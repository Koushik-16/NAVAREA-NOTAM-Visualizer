/*
 * The 3D globe: CesiumJS (vendor/cesium, loaded only when the globe is first opened) with land heights and sea
 * depths from this server (/api/terrain, ETOPO1), the local raster base map draped over it, and the warnings drawn
 * on the ground. NOTAM airspace with heights is a solid between its lower and upper limits.
 *
 * The server does the work (/api/scene): it cuts the warnings into triangles lying on the land, and works out the
 * movement of voyages and flights moment by moment. This script only hands the result to the graphics card.
 *
 * CesiumWidget is used rather than Viewer: the Viewer's buttons need script evaluation, which the page's security
 * policy does not allow. Nothing here reaches the internet; Cesium ion and its default imagery are never used.
 */
(function () {
    'use strict';

    var API = 'api/';
    var CESIUM_BASE = 'vendor/cesium/';
    var TILE = 65;
    var TILE_CACHE = 64;
    var FT = 0.3048;
    var ZOOM_STEP = 2;              // each button press or key halves or doubles the distance
    var ZOOM_MS = 250;
    var CLOSEST_M = 150;            // nearest the zoom buttons and double-click go to the ground
    var FARTHEST_M = 40000000;      // farthest they go out: the whole Earth in view

    var app = null;
    var $ = function (id) { return document.getElementById(id); };

    var globe = { mirrors: new Map(), mirrorTimer: null, on: false, widget: null, loading: null, terrain: null, overlay: null, warnings: null, ships: null, flights: null, flightList: [],
        request: null, aisTimer: null, tiles: new Map(), handler: null, zoomFrame: 0, viewKey: null };

    // ---- Loading Cesium on first use ----

    function loadCesium() {
        if (globe.loading) { return globe.loading; }
        globe.loading = new Promise(function (resolve, reject) {
            window.CESIUM_BASE_URL = CESIUM_BASE;
            var css = document.createElement('link');
            css.rel = 'stylesheet';
            css.href = CESIUM_BASE + 'Widgets/CesiumWidget/CesiumWidget.css';
            document.head.appendChild(css);
            var script = document.createElement('script');
            script.src = CESIUM_BASE + 'Cesium.js';
            script.onload = function () {
                if (window.Cesium && window.Cesium.CesiumWidget) {
                    // Without this, Cesium starts its workers from blob: scripts, which the page's
                    // Content-Security-Policy refuses; it then loads vendor/cesium/Workers/*.js instead.
                    try { delete window.CESIUM_WORKERS; } catch (e) { window.CESIUM_WORKERS = undefined; }
                    resolve(window.Cesium);
                } else {
                    globe.loading = null;
                    reject(new Error('The 3D globe library did not start. Run scripts\\dev-setup.ps1 again to repair vendor/cesium.'));
                }
            };
            script.onerror = function () { globe.loading = null; reject(new Error('The 3D globe library is missing (vendor/cesium).')); };
            document.head.appendChild(script);
        });
        return globe.loading;
    }

    function webGl2() {
        try { return !!document.createElement('canvas').getContext('webgl2'); } catch (e) { return false; }
    }

    // ---- Terrain: 65 x 65 heights per tile from the server, finer levels resampled here ----

    function fetchTile(level, x, y) {
        var key = level + '/' + x + '/' + y;
        var cached = globe.tiles.get(key);
        if (cached) {
            globe.tiles.delete(key);
            globe.tiles.set(key, cached);
            return cached;
        }
        var promise = app.apiFetch(API + 'terrain/' + key + '?v=' + encodeURIComponent(globe.terrain.version), { headers: { Accept: 'application/octet-stream' } }).then(function (response) {
            if (!response.ok) { throw new Error('terrain ' + response.status); }
            return response.arrayBuffer();
        }).then(function (buffer) {
            return new Int16Array(buffer);
        }).catch(function () {
            globe.tiles.delete(key);
            return new Int16Array(TILE * TILE);
        });
        globe.tiles.set(key, promise);
        if (globe.tiles.size > TILE_CACHE) { globe.tiles.delete(globe.tiles.keys().next().value); }
        return promise;
    }

    /** Past the server's finest level, a tile is a bilinear piece of its ancestor at that level. */
    function terrainTile(x, y, level) {
        var max = globe.terrain.maxLevel;
        if (level <= max) { return fetchTile(level, x, y); }
        var shift = level - max;
        var n = 1 << shift;
        var px = x >> shift;
        var py = y >> shift;
        var ox = x - (px << shift);
        var oy = y - (py << shift);
        return fetchTile(max, px, py).then(function (parent) {
            var out = new Float32Array(TILE * TILE);
            var last = TILE - 1;
            for (var j = 0; j < TILE; j++) {
                var v = (oy + j / last) / n * last;
                var j0 = Math.min(Math.floor(v), last - 1);
                var fy = v - j0;
                for (var i = 0; i < TILE; i++) {
                    var u = (ox + i / last) / n * last;
                    var i0 = Math.min(Math.floor(u), last - 1);
                    var fx = u - i0;
                    var a = parent[j0 * TILE + i0];
                    var b = parent[j0 * TILE + i0 + 1];
                    var c = parent[(j0 + 1) * TILE + i0];
                    var d = parent[(j0 + 1) * TILE + i0 + 1];
                    out[j * TILE + i] = (a * (1 - fx) + b * fx) * (1 - fy) + (c * (1 - fx) + d * fx) * fy;
                }
            }
            return out;
        });
    }

    // ---- Pictures on the globe ----

    function rasterMaps() {
        return app.maps().filter(function (m) { return m.format !== 'VECTOR' && m.format !== 'IMAGE'; });
    }

    function fillImageryChoices() {
        var select = $('globeImagery');
        var current = select.value || app.storedGet('navnotam.globeImagery') || '';
        select.textContent = '';
        select.appendChild(app.el('option', { value: 'natural', text: 'Natural Earth (built in, coarse)' }));
        rasterMaps().forEach(function (m) { select.appendChild(app.el('option', { value: m.id, text: m.name || m.id })); });
        var active = app.activeMap();
        var preferred = active && rasterMaps().some(function (m) { return m.id === active.id; }) ? active.id : (rasterMaps()[0] ? rasterMaps()[0].id : 'natural');
        select.value = Array.prototype.some.call(select.options, function (o) { return o.value === current; }) ? current : preferred;
    }

    function applyImagery() {
        var Cesium = window.Cesium;
        var layers = globe.widget.imageryLayers;
        if (globe.overlay) { layers.remove(globe.overlay, true); globe.overlay = null; }
        var id = $('globeImagery').value;
        app.storedSet('navnotam.globeImagery', id);
        var info = rasterMaps().filter(function (m) { return m.id === id; })[0];
        if (!info) { globe.widget.scene.requestRender(); return; }
        var b = info.bounds;
        var crosses = b[0] > b[2];
        var provider = new Cesium.UrlTemplateImageryProvider({
            url: 'maps/' + encodeURIComponent(info.id) + '/{z}/{x}/{y}',
            tilingScheme: new Cesium.WebMercatorTilingScheme(),
            tileWidth: info.tileSize || 256,
            tileHeight: info.tileSize || 256,
            minimumLevel: 0,
            maximumLevel: info.maxZoom,
            rectangle: crosses || b[2] - b[0] >= 350 ? undefined : Cesium.Rectangle.fromDegrees(b[0], Math.max(b[1], -85.05), b[2], Math.min(b[3], 85.05)),
            credit: info.attribution || info.name || info.id
        });
        globe.overlay = layers.addImageryProvider(provider);
    }

    // ---- Warnings ----

    function severityColor(severity, alpha) {
        var hex = (app.severityColors && app.severityColors[severity]) || '#4ea4ff';
        return window.Cesium.Color.fromCssColorString(hex).withAlpha(alpha);
    }

    function exaggeration() { return Number($('globeExaggeration').value) || 1; }

    /** Unpacks the server's file (WarningScene.java says what is in it). */
    function readScene(buffer) {
        var view = new DataView(buffer);
        if (buffer.byteLength < 8 || view.getUint32(0, false) !== 0x4E565331) { throw new Error('The 3D scene could not be read.'); }
        var length = view.getUint32(4, true);
        var head = JSON.parse(new TextDecoder().decode(new Uint8Array(buffer, 8, length)));
        head.numbers = new Int32Array(buffer, 8 + length, head.positions * 3);
        head.corners = new Int32Array(buffer, 8 + length + head.positions * 12, head.corners);
        return head;
    }

    /** Longitude, latitude and height of each position as the x, y, z the graphics card works in. */
    function toSpace(numbers, times) {
        var out = new Float64Array(numbers.length);
        var a = 6378137.0, e2 = 0.00669437999014;
        var unit = Math.PI / 180e7;
        for (var i = 0; i < numbers.length; i += 3) {
            var lon = numbers[i] * unit, lat = numbers[i + 1] * unit, h = numbers[i + 2] / 10 * times;
            var sin = Math.sin(lat), cos = Math.cos(lat);
            var n = a / Math.sqrt(1 - e2 * sin * sin);
            out[i] = (n + h) * cos * Math.cos(lon);
            out[i + 1] = (n + h) * cos * Math.sin(lon);
            out[i + 2] = (n * (1 - e2) + h) * sin;
        }
        return out;
    }

    function clearWarnings() {
        globe.warnings.forEach(function (p) { globe.widget.scene.primitives.remove(p); });
        globe.warnings = [];
    }

    function drawWarnings() {
        clearWarnings();
        var scene = globe.sceneData;
        if (!scene) { globe.widget.scene.requestRender(); return; }
        var Cesium = window.Cesium;
        var space = toSpace(scene.numbers, exaggeration());
        var primitives = globe.widget.scene.primitives;
        var areas = [];
        var lines = new Cesium.PolylineCollection();
        var places = new Cesium.PointPrimitiveCollection();
        var materials = {};
        scene.shapes.forEach(function (shape) {
            if (shape.fill && shape.fill[3]) {
                var values = space.subarray(shape.fill[0] * 3, (shape.fill[0] + shape.fill[1]) * 3);
                var corners = scene.corners.subarray(shape.fill[2], shape.fill[2] + shape.fill[3]);
                areas.push(new Cesium.GeometryInstance({
                    id: shape,
                    geometry: new Cesium.Geometry({
                        attributes: { position: new Cesium.GeometryAttribute({ componentDatatype: Cesium.ComponentDatatype.DOUBLE, componentsPerAttribute: 3, values: values.slice() }) },
                        indices: shape.fill[1] > 65535 ? new Uint32Array(corners) : new Uint16Array(corners),
                        primitiveType: Cesium.PrimitiveType.TRIANGLES,
                        boundingSphere: Cesium.BoundingSphere.fromVertices(values)
                    }),
                    attributes: { color: Cesium.ColorGeometryInstanceAttribute.fromColor(severityColor(shape.severity, shape.solid ? 0.24 : 0.3)) }
                }));
            }
            materials[shape.severity] = materials[shape.severity] || Cesium.Material.fromType('Color', { color: severityColor(shape.severity, 1) });
            (shape.lines || []).forEach(function (part) {
                var positions = [];
                for (var i = part[0]; i < part[0] + part[1]; i++) { positions.push(new Cesium.Cartesian3(space[i * 3], space[i * 3 + 1], space[i * 3 + 2])); }
                lines.add({ id: shape, positions: positions, width: shape.fill ? 2 : 3, material: materials[shape.severity] });
            });
            if (shape.at !== undefined) {
                places.add({ id: shape, position: new Cesium.Cartesian3(space[shape.at * 3], space[shape.at * 3 + 1], space[shape.at * 3 + 2]), pixelSize: 9,
                    color: severityColor(shape.severity, 1), outlineColor: Cesium.Color.BLACK, outlineWidth: 1.5, disableDepthTestDistance: Number.POSITIVE_INFINITY });
            }
        });
        if (areas.length) {
            globe.warnings.push(primitives.add(new Cesium.Primitive({ geometryInstances: areas, asynchronous: true,
                appearance: new Cesium.PerInstanceColorAppearance({ flat: true, translucent: true, closed: false }) })));
        }
        globe.warnings.push(primitives.add(lines), primitives.add(places));
        keepRendering(function () { return globe.warnings.every(function (p) { return p.ready !== false; }); });
    }

    /** After the height slider has been still for a moment. */
    function drawWarningsSoon() {
        clearTimeout(globe.redrawTimer);
        globe.redrawTimer = setTimeout(drawWarnings, 200);
    }

    function loadWarnings() {
        if (!globe.on) { return; }
        if (globe.request) { globe.request.abort(); globe.request = null; }
        if (!app.warningsShown()) {
            globe.sceneData = null;
            drawWarnings();
            return;
        }
        var request = globe.request = new AbortController();
        app.apiFetch(API + 'scene/warnings?volumes=' + $('globeVolumes').checked + '&' + app.filterParams(), { headers: { Accept: 'application/octet-stream' }, signal: request.signal })
            .then(function (response) {
                if (!response.ok) { throw new Error('The 3D scene could not be loaded (' + response.status + ').'); }
                return response.arrayBuffer();
            }).then(function (buffer) {
                if (globe.request !== request) { return; }
                globe.request = null;
                globe.sceneData = readScene(buffer);
                drawWarnings();
            }).catch(function (error) {
                if (globe.request === request) { globe.request = null; }
                app.reportUnlessAborted(error);
            });
    }

    /**
     * The globe is drawn only when something changes. What arrives later (models, shapes being handed to the graphics
     * card) needs a few more drawings until it is there: they are asked for until done() says so, for 20 s at most.
     */
    function keepRendering(done) {
        var until = Date.now() + 20000;
        (function again() {
            if (!globe.widget || globe.widget.isDestroyed()) { return; }
            globe.widget.scene.requestRender();
            if (!done() && Date.now() < until) { setTimeout(again, 60); } else { setTimeout(function () { globe.widget.scene.requestRender(); }, 60); }
        }());
    }

    // ---- Ports and airports as objects, when the view is close enough to see them ----

    var STRUCTURES_WITHIN_M = 350000;
    var STRUCTURES_SHOWN = 36;

    function loadStructures() {
        if (!globe.on || !globe.widget) { return; }
        var Cesium = window.Cesium;
        var distance = viewDistance();
        var spot = middleSpot();
        if (!$('globeStructures').checked || !spot || distance > STRUCTURES_WITHIN_M) { showStructures([]); return; }
        var middle = Cesium.Cartographic.fromCartesian(spot);
        var lat = Cesium.Math.toDegrees(middle.latitude);
        var lon = Cesium.Math.toDegrees(middle.longitude);
        // What can be seen: about as far to each side as the camera is away.
        var up = Math.max(0.1, distance / 111000 * 0.9);
        var side = Math.min(20, up / Math.max(0.1, Math.cos(middle.latitude)));
        var box = 'west=' + Math.max(-180, lon - side).toFixed(1) + '&south=' + Math.max(-90, lat - up).toFixed(1) +
            '&east=' + Math.min(180, lon + side).toFixed(1) + '&north=' + Math.min(90, lat + up).toFixed(1);
        if (box === globe.structureBox) { return; }
        globe.structureBox = box;
        app.getJson(API + 'scene/structures?' + box).then(function (list) {
            if (globe.structureBox !== box) { return; }
            list.sort(function (a, b) { return Math.hypot(a.lat - lat, a.lon - lon) - Math.hypot(b.lat - lat, b.lon - lon); });
            showStructures(list.slice(0, STRUCTURES_SHOWN));
        }).catch(function () { globe.structureBox = null; });
    }

    function showStructures(list) {
        var Cesium = window.Cesium;
        var primitives = globe.widget.scene.primitives;
        var wanted = new Set(list.map(function (s) { return s.kind + s.id; }));
        if (!list.length) { globe.structureBox = null; }
        var changed = false;
        globe.structures.forEach(function (held, key) {
            if (!wanted.has(key) || held.times !== exaggeration()) {
                held.gone = true;
                if (held.model) { primitives.remove(held.model); }
                globe.structureLabels.remove(held.label);
                globe.structures.delete(key);
                changed = true;
            }
        });
        list.forEach(function (s) {
            var key = s.kind + s.id;
            if (globe.structures.has(key)) { return; }
            var height = s.height * exaggeration();
            var position = Cesium.Cartesian3.fromDegrees(s.lon, s.lat, height);
            var held = { times: exaggeration(), model: null, gone: false, label: globe.structureLabels.add({ position: Cesium.Cartesian3.fromDegrees(s.lon, s.lat, height + 120), text: s.name,
                font: '11px sans-serif', fillColor: Cesium.Color.WHITE, outlineColor: Cesium.Color.BLACK, outlineWidth: 3, style: Cesium.LabelStyle.FILL_AND_OUTLINE,
                pixelOffset: new Cesium.Cartesian2(0, -20), disableDepthTestDistance: Number.POSITIVE_INFINITY,
                distanceDisplayCondition: new Cesium.DistanceDisplayCondition(0, 160000) }) };
            globe.structures.set(key, held);
            changed = true;
            Cesium.Model.fromGltfAsync({ url: 'models/' + s.kind + '.glb', minimumPixelSize: 34, maximumScale: 60, modelMatrix: facing(position, s.heading || 0, 0, 0) }).then(function (model) {
                if (held.gone) { model.destroy(); return; }
                held.model = primitives.add(model);
                keepRendering(function () { return model.ready; });
            }).catch(function (e) { console.warn('A 3D object could not be shown:', e); });
        });
        if (changed) { globe.widget.scene.requestRender(); }
    }

    /** Where an object stands and how it is turned: course clockwise from north, nose up, right wing down; in degrees. */
    function facing(position, course, pitch, bank, result) {
        var Cesium = window.Cesium;
        var turn = new Cesium.HeadingPitchRoll(Cesium.Math.toRadians(course - 90), -Cesium.Math.toRadians(pitch), Cesium.Math.toRadians(bank));
        return Cesium.Transforms.headingPitchRollToFixedFrame(position, turn, Cesium.Ellipsoid.WGS84, undefined, result);
    }

    // ---- AIS ships, when that layer is on ----

    function loadShips() {
        if (!globe.on || !$('layerAis').checked) { globe.ships.entities.removeAll(); return; }
        app.getJson(API + 'ais').then(function (result) {
            var Cesium = window.Cesium;
            var entities = globe.ships.entities;
            entities.suspendEvents();
            entities.removeAll();
            result.ships.forEach(function (ship) {
                var danger = ship.inWarnings && ship.inWarnings.length;
                var course = ship.heading != null ? ship.heading : ship.cog;
                entities.add({ name: ship.name || 'MMSI ' + ship.mmsi, position: Cesium.Cartesian3.fromDegrees(ship.lon, ship.lat),
                    billboard: { image: window.NavIcons.canvas('ship', danger ? '#ff3b3b' : '#2ee6d6'), width: 24, height: 24, alignedAxis: Cesium.Cartesian3.UNIT_Z,
                        rotation: -Cesium.Math.toRadians(course || 0), disableDepthTestDistance: Number.POSITIVE_INFINITY },
                    label: ship.name ? { text: ship.name, font: '12px sans-serif', pixelOffset: new Cesium.Cartesian2(0, -16), fillColor: Cesium.Color.WHITE,
                        outlineColor: Cesium.Color.BLACK, outlineWidth: 3, style: Cesium.LabelStyle.FILL_AND_OUTLINE,
                        distanceDisplayCondition: new Cesium.DistanceDisplayCondition(0, 400000),
                        disableDepthTestDistance: Number.POSITIVE_INFINITY } : undefined });
            });
            entities.resumeEvents();
            globe.widget.scene.requestRender();
        }).catch(function () { /* tried again on the next round */ });
    }

    // ---- Moving between the 2D chart and the globe ----

    /** Puts the camera over what the 2D chart shows; with fly, moves there smoothly. */
    function cameraFromMap(fly) {
        var Cesium = window.Cesium;
        var view = app.map.getView();
        var center = ol.proj.toLonLat(view.getCenter());
        var size = app.map.getSize() || [1000, 800];
        var lat = Math.max(-80, Math.min(80, center[1]));
        var groundHeight = view.getResolution() * size[1] * Math.cos(lat * Math.PI / 180);
        var height = Math.max(2000, Math.min(25000000, groundHeight * 0.87));
        var destination = Cesium.Cartesian3.fromDegrees(center[0], lat, height);
        if (fly) {
            globe.widget.camera.flyTo({ destination: destination, duration: 1 });
        } else {
            globe.widget.camera.setView({ destination: destination });
        }
        globe.viewKey = viewKey();
        globe.viewSize = String(app.map.getSize());
    }

    /** The 2D chart's centre and scale, to notice when a button (default view, zoom to results, go to a
     *  position, show a warning) has moved it while the globe is shown. A panel being resized does not count. */
    function viewKey() {
        var view = app.map.getView();
        var center = view.getCenter() || [0, 0];
        return Math.round(center[0]) + ',' + Math.round(center[1]) + ',' + view.getResolution();
    }

    function followMap() {
        if (!globe.on || !globe.widget || viewKey() === globe.viewKey) { return; }
        // While the camera rides along with a ship or aircraft, the chart does not steer it.
        if (globe.journey && globe.journey.following) { globe.viewKey = viewKey(); return; }
        // When the chart's size changed (a panel opened, closed or was resized), the chart may have changed its
        // own scale to fit; that is not a request to move, so the globe stays where it is.
        var size = String(app.map.getSize());
        if (size !== globe.viewSize) {
            globe.viewSize = size;
            globe.viewKey = viewKey();
            return;
        }
        cameraFromMap(true);
    }

    // ---- Zooming: the + and − buttons and keys, Ctrl + wheel (a touchpad pinch), double-click ----

    /** How far the camera is from the ground in the middle of the view (or below it, looking at the sky). */
    function viewDistance() {
        var camera = globe.widget.camera;
        var spot = middleSpot();
        return spot ? window.Cesium.Cartesian3.distance(camera.positionWC, spot) : camera.positionCartographic.height;
    }

    /** The point of the ground in the middle of the view, or undefined when the middle shows the sky. */
    function middleSpot() {
        var Cesium = window.Cesium;
        var scene = globe.widget.scene;
        var ray = globe.widget.camera.getPickRay(new Cesium.Cartesian2(scene.canvas.clientWidth / 2, scene.canvas.clientHeight / 2));
        return ray ? scene.globe.pick(ray, scene) : undefined;
    }

    /** Divides the distance to the middle of the view by factor (more than 1 zooms in), in a short glide. */
    function zoomBy(factor) {
        if (!globe.widget) { return; }
        var camera = globe.widget.camera;
        var distance = viewDistance();
        var wanted = Math.max(CLOSEST_M, Math.min(FARTHEST_M, distance / factor));
        var amount = distance - wanted;
        if (Math.abs(amount) < 1) { return; }
        camera.cancelFlight();
        cancelAnimationFrame(globe.zoomFrame);
        var start = performance.now();
        var moved = 0;
        function step(now) {
            var t = Math.min(1, (now - start) / ZOOM_MS);
            var part = amount * (1 - Math.pow(1 - t, 3)) - moved;
            moved += part;
            camera.zoomIn(part);
            globe.widget.scene.requestRender();
            if (t < 1) { globe.zoomFrame = requestAnimationFrame(step); }
        }
        globe.zoomFrame = requestAnimationFrame(step);
    }

    /** Double-click: flies to the spot under the pointer and halves the distance to it, keeping the view's tilt. */
    function zoomToSpot(position) {
        var Cesium = window.Cesium;
        var widget = globe.widget;
        var ray = widget.camera.getPickRay(position);
        var spot = ray && widget.scene.globe.pick(ray, widget.scene);
        if (!spot) { return; }
        var camera = widget.camera;
        var distance = Cesium.Cartesian3.distance(camera.positionWC, spot);
        cancelAnimationFrame(globe.zoomFrame);
        camera.flyToBoundingSphere(new Cesium.BoundingSphere(spot, 0), {
            offset: new Cesium.HeadingPitchRange(camera.heading, camera.pitch, Math.max(CLOSEST_M, distance / ZOOM_STEP)),
            duration: 0.6
        });
    }

    function mapFromCamera() {
        var Cesium = window.Cesium;
        // The spot in the middle of the view (where a tilted camera looks), else the point below the camera.
        var spot = middleSpot();
        var camera = globe.widget.camera;
        var position = spot ? Cesium.Cartographic.fromCartesian(spot) : camera.positionCartographic;
        var lon = Cesium.Math.toDegrees(position.longitude);
        var lat = Cesium.Math.toDegrees(position.latitude);
        var view = app.map.getView();
        var size = app.map.getSize() || [1000, 800];
        var groundHeight = (spot ? Cesium.Cartesian3.distance(camera.positionWC, spot) : position.height) / 0.87;
        var resolution = groundHeight / size[1] / Math.max(0.05, Math.cos(lat * Math.PI / 180));
        view.setCenter(ol.proj.fromLonLat([lon, Math.max(-85, Math.min(85, lat))]));
        view.setResolution(view.getConstrainedResolution(resolution));
    }

    function applyExaggeration() {
        var value = Number($('globeExaggeration').value) || 1;
        $('globeExaggerationText').textContent = '×' + value;
        globe.widget.scene.verticalExaggeration = value;
        globe.widget.scene.requestRender();
    }

    function terrainProvider(Cesium, terrainInfo) {
        globe.terrain = terrainInfo;
        globe.tiles.clear();
        if (!terrainInfo.available) { return new Cesium.EllipsoidTerrainProvider(); }
        var credits = terrainInfo.credits && terrainInfo.credits.length ? terrainInfo.credits.join('; ') : 'Heights: terrain files on this server';
        return new Cesium.CustomHeightmapTerrainProvider({
            width: TILE, height: TILE,
            tilingScheme: new Cesium.GeographicTilingScheme(),
            callback: terrainTile,
            credit: new Cesium.Credit(credits, true)
        });
    }

    /** Shown under the globe options: how fine the heights are at best. */
    function showTerrainDetail(terrainInfo) {
        var text = $('globeTerrainText');
        if (!text) { return; }
        text.textContent = terrainInfo.available
            ? 'Heights: ' + terrainInfo.gridCount + (terrainInfo.gridCount === 1 ? ' grid' : ' grids') + ', finest ' + terrainInfo.finestMetres + ' m'
            : 'Heights: none (smooth globe)';
    }

    /**
     * How sharp the globe is drawn. Normal: Cesium's defaults. High: at the screen's real pixel density (sharp on
     * high-resolution screens) and with finer terrain and picture tiles. Highest: finer still. Each step asks more of
     * the graphics card and loads more tiles.
     */
    var DETAIL = {
        low: { device: false, error: 4, cache: 40, scale: 0.75, plain: true },
        normal: { device: false, error: 2, cache: 100 },
        high: { device: true, error: 1.5, cache: 300 },
        highest: { device: true, error: 1, cache: 600 }
    };

    function applyDetail(widget) {
        var choice = DETAIL[$('globeDetail').value] || DETAIL.normal;
        app.storedSet('navnotam.globeDetail', $('globeDetail').value);
        widget.useBrowserRecommendedResolution = !choice.device;
        widget.resolutionScale = choice.device ? Math.max(1, Math.min(window.devicePixelRatio || 1, 2)) : choice.scale || 1;
        // On a slow computer: no air, sun, stars or smoothing, and half the pictures a second while something moves.
        var scene = widget.scene;
        var plain = !!choice.plain;
        scene.globe.showGroundAtmosphere = !plain;
        scene.skyAtmosphere.show = !plain;
        scene.fog.enabled = !plain;
        [scene.skyBox, scene.sun, scene.moon].forEach(function (part) { if (part) { part.show = !plain; } });
        scene.postProcessStages.fxaa.enabled = !plain && !choice.device;
        widget.targetFrameRate = plain ? 24 : undefined;
        widget.scene.globe.maximumScreenSpaceError = choice.error;
        widget.scene.globe.tileCacheSize = choice.cache;
        widget.scene.requestRender();
    }

    function createWidget(Cesium, terrainInfo) {
        var sideways = new Cesium.Cartesian3();
        var widget = new Cesium.CesiumWidget($('globe'), {
            baseLayer: Cesium.ImageryLayer.fromProviderAsync(Cesium.TileMapServiceImageryProvider.fromUrl(Cesium.buildModuleUrl('Assets/Textures/NaturalEarthII'))),
            terrainProvider: terrainProvider(Cesium, terrainInfo),
            scene3DOnly: true,
            requestRenderMode: true,
            maximumRenderTimeChange: Infinity,
            shouldAnimate: false
        });
        widget.scene.globe.depthTestAgainstTerrain = false;
        widget.scene.globe.baseColor = Cesium.Color.fromCssColorString('#0b2236');
        applyDetail(widget);
        var controller = widget.scene.screenSpaceCameraController;
        controller.enableCollisionDetection = true;
        // A touchpad pinch reaches the page as Ctrl + wheel, which Cesium ignores by default; zoom with it too.
        controller.zoomEventTypes = [Cesium.CameraEventType.WHEEL, Cesium.CameraEventType.PINCH,
            { eventType: Cesium.CameraEventType.WHEEL, modifier: Cesium.KeyboardEventModifier.CTRL }];
        globe.widget = widget;
        // The hidden 2D chart follows the globe, so that its buttons (default view, zoom to results, go to a
        // position) always move the globe, and "only in the map view" means what the globe shows.
        widget.camera.moveEnd.addEventListener(function () {
            if (!globe.on) { return; }
            mapFromCamera();
            globe.viewKey = viewKey();
            globe.viewSize = String(app.map.getSize());
            loadStructures();
        });
        globe.warnings = [];
        globe.structures = new Map();
        globe.structureLabels = widget.scene.primitives.add(new Cesium.LabelCollection());
        globe.ships = new Cesium.CustomDataSource('ships');
        globe.flights = new Cesium.CustomDataSource('flights');
        widget.dataSources.add(globe.ships);
        widget.dataSources.add(globe.flights);

        // Objects are lit from over the viewer's shoulder, so they are never dark, unless daylight is asked for.
        var lamp = new Cesium.DirectionalLight({ direction: new Cesium.Cartesian3(1, 0, 0), intensity: 2.6 });
        var sun = widget.scene.light;
        widget.scene.preRender.addEventListener(function (scene) {
            var daylight = $('globeLight').checked;
            scene.light = daylight ? sun : lamp;
            if (daylight) { return; }
            var camera = scene.camera;
            Cesium.Cartesian3.multiplyByScalar(camera.upWC, -0.45, lamp.direction);
            Cesium.Cartesian3.add(lamp.direction, camera.directionWC, lamp.direction);
            Cesium.Cartesian3.add(lamp.direction, Cesium.Cartesian3.multiplyByScalar(camera.rightWC, 0.35, sideways), lamp.direction);
            Cesium.Cartesian3.normalize(lamp.direction, lamp.direction);
        });
        globe.handler = new Cesium.ScreenSpaceEventHandler(widget.scene.canvas);
        globe.handler.setInputAction(function (click) {
            var picked = widget.scene.pick(click.position);
            // The shapes carry the server's description of the warning they belong to (see drawWarnings).
            var id = picked && picked.id && picked.id.severity && picked.id.id;
            if (id) { app.selectWarning(id, true); }
        }, Cesium.ScreenSpaceEventType.LEFT_CLICK);
        globe.handler.setInputAction(function (click) { zoomToSpot(click.position); }, Cesium.ScreenSpaceEventType.LEFT_DOUBLE_CLICK);
        globe.handler.setInputAction(function (move) {
            var ray = widget.camera.getPickRay(move.endPosition);
            var spot = ray && widget.scene.globe.pick(ray, widget.scene);
            if (!spot) { return; }
            var c = Cesium.Cartographic.fromCartesian(spot);
            var height = widget.scene.globe.getHeight(c);
            var exaggeration = Number($('globeExaggeration').value) || 1;
            $('coordText').textContent = app.formatPosition(Cesium.Math.toDegrees(c.latitude), Cesium.Math.toDegrees(c.longitude)) +
                (height != null ? '   ' + (height / exaggeration >= 0 ? 'height ' : 'depth ') + Math.abs(Math.round(height / exaggeration)) + ' m' : '');
        }, Cesium.ScreenSpaceEventType.MOUSE_MOVE);

        fillImageryChoices();
        applyImagery();
        applyExaggeration();
    }

    function setGlobe(on) {
        if (on === globe.on) { return; }
        if (on && !webGl2()) {
            app.toast('This browser or graphics card cannot draw the 3D globe (WebGL 2 is needed).', 'error');
            return;
        }
        var button = $('globeBtn');
        if (on) {
            button.disabled = true;
            Promise.all([loadCesium(), app.getJson(API + 'terrain')]).then(function (loaded) {
                globe.on = true;
                $('globe').hidden = false;
                $('globeZoom').hidden = false;
                $('map').classList.add('behind-globe');
                $('globeOptions').hidden = false;
                if (!globe.widget) {
                    createWidget(loaded[0], loaded[1]);
                } else {
                    fillImageryChoices();
                    // Terrain added or removed on the server since the globe was last open: start again from it.
                    if (loaded[1].version !== globe.terrain.version) {
                        globe.widget.scene.terrainProvider = terrainProvider(loaded[0], loaded[1]);
                    }
                }
                showTerrainDetail(globe.terrain);
                if (!loaded[1].available) { app.toast('No terrain files on the server: the globe is smooth. See maps/terrain.', 'error'); }
                globe.widget.resize();
                cameraFromMap();
                loadWarnings();
                loadShips();
                drawFlights();
                drawJourney();
                document.dispatchEvent(new CustomEvent('navglobe:open'));
                clearInterval(globe.mirrorTimer);
                syncMirrors();
                globe.mirrorTimer = setInterval(function () { if (!document.hidden) { syncMirrors(); } }, 600);
                clearInterval(globe.aisTimer);
                globe.aisTimer = setInterval(function () { if (!document.hidden) { loadShips(); } }, 10000);
                button.setAttribute('aria-pressed', 'true');
                button.classList.add('on');
                app.storedSet('navnotam.globe', 'on');
            }).catch(function (error) {
                app.toast(error.message, 'error');
            }).finally(function () { button.disabled = false; });
            return;
        }
        globe.on = false;
        clearInterval(globe.mirrorTimer);
        stopFollowing();
        clearInterval(globe.aisTimer);
        if (globe.request) { globe.request.abort(); globe.request = null; }
        cancelAnimationFrame(globe.zoomFrame);
        mapFromCamera();
        $('globe').hidden = true;
        $('globeZoom').hidden = true;
        $('map').classList.remove('behind-globe');
        $('globeOptions').hidden = true;
        button.setAttribute('aria-pressed', 'false');
        button.classList.remove('on');
        app.storedSet('navnotam.globe', 'off');
        app.map.updateSize();
    }

    // ---- A journey played on the globe: a ship's voyage (js/routes.js) or a flight (js/flights.js) ----


    /** Kept above the sea and the lines of the chart drawn on the globe, so the way travelled is never hidden by them. */
    var JOURNEY_LIFT_M = 150;
    var TILT_LOW = -0.35;           // the camera rides along looking down at between 20 and 40 degrees
    var TILT_HIGH = -0.7;
    var SETTLE_IN_MS = 1200;

    /** The way ahead faint, the way travelled bright. Only one number changes as it plays, however long the route is. */
    function journeyMaterial(color) {
        return new window.Cesium.Material({ translucent: true, fabric: {
            uniforms: { color: color, travelled: 0 },
            source: 'czm_material czm_getMaterial(czm_materialInput materialInput) { czm_material m = czm_getDefaultMaterial(materialInput);' +
                ' float edge = abs(materialInput.st.t - 0.5) * 2.0; bool done = materialInput.st.s <= travelled;' +
                ' m.diffuse = done && edge > 0.6 ? vec3(0.0) : color.rgb; m.alpha = done ? 1.0 : (edge > 0.6 ? 0.0 : 0.45); return m; }'
        } });
    }

    function setJourney(journey) {
        if (globe.journey && journey && globe.journey.key === journey.key && globe.journey.owner === journey.owner) { return; }
        stopFollowing();
        removeJourney();
        globe.journey = journey;
        if (!journey || !globe.on) { return; }
        var points = journey.points().map(function (p) { return [round(p[0], 1e6), round(p[1], 1e6), Math.round(p[2] || 0), round(p[3], 1e6)]; });
        // The server works out the movement: position, course, climb and lean at each moment.
        app.postJson(API + 'scene/journey', { kind: journey.kind, points: points }).then(function (track) {
            if (globe.journey !== journey) { return; }
            journey.track = track;
            drawJourney();
        }).catch(app.reportUnlessAborted);
    }

    function round(v, scale) { return Math.round(v * scale) / scale; }

    function removeJourney() {
        var j = globe.journey;
        if (!j || !globe.widget) { return; }
        (j.parts || []).forEach(function (p) { globe.widget.scene.primitives.remove(p); });
        if (j.model) { globe.widget.scene.primitives.remove(j.model); }
        j.parts = null;
        j.model = null;
        globe.widget.scene.requestRender();
    }

    function journeyHeight(metres) {
        return metres * exaggeration() + (globe.journey.kind === 'ship' ? 0 : 5);
    }

    /** The path and the ship or aircraft on it, from the server's track. */
    function drawJourney() {
        var j = globe.journey;
        if (!globe.widget || !globe.on || !j) { return; }
        if (!j.track) { if (!j.parts) { var again = j; globe.journey = null; setJourney(again); } return; }
        removeJourney();
        var Cesium = window.Cesium;
        var primitives = globe.widget.scene.primitives;
        var color = Cesium.Color.fromCssColorString(j.color || '#ffe14d');
        var t = j.track;
        var positions = [];
        for (var i = 0; i < t.frames; i++) { positions.push(Cesium.Cartesian3.fromDegrees(t.lon[i], t.lat[i], journeyHeight(t.height[i]) + JOURNEY_LIFT_M)); }
        j.material = journeyMaterial(color);
        var lines = new Cesium.PolylineCollection();
        lines.add({ positions: positions, width: 6, material: j.material });
        // From an aircraft down to the ground under it, which shows its height.
        j.drop = j.kind === 'aircraft' ? lines.add({ positions: [positions[0], positions[0].clone()], width: 1.5, material: Cesium.Material.fromType('Color', { color: color.withAlpha(0.7) }) }) : null;
        var labels = new Cesium.LabelCollection();
        j.labelPart = labels.add({ position: positions[0], text: '', font: '13px sans-serif', fillColor: Cesium.Color.WHITE, outlineColor: Cesium.Color.BLACK, outlineWidth: 4,
            style: Cesium.LabelStyle.FILL_AND_OUTLINE, horizontalOrigin: Cesium.HorizontalOrigin.CENTER, pixelOffset: new Cesium.Cartesian2(0, -52), disableDepthTestDistance: Number.POSITIVE_INFINITY });
        // Seen at once, until the model has arrived, and if it cannot be shown at all.
        var icons = new Cesium.BillboardCollection();
        j.icon = icons.add({ position: positions[0], image: window.NavIcons.canvas(j.kind, j.color || '#ffe14d'), width: 36, height: 36, alignedAxis: Cesium.Cartesian3.UNIT_Z,
            disableDepthTestDistance: Number.POSITIVE_INFINITY });
        j.parts = [primitives.add(lines), primitives.add(icons), primitives.add(labels)];
        j.matrix = facing(positions[0], t.heading[0], 0, 0);
        Cesium.Model.fromGltfAsync({ url: 'models/' + j.kind + '.glb', modelMatrix: j.matrix, minimumPixelSize: j.kind === 'ship' ? 120 : 110, maximumScale: 60000 }).then(function (model) {
            if (globe.journey !== j || !j.parts || j.model) { model.destroy(); return; }
            j.model = primitives.add(model);
            keepRendering(function () {
                if (model.ready && globe.journey === j) { j.icon.show = false; }
                return model.ready || globe.journey !== j;
            });
        }).catch(function (e) { console.warn('The 3D model could not be shown, so its picture is used:', e); });
        if (j.at) { moveJourney(j.at); }
        globe.widget.scene.requestRender();
    }

    function between(list, i, f) { return list[i] + (list[i + 1] - list[i]) * f; }

    function angleBetween(list, i, f) {
        var step = ((list[i + 1] - list[i] + 540) % 360 + 360) % 360 - 180;
        return list[i] + step * f;
    }

    /** at: { hours, label, follow } and, for a globe that has no track yet, nothing is moved. */
    function moveJourney(at) {
        var j = globe.journey;
        if (!j) { return; }
        j.at = at;
        if (!globe.widget || !globe.on || !j.track || !j.parts) { return; }
        var Cesium = window.Cesium;
        var t = j.track;
        var share = Math.max(0, Math.min(1, (at.hours - t.startHours) / t.hours));
        var where = share * (t.frames - 1);
        var i = Math.min(t.frames - 2, Math.floor(where));
        var f = where - i;
        var lon = angleBetween(t.lon, i, f);
        var lat = between(t.lat, i, f);
        var height = journeyHeight(between(t.height, i, f));
        j.position = Cesium.Cartesian3.fromDegrees(lon, lat, height, undefined, j.position);
        j.heading = angleBetween(t.heading, i, f);
        facing(j.position, j.heading, t.pitch ? between(t.pitch, i, f) : 0, t.bank ? between(t.bank, i, f) : 0, j.matrix);
        if (j.model) { j.model.modelMatrix = j.matrix; }
        j.material.uniforms.travelled = share;
        j.icon.position = j.position;
        j.icon.rotation = -Cesium.Math.toRadians(j.heading);
        j.labelPart.position = j.position;
        if (j.labelPart.text !== at.label) { j.labelPart.text = at.label || ''; }
        if (j.drop) { j.drop.positions = [j.position, Cesium.Cartesian3.fromDegrees(lon, lat, 0)]; }
        if (at.follow) { follow(j); } else { stopFollowing(); }
        globe.widget.scene.requestRender();
    }

    /**
     * Rides along: the camera keeps its place beside the ship or aircraft as it moves. Its wheel and buttons work as
     * usual meanwhile, to come closer, go farther or look from another side; what they change is kept.
     */
    function follow(j) {
        var Cesium = window.Cesium;
        var camera = globe.widget.camera;
        var now = performance.now();
        if (!j.following) {
            camera.cancelFlight();
            cancelAnimationFrame(globe.zoomFrame);
            j.following = { since: now, heading: camera.heading, pitch: camera.pitch, range: Math.max(3000, Cesium.Cartesian3.distance(camera.positionWC, j.position)) };
            j.following.toPitch = Math.max(TILT_HIGH, Math.min(TILT_LOW, camera.pitch));
            j.following.toRange = Math.max(j.kind === 'ship' ? 20000 : 60000, Math.min(900000, j.following.range * 0.6));
        }
        var start = j.following;
        var part = Math.min(1, (now - start.since) / SETTLE_IN_MS);
        if (part < 1) {
            // Glides from the present view into the one beside it.
            var eased = 1 - Math.pow(1 - part, 3);
            camera.lookAt(j.position, new Cesium.HeadingPitchRange(start.heading, start.pitch + (start.toPitch - start.pitch) * eased, start.range + (start.toRange - start.range) * eased));
        } else {
            // camera.position is measured from the place looked at, so moving that place moves the camera with it.
            camera.lookAt(j.position, Cesium.Cartesian3.clone(camera.position));
        }
    }

    function stopFollowing() {
        var j = globe.journey;
        if (!j || !j.following) { return; }
        j.following = null;
        if (globe.widget) { globe.widget.camera.lookAtTransform(window.Cesium.Matrix4.IDENTITY); }
    }

    function clearJourney(owner) {
        if (!globe.journey || (owner && globe.journey.owner !== owner)) { return; }
        stopFollowing();
        removeJourney();
        globe.journey = null;
    }

    // ---- Chart layers on the globe: lanes, ports, routes, flight plans, aerodromes, airways, shapes ----

    /** Features drawn per layer at most, so a crowded view stays smooth. */
    var MIRROR_MAX_FEATURES = 8000;
    /** Height of mirrored shapes above the sea or ground, in metres (the globe does not hide them behind terrain). */
    var MIRROR_HEIGHT = 30;

    /**
     * Every chart layer marked with layer.set('globe', true) is drawn on the globe too, in the colours, sizes and
     * labels its own style gives at the chart's present zoom. A layer is drawn again whenever its features, its
     * visibility or the zoom change.
     */
    function syncMirrors() {
        if (!globe.on || !globe.widget) { return; }
        var Cesium = window.Cesium;
        var scene = globe.widget.scene;
        var view = app.map.getView();
        var resolution = view.getResolution();
        var zoom = Math.round(view.getZoom() || 0);
        var seen = new Set();
        var changed = false;
        app.map.getLayers().getArray().forEach(function (layer) {
            if (!layer.get('globe') || !layer.getVisible() || !layer.getSource || !layer.getSource() || !layer.getSource().getFeatures) { return; }
            seen.add(layer);
            var key = layer.getSource().getRevision() + ':' + layer.getRevision() + ':' + zoom;
            var held = globe.mirrors.get(layer);
            if (held && held.key === key) { return; }
            if (held) { removeMirror(held); }
            globe.mirrors.set(layer, buildMirror(Cesium, scene, layer, resolution, key));
            changed = true;
        });
        globe.mirrors.forEach(function (held, layer) {
            if (!seen.has(layer)) {
                removeMirror(held);
                globe.mirrors.delete(layer);
                changed = true;
            }
        });
        if (changed) { scene.requestRender(); }
    }

    function removeMirror(held) {
        held.collections.forEach(function (c) { globe.widget.scene.primitives.remove(c); });
    }

    function cesiumColor(Cesium, color) {
        if (!color) { return null; }
        if (Array.isArray(color)) {
            return Cesium.Color.fromBytes(color[0], color[1], color[2], Math.round((color[3] === undefined ? 1 : color[3]) * 255));
        }
        return typeof color === 'string' ? Cesium.Color.fromCssColorString(color) : null;
    }

    function buildMirror(Cesium, scene, layer, resolution, key) {
        var lines = scene.primitives.add(new Cesium.PolylineCollection());
        var points = scene.primitives.add(new Cesium.PointPrimitiveCollection());
        var labels = scene.primitives.add(new Cesium.LabelCollection());
        var held = { key: key, collections: [lines, points, labels] };
        var features = layer.getSource().getFeatures();
        // How it looks on the chart, whoever draws it there (js/drawmode.js).
        var layerStyle = layer.get('plainStyle') || layer.getStyleFunction();
        for (var i = 0; i < features.length && i < MIRROR_MAX_FEATURES; i++) {
            var feature = features[i];
            var kind = feature.get('kind');
            if (kind === 'aircraft' || kind === 'ship') { continue; }
            var styleFn = feature.getStyleFunction() || layerStyle;
            var styles = styleFn ? styleFn(feature, resolution) : null;
            if (!styles) { continue; }
            if (!Array.isArray(styles)) { styles = [styles]; }
            // The topmost stroke gives the colour; an outline under it makes the line a little wider.
            var stroke = null;
            var width = 0;
            styles.forEach(function (s) {
                var st = s.getStroke && s.getStroke();
                if (st && st.getColor()) {
                    width = Math.max(width, st.getWidth() || 1);
                    if (!(s.getGeometry && typeof s.getGeometry() === 'function')) { stroke = st; }
                }
            });
            styles.forEach(function (s) {
                var geometry = feature.getGeometry();
                var custom = s.getGeometryFunction && s.getGeometry() ? s.getGeometryFunction()(feature) : null;
                if (custom) { geometry = custom; }
                if (!geometry) { return; }
                mirrorGeometry(Cesium, held, geometry, s, custom ? s.getStroke && s.getStroke() : stroke, custom ? null : width);
            });
        }
        return held;
    }

    function positionsOf(Cesium, coordinates) {
        var flat = [];
        coordinates.forEach(function (c) {
            var ll = ol.proj.toLonLat(c);
            flat.push(ll[0], ll[1], MIRROR_HEIGHT);
        });
        return Cesium.Cartesian3.fromDegreesArrayHeights(flat);
    }

    function mirrorGeometry(Cesium, held, geometry, style, stroke, width) {
        var lines = held.collections[0];
        var points = held.collections[1];
        var labels = held.collections[2];
        var type = geometry.getType();
        var addLine = function (coordinates) {
            if (!stroke || coordinates.length < 2) { return; }
            var color = cesiumColor(Cesium, stroke.getColor());
            if (!color) { return; }
            lines.add({ positions: positionsOf(Cesium, coordinates), width: Math.max(1.5, Math.min(6, width || stroke.getWidth() || 1.5)),
                material: Cesium.Material.fromType('Color', { color: color }) });
        };
        if (type === 'LineString') {
            addLine(geometry.getCoordinates());
        } else if (type === 'MultiLineString') {
            geometry.getCoordinates().forEach(addLine);
        } else if (type === 'Polygon') {
            geometry.getCoordinates().forEach(addLine);
        } else if (type === 'MultiPolygon') {
            geometry.getCoordinates().forEach(function (polygon) { polygon.forEach(addLine); });
        } else if (type === 'Circle') {
            addLine(ol.geom.Polygon.fromCircle(geometry, 64).getCoordinates()[0]);
        } else if (type === 'GeometryCollection') {
            geometry.getGeometries().forEach(function (g) { mirrorGeometry(Cesium, held, g, style, stroke, width); });
            return;
        }
        if (type !== 'Point' && type !== 'MultiPoint') { return; }
        var spots = type === 'Point' ? [geometry.getCoordinates()] : geometry.getCoordinates();
        var image = style.getImage && style.getImage();
        var text = style.getText && style.getText();
        spots.forEach(function (c) {
            var ll = ol.proj.toLonLat(c);
            var position = Cesium.Cartesian3.fromDegrees(ll[0], ll[1], MIRROR_HEIGHT);
            if (image && image.getFill) {
                var fill = image.getFill() && cesiumColor(Cesium, image.getFill().getColor());
                var edge = image.getStroke && image.getStroke() && cesiumColor(Cesium, image.getStroke().getColor());
                var radius = image.getRadius ? image.getRadius() : 4;
                points.add({ position: position, color: fill || Cesium.Color.WHITE, pixelSize: Math.max(4, Math.min(16, radius * 2)),
                    outlineColor: edge || Cesium.Color.BLACK, outlineWidth: edge ? 1.5 : 0, disableDepthTestDistance: Number.POSITIVE_INFINITY });
            }
            var words = text && text.getText();
            if (words) {
                var textFill = text.getFill() && cesiumColor(Cesium, text.getFill().getColor());
                labels.add({ position: position, text: String(Array.isArray(words) ? words.join('') : words), font: text.getFont() || '11px sans-serif',
                    fillColor: textFill || Cesium.Color.WHITE, outlineColor: Cesium.Color.BLACK, outlineWidth: 3, style: Cesium.LabelStyle.FILL_AND_OUTLINE,
                    pixelOffset: new Cesium.Cartesian2(text.getOffsetX() || 0, (text.getOffsetY() || 0) - 2), disableDepthTestDistance: Number.POSITIVE_INFINITY });
            }
        });
    }

    // ---- Flights at their altitudes (from js/flights.js) ----

    /** Each flight: { name, color, points: [[lat, lon, altitude ft], ...] }. Exaggeration lifts them with the terrain. */
    function drawFlights() {
        if (!globe.widget || !globe.flights) { return; }
        var Cesium = window.Cesium;
        var entities = globe.flights.entities;
        var exaggeration = Number($('globeExaggeration').value) || 1;
        entities.suspendEvents();
        entities.removeAll();
        globe.flightList.forEach(function (flight) {
            if (!flight.points || flight.points.length < 2) { return; }
            var flat = [];
            flight.points.forEach(function (p) { flat.push(p[1], p[0], Math.max(0, (p[2] || 0) * FT * exaggeration)); });
            var color = Cesium.Color.fromCssColorString(flight.color || '#4fb3ff');
            entities.add({ name: flight.name, polyline: { positions: Cesium.Cartesian3.fromDegreesArrayHeights(flat), width: 3,
                material: new Cesium.PolylineOutlineMaterialProperty({ color: color, outlineColor: Cesium.Color.BLACK, outlineWidth: 1 }) } });
            // A curtain down to the ground shows the climb and descent.
            if (flight.curtain) {
                entities.add({ wall: { positions: Cesium.Cartesian3.fromDegreesArrayHeights(flat), material: color.withAlpha(0.18), outline: false } });
            }
            var first = flight.points[0];
            entities.add({ position: Cesium.Cartesian3.fromDegrees(first[1], first[0], Math.max(0, (first[2] || 0) * FT * exaggeration)),
                label: { text: flight.name, font: '12px sans-serif', fillColor: Cesium.Color.WHITE, outlineColor: Cesium.Color.BLACK, outlineWidth: 3,
                    style: Cesium.LabelStyle.FILL_AND_OUTLINE, pixelOffset: new Cesium.Cartesian2(0, -14), disableDepthTestDistance: Number.POSITIVE_INFINITY } });
        });
        entities.resumeEvents();
        globe.widget.scene.requestRender();
    }

    function flyToFlights() {
        if (!globe.widget || !globe.flights || !globe.flights.entities.values.length) { return; }
        globe.widget.camera.flyTo({ destination: boundingRectangle(), duration: 1.2 });
    }

    function boundingRectangle() {
        var Cesium = window.Cesium;
        var west = 180, south = 90, east = -180, north = -90;
        globe.flightList.forEach(function (f) {
            (f.points || []).forEach(function (p) {
                var lon = ((p[1] + 540) % 360) - 180;
                west = Math.min(west, lon); east = Math.max(east, lon);
                south = Math.min(south, p[0]); north = Math.max(north, p[0]);
            });
        });
        return Cesium.Rectangle.fromDegrees(west - 1, Math.max(-89, south - 1), east + 1, Math.min(89, north + 1));
    }

    /** The globe as a PNG, for the briefing PDF: drawn now and read at once, before the browser clears it. */
    function capture() {
        return new Promise(function (resolve) {
            globe.widget.scene.render();
            var data = globe.widget.scene.canvas.toDataURL('image/png');
            var bytes = atob(data.slice(data.indexOf(',') + 1));
            var array = new Uint8Array(bytes.length);
            for (var i = 0; i < bytes.length; i++) { array[i] = bytes.charCodeAt(i); }
            resolve(new Blob([array], { type: 'image/png' }));
        });
    }

    function start() {
        app = window.NavApp;
        window.NavGlobe = {
            isOn: function () { return globe.on; },
            capture: capture,
            /** The Cesium widget once the globe has been opened (for tools and checks), otherwise null. */
            widget: function () { return globe.widget; },
            /**
             * A journey to play on the globe: { owner, kind: 'ship' | 'aircraft', name, color, key, points() } where points()
             * gives [[lat, lon, altFt, hours], ...]. It is asked for once for each key.
             */
            setJourney: setJourney,
            moveJourney: moveJourney,
            clearJourney: clearJourney,
            /** For checks: what is being played and where it is. */
            journey: function () { return globe.journey; },
            /** For checks: how many shapes and objects are on the globe. */
            counts: function () { return { shapes: globe.sceneData ? globe.sceneData.shapes.length : 0, structures: globe.structures ? globe.structures.size : 0 }; },
            /** Flights to draw at their altitudes; with show, the globe opens and flies to them. */
            setFlights: function (list, show) {
                globe.flightList = list || [];
                if (show && !globe.on) {
                    var wait = setInterval(function () {
                        if (globe.on && globe.widget) { clearInterval(wait); drawFlights(); flyToFlights(); }
                    }, 200);
                    setTimeout(function () { clearInterval(wait); }, 30000);
                    setGlobe(true);
                    return;
                }
                drawFlights();
                if (show) { flyToFlights(); }
            }
        };
        $('globeBtn').addEventListener('click', function () { setGlobe(!globe.on); });
        $('globeImagery').addEventListener('change', function () { if (globe.widget) { applyImagery(); } });
        // A computer with little memory or few processors starts with less detail. The choice made in the panel is kept.
        var weak = (navigator.deviceMemory || 8) <= 4 || (navigator.hardwareConcurrency || 8) <= 4;
        $('globeDetail').value = DETAIL[app.storedGet('navnotam.globeDetail')] ? app.storedGet('navnotam.globeDetail') : weak ? 'low' : 'high';
        $('globeDetail').addEventListener('change', function () { if (globe.widget) { applyDetail(globe.widget); } });
        $('globeExaggeration').addEventListener('input', function () { if (globe.widget) { applyExaggeration(); drawFlights(); drawJourney(); drawWarningsSoon(); globe.structureBox = null; loadStructures(); } });
        $('globeVolumes').addEventListener('change', loadWarnings);
        $('globeStructures').addEventListener('change', function () { if (globe.widget) { globe.structureBox = null; loadStructures(); } });
        $('globeLight').addEventListener('change', function () {
            if (!globe.widget) { return; }
            globe.widget.scene.globe.enableLighting = $('globeLight').checked;
            globe.widget.clock.currentTime = window.Cesium.JulianDate.now();
            globe.widget.scene.requestRender();
        });
        $('layerAis').addEventListener('change', loadShips);
        $('globeZoomIn').addEventListener('click', function () { zoomBy(ZOOM_STEP); });
        $('globeZoomOut').addEventListener('click', function () { zoomBy(1 / ZOOM_STEP); });
        // Ctrl + wheel over the globe zooms the globe (see createWidget), not the whole page.
        $('globe').addEventListener('wheel', function (e) { if (e.ctrlKey) { e.preventDefault(); } }, { passive: false });
        app.map.on('moveend', followMap);
        app.onFiltersApplied(loadWarnings);
        document.addEventListener('keydown', function (e) {
            if (/INPUT|TEXTAREA|SELECT/.test(e.target.tagName) || e.ctrlKey || e.metaKey || e.altKey || document.querySelector('dialog[open]')) { return; }
            if (e.key === '3') { setGlobe(!globe.on); }
            else if (globe.on && (e.key === '+' || e.key === '=')) { e.preventDefault(); zoomBy(ZOOM_STEP); }
            else if (globe.on && (e.key === '-' || e.key === '_')) { e.preventDefault(); zoomBy(1 / ZOOM_STEP); }
        });
        if (app.storedGet('navnotam.globe') === 'on') { setGlobe(true); }
    }

    if (window.NavApp) { start(); } else { document.addEventListener('navapp:ready', start, { once: true }); }
}());
