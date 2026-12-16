/*
 * Shipping lanes on the Routes page: the shortest voyage along the world's sea lanes between ports or positions,
 * entering IMO traffic separation schemes in their proper lane; the lanes and schemes as a chart layer with the
 * direction of traffic; the COLREG Rule 10 check of the route as it stands; wind, waves and fuel on passage; and the
 * past voyages of ships heard by the AIS receiver.
 */
(function () {
    'use strict';

    var API = 'api/';
    var LANE_COLOR = '#d633c9';
    var NETWORK_COLOR = 'rgba(120, 190, 230, 0.55)';
    var PAST_COLOR = '#ff9f1c';
    var LOCODE = /^\s*([A-Za-z]{2}\s?[A-Za-z0-9]{3})\b/;
    var RULE_COLORS = { CRITICAL: '#ff3b3b', HIGH: '#ff8a3d', MEDIUM: '#f2d33b', LOW: '#7fd36b', INFO: '#8fb3ff' };

    var app = null;
    var routes = null;
    var $ = function (id) { return document.getElementById(id); };

    var lanes = { layer: null, source: null, ruleLayer: null, ruleSource: null, pastLayer: null, pastSource: null, request: null, timer: null, info: null };
    var ports = { layer: null, source: null, request: null };
    var portTimer = null;
    var MAX_CALLS = 20;
    /** The ports layer shows from this zoom in; further out there would be too many to read. */
    var PORTS_MIN_ZOOM = 5;

    // ---- Places: a port (UN/LOCODE) or a position ----

    function place(text) {
        var t = (text || '').trim();
        if (!t) { return Promise.reject(new Error('Give a port or a position.')); }
        var code = LOCODE.exec(t);
        var candidate = code ? code[1].replace(/\s/g, '').toUpperCase() : null;
        // A UN/LOCODE first ("INBOM" or "INBOM · Mumbai, IN"), but only when such a port exists.
        var byCode = candidate ? app.getJson(API + 'ports?q=' + encodeURIComponent(candidate)).then(function (found) {
            return found.some(function (p) { return p.locode === candidate; }) ? { port: candidate } : null;
        }) : Promise.resolve(null);
        return byCode.then(function (port) {
            if (port) { return port; }
            return routes.parsePosition(t).then(function (p) {
                return { lat: p[0], lon: p[1] };
            }).catch(function () {
                // A port's name.
                return app.getJson(API + 'ports?q=' + encodeURIComponent(t)).then(function (found) {
                    if (!found.length) { throw new Error('"' + t + '" is not a port (name or UN/LOCODE) or a position.'); }
                    return { port: found[0].locode };
                });
            });
        });
    }

    function suggestPorts(input) {
        clearTimeout(portTimer);
        var text = input.value.trim();
        if (text.length < 2 || /\d{2}/.test(text)) { return; }
        portTimer = setTimeout(function () {
            app.getJson(API + 'ports?q=' + encodeURIComponent(text)).then(function (found) {
                var list = $('laPorts');
                list.textContent = '';
                found.forEach(function (p) {
                    list.appendChild(app.el('option', { value: p.locode + ' · ' + p.name + ', ' + p.country }));
                });
            }).catch(function () { /* suggestions are optional */ });
        }, 250);
    }

    // ---- Port calls on the way, each with the hours spent there ----

    function addCall(text, hours) {
        var box = $('laCalls');
        if (box.children.length >= MAX_CALLS) { app.toast('At most ' + MAX_CALLS + ' port calls.', 'error'); return null; }
        var placeInput = app.el('input', { 'class': 'input', type: 'text', list: 'laPorts', autocomplete: 'off', placeholder: 'Port or position',
            'aria-label': 'Port call ' + (box.children.length + 1), value: text || '' });
        var stay = app.el('input', { 'class': 'input num', type: 'number', min: '0', max: '720', step: '0.5', value: hours === undefined ? '' : String(hours),
            placeholder: '0', 'aria-label': 'Hours in port', title: 'Hours spent there before sailing on' });
        var row = app.el('div', { 'class': 'la-call' }, [placeInput, stay, app.el('span', { 'class': 'muted', text: 'h' }),
            app.el('button', { type: 'button', 'class': 'icon-btn small', 'aria-label': 'Remove this port call', title: 'Remove', onclick: function () { row.remove(); } }, [app.icon('close')])]);
        placeInput.addEventListener('input', function () { suggestPorts(placeInput); });
        placeInput.addEventListener('keydown', function (e) { if (e.key === 'Enter') { e.preventDefault(); findRoute(); } });
        box.appendChild(row);
        return placeInput;
    }

    function calls() {
        return Array.prototype.map.call($('laCalls').children, function (row) {
            var inputs = row.querySelectorAll('input');
            var hours = Number(inputs[1].value);
            return { text: inputs[0].value.trim(), hours: hours > 0 && hours <= 720 ? hours : 0 };
        }).filter(function (c) { return c.text; });
    }

    // ---- The shortest voyage along the lanes ----

    function findRoute() {
        var button = $('laFind');
        var result = $('laResult');
        var via = calls();
        button.disabled = true;
        result.textContent = 'Working out the route…';
        Promise.all([place($('laFrom').value), place($('laTo').value)].concat(via.map(function (c) { return place(c.text); }))).then(function (places) {
            var avoid = Array.prototype.filter.call(document.querySelectorAll('#laPassages input'), function (c) { return c.checked; })
                .map(function (c) { return c.value; });
            var stops = places.slice(2).map(function (p, i) { return Object.assign({ waitHours: via[i].hours }, p); });
            return app.postJson(API + 'routes/auto', { from: places[0], to: places[1], via: stops, avoid: avoid });
        }).then(function (auto) {
            var name = auto.waypoints[0].name + ' to ' + auto.waypoints[auto.waypoints.length - 1].name;
            if (!routes.setWaypoints(auto.waypoints, name)) { result.textContent = ''; return; }
            renderAuto(auto);
            if (!lanes.layer.getVisible()) { setLanes(true); }
        }).catch(function (error) {
            result.textContent = '';
            result.appendChild(app.el('div', { 'class': 'field-error', text: error.message }));
        }).finally(function () { button.disabled = false; });
    }

    function renderAuto(auto) {
        var box = $('laResult');
        box.textContent = '';
        var kv = app.el('dl', { 'class': 'kv' });
        function row(k, v) { kv.appendChild(app.el('dt', { text: k })); kv.appendChild(app.el('dd', { text: v })); }
        row('Length', Math.round(auto.lengthNm).toLocaleString() + ' NM, ' + auto.waypoints.length + ' waypoints');
        var inPort = (auto.calls || []).filter(function (c) { return c.waitHours > 0; });
        if ((auto.calls || []).length > 2) {
            row('Port calls', auto.calls.slice(1, -1).map(function (c) {
                return c.name + ' (' + Math.round(c.alongNm).toLocaleString() + ' NM' + (c.waitHours > 0 ? ', ' + c.waitHours + ' h in port' : '') + ')';
            }).join('; '));
        }
        if (inPort.length) {
            row('Time in port', inPort.reduce(function (sum, c) { return sum + c.waitHours; }, 0) + ' h, counted in the ETAs');
        }
        row('Passes through', auto.passages.length ? auto.passages.join(', ') : 'no canal or strait of note');
        row('Traffic separation', auto.schemes.length ? auto.schemes.slice(0, 12).join(', ') + (auto.schemes.length > 12 ? ' and ' + (auto.schemes.length - 12) + ' more' : '')
            : (auto.routeingMeasures ? 'none on the way' : 'no schemes installed on the server'));
        if (auto.simplifiedNm > 0.5) { row('Simplified', 'within ' + auto.simplifiedNm + ' NM of the lanes, to keep the waypoints few'); }
        box.appendChild(kv);
        box.appendChild(app.el('p', { 'class': 'muted', text: 'Check the route against the chart and notices to mariners: lanes are a planning aid, not a safe-water guarantee.' }));
    }

    function loadInfo() {
        app.getJson(API + 'sealanes/info').then(function (info) {
            lanes.info = info;
            var box = $('laPassages');
            box.textContent = '';
            info.passages.forEach(function (p) {
                var on = p.key === 'northwest' || p.key === 'northeast';
                box.appendChild(app.el('label', { 'class': 'toggle-row' }, [
                    app.el('input', { type: 'checkbox', value: p.key }), document.createTextNode(' ' + p.name)]));
                box.lastChild.firstChild.checked = on;
            });
            if (!info.available) {
                $('laResult').textContent = 'The sea-lane network is not installed on this server (scripts/get-route-data.py).';
                $('laFind').disabled = true;
            }
        }).catch(function () { /* shown when used */ });
    }

    // ---- Lanes and schemes on the chart ----

    function arrowStyle(rotation) {
        return new ol.style.RegularShape({ points: 3, radius: 6, rotation: rotation, rotateWithView: true,
            fill: new ol.style.Fill({ color: LANE_COLOR }), stroke: new ol.style.Stroke({ color: '#000', width: 1 }) });
    }

    var STYLES = {};
    function baseStyle(type) {
        if (STYLES[type]) { return STYLES[type]; }
        var stroke;
        var fill = null;
        switch (type) {
            case 'separation_zone':
            case 'separation_roundabout':
                stroke = new ol.style.Stroke({ color: LANE_COLOR, width: 1 });
                fill = new ol.style.Fill({ color: 'rgba(214, 51, 201, 0.28)' });
                break;
            case 'separation_line':
                stroke = new ol.style.Stroke({ color: LANE_COLOR, width: 2, lineDash: [8, 5] });
                break;
            case 'separation_boundary':
                stroke = new ol.style.Stroke({ color: LANE_COLOR, width: 1, lineDash: [3, 5] });
                break;
            case 'precautionary_area':
                stroke = new ol.style.Stroke({ color: LANE_COLOR, width: 1.5, lineDash: [12, 4, 2, 4] });
                fill = new ol.style.Fill({ color: 'rgba(214, 51, 201, 0.07)' });
                break;
            case 'inshore_traffic_zone':
                stroke = new ol.style.Stroke({ color: '#9b6bff', width: 1.5, lineDash: [6, 6] });
                fill = new ol.style.Fill({ color: 'rgba(155, 107, 255, 0.08)' });
                break;
            case 'deep_water_route_centreline':
            case 'deep_water_route_part':
                stroke = new ol.style.Stroke({ color: '#3b8bff', width: 2, lineDash: [10, 6] });
                break;
            case 'separation_lane':
                stroke = new ol.style.Stroke({ color: LANE_COLOR, width: 2 });
                break;
            default:
                stroke = new ol.style.Stroke({ color: 'rgba(214, 51, 201, 0.7)', width: 1.2, lineDash: [4, 4] });
        }
        STYLES[type] = new ol.style.Style({ stroke: stroke, fill: fill, zIndex: type === 'separation_lane' ? 2 : 1 });
        return STYLES[type];
    }

    var networkStyle = null;

    function laneStyle(feature, resolution) {
        var type = feature.get('type');
        if (type === 'network') {
            networkStyle = networkStyle || new ol.style.Style({ stroke: new ol.style.Stroke({ color: NETWORK_COLOR, width: 1 }) });
            return networkStyle;
        }
        var style = baseStyle(type);
        if (type !== 'separation_lane') { return style; }
        // Arrows in the direction of traffic, about every 60 pixels.
        var out = [style];
        var coords = feature.getGeometry().getCoordinates();
        var spacing = resolution * 70;
        var carry = spacing / 2;
        for (var i = 1; i < coords.length; i++) {
            var a = coords[i - 1];
            var b = coords[i];
            var dx = b[0] - a[0];
            var dy = b[1] - a[1];
            var length = Math.sqrt(dx * dx + dy * dy);
            var rotation = Math.atan2(dx, dy);
            var at = carry;
            while (at < length && out.length < 40) {
                out.push(new ol.style.Style({ geometry: new ol.geom.Point([a[0] + dx * at / length, a[1] + dy * at / length]), image: arrowStyle(rotation) }));
                at += spacing;
            }
            carry = at - length;
        }
        return out;
    }

    function viewBox() {
        var extent = ol.proj.transformExtent(app.map.getView().calculateExtent(app.map.getSize()), 'EPSG:3857', 'EPSG:4326');
        var west = extent[0];
        var east = extent[2];
        if (east - west >= 360) { west = -180; east = 180; }
        west = ((west + 540) % 360) - 180;
        east = ((east + 540) % 360) - 180;
        return { west: west, south: Math.max(-90, extent[1]), east: east, north: Math.min(90, extent[3]) };
    }

    function loadLanes() {
        if (!lanes.layer.getVisible()) { return; }
        var zoom = app.map.getView().getZoom();
        if (lanes.request) { lanes.request.abort(); }
        if (zoom < 3) {
            lanes.source.clear(true);
            app.toast('Zoom in to see the shipping lanes.', '');
            return;
        }
        lanes.request = new AbortController();
        var box = viewBox();
        var params = new URLSearchParams({ west: box.west, south: box.south, east: box.east, north: box.north, network: zoom >= 4 ? 'true' : 'false' });
        app.getJson(API + 'sealanes?' + params, lanes.request.signal).then(function (result) {
            var format = new ol.format.GeoJSON();
            var features = format.readFeatures(result, { featureProjection: 'EPSG:3857' });
            (result.network || []).forEach(function (line) {
                var unwrapped = [];
                line.forEach(function (p, i) {
                    var lon = p[0];
                    if (i > 0) { var prev = unwrapped[i - 1][0]; while (lon - prev > 180) { lon -= 360; } while (lon - prev < -180) { lon += 360; } }
                    unwrapped.push([lon, p[1]]);
                });
                var f = new ol.Feature({ geometry: new ol.geom.LineString(unwrapped.map(function (p) { return ol.proj.fromLonLat(p); })) });
                f.set('type', 'network');
                features.push(f);
            });
            lanes.source.clear(true);
            lanes.source.addFeatures(features);
        }).catch(function (error) { if (error.name !== 'AbortError') { app.toast(error.message, 'error'); } });
    }

    function loadPorts() {
        if (!ports.layer.getVisible()) { return; }
        if (ports.request) { ports.request.abort(); }
        if (app.map.getView().getZoom() < PORTS_MIN_ZOOM) { ports.source.clear(true); return; }
        ports.request = new AbortController();
        var box = viewBox();
        app.getJson(API + 'ports/map?' + new URLSearchParams(box), ports.request.signal).then(function (found) {
            ports.source.clear(true);
            ports.source.addFeatures(found.map(function (p) {
                var f = new ol.Feature({ geometry: new ol.geom.Point(ol.proj.fromLonLat([p.lon, p.lat])) });
                f.set('port', p);
                return f;
            }));
        }).catch(function (error) { if (error.name !== 'AbortError') { app.toast(error.message, 'error'); } });
    }

    function portStyle(feature, resolution) {
        var p = feature.get('port');
        var zoom = app.map.getView().getZoomForResolution(resolution);
        return new ol.style.Style({
            image: new ol.style.RegularShape({ points: 4, radius: 5, angle: Math.PI / 4, fill: new ol.style.Fill({ color: '#29c5f6' }),
                stroke: new ol.style.Stroke({ color: '#04263a', width: 1.5 }) }),
            text: zoom >= 7 ? new ol.style.Text({ text: p.name, offsetY: -12, font: '11px sans-serif',
                fill: new ol.style.Fill({ color: '#fff' }), stroke: new ol.style.Stroke({ color: '#04263a', width: 3 }) }) : undefined
        });
    }

    function setPorts(on) {
        ports.layer.setVisible(on);
        $('layerPorts').checked = on;
        app.storedSet('navnotam.ports', on ? 'on' : 'off');
        if (on) {
            if (app.map.getView().getZoom() < PORTS_MIN_ZOOM) { app.toast('Zoom in to see the ports.', ''); }
            loadPorts();
        } else {
            ports.source.clear(true);
        }
    }

    /** A port on the chart as the departure, a port call or the destination of the voyage along the lanes. */
    function usePort(p, role) {
        var text = p.locode + ' · ' + p.name + ', ' + p.country;
        app.showPage('routes');
        $('laAuto').open = true;
        if (role === 'from') {
            $('laFrom').value = text;
        } else if (role === 'to') {
            $('laTo').value = text;
        } else {
            var input = addCall(text, 24);
            if (input) { input.nextSibling.focus(); }
        }
        app.toast(p.name + (role === 'from' ? ' is the departure.' : role === 'to' ? ' is the destination.' : ' is a port call (24 h; change it in the list).'), 'success');
    }

    function setLanes(on) {
        lanes.layer.setVisible(on);
        $('layerLanes').checked = on;
        $('laShowLanes').checked = on;
        app.storedSet('navnotam.lanes', on ? 'on' : 'off');
        if (on) { loadLanes(); } else { lanes.source.clear(true); }
    }

    var TYPE_NAMES = {
        separation_lane: 'Traffic lane (arrows: direction of traffic)', separation_zone: 'Separation zone', separation_line: 'Separation line',
        separation_boundary: 'Scheme boundary', separation_roundabout: 'Roundabout', separation_crossing: 'Crossing area',
        precautionary_area: 'Precautionary area', inshore_traffic_zone: 'Inshore traffic zone', deep_water_route_centreline: 'Deep-water route',
        deep_water_route_part: 'Deep-water route', recommended_route_centreline: 'Recommended route', recommended_track: 'Recommended track',
        two_way_route_part: 'Two-way route', 'two-way_route_part': 'Two-way route'
    };

    function onMapClick(event) {
        if (ports.layer.getVisible()) {
            var port = null;
            app.map.forEachFeatureAtPixel(event.pixel, function (feature) { port = feature.get('port'); return true; },
                { hitTolerance: 5, layerFilter: function (l) { return l === ports.layer; } });
            if (port) {
                window.NavPick.show(app.map, event.pixel, port.name, port.locode + ' · ' + port.country + ' · ' + app.formatPosition(port.lat, port.lon), [
                    { label: 'Depart from here', run: function () { usePort(port, 'from'); } },
                    { label: 'Call here on the way', run: function () { usePort(port, 'via'); } },
                    { label: 'Arrive here', run: function () { usePort(port, 'to'); } }
                ]);
                return true;
            }
        }
        if (!lanes.layer.getVisible()) { return false; }
        var hit = null;
        app.map.forEachFeatureAtPixel(event.pixel, function (feature, layer) {
            if (layer === lanes.ruleLayer || (layer === lanes.layer && feature.get('type') !== 'network')) { hit = feature; return true; }
            return false;
        }, { hitTolerance: 4, layerFilter: function (l) { return l === lanes.layer || l === lanes.ruleLayer; } });
        if (!hit) { return false; }
        if (hit.get('finding')) {
            var f = hit.get('finding');
            app.toast(f.rule + ': ' + f.title + (f.name ? ' (' + f.name + ')' : ''), '');
            return false;
        }
        app.toast((TYPE_NAMES[hit.get('type')] || hit.get('type')) + (hit.get('name') ? ': ' + hit.get('name') : ''), '');
        return false;
    }

    // ---- What the plan says: Rule 10, weather and fuel ----

    function onPlan(plan) {
        renderRule10(plan);
        renderVoyage(plan);
    }

    function renderRule10(plan) {
        var box = $('laRule10');
        box.textContent = '';
        lanes.ruleSource.clear(true);
        $('laRuleCount').textContent = '';
        if (!plan) { return; }
        if (!plan.rule10Available) {
            box.appendChild(app.el('p', { 'class': 'muted', text: 'No traffic separation schemes are installed on the server (scripts/get-route-data.py tss), so the route cannot be checked.' }));
            return;
        }
        var findings = plan.rule10 || [];
        var serious = findings.filter(function (f) { return f.severity === 'CRITICAL' || f.severity === 'HIGH' || f.severity === 'MEDIUM'; }).length;
        $('laRuleCount').textContent = findings.length ? String(serious || findings.length) : '';
        if (serious) { $('laRuleFold').open = true; }
        if (!findings.length) {
            box.appendChild(app.el('p', { 'class': 'muted', text: 'The route meets no traffic separation scheme, or follows the schemes it meets as Rule 10 asks.' }));
            return;
        }
        findings.forEach(function (f) {
            var card = app.el('button', { type: 'button', 'class': 'la-finding' }, [
                app.el('i', { 'class': 'la-dot' }),
                app.el('span', {}, [
                    app.el('b', { text: f.title }),
                    app.el('span', { 'class': 'muted', text: '  ' + f.rule + (f.name ? ' · ' + f.name : '') + ' · ' + Math.round(f.alongNm) + ' NM along' }),
                    app.el('span', { 'class': 'la-detail', text: f.detail })
                ])
            ]);
            card.firstChild.style.background = RULE_COLORS[f.severity] || '#999';
            card.addEventListener('click', function () {
                app.map.getView().animate({ center: ol.proj.fromLonLat([f.lon, f.lat]), zoom: Math.max(app.map.getView().getZoom(), 10), duration: 300 });
                app.showMapOnPhone();
            });
            box.appendChild(card);
            var marker = new ol.Feature({ geometry: new ol.geom.Point(ol.proj.fromLonLat([f.lon, f.lat])) });
            marker.set('finding', f);
            marker.setStyle(new ol.style.Style({ image: new ol.style.RegularShape({ points: 3, radius: 9,
                fill: new ol.style.Fill({ color: RULE_COLORS[f.severity] || '#999' }), stroke: new ol.style.Stroke({ color: '#000', width: 1.5 }) }) }));
            lanes.ruleSource.addFeature(marker);
        });
    }

    function fmt(v, digits) { return v === null || v === undefined ? '–' : Number(v).toFixed(digits || 0); }

    function renderVoyage(plan) {
        var box = $('laVoyage');
        box.textContent = '';
        if (!plan || !plan.voyage) { return; }
        var v = plan.voyage;
        var kv = app.el('dl', { 'class': 'kv' });
        function row(k, val) { kv.appendChild(app.el('dt', { text: k })); kv.appendChild(app.el('dd', { text: val })); }
        if (v.fuelT !== undefined) {
            row('Fuel for the voyage', fmt(v.fuelT, 1) + ' t');
            row('In calm water', fmt(v.calmFuelT, 1) + ' t');
            row('For wind and seas', fmt(v.weatherAllowanceT, 1) + ' t' + (v.weatherAvailable ? '' : ' (no forecast loaded)'));
            row('Consumption', fmt(v.fuelTPerDay, 1) + ' t/day at ' + fmt(v.designSpeedKn, 1) + ' kn, with the cube of the speed');
        } else {
            row('Fuel', 'Give the consumption (t/day) above for a fuel estimate.');
        }
        if (!v.weatherAvailable) {
            row('Weather', 'No wind or wave forecast covers this voyage (GRIB2 files in the weather folder).');
        } else {
            var worstWind = null;
            var worstWave = null;
            v.weatherSamples.forEach(function (s) {
                if (s.windKn !== null && (!worstWind || s.windKn > worstWind.windKn)) { worstWind = s; }
                if (s.waveM !== null && (!worstWave || s.waveM > worstWave.waveM)) { worstWave = s; }
            });
            if (worstWind) { row('Strongest wind', fmt(worstWind.windKn) + ' kn from ' + app.threeDigits(worstWind.windFrom || 0) + '°, ' + app.formatUtc(worstWind.eta) + ', ' + Math.round(worstWind.alongNm) + ' NM along'); }
            if (worstWave) { row('Highest seas', fmt(worstWave.waveM, 1) + ' m, ' + app.formatUtc(worstWave.eta) + ', ' + Math.round(worstWave.alongNm) + ' NM along'); }
        }
        box.appendChild(kv);
        if (!v.legs || !v.legs.length || (!v.weatherAvailable && v.fuelT === undefined)) { return; }
        var table = app.el('table', { 'class': 'rt-table' });
        table.appendChild(app.el('thead', {}, [app.el('tr', {}, ['Leg', 'Max wind kn', 'Max seas m', 'Fuel t'].map(function (h) { return app.el('th', { text: h }); }))]));
        var body = app.el('tbody');
        v.legs.forEach(function (l) {
            body.appendChild(app.el('tr', {}, [String(l.leg + 1), fmt(l.maxWindKn), fmt(l.maxWaveM, 1), l.fuelT === undefined ? '–' : fmt(l.fuelT, 2)]
                .map(function (t) { return app.el('td', { 'class': 'num', text: t }); })));
        });
        table.appendChild(body);
        box.appendChild(app.el('div', { 'class': 'rt-table-wrap' }, [table]));
        box.appendChild(app.el('p', { 'class': 'muted', text: 'The weather allowance is a rule of thumb (added power in head seas and head wind), not a model of this ship.' }));
    }

    // ---- Past voyages from AIS ----

    function findShips() {
        var box = $('laShips');
        box.textContent = 'Looking…';
        app.getJson(API + 'ais/history?q=' + encodeURIComponent($('laShipQuery').value.trim())).then(function (result) {
            box.textContent = '';
            if (!result.enabled) { box.appendChild(app.el('p', { 'class': 'muted', text: 'Positions are not being stored (AIS_KEEP_DAYS=0 in devices.ini).' })); return; }
            if (!result.ships.length) { box.appendChild(app.el('p', { 'class': 'muted', text: 'No ship with stored positions matches.' })); return; }
            result.ships.slice(0, 50).forEach(function (s) {
                box.appendChild(app.el('button', { type: 'button', 'class': 'la-ship', onclick: function () { loadVoyages(s); } }, [
                    app.el('b', { text: s.name || 'MMSI ' + s.mmsi }),
                    app.el('span', { 'class': 'muted', text: '  ' + s.mmsi + (s.callsign ? ' · ' + s.callsign : '') + (s.destination ? ' · to ' + s.destination : '') + ' · last heard ' + app.formatUtc(s.lastSeen) })
                ]));
            });
        }).catch(function (error) { box.textContent = ''; app.reportUnlessAborted(error); });
    }

    function loadVoyages(ship) {
        var box = $('laVoyages');
        box.textContent = 'Loading the voyages of ' + (ship.name || ship.mmsi) + '…';
        var from = new Date(Date.now() - 90 * 86400000).toISOString();
        app.getJson(API + 'ais/history/' + ship.mmsi + '?from=' + encodeURIComponent(from)).then(function (result) {
            box.textContent = '';
            lanes.pastSource.clear(true);
            if (!result.voyages.length) { box.appendChild(app.el('p', { 'class': 'muted', text: 'No positions in the last 90 days.' })); return; }
            box.appendChild(app.el('h4', { text: (ship.name || 'MMSI ' + ship.mmsi) + ': ' + result.voyages.length + ' voyage' + (result.voyages.length === 1 ? '' : 's') }));
            result.voyages.slice().reverse().forEach(function (v) {
                var feature = drawPast(v);
                box.appendChild(app.el('div', { 'class': 'la-voyage' }, [
                    app.el('span', { text: app.formatUtc(v.start) + ' – ' + app.formatUtc(v.end) }),
                    app.el('span', { 'class': 'muted', text: Math.round(v.distanceNm) + ' NM, ' + fmt(v.hours, 1) + ' h' + (v.averageKn ? ', ' + v.averageKn + ' kn average' : '') }),
                    app.el('span', { 'class': 'row' }, [
                        app.el('button', { type: 'button', 'class': 'link-btn', text: 'Show', onclick: function () { app.fitExtent(feature.getGeometry().getExtent()); } }),
                        app.el('button', { type: 'button', 'class': 'link-btn', text: 'Use as route', onclick: function () { useAsRoute(v, ship); } })
                    ])
                ]));
            });
            if (result.truncated) { box.appendChild(app.el('p', { 'class': 'muted', text: 'Only the first 20,000 positions are shown.' })); }
            app.fitExtent(lanes.pastSource.getExtent());
        }).catch(function (error) { box.textContent = ''; app.reportUnlessAborted(error); });
    }

    function drawPast(voyage) {
        var coords = [];
        var previous = null;
        voyage.points.forEach(function (p) {
            var lon = p[1];
            if (previous !== null) { while (lon - previous > 180) { lon -= 360; } while (lon - previous < -180) { lon += 360; } }
            previous = lon;
            coords.push(ol.proj.fromLonLat([lon, p[0]]));
        });
        var feature = new ol.Feature({ geometry: new ol.geom.LineString(coords) });
        lanes.pastSource.addFeature(feature);
        return feature;
    }

    /** Douglas-Peucker in degrees scaled by latitude: a sailed track as a few waypoints. */
    function simplify(points, tolerance) {
        if (points.length < 3) { return points.slice(); }
        var keep = new Array(points.length);
        keep[0] = keep[points.length - 1] = true;
        var stack = [[0, points.length - 1]];
        while (stack.length) {
            var span = stack.pop();
            var a = points[span[0]];
            var b = points[span[1]];
            var cos = Math.cos(a[0] * Math.PI / 180);
            var worst = -1;
            var index = -1;
            for (var i = span[0] + 1; i < span[1]; i++) {
                var p = points[i];
                var ax = a[1] * cos, ay = a[0], bx = b[1] * cos, by = b[0], px = p[1] * cos, py = p[0];
                var dx = bx - ax, dy = by - ay;
                var len2 = dx * dx + dy * dy;
                var t = len2 ? Math.max(0, Math.min(1, ((px - ax) * dx + (py - ay) * dy) / len2)) : 0;
                var d = Math.hypot(px - (ax + t * dx), py - (ay + t * dy));
                if (d > worst) { worst = d; index = i; }
            }
            if (worst > tolerance) {
                keep[index] = true;
                stack.push([span[0], index], [index, span[1]]);
            }
        }
        return points.filter(function (p, i) { return keep[i]; });
    }

    function useAsRoute(voyage, ship) {
        var tolerance = 1 / 60;
        var points = simplify(voyage.points, tolerance);
        while (points.length > 300) { tolerance *= 2; points = simplify(voyage.points, tolerance); }
        var waypoints = points.map(function (p) { return { lat: p[0], lon: p[1], legType: 'GC' }; });
        routes.setWaypoints(waypoints, (ship.name || 'MMSI ' + ship.mmsi) + ' ' + voyage.start.slice(0, 10));
    }

    // ---- Start ----

    function start() {
        app = window.NavApp;
        routes = window.NavRoutes;
        if (!routes) { return; }
        lanes.source = new ol.source.Vector();
        lanes.layer = new ol.layer.Vector({ source: lanes.source, style: laneStyle, zIndex: 6, visible: false });
        lanes.ruleSource = new ol.source.Vector();
        lanes.ruleLayer = new ol.layer.Vector({ source: lanes.ruleSource, zIndex: 14, visible: false });
        lanes.pastSource = new ol.source.Vector();
        lanes.pastLayer = new ol.layer.Vector({ source: lanes.pastSource, zIndex: 9, visible: false, style: [
            new ol.style.Style({ stroke: new ol.style.Stroke({ color: 'rgba(0,0,0,0.55)', width: 4 }) }),
            new ol.style.Style({ stroke: new ol.style.Stroke({ color: PAST_COLOR, width: 2 }) })] });
        ports.source = new ol.source.Vector();
        ports.layer = new ol.layer.Vector({ source: ports.source, style: portStyle, zIndex: 17, visible: false, declutter: true });
        [lanes.layer, lanes.pastLayer, lanes.ruleLayer, ports.layer].forEach(function (l) { l.set('globe', true); app.map.addLayer(l); });

        routes.onPlan(onPlan);
        app.onMapClick(onMapClick);
        app.onPageShown(function (name) {
            var on = name === 'routes';
            lanes.ruleLayer.setVisible(on);
            lanes.pastLayer.setVisible(on);
            if (on && !lanes.info) { loadInfo(); }
        });
        app.map.on('moveend', function () {
            clearTimeout(lanes.timer);
            lanes.timer = setTimeout(function () { loadLanes(); loadPorts(); }, 250);
        });
        $('layerLanes').addEventListener('change', function () { setLanes($('layerLanes').checked); });
        $('laShowLanes').addEventListener('change', function () { setLanes($('laShowLanes').checked); });
        $('laFind').addEventListener('click', findRoute);
        $('layerPorts').addEventListener('change', function () { setPorts($('layerPorts').checked); });
        $('laAddCall').addEventListener('click', function () { var input = addCall('', ''); if (input) { input.focus(); } });
        ['laFrom', 'laTo'].forEach(function (id) {
            $(id).addEventListener('input', function () { suggestPorts($(id)); });
            $(id).addEventListener('keydown', function (e) { if (e.key === 'Enter') { e.preventDefault(); findRoute(); } });
        });
        $('laShipFind').addEventListener('click', findShips);
        $('laShipQuery').addEventListener('keydown', function (e) { if (e.key === 'Enter') { e.preventDefault(); findShips(); } });
        $('laPastFold').addEventListener('toggle', function () { if ($('laPastFold').open && !$('laShips').childNodes.length) { findShips(); } });
        if (app.currentPage() === 'routes') { lanes.ruleLayer.setVisible(true); lanes.pastLayer.setVisible(true); loadInfo(); }
        if (app.storedGet('navnotam.lanes') === 'on') { setLanes(true); }
        if (app.storedGet('navnotam.ports') === 'on') { setPorts(true); }
    }

    if (window.NavApp) { start(); } else { document.addEventListener('navapp:ready', start, { once: true }); }
}());
