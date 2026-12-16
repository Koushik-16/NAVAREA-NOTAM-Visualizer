/*
 * The 3D globe: CesiumJS (vendor/cesium, loaded only when the globe is first opened) with land heights and sea
 * depths from this server (/api/terrain, ETOPO1), the local raster base map draped over it, and the warnings drawn
 * on the ground. NOTAM airspace with heights is a solid between its lower and upper limits.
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
    var MAX_VOLUME_M = 20000;
    var FT = 0.3048;
    var SEVERITY_ORDER = { CRITICAL: 5, HIGH: 4, MEDIUM: 3, LOW: 2, INFO: 1 };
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

    /** Metres above mean sea level from a NOTAM limit such as SFC, FL245, 5000FT AMSL, 1500M or UNL; null if unreadable. */
    function limitMetres(text) {
        if (!text) { return null; }
        var t = String(text).toUpperCase().replace(/\s+/g, ' ').trim();
        if (/^(SFC|GND|SURFACE|MSL|0)\b/.test(t)) { return 0; }
        if (/^(UNL|UNLTD|UNLIMITED)\b/.test(t)) { return MAX_VOLUME_M; }
        var fl = t.match(/^FL ?(\d{1,3})\b/);
        if (fl) { return Number(fl[1]) * 100 * FT; }
        var value = t.match(/^(\d+(?:\.\d+)?) ?(FT|F|M|METRES|METERS|KM)?\b/);
        if (!value) { return null; }
        var n = Number(value[1]);
        var unit = value[2] || 'FT';
        return unit === 'KM' ? n * 1000 : /^M/.test(unit) ? n : n * FT;
    }

    function severityColor(severity, alpha) {
        var hex = (app.severityColors && app.severityColors[severity]) || '#4ea4ff';
        return window.Cesium.Color.fromCssColorString(hex).withAlpha(alpha);
    }

    function ringPositions(ring) {
        var flat = [];
        ring.forEach(function (p) { flat.push(p[0], p[1]); });
        return window.Cesium.Cartesian3.fromDegreesArray(flat);
    }

    function addWarning(collection, feature, volumes) {
        var Cesium = window.Cesium;
        var p = feature.properties || {};
        var g = feature.geometry;
        if (!g) { return; }
        var base = { name: p.identifier, properties: { warningId: p.warningId } };
        var fill = severityColor(p.severity, 0.35);
        var line = severityColor(p.severity, 1);
        var lower = limitMetres(p.lowerLimit);
        var upper = limitMetres(p.upperLimit);
        var solid = volumes && p.type === 'NOTAM' && upper !== null && upper > (lower || 0);
        var polygons = g.type === 'Polygon' ? [g.coordinates] : g.type === 'MultiPolygon' ? g.coordinates : [];
        polygons.forEach(function (rings) {
            var hierarchy = new Cesium.PolygonHierarchy(ringPositions(rings[0]), rings.slice(1).map(function (hole) { return new Cesium.PolygonHierarchy(ringPositions(hole)); }));
            if (solid) {
                collection.add(Object.assign({}, base, { polygon: {
                    hierarchy: hierarchy, height: lower || 0, extrudedHeight: Math.min(upper, MAX_VOLUME_M),
                    material: severityColor(p.severity, 0.28), outline: true, outlineColor: line
                } }));
            } else {
                collection.add(Object.assign({}, base, { polygon: { hierarchy: hierarchy, material: fill, classificationType: Cesium.ClassificationType.BOTH } }));
                collection.add(Object.assign({}, base, { polyline: { positions: ringPositions(rings[0]), width: 2, material: line, clampToGround: true } }));
            }
        });
        var lines = g.type === 'LineString' ? [g.coordinates] : g.type === 'MultiLineString' ? g.coordinates : [];
        lines.forEach(function (coords) {
            collection.add(Object.assign({}, base, { polyline: { positions: ringPositions(coords), width: 3, material: line, clampToGround: true } }));
        });
        var points = g.type === 'Point' ? [g.coordinates] : g.type === 'MultiPoint' ? g.coordinates : [];
        points.forEach(function (c) {
            collection.add(Object.assign({}, base, { position: Cesium.Cartesian3.fromDegrees(c[0], c[1]),
                point: { pixelSize: 9, color: line, outlineColor: Cesium.Color.BLACK, outlineWidth: 1.5, heightReference: Cesium.HeightReference.CLAMP_TO_GROUND,
                    disableDepthTestDistance: Number.POSITIVE_INFINITY } }));
        });
    }

    function loadWarnings() {
        if (!globe.on) { return; }
        if (globe.request) { globe.request.abort(); globe.request = null; }
        var entities = globe.warnings.entities;
        if (!app.warningsShown()) {
            entities.removeAll();
            globe.widget.scene.requestRender();
            return;
        }
        globe.request = new AbortController();
        app.getJson(API + 'warnings/geojson?' + app.filterParams(), globe.request.signal).then(function (collection) {
            globe.request = null;
            var volumes = $('globeVolumes').checked;
            // Lower severities first, so the most serious are drawn last, on top.
            var features = collection.features.slice().sort(function (a, b) {
                return (SEVERITY_ORDER[a.properties.severity] || 0) - (SEVERITY_ORDER[b.properties.severity] || 0);
            });
            entities.suspendEvents();
            entities.removeAll();
            features.forEach(function (f) { addWarning(entities, f, volumes); });
            entities.resumeEvents();
            globe.widget.scene.requestRender();
        }).catch(function (error) {
            globe.request = null;
            app.reportUnlessAborted(error);
        });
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
                entities.add({ name: ship.name || 'MMSI ' + ship.mmsi, position: Cesium.Cartesian3.fromDegrees(ship.lon, ship.lat),
                    point: { pixelSize: 8, color: Cesium.Color.fromCssColorString(danger ? '#ff3b3b' : '#2ee6d6'), outlineColor: Cesium.Color.BLACK,
                        outlineWidth: 1.5, heightReference: Cesium.HeightReference.CLAMP_TO_GROUND, disableDepthTestDistance: Number.POSITIVE_INFINITY },
                    label: ship.name ? { text: ship.name, font: '12px sans-serif', pixelOffset: new Cesium.Cartesian2(0, -16), fillColor: Cesium.Color.WHITE,
                        outlineColor: Cesium.Color.BLACK, outlineWidth: 3, style: Cesium.LabelStyle.FILL_AND_OUTLINE,
                        distanceDisplayCondition: new Cesium.DistanceDisplayCondition(0, 400000), heightReference: Cesium.HeightReference.CLAMP_TO_GROUND,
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
        normal: { device: false, error: 2, cache: 100 },
        high: { device: true, error: 1.5, cache: 300 },
        highest: { device: true, error: 1, cache: 600 }
    };

    function applyDetail(widget) {
        var choice = DETAIL[$('globeDetail').value] || DETAIL.normal;
        app.storedSet('navnotam.globeDetail', $('globeDetail').value);
        widget.useBrowserRecommendedResolution = !choice.device;
        widget.resolutionScale = choice.device ? Math.max(1, Math.min(window.devicePixelRatio || 1, 2)) : 1;
        widget.scene.globe.maximumScreenSpaceError = choice.error;
        widget.scene.globe.tileCacheSize = choice.cache;
        widget.scene.requestRender();
    }

    function createWidget(Cesium, terrainInfo) {
        var widget = new Cesium.CesiumWidget($('globe'), {
            baseLayer: Cesium.ImageryLayer.fromProviderAsync(Cesium.TileMapServiceImageryProvider.fromUrl(Cesium.buildModuleUrl('Assets/Textures/NaturalEarthII'))),
            terrainProvider: terrainProvider(Cesium, terrainInfo),
            requestRenderMode: true,
            maximumRenderTimeChange: Infinity,
            shouldAnimate: false
        });
        widget.scene.globe.depthTestAgainstTerrain = false;
        widget.scene.globe.baseColor = Cesium.Color.fromCssColorString('#0b2236');
        widget.scene.globe.showGroundAtmosphere = true;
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
        });
        globe.warnings = new Cesium.CustomDataSource('warnings');
        globe.ships = new Cesium.CustomDataSource('ships');
        globe.flights = new Cesium.CustomDataSource('flights');
        globe.journeySource = new Cesium.CustomDataSource('journey');
        widget.dataSources.add(globe.warnings);
        widget.dataSources.add(globe.ships);
        widget.dataSources.add(globe.flights);
        widget.dataSources.add(globe.journeySource);

        globe.handler = new Cesium.ScreenSpaceEventHandler(widget.scene.canvas);
        globe.handler.setInputAction(function (click) {
            var picked = widget.scene.pick(click.position);
            var entity = picked && picked.id;
            var id = entity && entity.properties && entity.properties.warningId && entity.properties.warningId.getValue();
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
        if (globe.journey && globe.journey.following && globe.widget) {
            globe.widget.camera.lookAtTransform(window.Cesium.Matrix4.IDENTITY);
            globe.journey.following = false;
        }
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

    var VEHICLE_ICONS = {};

    /** A ship or an aircraft seen from above, pointing up (north), drawn once on a canvas. */
    function vehicleIcon(kind, color) {
        var key = kind + color;
        if (VEHICLE_ICONS[key]) { return VEHICLE_ICONS[key]; }
        var canvas = document.createElement('canvas');
        canvas.width = 48;
        canvas.height = 48;
        var g = canvas.getContext('2d');
        g.fillStyle = color;
        g.strokeStyle = '#000';
        g.lineWidth = 2;
        g.beginPath();
        if (kind === 'aircraft') {
            g.moveTo(24, 3); g.lineTo(28, 18); g.lineTo(45, 27); g.lineTo(45, 31); g.lineTo(28, 27); g.lineTo(27, 38);
            g.lineTo(33, 43); g.lineTo(33, 46); g.lineTo(24, 43); g.lineTo(15, 46); g.lineTo(15, 43); g.lineTo(21, 38);
            g.lineTo(20, 27); g.lineTo(3, 31); g.lineTo(3, 27); g.lineTo(20, 18);
        } else {
            g.moveTo(24, 3); g.quadraticCurveTo(35, 14, 34, 28); g.lineTo(33, 44); g.lineTo(15, 44); g.lineTo(14, 28);
            g.quadraticCurveTo(13, 14, 24, 3);
        }
        g.closePath();
        g.fill();
        g.stroke();
        VEHICLE_ICONS[key] = canvas.toDataURL('image/png');
        return VEHICLE_ICONS[key];
    }

    function journeyHeight(altFt) {
        var exaggeration = Number($('globeExaggeration').value) || 1;
        return Math.max(0, (altFt || 0) * FT * exaggeration) + (globe.journey && globe.journey.kind === 'ship' ? 10 : 0);
    }

    /** The whole path, faint, and what has been travelled, bright; the vehicle where it is now. */
    function drawJourney() {
        if (!globe.widget || !globe.journeySource) { return; }
        var Cesium = window.Cesium;
        var entities = globe.journeySource.entities;
        entities.removeAll();
        var j = globe.journey;
        if (!j || j.points.length < 2) { globe.widget.scene.requestRender(); return; }
        var color = Cesium.Color.fromCssColorString(j.color || '#ffe14d');
        var flat = [];
        j.points.forEach(function (p) { flat.push(p[1], p[0], journeyHeight(p[2])); });
        entities.add({ polyline: { positions: Cesium.Cartesian3.fromDegreesArrayHeights(flat), width: 2, material: color.withAlpha(0.35) } });
        entities.add({ polyline: { width: 4, positions: new Cesium.CallbackProperty(function () { return j.trail || []; }, false),
            material: new Cesium.PolylineOutlineMaterialProperty({ color: color, outlineColor: Cesium.Color.BLACK, outlineWidth: 1 }) } });
        j.vehicle = entities.add({
            position: new Cesium.CallbackProperty(function () { return j.position; }, false),
            billboard: { image: vehicleIcon(j.kind, j.color || '#ffe14d'), width: 30, height: 30, alignedAxis: Cesium.Cartesian3.UNIT_Z,
                rotation: new Cesium.CallbackProperty(function () { return -Cesium.Math.toRadians(j.heading || 0); }, false),
                disableDepthTestDistance: Number.POSITIVE_INFINITY },
            label: { text: new Cesium.CallbackProperty(function () { return j.label || ''; }, false), font: '12px sans-serif',
                fillColor: Cesium.Color.WHITE, outlineColor: Cesium.Color.BLACK, outlineWidth: 3, style: Cesium.LabelStyle.FILL_AND_OUTLINE,
                pixelOffset: new Cesium.Cartesian2(0, -26), disableDepthTestDistance: Number.POSITIVE_INFINITY }
        });
        if (j.at) { moveJourney(j.at); }
        globe.widget.scene.requestRender();
    }

    /** at: { lat, lon, altFt, heading, index (path point before the vehicle), label, follow }. */
    function moveJourney(at) {
        var j = globe.journey;
        if (!j) { return; }
        j.at = at;
        if (!globe.widget || !globe.on) { return; }
        var Cesium = window.Cesium;
        j.position = Cesium.Cartesian3.fromDegrees(at.lon, at.lat, journeyHeight(at.altFt));
        j.heading = at.heading;
        j.label = at.label;
        var flat = [];
        for (var i = 0; i <= Math.min(at.index, j.points.length - 1); i++) {
            flat.push(j.points[i][1], j.points[i][0], journeyHeight(j.points[i][2]));
        }
        flat.push(at.lon, at.lat, journeyHeight(at.altFt));
        j.trail = flat.length >= 6 ? Cesium.Cartesian3.fromDegreesArrayHeights(flat) : [];
        var camera = globe.widget.camera;
        if (at.follow) {
            // Keep looking at the vehicle from where the camera is, at the same distance, as it moves.
            if (!j.following) {
                j.following = true;
                j.range = Math.max(4000, Math.min(4e6, Cesium.Cartesian3.distance(camera.positionWC, j.position)));
                j.headingView = camera.heading;
                j.pitch = Math.min(-0.2, camera.pitch);
            }
            camera.lookAt(j.position, new Cesium.HeadingPitchRange(j.headingView, j.pitch, j.range));
        } else if (j.following) {
            j.following = false;
            camera.lookAtTransform(Cesium.Matrix4.IDENTITY);
        }
        globe.widget.scene.requestRender();
    }

    function clearJourney(owner) {
        if (!globe.journey || (owner && globe.journey.owner !== owner)) { return; }
        if (globe.journey.following && globe.widget) { globe.widget.camera.lookAtTransform(window.Cesium.Matrix4.IDENTITY); }
        globe.journey = null;
        drawJourney();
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
        var layerStyle = layer.getStyleFunction();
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
             * A journey to play on the globe: { owner, kind: 'ship' | 'aircraft', name, color, points: [[lat, lon, altFt], ...] }.
             * The same points (by key) are not drawn again.
             */
            setJourney: function (journey) {
                if (globe.journey && journey && globe.journey.key === journey.key && globe.journey.owner === journey.owner) { return; }
                if (globe.journey && globe.journey.following && globe.widget) { globe.widget.camera.lookAtTransform(window.Cesium.Matrix4.IDENTITY); }
                globe.journey = journey;
                drawJourney();
            },
            moveJourney: moveJourney,
            clearJourney: clearJourney,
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
        if (DETAIL[app.storedGet('navnotam.globeDetail')]) { $('globeDetail').value = app.storedGet('navnotam.globeDetail'); }
        $('globeDetail').addEventListener('change', function () { if (globe.widget) { applyDetail(globe.widget); } });
        $('globeExaggeration').addEventListener('input', function () { if (globe.widget) { applyExaggeration(); drawFlights(); drawJourney(); } });
        $('globeVolumes').addEventListener('change', loadWarnings);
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
