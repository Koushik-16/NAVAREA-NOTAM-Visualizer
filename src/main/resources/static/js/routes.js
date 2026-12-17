/*
 * Route planning: waypoints placed on the chart or typed in, legs along great circles or rhumb lines, turns at
 * waypoints drawn as arcs, times from the speed of each leg, the warnings within a corridor either side of the
 * route, and the voyage played back with the ship moving along it. Routes are kept in the database, each
 * belonging to the account that made it, and can be shared read-only. RTZ (IEC 61174), GPX and CSV go in and out.
 *
 * The path is worked out here the same way as on the server (RouteGeometry.java), so it follows the mouse while a
 * waypoint is dragged. What is stored, and the check against the warnings, is the server's own calculation.
 */
(function () {
    'use strict';

    var API = 'api/';
    var EARTH_RADIUS_NM = 3440.065;
    var STEP_NM = 5;
    var ARC_STEP_DEG = 5;
    var MAX_SHARE_OF_LEG = 0.45;
    var MAX_WAYPOINTS = 500;
    var MAX_WAIT_HOURS = 720;
    var PLAN_DELAY_MS = 700;
    var ROUTE_COLOR = '#ff4fd8';
    var SHIP_COLOR = '#ffe14d';
    var DETOUR_COLOR = '#39d98a';

    var app = null;
    var $ = function (id) { return document.getElementById(id); };

    var route = blankRoute();
    var built = null;
    /** Counts each new build of the path, so the 3D globe redraws the voyage only when it changed. */
    var builtVersion = 0;
    var plan = null;
    var dirty = false;
    var addMode = false;
    var selected = -1;
    var planTimer = null;
    var planRequest = null;
    var playback = { hours: 0, playing: false, last: null, rate: 600, nearShip: {} };

    var pathSource, wpSource, handleSource, corridorSource, warnSource, shipSource, detourSource;
    var pathLayer, wpLayer, handleLayer, corridorLayer, warnLayer, shipLayer, detourLayer, modify;
    var drawing = null;     // who paints the route: the graphics card, GeoServer or the browser (js/drawmode.js)
    var detour = null;
    var detourRequest = null;
    var planHooks = [];

    function blankRoute() {
        return { id: null, version: null, mine: true, owner: null, name: '', shared: false, notes: '', departure: '', speedKn: 12, corridorNm: 5,
            fuelTonnesPerDay: null, designSpeedKn: null, waypoints: [] };
    }

    // ---- Navigation on the sphere: the same formulas as RouteGeometry.java and GeoMath.java ----

    function rad(d) { return d * Math.PI / 180; }
    function deg(r) { return r * 180 / Math.PI; }

    function continuous(lon, near) {
        while (lon - near > 180) { lon -= 360; }
        while (lon - near < -180) { lon += 360; }
        return lon;
    }

    function normalized(lon) {
        var value = ((lon + 180) % 360 + 360) % 360 - 180;
        return value === -180 && lon > 0 ? 180 : value;
    }

    function distanceNm(a, b) {
        var dLat = rad(b[0] - a[0]);
        var dLon = rad(b[1] - a[1]);
        var h = Math.pow(Math.sin(dLat / 2), 2) + Math.cos(rad(a[0])) * Math.cos(rad(b[0])) * Math.pow(Math.sin(dLon / 2), 2);
        return 2 * EARTH_RADIUS_NM * Math.atan2(Math.sqrt(h), Math.sqrt(1 - h));
    }

    function bearing(a, b) {
        var lat1 = rad(a[0]);
        var lat2 = rad(b[0]);
        var dLon = rad(b[1] - a[1]);
        var y = Math.sin(dLon) * Math.cos(lat2);
        var x = Math.cos(lat1) * Math.sin(lat2) - Math.sin(lat1) * Math.cos(lat2) * Math.cos(dLon);
        return (deg(Math.atan2(y, x)) + 360) % 360;
    }

    function destination(from, nm, courseDeg) {
        var angular = nm / EARTH_RADIUS_NM;
        var theta = rad(courseDeg);
        var lat1 = rad(from[0]);
        var lon1 = rad(from[1]);
        var lat2 = Math.asin(Math.sin(lat1) * Math.cos(angular) + Math.cos(lat1) * Math.sin(angular) * Math.cos(theta));
        var lon2 = lon1 + Math.atan2(Math.sin(theta) * Math.sin(angular) * Math.cos(lat1), Math.cos(angular) - Math.sin(lat1) * Math.sin(lat2));
        var lon = deg(lon2);
        if (lon > 180) { lon -= 360; } else if (lon < -180) { lon += 360; }
        return [deg(lat2), lon];
    }

    function unit(p) {
        var lat = rad(p[0]);
        var lon = rad(p[1]);
        return [Math.cos(lat) * Math.cos(lon), Math.cos(lat) * Math.sin(lon), Math.sin(lat)];
    }

    /** The great circle from a to b: the points after a, up to and including b, at most stepNm apart. */
    function greatCirclePath(from, to, stepNm) {
        var a = unit(from);
        var b = unit(to);
        var cross = [a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]];
        var angle = Math.atan2(Math.sqrt(cross[0] * cross[0] + cross[1] * cross[1] + cross[2] * cross[2]), a[0] * b[0] + a[1] * b[1] + a[2] * b[2]);
        var steps = Math.ceil(angle * EARTH_RADIUS_NM / stepNm);
        if (steps <= 1 || Math.PI - angle < 1e-9) { return [to]; }
        steps = Math.min(steps, 400);
        var sin = Math.sin(angle);
        var out = [];
        var previousLon = from[1];
        for (var k = 1; k < steps; k++) {
            var f = k / steps;
            var wa = Math.sin((1 - f) * angle) / sin;
            var wb = Math.sin(f * angle) / sin;
            var x = wa * a[0] + wb * b[0], y = wa * a[1] + wb * b[1], z = wa * a[2] + wb * b[2];
            var lon = continuous(deg(Math.atan2(y, x)), previousLon);
            out.push([deg(Math.atan2(z, Math.sqrt(x * x + y * y))), lon]);
            previousLon = lon;
        }
        out.push([to[0], continuous(to[1], previousLon)]);
        return out;
    }

    function mercatorY(latDeg) {
        var lat = Math.max(-89.9, Math.min(89.9, latDeg));
        return Math.log(Math.tan(Math.PI / 4 + rad(lat) / 2));
    }

    function latitudeOf(y) { return deg(2 * Math.atan(Math.exp(y)) - Math.PI / 2); }

    function rhumbCourse(from, to) {
        var dLon = rad(continuous(to[1], from[1]) - from[1]);
        var dPsi = mercatorY(to[0]) - mercatorY(from[0]);
        return (deg(Math.atan2(dLon, dPsi)) + 360) % 360;
    }

    function rhumbDistanceNm(from, to) {
        var dLat = rad(to[0] - from[0]);
        var dLon = rad(continuous(to[1], from[1]) - from[1]);
        var dPsi = mercatorY(to[0]) - mercatorY(from[0]);
        var q = Math.abs(dPsi) > 1e-12 ? dLat / dPsi : Math.cos(rad(from[0]));
        return Math.sqrt(dLat * dLat + q * q * dLon * dLon) * EARTH_RADIUS_NM;
    }

    function rhumbDestination(from, nm, courseDeg) {
        var delta = nm / EARTH_RADIUS_NM;
        var theta = rad(courseDeg);
        var lat1 = rad(from[0]);
        var lat2 = Math.max(-Math.PI / 2 + 1e-9, Math.min(Math.PI / 2 - 1e-9, lat1 + delta * Math.cos(theta)));
        var dPsi = mercatorY(deg(lat2)) - mercatorY(from[0]);
        var q = Math.abs(dPsi) > 1e-12 ? (lat2 - lat1) / dPsi : Math.cos(lat1);
        return [deg(lat2), from[1] + deg(delta * Math.sin(theta) / q)];
    }

    function legTypeOf(w) { return w.legType === 'RL' ? 'RL' : 'GC'; }

    function departureCourse(a, b, type) { return type === 'RL' ? rhumbCourse(a, b) : bearing(a, b); }
    function arrivalCourse(a, b, type) { return type === 'RL' ? rhumbCourse(a, b) : (bearing(b, a) + 180) % 360; }
    function legLength(a, b, type) { return type === 'RL' ? rhumbDistanceNm(a, b) : distanceNm(a, b); }

    function signedTurn(from, to) {
        var turn = ((to - from) % 360 + 540) % 360 - 180;
        return turn === -180 ? 180 : turn;
    }

    function alongFrom(origin, toward, nm, type) {
        var p = type === 'RL' ? rhumbDestination(origin, nm, rhumbCourse(origin, toward)) : destination(origin, nm, bearing(origin, toward));
        return [p[0], continuous(p[1], origin[1])];
    }

    function legPath(from, to, type) {
        if (type !== 'RL') { return greatCirclePath(from, to, STEP_NM); }
        var steps = Math.max(1, Math.ceil(rhumbDistanceNm(from, to) / STEP_NM));
        var y1 = mercatorY(from[0]);
        var y2 = mercatorY(to[0]);
        var dLon = to[1] - from[1];
        var out = [];
        for (var k = 1; k <= steps; k++) {
            var f = k / steps;
            out.push(k === steps ? to : [latitudeOf(y1 + (y2 - y1) * f), from[1] + dLon * f]);
        }
        return out;
    }

    /** The sailed path: legs, turn arcs, and distance and time to every point. See RouteGeometry.build. */
    function buildPath(waypoints, defaultSpeed) {
        var n = waypoints.length;
        if (n < 2) { return null; }
        var at = [];
        var previousLon = waypoints[0].lon;
        waypoints.forEach(function (w) {
            var lon = continuous(w.lon, previousLon);
            at.push([w.lat, lon]);
            previousLon = lon;
        });
        var turnIn = [], turnOut = [], arcs = [];
        for (var i = 1; i < n - 1; i++) {
            var radius = Number(waypoints[i].turnRadiusNm) || 0;
            if (radius <= 0) { continue; }
            var inType = legTypeOf(waypoints[i - 1]);
            var outType = legTypeOf(waypoints[i]);
            var courseIn = arrivalCourse(at[i - 1], at[i], inType);
            var courseOut = departureCourse(at[i], at[i + 1], outType);
            var turn = signedTurn(courseIn, courseOut);
            if (Math.abs(turn) < 0.5 || Math.abs(turn) > 179) { continue; }
            var half = rad(Math.abs(turn) / 2);
            var cut = radius * Math.tan(half);
            var limit = MAX_SHARE_OF_LEG * Math.min(legLength(at[i - 1], at[i], inType), legLength(at[i], at[i + 1], outType));
            if (cut > limit) { cut = limit; }
            if (cut < 1e-4) { continue; }
            var effective = cut / Math.tan(half);
            var start = alongFrom(at[i], at[i - 1], cut, inType);
            var end = alongFrom(at[i], at[i + 1], cut, outType);
            var side = turn > 0 ? 1 : -1;
            var centre = destination(start, effective, courseIn + 90 * side);
            centre[1] = continuous(centre[1], start[1]);
            var fromBearing = bearing(centre, start);
            var sweep = Math.abs(turn);
            var steps = Math.max(2, Math.ceil(sweep / ARC_STEP_DEG));
            var arc = [];
            for (var k = 0; k <= steps; k++) {
                var p = k === 0 ? start : k === steps ? end : destination(centre, effective, fromBearing + side * sweep * k / steps);
                arc.push([p[0], continuous(p[1], start[1])]);
            }
            turnIn[i] = start;
            turnOut[i] = end;
            arcs[i] = arc;
        }

        var points = [at[0]];
        var legOf = [0];
        var passIndex = [0];
        for (var j = 0; j < n - 1; j++) {
            var from = turnOut[j] || at[j];
            var to = turnIn[j + 1] || at[j + 1];
            legPath(from, to, legTypeOf(waypoints[j])).forEach(function (p) { points.push(p); legOf.push(j); });
            var arcHere = arcs[j + 1];
            if (!arcHere) {
                passIndex.push(points.length - 1);
            } else {
                var middle = Math.floor(arcHere.length / 2);
                for (var m = 1; m < arcHere.length; m++) {
                    points.push(arcHere[m]);
                    legOf.push(m <= middle ? j : j + 1);
                    if (m === middle) { passIndex.push(points.length - 1); }
                }
            }
        }

        var waitAt = {};
        for (var wi = 0; wi < n - 1; wi++) {
            var wait = waitOf(waypoints[wi]);
            if (wait > 0) { waitAt[passIndex[wi]] = (waitAt[passIndex[wi]] || 0) + wait; }
        }
        var path = [];
        var pathIndexOf = [];
        var nm = 0, hours = 0;
        for (var q = 0; q < points.length; q++) {
            if (q > 0) {
                var step = distanceNm(points[q - 1], points[q]);
                nm += step;
                hours += step / speedOf(waypoints[legOf[q]], defaultSpeed);
            }
            path.push({ lat: points[q][0], lon: points[q][1], nm: nm, hours: hours, leg: legOf[q] });
            pathIndexOf[q] = path.length - 1;
            if (waitAt[q]) {
                hours += waitAt[q];
                path.push({ lat: points[q][0], lon: points[q][1], nm: nm, hours: hours, leg: legOf[q], waiting: true });
            }
        }
        var legs = [];
        for (var l = 0; l < n - 1; l++) {
            var type = legTypeOf(waypoints[l]);
            var speed = speedOf(waypoints[l], defaultSpeed);
            var length = legLength(at[l], at[l + 1], type);
            legs.push({ type: type, course: departureCourse(at[l], at[l + 1], type), nm: length, speed: speed, hours: length / speed });
        }
        return {
            path: path,
            passes: passIndex.map(function (index, i) {
                var at = path[pathIndexOf[index]];
                return { nm: at.nm, hours: at.hours, departHours: at.hours + (i < n - 1 ? waitOf(waypoints[i]) : 0), index: pathIndexOf[index] };
            }),
            legs: legs,
            lengthNm: nm,
            durationHours: hours
        };
    }

    /** Hours spent at a waypoint before sailing on: a port call, an anchorage. */
    function waitOf(w) {
        var wait = Number(w.waitHours);
        return wait > 0 && wait <= MAX_WAIT_HOURS ? wait : 0;
    }

    function speedOf(w, fallback) {
        var speed = Number(w.speedKn);
        return speed > 0 ? speed : fallback;
    }

    // ---- Formats ----

    function nm(value) { return (value >= 100 ? value.toFixed(1) : value.toFixed(2)) + ' NM'; }

    function duration(hours) {
        if (!isFinite(hours)) { return '–'; }
        var minutes = Math.round(hours * 60);
        var days = Math.floor(minutes / 1440);
        var h = Math.floor((minutes % 1440) / 60);
        var m = minutes % 60;
        return (days ? days + 'd ' : '') + String(h).padStart(2, '0') + 'h ' + String(m).padStart(2, '0') + 'm';
    }

    function departureTime() {
        var value = $('rtDeparture').value;
        if (!value) { return null; }
        var time = Date.parse(value + (value.length === 16 ? ':00' : '') + 'Z');
        return isNaN(time) ? null : time;
    }

    function timeAt(hours) {
        var start = departureTime();
        if (start === null) { return '+' + duration(hours); }
        return app.formatUtc(new Date(start + hours * 3600000).toISOString());
    }

    function course(value) { return app.threeDigits(value) + '°T'; }

    function shortPosition(lat, lon) { return app.formatPosition(lat, normalized(lon)); }

    // ---- Typed positions: the common forms here, anything else through the server's coordinate reader ----

    var HEMI_PAIR = /^\s*(\d{1,2}(?:[.,]\d+)?)(?:[°\s:-]+(\d{1,2}(?:[.,]\d+)?))?(?:['\s:-]+(\d{1,2}(?:[.,]\d+)?))?["'\s]*([NS])[\s,;/]+(\d{1,3}(?:[.,]\d+)?)(?:[°\s:-]+(\d{1,2}(?:[.,]\d+)?))?(?:['\s:-]+(\d{1,2}(?:[.,]\d+)?))?["'\s]*([EW])\s*$/i;
    var DECIMAL_PAIR = /^\s*(-?\d{1,2}(?:\.\d+)?)\s*[,;\s]\s*(-?\d{1,3}(?:\.\d+)?)\s*$/;

    function partsToDegrees(d, m, s) {
        var number = function (v) { return v ? Number(String(v).replace(',', '.')) : 0; };
        return number(d) + number(m) / 60 + number(s) / 3600;
    }

    function parsePositionLocally(text) {
        var match = HEMI_PAIR.exec(text);
        if (match) {
            var lat = partsToDegrees(match[1], match[2], match[3]) * (/S/i.test(match[4]) ? -1 : 1);
            var lon = partsToDegrees(match[5], match[6], match[7]) * (/W/i.test(match[8]) ? -1 : 1);
            return Math.abs(lat) <= 90 && Math.abs(lon) <= 180 ? [lat, lon] : null;
        }
        match = DECIMAL_PAIR.exec(text);
        if (match) {
            var la = Number(match[1]);
            var lo = Number(match[2]);
            return Math.abs(la) <= 90 && Math.abs(lo) <= 180 ? [la, lo] : null;
        }
        return null;
    }

    /** All positions in a text, in order, in any notation the server reads (DMS, MGRS, GEOREF, ...). */
    function positionsFromServer(text) {
        return app.postJson(API + 'preview', { text: text }).then(function (areas) {
            var out = [];
            areas.forEach(function (area) {
                (area.vertices || []).forEach(function (v) { out.push([v[0], v[1]]); });
            });
            return out;
        });
    }

    function parsePosition(text) {
        var local = parsePositionLocally(text);
        if (local) { return Promise.resolve(local); }
        return positionsFromServer(text).then(function (found) {
            if (found.length !== 1) { throw new Error('Type one position, such as 18-55.2N 072-49.8E.'); }
            return found[0];
        });
    }

    // ---- Map layers ----

    function createLayers() {
        var map = app.map;
        pathSource = new ol.source.Vector();
        wpSource = new ol.source.Vector();
        handleSource = new ol.source.Vector();
        corridorSource = new ol.source.Vector();
        warnSource = new ol.source.Vector();
        shipSource = new ol.source.Vector();
        detourSource = new ol.source.Vector();
        detourLayer = new ol.layer.Vector({ source: detourSource, zIndex: 10, visible: false, style: [
            new ol.style.Style({ stroke: new ol.style.Stroke({ color: 'rgba(0,0,0,0.6)', width: 5 }) }),
            new ol.style.Style({
                stroke: new ol.style.Stroke({ color: DETOUR_COLOR, width: 3, lineDash: [10, 6] }),
                image: new ol.style.Circle({ radius: 6, fill: new ol.style.Fill({ color: DETOUR_COLOR }), stroke: new ol.style.Stroke({ color: '#000', width: 1.5 }) })
            })
        ] });
        corridorLayer = new ol.layer.Vector({ source: corridorSource, style: corridorStyle, zIndex: 8, visible: false });
        warnLayer = new ol.layer.Vector({ source: warnSource, style: warningStyle, zIndex: 9, visible: false });
        pathLayer = new ol.layer.Vector({ source: pathSource, style: pathStyle, zIndex: 10, visible: false, updateWhileInteracting: true, updateWhileAnimating: true });
        handleLayer = new ol.layer.Vector({ source: handleSource, style: handleStyle, zIndex: 11, visible: false });
        wpLayer = new ol.layer.Vector({ source: wpSource, style: waypointStyle, zIndex: 12, visible: false, updateWhileInteracting: true });
        shipLayer = new ol.layer.Vector({ source: shipSource, style: shipStyle, zIndex: 13, visible: false, updateWhileAnimating: true, updateWhileInteracting: true });
        // Drawn on the 3D globe too (the ship itself has its own there).
        [detourLayer, corridorLayer, warnLayer, pathLayer, wpLayer].forEach(function (l) { l.set('globe', true); });
        [corridorLayer, warnLayer, pathLayer, detourLayer, handleLayer, wpLayer, shipLayer].forEach(function (layer) { map.addLayer(layer); });

        var plainDetour = detourLayer.getStyleFunction();
        drawing = window.NavDraw.create(app, { zIndex: 10, parts: [
            { layer: corridorLayer, style: corridorStyle, shape: function () { return { kind: 'corridor' }; },
                flat: { 'fill-color': [255, 79, 216, 0.08], 'stroke-color': [255, 79, 216, 0.6], 'stroke-width': 1, 'stroke-line-dash': [4, 4] } },
            { layer: detourLayer, style: plainDetour, shape: function (f) { return f.getGeometry().getType() === 'Point' ? null : { kind: 'detour' }; }, flat: null },
            { layer: pathLayer, style: pathStyle, labels: pathLabel,
                shape: function (f) { return { kind: f.get('legType') === 'RL' ? 'rhumb' : 'route', label: f.get('label') }; },
                flat: [
                    { style: { 'stroke-color': [0, 0, 0, 0.55], 'stroke-width': 6, 'stroke-line-cap': 'round', 'stroke-line-join': 'round' } },
                    { filter: ['==', ['get', 'legType'], 'RL'], style: { 'stroke-color': ROUTE_COLOR, 'stroke-width': 3, 'stroke-line-dash': [10, 6] } },
                    { filter: ['!=', ['get', 'legType'], 'RL'], style: { 'stroke-color': ROUTE_COLOR, 'stroke-width': 3, 'stroke-line-cap': 'round', 'stroke-line-join': 'round' } }
                ] },
            { layer: wpLayer, style: waypointStyle, flat: null, over: function (f) { return f.get('index') === selected; },
                shape: function (f) {
                    var w = route.waypoints[f.get('index')];
                    return { kind: 'waypoint', label: (f.get('index') + 1) + (w && w.name ? ' ' + w.name : '') };
                } }
        ] });

        modify = new ol.interaction.Modify({ source: wpSource, pixelTolerance: 10, style: function () { return null; } });
        modify.setActive(false);
        modify.on('modifystart', function () { stopPlayback(); });
        modify.on('modifyend', function (event) {
            event.features.forEach(function (feature) {
                var index = feature.get('index');
                var p = ol.proj.toLonLat(feature.getGeometry().getCoordinates());
                route.waypoints[index].lat = clampLat(p[1]);
                route.waypoints[index].lon = normalized(p[0]);
            });
            changed();
        });
        // While a waypoint is dragged, the path follows it.
        wpSource.on('changefeature', function (event) {
            var feature = event.feature;
            var index = feature.get('index');
            if (index === undefined || !route.waypoints[index]) { return; }
            var p = ol.proj.toLonLat(feature.getGeometry().getCoordinates());
            route.waypoints[index].lat = clampLat(p[1]);
            route.waypoints[index].lon = normalized(p[0]);
            requestRedrawPath();
        });
        map.addInteraction(modify);

        app.onMapClick(onMapClick);
        map.on('pointermove', function (event) {
            if (event.dragging || !isActive() || app.isMeasuring()) { return; }
            var over = map.hasFeatureAtPixel(event.pixel, { layerFilter: function (l) { return l === wpLayer || l === handleLayer || l === warnLayer; }, hitTolerance: 6 });
            map.getTargetElement().style.cursor = over ? 'pointer' : (addMode ? 'crosshair' : '');
        });
    }

    function clampLat(lat) { return Math.max(-85, Math.min(85, lat)); }

    var redrawQueued = false;
    function requestRedrawPath() {
        if (redrawQueued) { return; }
        redrawQueued = true;
        requestAnimationFrame(function () {
            redrawQueued = false;
            built = buildPath(route.waypoints, routeSpeed());
            builtVersion++;
            drawPath();
            renderSummary();
        });
    }

    function toMap(lat, lon) { return ol.proj.fromLonLat([lon, lat]); }

    function pathStyle(feature, resolution) {
        var rl = feature.get('legType') === 'RL';
        var styles = [
            new ol.style.Style({ stroke: new ol.style.Stroke({ color: 'rgba(0,0,0,.55)', width: 6 }) }),
            new ol.style.Style({ stroke: new ol.style.Stroke({ color: feature.get('done') ? '#9aa7b4' : ROUTE_COLOR, width: 3, lineDash: rl ? [10, 6] : undefined }) })
        ];
        return styles.concat(pathLabel(feature, resolution));
    }

    /** The length and course of a leg, when there is room for them. */
    function pathLabel(feature, resolution) {
        var styles = [];
        var label = feature.get('label');
        var geometry = feature.getGeometry();
        if (label && geometry.getLength() / resolution > 140) {
            styles.push(new ol.style.Style({
                geometry: new ol.geom.Point(geometry.getCoordinateAt(0.5)),
                text: new ol.style.Text({
                    text: label, font: '600 11px Consolas, monospace', offsetY: -14, overflow: true,
                    fill: new ol.style.Fill({ color: '#fff' }), backgroundFill: new ol.style.Fill({ color: 'rgba(60,8,52,.88)' }), padding: [2, 5, 2, 5]
                })
            }));
        }
        return styles;
    }

    function waypointStyle(feature) {
        var index = feature.get('index');
        var isSelected = index === selected;
        var w = route.waypoints[index];
        return new ol.style.Style({
            image: new ol.style.Circle({
                radius: isSelected ? 9 : 7,
                fill: new ol.style.Fill({ color: isSelected ? '#ffffff' : ROUTE_COLOR }),
                stroke: new ol.style.Stroke({ color: isSelected ? ROUTE_COLOR : '#ffffff', width: 2 })
            }),
            text: new ol.style.Text({
                text: (w && w.name) ? (index + 1) + ' ' + w.name : String(index + 1),
                font: '700 11px system-ui, sans-serif', offsetX: 12, offsetY: -12, textAlign: 'left',
                fill: new ol.style.Fill({ color: '#fff' }), stroke: new ol.style.Stroke({ color: 'rgba(0,0,0,.85)', width: 3 })
            })
        });
    }

    var handleStyleCache = new ol.style.Style({
        image: new ol.style.Circle({ radius: 6, fill: new ol.style.Fill({ color: 'rgba(255,79,216,.25)' }), stroke: new ol.style.Stroke({ color: ROUTE_COLOR, width: 1.5 }) }),
        text: new ol.style.Text({ text: '+', font: '700 12px system-ui, sans-serif', fill: new ol.style.Fill({ color: '#fff' }) })
    });
    function handleStyle() { return handleStyleCache; }

    function corridorStyle() {
        return new ol.style.Style({
            fill: new ol.style.Fill({ color: 'rgba(255,79,216,.08)' }),
            stroke: new ol.style.Stroke({ color: 'rgba(255,79,216,.6)', width: 1, lineDash: [4, 4] })
        });
    }

    function warningStyle(feature) {
        var color = app.severityColors[feature.get('severity')] || '#8aa0b8';
        var near = playback.nearShip[feature.get('warningId')];
        var faded = feature.get('faded');
        var rgb = ol.color.asArray(color);
        return new ol.style.Style({
            fill: new ol.style.Fill({ color: [rgb[0], rgb[1], rgb[2], near ? 0.45 : faded ? 0.06 : 0.22] }),
            stroke: new ol.style.Stroke({ color: near ? '#ffffff' : color, width: near ? 3 : 2, lineDash: faded ? [4, 4] : undefined }),
            image: new ol.style.Circle({ radius: near ? 9 : 6, fill: new ol.style.Fill({ color: [rgb[0], rgb[1], rgb[2], 0.5] }), stroke: new ol.style.Stroke({ color: near ? '#fff' : color, width: 2 }) })
        });
    }

    function shipStyle(feature) {
        if (feature.get('kind') === 'trail') {
            return new ol.style.Style({ stroke: new ol.style.Stroke({ color: SHIP_COLOR, width: 4 }) });
        }
        return new ol.style.Style({ image: window.NavIcons.style('ship', SHIP_COLOR, feature.get('course'), 34) });
    }

    function setLayersVisible(on) {
        [corridorLayer, warnLayer, pathLayer, detourLayer, handleLayer, wpLayer, shipLayer].forEach(function (layer) { layer.setVisible(on); });
        drawing.show(on);
        modify.setActive(on && editable());
        if (!on) { setAddMode(false); stopPlayback(); }
    }

    // ---- Drawing the route ----

    function render() {
        built = buildPath(route.waypoints, routeSpeed());
        builtVersion++;
        drawWaypoints();
        drawPath();
        renderTable();
        renderSummary();
        renderVoyage();
    }

    function drawWaypoints() {
        wpSource.clear(true);
        handleSource.clear(true);
        var features = route.waypoints.map(function (w, index) {
            var f = new ol.Feature({ geometry: new ol.geom.Point(toMap(w.lat, w.lon)) });
            f.set('index', index);
            f.set('kind', 'waypoint');
            return f;
        });
        wpSource.addFeatures(features);
    }

    function drawPath() {
        pathSource.clear(true);
        handleSource.clear(true);
        if (!built) { return; }
        var path = built.path;
        // One feature per leg, so each is drawn in its own manner and labelled with its length and course.
        var groups = [];
        var current = null;
        for (var i = 0; i < path.length; i++) {
            var p = path[i];
            if (!current || current.leg !== p.leg) {
                current = { leg: p.leg, coordinates: current ? [current.coordinates[current.coordinates.length - 1]] : [] };
                groups.push(current);
            }
            current.coordinates.push(toMap(p.lat, p.lon));
        }
        groups.forEach(function (group) {
            if (group.coordinates.length < 2) { return; }
            var leg = built.legs[group.leg];
            var f = new ol.Feature({ geometry: new ol.geom.LineString(group.coordinates) });
            f.set('legType', leg.type);
            f.set('label', nm(leg.nm) + '  ' + course(leg.course) + (leg.type === 'RL' ? '  RL' : ''));
            pathSource.addFeature(f);
        });
        if (editable()) {
            built.passes.forEach(function (pass, index) {
                if (index === built.passes.length - 1) { return; }
                var middle = (pass.nm + built.passes[index + 1].nm) / 2;
                var point = pointAtDistance(middle);
                var f = new ol.Feature({ geometry: new ol.geom.Point(toMap(point.lat, point.lon)) });
                f.set('kind', 'handle');
                f.set('leg', index);
                f.set('lat', point.lat);
                f.set('lon', normalized(point.lon));
                handleSource.addFeature(f);
            });
        }
    }

    function pointAtDistance(target) {
        var path = built.path;
        for (var i = 1; i < path.length; i++) {
            if (path[i].nm >= target) {
                var a = path[i - 1], b = path[i];
                var f = b.nm > a.nm ? (target - a.nm) / (b.nm - a.nm) : 0;
                return { lat: a.lat + (b.lat - a.lat) * f, lon: a.lon + (b.lon - a.lon) * f };
            }
        }
        return path[path.length - 1];
    }

    // ---- The waypoint table ----

    function renderTable() {
        var body = $('rtRows');
        body.textContent = '';
        var canEdit = editable();
        route.waypoints.forEach(function (w, index) {
            var leg = built && built.legs[index];
            var pass = built && built.passes[index];
            var row = app.el('tr', { 'class': index === selected ? 'selected' : '', 'data-index': index });
            row.addEventListener('click', function (event) {
                if (event.target.closest('input,select,button')) { return; }
                selectWaypoint(index, true);
            });
            row.appendChild(app.el('td', { 'class': 'num', text: String(index + 1) }));
            var name = app.el('input', { 'class': 'input', type: 'text', maxlength: '60', value: w.name || '', 'aria-label': 'Name of waypoint ' + (index + 1), placeholder: 'WP' + (index + 1) });
            name.disabled = !canEdit;
            name.addEventListener('change', function () { w.name = name.value.trim(); changed(true); });
            var position = app.el('input', { 'class': 'input pos', type: 'text', value: shortPosition(w.lat, w.lon), 'aria-label': 'Position of waypoint ' + (index + 1), spellcheck: 'false' });
            position.disabled = !canEdit;
            position.addEventListener('change', function () {
                parsePosition(position.value).then(function (p) {
                    w.lat = clampLat(p[0]);
                    w.lon = normalized(p[1]);
                    changed();
                }).catch(function (error) {
                    position.classList.add('bad');
                    app.toast(error.message, 'error');
                });
            });
            row.appendChild(app.el('td', { 'class': 'wp' }, [name, position]));
            var last = index === route.waypoints.length - 1;
            var legType = app.el('select', { 'class': 'input', 'aria-label': 'Leg from waypoint ' + (index + 1), title: 'GC: great circle, the shortest way. RL: rhumb line, a constant course.' }, [
                app.el('option', { value: 'GC', text: 'GC' }), app.el('option', { value: 'RL', text: 'RL' })
            ]);
            legType.value = legTypeOf(w);
            legType.disabled = !canEdit || last;
            legType.addEventListener('change', function () { w.legType = legType.value; changed(); });
            row.appendChild(app.el('td', {}, [last ? app.el('span', { 'class': 'muted', text: '–' }) : legType]));
            var speed = app.el('input', { 'class': 'input num', type: 'number', min: '0.1', max: '60', step: '0.1', value: w.speedKn || '', placeholder: String(routeSpeed()), 'aria-label': 'Speed on the leg from waypoint ' + (index + 1) });
            speed.disabled = !canEdit || last;
            speed.addEventListener('change', function () {
                var value = Number(speed.value);
                w.speedKn = speed.value === '' ? null : (value > 0 && value <= 60 ? value : w.speedKn);
                changed();
            });
            row.appendChild(app.el('td', {}, [last ? null : speed]));
            var turn = app.el('input', { 'class': 'input num', type: 'number', min: '0', max: '50', step: '0.1', value: w.turnRadiusNm || '', placeholder: '0', 'aria-label': 'Turn radius at waypoint ' + (index + 1), title: 'Turn radius in NM. The turn is drawn as an arc.' });
            turn.disabled = !canEdit || index === 0 || last;
            turn.addEventListener('change', function () {
                var value = Number(turn.value);
                w.turnRadiusNm = value >= 0 && value <= 50 ? value : 0;
                changed();
            });
            row.appendChild(app.el('td', {}, [index === 0 || last ? null : turn]));
            var wait = app.el('input', { 'class': 'input num', type: 'number', min: '0', max: String(MAX_WAIT_HOURS), step: '0.5', value: w.waitHours || '', placeholder: '0',
                'aria-label': 'Hours at waypoint ' + (index + 1), title: 'Hours spent here before sailing on: a port call, an anchorage, waiting for a pilot or a berth.' });
            wait.disabled = !canEdit || last;
            wait.addEventListener('change', function () {
                var value = Number(wait.value);
                w.waitHours = value >= 0 && value <= MAX_WAIT_HOURS ? value : 0;
                changed();
            });
            row.appendChild(app.el('td', {}, [last ? null : wait]));
            row.appendChild(app.el('td', { 'class': 'info' }, [
                app.el('div', { text: leg ? course(leg.course) + '  ' + nm(leg.nm) : '' }),
                app.el('div', { 'class': 'muted', text: passText(pass) })
            ]));
            var remove = app.el('button', { type: 'button', 'class': 'icon-btn small', title: 'Remove waypoint ' + (index + 1), 'aria-label': 'Remove waypoint ' + (index + 1),
                onclick: function () { removeWaypoint(index); } }, [app.icon('close')]);
            remove.disabled = !canEdit;
            row.appendChild(app.el('td', {}, [remove]));
            body.appendChild(row);
        });
        $('rtEmpty').hidden = route.waypoints.length > 0;
    }

    /** When the ship is at a waypoint: arrival, and departure after a wait. */
    function passText(pass) {
        if (!pass) { return ''; }
        return pass.departHours > pass.hours + 1e-9 ? 'arr ' + timeAt(pass.hours) + ' · dep ' + timeAt(pass.departHours) : timeAt(pass.hours);
    }

    function renderSummary() {
        var box = $('rtSummary');
        box.textContent = '';
        if (!built) {
            box.appendChild(app.el('span', { 'class': 'muted', text: route.waypoints.length === 1 ? 'Add a second waypoint.' : 'No route yet.' }));
            return;
        }
        var start = departureTime();
        var items = [
            ['Distance', nm(built.lengthNm)],
            ['Time', duration(built.durationHours)],
            ['Legs', String(built.legs.length)],
            ['Arrival', start === null ? 'Set a departure time' : app.formatUtc(new Date(start + built.durationHours * 3600000).toISOString())]
        ];
        items.forEach(function (item) {
            box.appendChild(app.el('div', {}, [app.el('span', { 'class': 'muted', text: item[0] }), app.el('b', { text: item[1] })]));
        });
        // Row labels follow the drag, without rebuilding the inputs under the pointer.
        Array.prototype.forEach.call($('rtRows').children, function (row, index) {
            var cells = row.children;
            var leg = built.legs[index];
            var pass = built.passes[index];
            if (cells.length > 6 && cells[6].children.length === 2) {
                cells[6].children[0].textContent = leg ? course(leg.course) + '  ' + nm(leg.nm) : '';
                cells[6].children[1].textContent = passText(pass);
            }
        });
    }

    // ---- Editing ----

    function editable() { return route.mine; }

    function routeSpeed() {
        var value = Number($('rtSpeed').value);
        return value > 0 && value <= 60 ? value : 12;
    }

    function changed(textOnly) {
        dirty = true;
        if (!textOnly) { clearDetour(); }
        renderState();
        if (textOnly) {
            wpSource.changed();
            return;
        }
        render();
        schedulePlan();
    }

    function selectWaypoint(index, zoom) {
        selected = index;
        wpSource.changed();
        Array.prototype.forEach.call($('rtRows').children, function (row, i) { row.classList.toggle('selected', i === index); });
        var w = route.waypoints[index];
        if (zoom && w) {
            app.map.getView().animate({ center: toMap(w.lat, w.lon), duration: 250 });
        }
    }

    function appendWaypoint(lat, lon) {
        if (route.waypoints.length >= MAX_WAYPOINTS) { app.toast('A route can have at most ' + MAX_WAYPOINTS + ' waypoints.', 'error'); return; }
        route.waypoints.push({ name: '', lat: clampLat(lat), lon: normalized(lon), legType: 'GC', speedKn: null, turnRadiusNm: 0, waitHours: 0 });
        selected = route.waypoints.length - 1;
        changed();
    }

    function insertWaypoint(at, lat, lon) {
        if (route.waypoints.length >= MAX_WAYPOINTS) { app.toast('A route can have at most ' + MAX_WAYPOINTS + ' waypoints.', 'error'); return; }
        var previous = route.waypoints[at - 1] || {};
        route.waypoints.splice(at, 0, { name: '', lat: clampLat(lat), lon: normalized(lon), legType: legTypeOf(previous), speedKn: previous.speedKn || null, turnRadiusNm: 0, waitHours: 0 });
        selected = at;
        changed();
    }

    function removeWaypoint(index) {
        route.waypoints.splice(index, 1);
        selected = Math.min(selected, route.waypoints.length - 1);
        changed();
    }

    function setAddMode(on) {
        addMode = on && editable();
        var button = $('rtAddMode');
        button.classList.toggle('active', addMode);
        button.setAttribute('aria-pressed', String(addMode));
        button.textContent = addMode ? 'Stop adding' : 'Add waypoints on the map';
        if (app && app.map) { app.map.getTargetElement().style.cursor = addMode ? 'crosshair' : ''; }
        if (addMode) { app.showMapOnPhone(); }
    }

    function onMapClick(event) {
        if (!isActive()) { return false; }
        var map = app.map;
        var hit = null;
        map.forEachFeatureAtPixel(event.pixel, function (feature, layer) {
            if (layer === wpLayer || layer === handleLayer) { hit = feature; return true; }
            return false;
        }, { hitTolerance: 6 });
        if (hit && hit.get('kind') === 'waypoint') {
            selectWaypoint(hit.get('index'), false);
            return true;
        }
        if (hit && hit.get('kind') === 'handle' && editable()) {
            insertWaypoint(hit.get('leg') + 1, hit.get('lat'), hit.get('lon'));
            return true;
        }
        if (addMode) {
            var p = ol.proj.toLonLat(event.coordinate);
            appendWaypoint(p[1], p[0]);
            return true;
        }
        var warningId = null;
        map.forEachFeatureAtPixel(event.pixel, function (feature) {
            warningId = feature.get('warningId');
            return warningId != null;
        }, { layerFilter: function (layer) { return layer === warnLayer; }, hitTolerance: 4 });
        if (warningId != null) {
            app.selectWarning(warningId, true);
            return true;
        }
        return false;
    }

    function isActive() { return app && app.currentPage() === 'routes'; }

    // ---- Warnings along the route (asked of the server, which also stores nothing here) ----

    function payload() {
        var start = departureTime();
        return {
            name: $('rtName').value.trim(),
            shared: $('rtShared').checked,
            notes: $('rtNotes').value,
            departure: start === null ? null : new Date(start).toISOString(),
            speedKn: routeSpeed(),
            corridorNm: corridorNm(),
            fuelTonnesPerDay: Number($('rtFuel').value) > 0 ? Number($('rtFuel').value) : null,
            designSpeedKn: Number($('rtDesignSpeed').value) > 0 ? Number($('rtDesignSpeed').value) : null,
            version: route.version,
            waypoints: route.waypoints.map(function (w) {
                return { name: w.name || null, lat: w.lat, lon: w.lon, legType: legTypeOf(w), speedKn: Number(w.speedKn) > 0 ? Number(w.speedKn) : null, turnRadiusNm: Number(w.turnRadiusNm) || 0, waitHours: waitOf(w) };
            })
        };
    }

    function corridorNm() {
        var value = Number($('rtCorridor').value);
        return value >= 0 && value <= 200 ? value : 5;
    }

    function schedulePlan() {
        clearTimeout(planTimer);
        planTimer = setTimeout(requestPlan, PLAN_DELAY_MS);
    }

    function requestPlan() {
        if (planRequest) { planRequest.abort(); }
        if (route.waypoints.length < 2) {
            plan = null;
            warnSource.clear(true);
            corridorSource.clear(true);
            renderWarnings();
            planHooks.forEach(function (hook) { hook(null); });
            return;
        }
        planRequest = new AbortController();
        $('rtWarnings').setAttribute('aria-busy', 'true');
        app.apiFetch(API + 'routes/plan', {
            method: 'POST', signal: planRequest.signal,
            headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(payload())
        }).then(app.readJson).then(function (result) {
            plan = result;
            drawCorridor();
            drawWarnings();
            renderWarnings();
            renderVoyage();
            planHooks.forEach(function (hook) { hook(result); });
        }).catch(function (error) {
            if (error.name === 'AbortError') { return; }
            $('rtWarnings').textContent = '';
            $('rtWarnings').appendChild(app.el('div', { 'class': 'empty', text: error.message }));
        }).finally(function () {
            $('rtWarnings').removeAttribute('aria-busy');
        });
    }

    // ---- A way round the warnings (worked out by the server; nothing changes until it is accepted) ----

    function clearDetour() {
        if (detourRequest) { detourRequest.abort(); detourRequest = null; }
        detour = null;
        if (detourSource) { detourSource.clear(true); }
        if ($('rtAvoidResult')) { $('rtAvoidResult').textContent = ''; }
    }

    function findDetour() {
        if (route.waypoints.length < 2) { return; }
        clearDetour();
        detourRequest = new AbortController();
        var button = $('rtAvoid');
        button.disabled = true;
        $('rtAvoidResult').textContent = 'Looking for a way round…';
        app.apiFetch(API + 'routes/avoid', {
            method: 'POST', signal: detourRequest.signal,
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ route: payload(), marginNm: Number($('rtAvoidMargin').value), minSeverity: $('rtAvoidSeverity').value })
        }).then(app.readJson).then(function (result) {
            detour = result;
            drawDetour();
            renderDetour();
        }).catch(function (error) {
            if (error.name === 'AbortError') { return; }
            $('rtAvoidResult').textContent = error.message;
        }).finally(function () {
            detourRequest = null;
            renderState();
        });
    }

    function drawDetour() {
        detourSource.clear(true);
        if (!detour || !detour.addedWaypoints) { return; }
        var coords = buildPath(detour.waypoints, routeSpeed()).path.map(function (p) { return toMap(p.lat, p.lon); });
        detourSource.addFeature(new ol.Feature(new ol.geom.LineString(coords)));
        detour.waypoints.forEach(function (w) {
            if (/^Avoid \d+$/.test(w.name || '')) { detourSource.addFeature(new ol.Feature(new ol.geom.Point(toMap(w.lat, w.lon)))); }
        });
    }

    function renderDetour() {
        var box = $('rtAvoidResult');
        box.textContent = '';
        if (!detour) { return; }
        var names = function (list) { return list.map(function (w) { return w.identifier; }).join(', '); };
        if (!detour.addedWaypoints) {
            box.appendChild(app.el('p', { text: detour.unavoidable.length
                ? 'No way round was found. A start or end point, or the whole width of the way, lies inside: ' + names(detour.unavoidable) + '.'
                : 'The route already keeps clear of every warning at or above that severity.' }));
            return;
        }
        var extra = detour.lengthNmAfter - detour.lengthNmBefore;
        box.appendChild(app.el('p', { text: 'Adds ' + detour.addedWaypoints + ' waypoint' + (detour.addedWaypoints === 1 ? '' : 's') + ' (green on the chart), ' +
            nm(Math.max(0, extra)) + ' longer, ' + duration(Math.max(0, detour.durationHoursAfter - detour.durationHoursBefore)) + ' more.' }));
        if (detour.avoided.length) { box.appendChild(app.el('p', { 'class': 'muted', text: 'Keeps clear of: ' + names(detour.avoided) })); }
        if (detour.unavoidable.length) { box.appendChild(app.el('p', { 'class': 'field-error', text: 'Still crosses: ' + names(detour.unavoidable) })); }
        box.appendChild(app.el('div', { 'class': 'row' }, [
            app.el('button', { type: 'button', 'class': 'btn primary', text: 'Use this route', onclick: acceptDetour }),
            app.el('button', { type: 'button', 'class': 'btn', text: 'Discard', onclick: clearDetour })
        ]));
    }

    function acceptDetour() {
        if (!detour) { return; }
        route.waypoints = detour.waypoints.map(function (w) {
            return { name: w.name || '', lat: w.lat, lon: w.lon, legType: w.legType, speedKn: w.speedKn > 0 ? w.speedKn : null, turnRadiusNm: w.turnRadiusNm || 0, waitHours: waitOf(w) };
        });
        clearDetour();
        changed();
        app.toast('Route changed. Save it to keep it.', 'success');
    }

    function watchRoute() {
        if (!route.id) { return; }
        app.postJson(API + 'watches', {
            name: (route.name || 'Route') + ' (route)', kind: 'ROUTE', routeId: route.id,
            bufferNm: corridorNm(), minSeverity: $('rtAvoidSeverity').value || 'MEDIUM', types: []
        }).then(function () {
            app.toast('Watching this route. New warnings within ' + corridorNm() + ' NM will appear under the bell.', 'success');
            document.dispatchEvent(new CustomEvent('navapp:watches-changed'));
        }).catch(app.reportUnlessAborted);
    }

    /** The corridor: every point within its width of the path, drawn from the path's own points. */
    function drawCorridor() {
        corridorSource.clear(true);
        if (!built || corridorNm() <= 0) { return; }
        var width = corridorNm();
        var path = built.path;
        var left = [], right = [];
        for (var i = 0; i < path.length; i++) {
            var a = path[Math.max(0, i - 1)], b = path[Math.min(path.length - 1, i + 1)];
            var heading = bearing([a.lat, a.lon], [b.lat, b.lon]);
            var here = [path[i].lat, path[i].lon];
            var l = destination(here, width, heading - 90);
            var r = destination(here, width, heading + 90);
            left.push(toMap(l[0], continuous(l[1], path[i].lon)));
            right.push(toMap(r[0], continuous(r[1], path[i].lon)));
        }
        var first = path[0], last = path[path.length - 1];
        var capEnd = [], capStart = [];
        var endHeading = bearing([path[Math.max(0, path.length - 2)].lat, path[Math.max(0, path.length - 2)].lon], [last.lat, last.lon]);
        var startHeading = bearing([first.lat, first.lon], [path[1].lat, path[1].lon]);
        for (var k = 0; k <= 12; k++) {
            var e = destination([last.lat, last.lon], width, endHeading + 90 - 180 * k / 12);
            capEnd.push(toMap(e[0], continuous(e[1], last.lon)));
            var s = destination([first.lat, first.lon], width, startHeading - 90 - 180 * k / 12);
            capStart.push(toMap(s[0], continuous(s[1], first.lon)));
        }
        // Down the port side, round the end, back up the starboard side and round the start.
        var ring = left.concat(capEnd.reverse(), right.slice().reverse(), capStart.reverse());
        ring.push(ring[0]);
        corridorSource.addFeature(new ol.Feature({ geometry: new ol.geom.Polygon([ring]) }));
    }

    function drawWarnings() {
        warnSource.clear(true);
        if (!plan) { return; }
        var format = new ol.format.GeoJSON();
        var onlyAtPass = $('rtOnlyAtPass').checked;
        plan.warnings.forEach(function (w) {
            if (!w.geometry) { return; }
            var feature = format.readFeature(JSON.parse(w.geometry), { featureProjection: 'EPSG:3857' });
            feature.set('warningId', w.id);
            feature.set('severity', w.severity);
            feature.set('faded', !w.inForceAtPass);
            if (onlyAtPass && !w.inForceAtPass) { return; }
            warnSource.addFeature(feature);
        });
    }

    /**
     * Warnings not in force when the ship passes but starting within the chosen hours after it leaves the spot: a
     * delay, or a longer wait in port, would put the ship in them.
     */
    function renderStartingSoon(warnings) {
        var box = $('rtSoon');
        var hours = Number($('rtSoonHours').value) || 3;
        var soon = warnings.filter(function (w) { return w.startsInHours !== undefined && w.startsInHours <= hours; })
            .sort(function (a, b) { return a.startsInHours - b.startsInHours; });
        box.textContent = '';
        $('rtSoonCount').textContent = soon.length ? String(soon.length) : '';
        if (!soon.length) {
            box.appendChild(app.el('div', { 'class': 'empty', text: 'No warning near the route starts within ' + hours + ' h after the ship passes.' }));
            return;
        }
        soon.forEach(function (w) {
            box.appendChild(app.el('button', { type: 'button', 'class': 'card sev-' + w.severity + ' soon-card', onclick: function () { app.selectWarning(w.id); } }, [
                app.el('div', { 'class': 'card-top' }, [
                    app.el('span', { 'class': 'card-id', text: w.identifier }),
                    app.el('span', { 'class': 'badge UPCOMING', text: 'starts ' + soonText(w.startsInHours) + ' after' })
                ]),
                app.el('div', { 'class': 'card-meta', text: (w.place || '') + ' · ' + nm(w.distanceNm) + ' off the route, ' + nm(w.alongNm) + ' along' }),
                app.el('div', { 'class': 'card-time', text: 'Ship there ' + app.formatUtc(w.eta) + (w.etd ? ' to ' + app.formatUtc(w.etd) : '') + ' · in force from ' + app.formatUtc(w.validFrom) })
            ]));
        });
    }

    function soonText(hours) {
        var minutes = Math.round(hours * 60);
        return minutes < 60 ? minutes + ' min' : Math.floor(minutes / 60) + ' h ' + String(minutes % 60).padStart(2, '0') + ' min';
    }

    function renderWarnings() {
        var box = $('rtWarnings');
        box.textContent = '';
        if (!plan) {
            $('rtWarnCount').textContent = '';
            box.appendChild(app.el('div', { 'class': 'empty', text: route.waypoints.length < 2 ? 'Add at least two waypoints.' : 'Working out…' }));
            return;
        }
        var onlyAtPass = $('rtOnlyAtPass').checked;
        var list = plan.warnings.filter(function (w) { return !onlyAtPass || w.inForceAtPass; });
        var atPass = plan.warnings.filter(function (w) { return w.inForceAtPass; }).length;
        $('rtWarnCount').textContent = atPass + (plan.warnings.length > atPass ? ' / ' + plan.warnings.length : '');
        box.appendChild(app.el('p', { 'class': 'muted small', text: (plan.departureGiven ? 'Voyage ' + app.formatUtc(plan.departure) + ' to ' + app.formatUtc(plan.arrival) : 'No departure time, so departure is taken as now.')
            + ' Corridor ' + plan.corridorNm + ' NM either side. ' + atPass + ' in force when the ship passes' + (plan.warnings.length > atPass ? ', ' + (plan.warnings.length - atPass) + ' more during the voyage.' : '.') }));
        if (plan.truncated) { box.appendChild(app.el('p', { 'class': 'muted small', text: 'Only the first ' + plan.warnings.length + ' warnings are listed. Narrow the corridor.' })); }
        renderStartingSoon(plan.warnings);
        if (!list.length) {
            box.appendChild(app.el('div', { 'class': 'empty', text: plan.warnings.length ? 'None in force when the ship passes.' : 'No warning within the corridor.' }));
            return;
        }
        list.forEach(function (w) {
            box.appendChild(app.el('button', {
                type: 'button', 'class': 'card sev-' + w.severity + (w.inForceAtPass ? '' : ' faded') + (playback.nearShip[w.id] ? ' near' : ''), 'data-warning': w.id,
                onclick: function () { app.selectWarning(w.id); }
            }, [
                app.el('div', { 'class': 'card-top' }, [
                    app.el('span', { 'class': 'card-id', text: w.identifier }),
                    app.el('span', { 'class': 'badge ' + (w.inside ? 'CRITICAL' : w.status), text: w.inside ? 'ON ROUTE' : nm(w.distanceNm) + ' off' })
                ]),
                app.el('div', { 'class': 'card-meta', text: [w.type, w.place, 'at ' + nm(w.alongNm) + ' from start', 'pass ' + timeAt((Date.parse(w.eta) - Date.parse(plan.departure)) / 3600000)].filter(Boolean).join(' · ') }),
                app.el('div', { 'class': 'card-time' + (w.inForceAtPass ? ' soon' : ''), text: (w.inForceAtPass ? 'In force when passing' : 'Not in force when passing') + (w.validTo ? ' · until ' + app.formatUtc(w.validTo) + (w.validToEstimated ? ' (est.)' : '') : '') }),
                w.snippet ? app.el('div', { 'class': 'card-text', text: w.snippet }) : null
            ]));
        });
    }

    // ---- The voyage: the ship moving along the route ----

    function positionAt(hours) {
        var path = built.path;
        if (hours <= 0) { return sample(path, 0, 0); }
        var lo = 0, hi = path.length - 1;
        if (hours >= path[hi].hours) { return sample(path, hi - 1, 1); }
        while (hi - lo > 1) {
            var mid = (lo + hi) >> 1;
            if (path[mid].hours <= hours) { lo = mid; } else { hi = mid; }
        }
        var span = path[hi].hours - path[lo].hours;
        return sample(path, lo, span > 0 ? (hours - path[lo].hours) / span : 0);
    }

    function sample(path, index, f) {
        var a = path[index], b = path[Math.min(index + 1, path.length - 1)];
        var lat = a.lat + (b.lat - a.lat) * f;
        var lon = a.lon + (b.lon - a.lon) * f;
        return {
            lat: lat, lon: lon, index: index,
            nm: a.nm + (b.nm - a.nm) * f,
            course: bearing([a.lat, a.lon], [b.lat, b.lon]),
            speed: speedOf(route.waypoints[b.leg] || {}, routeSpeed()),
            leg: b.leg
        };
    }

    function renderVoyage() {
        var ready = !!built;
        $('rtPlay').disabled = !ready;
        $('rtTime').disabled = !ready;
        if (!ready) {
            shipSource.clear(true);
            marks = null;
            $('rtShip').textContent = '';
            if (window.NavGlobe) { window.NavGlobe.clearJourney('routes'); }
            return;
        }
        playback.hours = Math.min(playback.hours, built.durationHours);
        $('rtTime').value = built.durationHours ? Math.round(playback.hours / built.durationHours * 1000) : 0;
        drawShip();
    }

    /** The ship, its wake and the last stretch of it: three features that are moved rather than made anew at every step. */
    var marks = null;

    function drawShip() {
        var at = positionAt(playback.hours);
        var here = toMap(at.lat, at.lon);
        var onGlobe = window.NavGlobe && window.NavGlobe.isOn();
        // The chart is hidden under the globe, so nothing is drawn (or recentred) there while the globe shows the voyage.
        if (!onGlobe || !playback.playing) {
            if (!marks || marks.built !== builtVersion) {
                marks = { built: builtVersion, index: -1, ship: new ol.Feature({ geometry: new ol.geom.Point(here) }),
                    wake: new ol.Feature({ geometry: new ol.geom.LineString([here, here]) }), last: new ol.Feature({ geometry: new ol.geom.LineString([here, here]) }) };
                marks.ship.set('kind', 'ship');
                marks.wake.set('kind', 'trail');
                marks.last.set('kind', 'trail');
                shipSource.clear(true);
                shipSource.addFeatures([marks.wake, marks.last, marks.ship]);
            }
            var from = built.path[at.index];
            if (marks.index !== at.index) {
                marks.index = at.index;
                var wake = built.path.slice(0, at.index + 1).map(function (p) { return toMap(p.lat, p.lon); });
                marks.wake.getGeometry().setCoordinates(wake.length > 1 ? wake : [wake[0], wake[0]]);
            }
            marks.last.getGeometry().setCoordinates([toMap(from.lat, from.lon), here]);
            marks.ship.set('course', at.course, true);
            marks.ship.getGeometry().setCoordinates(here);
        }
        if ($('rtFollow').checked && playback.playing && !onGlobe) { app.keepInView(here); }
        shipToGlobe(at);
        // Ten times a second is as fast as anyone reads.
        var now = performance.now();
        if (playback.playing && now - (playback.told || 0) < 100) { return; }
        playback.told = now;
        updateNearShip(at);
        renderShipReadout(at);
    }

    /** The voyage on the 3D globe too, when it is open: the route, the wake so far, and the ship. */
    function shipToGlobe(at) {
        var globe = window.NavGlobe;
        if (!globe || !globe.isOn() || app.currentPage() !== 'routes') { return; }
        var name = $('rtName').value.trim() || 'Ship';
        globe.setJourney({ owner: 'routes', kind: 'ship', name: name, color: '#ffe14d', key: 'route-' + builtVersion,
            points: function () { return built.path.map(function (p) { return [p.lat, p.lon, 0, p.hours]; }); } });
        globe.moveJourney({ lat: at.lat, lon: at.lon, altFt: 0, heading: at.course, hours: playback.hours,
            label: name + '  ' + timeAt(playback.hours), follow: $('rtFollow').checked && playback.playing });
    }

    /** Warnings in force now and within the corridor of where the ship is now: they are lit up on the chart. */
    function updateNearShip(at) {
        var near = {};
        if (plan) {
            var start = departureTime() !== null ? departureTime() : Date.parse(plan.departure);
            var now = start + playback.hours * 3600000;
            var reach = Math.max(corridorNm(), 2) * 2;
            plan.warnings.forEach(function (w) {
                var inForce = (!w.validFrom || Date.parse(w.validFrom) <= now) && (w.permanent || !w.validTo || Date.parse(w.validTo) >= now);
                if (inForce && Math.abs(w.alongNm - at.nm) <= reach + w.distanceNm) { near[w.id] = true; }
            });
        }
        var before = Object.keys(playback.nearShip).join(',');
        playback.nearShip = near;
        if (Object.keys(near).join(',') !== before) {
            warnSource.changed();
            Array.prototype.forEach.call($('rtWarnings').querySelectorAll('[data-warning]'), function (card) {
                card.classList.toggle('near', !!near[card.getAttribute('data-warning')]);
            });
        }
    }

    function renderShipReadout(at) {
        var box = $('rtShip');
        box.textContent = '';
        var row = function (key, value) {
            box.appendChild(app.el('dt', { text: key }));
            box.appendChild(app.el('dd', { text: value }));
        };
        var nextIndex = -1;
        for (var i = 0; i < built.passes.length; i++) {
            if (built.passes[i].nm > at.nm + 0.01) { nextIndex = i; break; }
        }
        row('Time', timeAt(playback.hours));
        row('Position', shortPosition(at.lat, at.lon));
        row('Course / speed', course(at.course) + '  ' + at.speed.toFixed(1) + ' kn');
        row('Run / to go', nm(at.nm) + ' / ' + nm(Math.max(0, built.lengthNm - at.nm)));
        if (nextIndex >= 0) {
            var next = route.waypoints[nextIndex];
            row('Next waypoint', (nextIndex + 1) + (next.name ? ' ' + next.name : '') + ' in ' + nm(built.passes[nextIndex].nm - at.nm) + ', ' + timeAt(built.passes[nextIndex].hours));
        }
        var near = Object.keys(playback.nearShip).length;
        row('Warnings here', near ? near + ' in force near the ship' : 'None');
    }

    function togglePlayback() {
        if (!built) { return; }
        if (playback.playing) { stopPlayback(); return; }
        if (playback.hours >= built.durationHours) { playback.hours = 0; }
        playback.playing = true;
        if (!(window.NavGlobe && window.NavGlobe.isOn())) { app.bringIntoView(pathSource.getExtent()); }
        playback.last = null;
        $('rtPlay').classList.add('active');
        $('rtPlay').setAttribute('aria-label', 'Pause the voyage');
        $('rtPlay').querySelector('use').setAttribute('href', '#i-pause');
        requestAnimationFrame(tick);
    }

    function stopPlayback() {
        playback.playing = false;
        var button = $('rtPlay');
        if (!button) { return; }
        button.classList.remove('active');
        button.setAttribute('aria-label', 'Play the voyage');
        button.querySelector('use').setAttribute('href', '#i-play');
    }

    function tick(time) {
        if (!playback.playing || !built) { return; }
        if (playback.last !== null) {
            playback.hours += (time - playback.last) / 1000 * playback.rate / 3600;
        }
        playback.last = time;
        if (playback.hours >= built.durationHours) {
            playback.hours = built.durationHours;
            stopPlayback();
        }
        $('rtTime').value = built.durationHours ? Math.round(playback.hours / built.durationHours * 1000) : 0;
        drawShip();
        if (playback.playing) { requestAnimationFrame(tick); }
    }

    // ---- Saved routes ----

    function renderState() {
        var text = route.id ? (route.mine ? '' : 'Shared by ' + route.owner + ', read only. ') + (dirty ? 'Changed, not saved.' : 'Saved.') : (dirty ? 'Not saved yet.' : '');
        $('rtState').textContent = text;
        $('rtSave').disabled = !editable() || route.waypoints.length < 2;
        $('rtSaveCopy').hidden = !route.id;
        $('rtSaveCopy').disabled = route.waypoints.length < 2;
        $('rtDelete').hidden = !route.id || !(route.mine || app.isAdmin());
        $('rtWatch').hidden = !route.id;
        $('rtAvoid').disabled = !editable() || route.waypoints.length < 2;
        $('rtTitle').textContent = route.id ? (route.name || 'Route') : 'New route';
        ['rtName', 'rtDeparture', 'rtSpeed', 'rtCorridor', 'rtShared', 'rtNotes', 'rtAddMode', 'rtReverse', 'rtClear'].forEach(function (id) { $(id).disabled = !editable(); });
    }

    function loadList(selectId) {
        return app.getJson(API + 'routes').then(function (routes) {
            var select = $('rtOpen');
            select.textContent = '';
            select.appendChild(app.el('option', { value: '', text: routes.length ? 'Open a saved route…' : 'No saved routes yet' }));
            var mine = app.el('optgroup', { label: 'My routes' });
            var shared = app.el('optgroup', { label: 'Shared by others' });
            routes.forEach(function (r) {
                var label = r.name + ' · ' + nm(r.lengthNm) + (r.shared && r.mine ? ' · shared' : '') + (r.mine ? '' : ' · ' + r.owner);
                (r.mine ? mine : shared).appendChild(app.el('option', { value: String(r.id), text: label }));
            });
            if (mine.children.length) { select.appendChild(mine); }
            if (shared.children.length) { select.appendChild(shared); }
            select.value = selectId ? String(selectId) : '';
        }).catch(app.reportUnlessAborted);
    }

    function confirmDiscard() {
        return !dirty || window.confirm('The route has changes that are not saved. Discard them?');
    }

    function openRoute(id) {
        return app.getJson(API + 'routes/' + id).then(function (saved) {
            applyRoute(saved);
            app.setHashParam('route', saved.id);
            fitRoute();
            $('rtOpen').value = String(saved.id);
        }).catch(function (error) {
            app.setHashParam('route', null);
            app.reportUnlessAborted(error);
        });
    }

    function applyRoute(saved) {
        route = {
            id: saved.id || null, version: saved.version || null, mine: saved.id ? !!saved.mine : true, owner: saved.owner || null,
            name: saved.name || '', shared: !!saved.shared, notes: saved.notes || '',
            departure: saved.departure || '', speedKn: saved.speedKn || 12, corridorNm: saved.corridorNm === undefined ? 5 : saved.corridorNm,
            fuelTonnesPerDay: saved.fuelTonnesPerDay || null, designSpeedKn: saved.designSpeedKn || null,
            waypoints: (saved.waypoints || []).map(function (w) {
                return { name: w.name || '', lat: w.lat, lon: w.lon, legType: legTypeOf(w), speedKn: w.speedKn || null, turnRadiusNm: w.turnRadiusNm || 0, waitHours: waitOf(w) };
            })
        };
        $('rtName').value = route.name;
        $('rtShared').checked = route.shared;
        $('rtNotes').value = route.notes;
        $('rtSpeed').value = route.speedKn;
        $('rtCorridor').value = route.corridorNm;
        $('rtFuel').value = route.fuelTonnesPerDay || '';
        $('rtDesignSpeed').value = route.designSpeedKn || '';
        $('rtDeparture').value = route.departure ? new Date(route.departure).toISOString().slice(0, 16) : '';
        selected = -1;
        dirty = false;
        plan = null;
        playback.hours = 0;
        stopPlayback();
        setAddMode(false);
        modify.setActive(isActive() && editable());
        render();
        renderState();
        renderWarnings();
        requestPlan();
    }

    function fitRoute() {
        if (!built) { return; }
        var extent = ol.extent.boundingExtent(built.path.map(function (p) { return toMap(p.lat, p.lon); }));
        app.fitExtent(extent);
    }

    function save(asCopy) {
        if (route.waypoints.length < 2) { return; }
        var body = payload();
        if (!body.name) {
            body.name = window.prompt('Name this route', 'Route ' + new Date().toISOString().slice(0, 10));
            if (!body.name) { return; }
            $('rtName').value = body.name;
        }
        var updating = route.id && route.mine && !asCopy;
        if (asCopy && route.id && body.name === route.name) { body.name = (body.name + ' (copy)').slice(0, 120); }
        if (!updating) { body.version = null; }
        $('rtSave').disabled = true;
        app.apiFetch(API + 'routes' + (updating ? '/' + route.id : ''), {
            method: updating ? 'PUT' : 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body)
        }).then(app.readJson).then(function (saved) {
            applyRoute(saved);
            app.setHashParam('route', saved.id);
            app.toast('Route "' + saved.name + '" saved.', 'success');
            loadList(saved.id);
        }).catch(function (error) {
            app.reportUnlessAborted(error);
            renderState();
        });
    }

    function remove() {
        if (!route.id || !window.confirm('Delete the route "' + route.name + '"? This cannot be undone.')) { return; }
        app.apiFetch(API + 'routes/' + route.id, { method: 'DELETE' }).then(app.readJson).then(function () {
            app.toast('Route deleted.', 'success');
            newRoute(true);
            loadList();
        }).catch(app.reportUnlessAborted);
    }

    function newRoute(force) {
        if (!force && !confirmDiscard()) { return; }
        applyRoute(blankRoute());
        app.setHashParam('route', null);
        $('rtOpen').value = '';
        setAddMode(true);
    }

    // ---- Import and export: RTZ (IEC 61174), GPX and CSV ----

    function importFile(file) {
        if (!confirmDiscard()) { return; }
        if (file.size > 5 * 1024 * 1024) { app.toast('This file is too large for a route.', 'error'); return; }
        file.text().then(function (text) {
            var name = file.name.replace(/\.[^.]+$/, '');
            if (/\.(rtz|xml)$/i.test(file.name) || /<route[\s>]/.test(text)) { return fromRtz(text, name); }
            if (/\.gpx$/i.test(file.name) || /<gpx[\s>]/.test(text)) { return fromGpx(text, name); }
            if (/\.csv$/i.test(file.name)) { return fromCsv(text, name); }
            return positionsFromServer(text).then(function (positions) {
                return { name: name, waypoints: positions.map(function (p) { return { lat: p[0], lon: p[1] }; }) };
            });
        }).then(function (imported) {
            if (!imported.waypoints.length) { throw new Error('No waypoints were found in ' + file.name + '.'); }
            if (imported.waypoints.length > MAX_WAYPOINTS) {
                app.toast('Only the first ' + MAX_WAYPOINTS + ' of ' + imported.waypoints.length + ' points were taken.', 'error');
                imported.waypoints = imported.waypoints.slice(0, MAX_WAYPOINTS);
            }
            var bad = imported.waypoints.filter(function (w) { return !isFinite(w.lat) || !isFinite(w.lon) || Math.abs(w.lat) > 90 || Math.abs(w.lon) > 180; });
            if (bad.length) { throw new Error(bad.length + ' position(s) in ' + file.name + ' could not be read.'); }
            applyRoute(Object.assign({ speedKn: routeSpeed(), corridorNm: corridorNm() }, imported));
            dirty = true;
            renderState();
            fitRoute();
            app.toast(imported.waypoints.length + ' waypoints read from ' + file.name + '. Save to keep the route.', 'success');
        }).catch(function (error) { app.toast(error.message, 'error'); });
    }

    function xml(text) {
        var doc = new DOMParser().parseFromString(text, 'application/xml');
        if (doc.getElementsByTagName('parsererror').length) { throw new Error('This file is not readable XML.'); }
        return doc;
    }

    function byTag(node, tag) { return Array.prototype.slice.call(node.getElementsByTagNameNS('*', tag)); }

    function fromRtz(text, fallbackName) {
        var doc = xml(text);
        var info = byTag(doc, 'routeInfo')[0];
        var points = byTag(doc, 'waypoint');
        var waypoints = points.map(function (node) {
            var position = byTag(node, 'position')[0];
            return {
                name: node.getAttribute('name') || '',
                lat: Number(position && position.getAttribute('lat')),
                lon: Number(position && position.getAttribute('lon')),
                turnRadiusNm: Number(node.getAttribute('radius')) || 0,
                legType: 'GC', speedKn: null, inbound: byTag(node, 'leg')[0] || null
            };
        });
        // In RTZ a waypoint's leg element describes the leg that arrives at it; here a waypoint holds the leg that leaves it.
        for (var i = 1; i < waypoints.length; i++) {
            var leg = waypoints[i].inbound;
            if (leg) {
                waypoints[i - 1].legType = /loxodrome/i.test(leg.getAttribute('geometryType') || '') ? 'RL' : 'GC';
                var speed = Number(leg.getAttribute('speedMax') || leg.getAttribute('speedMin'));
                if (speed > 0 && speed <= 60) { waypoints[i - 1].speedKn = speed; }
            }
        }
        waypoints.forEach(function (w) { delete w.inbound; w.turnRadiusNm = Math.min(50, Math.max(0, w.turnRadiusNm)); });
        return { name: (info && info.getAttribute('routeName')) || fallbackName, waypoints: waypoints };
    }

    function fromGpx(text, fallbackName) {
        var doc = xml(text);
        var points = byTag(doc, 'rtept');
        if (!points.length) { points = byTag(doc, 'trkpt'); }
        if (!points.length) { points = byTag(doc, 'wpt'); }
        var named = byTag(doc, 'rte')[0] || byTag(doc, 'trk')[0];
        var nameNode = named && Array.prototype.find.call(named.childNodes, function (n) { return n.localName === 'name'; });
        return {
            name: (nameNode && nameNode.textContent.trim()) || fallbackName,
            waypoints: points.map(function (node) {
                var label = Array.prototype.find.call(node.childNodes, function (n) { return n.localName === 'name'; });
                return { name: label ? label.textContent.trim().slice(0, 60) : '', lat: Number(node.getAttribute('lat')), lon: Number(node.getAttribute('lon')) };
            })
        };
    }

    function splitCsv(line) {
        var out = [], cell = '', quoted = false;
        for (var i = 0; i < line.length; i++) {
            var c = line[i];
            if (quoted) {
                if (c === '"' && line[i + 1] === '"') { cell += '"'; i++; } else if (c === '"') { quoted = false; } else { cell += c; }
            } else if (c === '"') { quoted = true; } else if (c === ',' || c === ';' || c === '\t') { out.push(cell.trim()); cell = ''; } else { cell += c; }
        }
        out.push(cell.trim());
        return out;
    }

    function fromCsv(text, fallbackName) {
        var lines = text.split(/\r?\n/).filter(function (line) { return line.trim(); });
        if (!lines.length) { return { name: fallbackName, waypoints: [] }; }
        var header = splitCsv(lines[0]).map(function (h) { return h.toLowerCase(); });
        var column = function (names) {
            for (var i = 0; i < header.length; i++) { if (names.indexOf(header[i]) >= 0) { return i; } }
            return -1;
        };
        var lat = column(['lat', 'latitude']);
        var lon = column(['lon', 'lng', 'long', 'longitude']);
        var hasHeader = lat >= 0 && lon >= 0;
        var name = hasHeader ? column(['name', 'waypoint', 'wpt', 'id']) : -1;
        var leg = column(['leg', 'legtype', 'leg type', 'geometry']);
        var speed = column(['speed', 'speedkn', 'speed (kn)', 'kn']);
        var radius = column(['radius', 'turn', 'turnradius', 'turn radius', 'turn radius (nm)']);
        var waitColumn = column(['wait_h', 'wait', 'wait (h)', 'stay', 'stay_h']);
        if (!hasHeader) { lat = 0; lon = 1; }
        var waypoints = lines.slice(hasHeader ? 1 : 0).map(function (line) {
            var cells = splitCsv(line);
            var latValue = Number(cells[lat]);
            var lonValue = Number(cells[lon]);
            if (!isFinite(latValue) || !isFinite(lonValue) || cells[lat] === '' || cells[lon] === '') {
                var both = parsePositionLocally((cells[lat] || '') + ' ' + (cells[lon] || ''));
                latValue = both ? both[0] : NaN;
                lonValue = both ? both[1] : NaN;
            }
            return {
                name: name >= 0 ? (cells[name] || '').slice(0, 60) : '',
                lat: latValue, lon: lonValue,
                legType: leg >= 0 && /^(rl|rhumb|loxodrome)/i.test(cells[leg] || '') ? 'RL' : 'GC',
                speedKn: speed >= 0 && Number(cells[speed]) > 0 && Number(cells[speed]) <= 60 ? Number(cells[speed]) : null,
                turnRadiusNm: radius >= 0 ? Math.min(50, Math.max(0, Number(cells[radius]) || 0)) : 0,
                waitHours: waitColumn >= 0 ? Math.min(MAX_WAIT_HOURS, Math.max(0, Number(cells[waitColumn]) || 0)) : 0
            };
        });
        return { name: fallbackName, waypoints: waypoints };
    }

    function escapeXml(value) {
        return String(value == null ? '' : value).replace(/[<>&"']/g, function (c) {
            return { '<': '&lt;', '>': '&gt;', '&': '&amp;', '"': '&quot;', "'": '&apos;' }[c];
        });
    }

    function fixed(value, digits) { return Number(value).toFixed(digits); }

    function toRtz() {
        var body = payload();
        var name = body.name || 'Route';
        var start = departureTime();
        var lines = ['<?xml version="1.0" encoding="UTF-8"?>',
            '<route xmlns="http://www.cirm.org/RTZ/1/0" version="1.0">',
            '  <routeInfo routeName="' + escapeXml(name) + '"' + (start !== null ? ' validityPeriodStart="' + new Date(start).toISOString() + '"' : '') + '/>',
            '  <waypoints>'];
        body.waypoints.forEach(function (w, i) {
            lines.push('    <waypoint id="' + (i + 1) + '" name="' + escapeXml(w.name || 'WP' + (i + 1)) + '"' + (w.turnRadiusNm ? ' radius="' + fixed(w.turnRadiusNm, 2) + '"' : '') + '>');
            lines.push('      <position lat="' + fixed(w.lat, 7) + '" lon="' + fixed(w.lon, 7) + '"/>');
            if (i > 0) {
                var from = body.waypoints[i - 1];
                lines.push('      <leg geometryType="' + (from.legType === 'RL' ? 'Loxodrome' : 'Orthodrome') + '" speedMax="' + fixed(from.speedKn || body.speedKn, 1) + '"/>');
            }
            lines.push('    </waypoint>');
        });
        lines.push('  </waypoints>');
        if (start !== null && built) {
            lines.push('  <schedules>', '    <schedule id="1" name="Planned">', '      <calculated>');
            built.passes.forEach(function (pass, i) {
                var time = new Date(start + pass.hours * 3600000).toISOString();
                var leave = new Date(start + pass.departHours * 3600000).toISOString();
                var times = i === 0 ? ' etd="' + leave + '"' : ' eta="' + time + '"' + (pass.departHours > pass.hours + 1e-9 ? ' etd="' + leave + '"' : '');
                lines.push('        <scheduleElement waypointId="' + (i + 1) + '"' + times
                    + (i < built.legs.length ? ' speed="' + fixed(built.legs[i].speed, 1) + '"' : '') + '/>');
            });
            lines.push('      </calculated>', '    </schedule>', '  </schedules>');
        }
        lines.push('</route>');
        return lines.join('\n');
    }

    function toGpx() {
        var body = payload();
        var lines = ['<?xml version="1.0" encoding="UTF-8"?>',
            '<gpx version="1.1" creator="NAVAREA NOTAM Visualizer" xmlns="http://www.topografix.com/GPX/1/1">',
            '  <rte>', '    <name>' + escapeXml(body.name || 'Route') + '</name>'];
        body.waypoints.forEach(function (w, i) {
            lines.push('    <rtept lat="' + fixed(w.lat, 7) + '" lon="' + fixed(w.lon, 7) + '"><name>' + escapeXml(w.name || 'WP' + (i + 1)) + '</name></rtept>');
        });
        lines.push('  </rte>', '</gpx>');
        return lines.join('\n');
    }

    function csvCell(value) {
        var text = String(value == null ? '' : value);
        // A cell a spreadsheet would read as a formula is written as text.
        if (/^[=+\-@\t\r]/.test(text) && !/^-?\d/.test(text)) { text = "'" + text; }
        return /[",;\n]/.test(text) ? '"' + text.replace(/"/g, '""') + '"' : text;
    }

    function toCsv() {
        var body = payload();
        var start = departureTime();
        var rows = [['name', 'lat', 'lon', 'leg', 'speed', 'radius', 'wait_h', 'course', 'distance_nm', 'eta_utc', 'etd_utc']];
        body.waypoints.forEach(function (w, i) {
            var leg = built && built.legs[i];
            var pass = built && built.passes[i];
            rows.push([w.name || 'WP' + (i + 1), fixed(w.lat, 7), fixed(w.lon, 7), i < body.waypoints.length - 1 ? w.legType : '',
                w.speedKn || '', w.turnRadiusNm || 0, w.waitHours || 0, leg ? fixed(leg.course, 1) : '', leg ? fixed(leg.nm, 2) : '',
                pass && start !== null ? new Date(start + pass.hours * 3600000).toISOString() : '',
                pass && start !== null && pass.departHours > pass.hours + 1e-9 ? new Date(start + pass.departHours * 3600000).toISOString() : '']);
        });
        return rows.map(function (row) { return row.map(csvCell).join(','); }).join('\r\n');
    }

    function download(kind) {
        if (route.waypoints.length < 2) { app.toast('Add at least two waypoints first.', 'error'); return; }
        var name = (($('rtName').value.trim() || 'route').replace(/[^\w.\- ]+/g, '_')).slice(0, 80);
        var content = kind === 'rtz' ? toRtz() : kind === 'gpx' ? toGpx() : toCsv();
        var type = kind === 'csv' ? 'text/csv' : 'application/xml';
        var link = app.el('a', { href: URL.createObjectURL(new Blob([content], { type: type + ';charset=utf-8' })), download: name + '.' + kind });
        document.body.appendChild(link);
        link.click();
        setTimeout(function () { URL.revokeObjectURL(link.href); link.remove(); }, 1000);
    }

    // ---- Wiring ----

    function wire() {
        $('rtNew').addEventListener('click', function () { newRoute(false); });
        $('rtOpen').addEventListener('change', function () {
            var id = $('rtOpen').value;
            if (!id) { return; }
            if (!confirmDiscard()) { $('rtOpen').value = route.id ? String(route.id) : ''; return; }
            openRoute(id);
        });
        $('rtImport').addEventListener('change', function () {
            if ($('rtImport').files.length) { importFile($('rtImport').files[0]); }
            $('rtImport').value = '';
        });
        $('rtExport').addEventListener('change', function () {
            if ($('rtExport').value) { download($('rtExport').value); }
            $('rtExport').value = '';
        });
        $('rtAddMode').addEventListener('click', function () { setAddMode(!addMode); });
        $('rtReverse').addEventListener('click', function () {
            if (route.waypoints.length < 2) { return; }
            // Each leg keeps its manner and speed, now from its other end.
            var legs = route.waypoints.map(function (w) { return { legType: w.legType, speedKn: w.speedKn }; });
            route.waypoints.reverse();
            var n = route.waypoints.length;
            route.waypoints.forEach(function (w, i) {
                var source = legs[n - 2 - i];
                w.legType = source ? source.legType : 'GC';
                w.speedKn = source ? source.speedKn : null;
            });
            changed();
        });
        $('rtClear').addEventListener('click', function () {
            if (route.waypoints.length && window.confirm('Remove all waypoints?')) {
                route.waypoints = [];
                selected = -1;
                changed();
            }
        });
        $('rtFit').addEventListener('click', fitRoute);
        $('rtSave').addEventListener('click', function () { save(false); });
        $('rtSaveCopy').addEventListener('click', function () { save(true); });
        $('rtDelete').addEventListener('click', remove);
        ['rtSpeed', 'rtCorridor', 'rtDeparture', 'rtFuel', 'rtDesignSpeed'].forEach(function (id) {
            $(id).addEventListener('change', function () { changed(); });
        });
        ['rtName', 'rtNotes'].forEach(function (id) {
            $(id).addEventListener('input', function () { dirty = true; renderState(); });
        });
        $('rtShared').addEventListener('change', function () { dirty = true; renderState(); });
        $('rtOnlyAtPass').addEventListener('change', function () { drawWarnings(); renderWarnings(); });
        $('rtSoonHours').addEventListener('change', function () {
            app.storedSet('navnotam.soonHours', $('rtSoonHours').value);
            if (plan) { renderStartingSoon(plan.warnings); }
        });
        if (/^[1-5]$/.test(app.storedGet('navnotam.soonHours') || '')) { $('rtSoonHours').value = app.storedGet('navnotam.soonHours'); }
        $('rtPlay').addEventListener('click', togglePlayback);
        $('rtRate').addEventListener('change', function () { playback.rate = Number($('rtRate').value) || 600; });
        $('rtTime').addEventListener('input', function () {
            if (!built) { return; }
            stopPlayback();
            playback.hours = Number($('rtTime').value) / 1000 * built.durationHours;
            drawShip();
        });
        $('rtAvoid').addEventListener('click', findDetour);
        $('rtWatch').addEventListener('click', watchRoute);
        $('rtDepartNow').addEventListener('click', function () {
            var now = new Date();
            now.setUTCSeconds(0, 0);
            $('rtDeparture').value = now.toISOString().slice(0, 16);
            changed();
        });

        document.addEventListener('keydown', function (e) {
            if (!isActive() || document.querySelector('dialog[open]')) { return; }
            if (/INPUT|TEXTAREA|SELECT/.test(e.target.tagName) || e.ctrlKey || e.metaKey || e.altKey) { return; }
            if (e.key === 'Escape' && addMode) { setAddMode(false); e.stopPropagation(); }
            if ((e.key === 'Delete' || e.key === 'Backspace') && selected >= 0 && editable()) { e.preventDefault(); removeWaypoint(selected); }
            if (e.key === ' ' && built) { e.preventDefault(); togglePlayback(); }
        }, true);
        window.addEventListener('beforeunload', function (e) {
            if (dirty) { e.preventDefault(); e.returnValue = ''; }
        });
        $('rtNewTab').addEventListener('click', function () {
            $('rtNewTab').href = location.pathname + '#page=routes' + (route.id ? '&route=' + route.id : '');
        });
    }

    function onPageShown(name) {
        var active = name === 'routes';
        setLayersVisible(active);
        if (active && !wire.loaded) {
            wire.loaded = true;
            loadList(app.hashParam('route'));
        }
        if (active && built) { setAddMode(false); }
        if (!active && window.NavGlobe) { window.NavGlobe.clearJourney('routes'); }
        if (active && built) { drawShip(); }
    }

    function start() {
        app = window.NavApp;
        playback.rate = Number($('rtRate').value) || 600;
        createLayers();
        wire();
        app.onPageShown(onPageShown);
        document.addEventListener('navglobe:open', function () { if (app.currentPage() === 'routes' && built) { drawShip(); } });
        // What js/sealanes.js uses: put waypoints in, hear about each plan, and the route as it stands.
        window.NavRoutes = {
            setWaypoints: function (waypoints, name) {
                if (!editable()) { newRoute(false); if (!editable()) { return false; } }
                if (route.waypoints.length && !window.confirm('Replace the ' + route.waypoints.length + ' waypoints of this route?')) { return false; }
                route.waypoints = waypoints.slice(0, MAX_WAYPOINTS).map(function (w) {
                    return { name: w.name || '', lat: clampLat(w.lat), lon: normalized(w.lon), legType: w.legType === 'RL' ? 'RL' : 'GC', speedKn: w.speedKn || null, turnRadiusNm: w.turnRadiusNm || 0, waitHours: waitOf(w) };
                });
                if (name && !$('rtName').value.trim()) { $('rtName').value = name.slice(0, 120); }
                selected = -1;
                setAddMode(false);
                changed();
                fitRoute();
                return true;
            },
            onPlan: function (hook) { planHooks.push(hook); },
            plan: function () { return plan; },
            departureTime: departureTime,
            parsePosition: parsePosition,
            isActive: isActive
        };
        applyRoute(blankRoute());
        var wanted = app.hashParam('route');
        if (wanted) { openRoute(wanted); }
        if (app.currentPage() === 'routes') { onPageShown('routes'); }
    }

    if (window.NavApp) { start(); } else { document.addEventListener('navapp:ready', start, { once: true }); }
}());
