/*
 * Shapes over the base map: the shapefiles and GeoJSON files in the server's maps folder. Each can be switched on
 * and off; several show at once, each in its own colour. Clicking a shape shows its attributes. Attribute text is
 * only ever set as text, never as markup.
 */
(function () {
    'use strict';

    var COLORS = ['#ffb000', '#00d4a0', '#ff5d8f', '#7aa6ff', '#c07bff', '#ff7a3d', '#9be35a', '#3ad7ff'];
    var MAX_ATTRIBUTES = 12;

    var app = null;
    var $ = function (id) { return document.getElementById(id); };
    var state = { overlays: [], layers: {}, shown: {} };

    function colorFor(index) { return COLORS[index % COLORS.length]; }

    function hexToRgba(hex, alpha) {
        var n = parseInt(hex.slice(1), 16);
        return 'rgba(' + ((n >> 16) & 255) + ',' + ((n >> 8) & 255) + ',' + (n & 255) + ',' + alpha + ')';
    }

    function styleFor(color) {
        var stroke = new ol.style.Stroke({ color: color, width: 1.8 });
        var fill = new ol.style.Fill({ color: hexToRgba(color, 0.18) });
        var point = new ol.style.Circle({ radius: 4.5, fill: new ol.style.Fill({ color: color }), stroke: new ol.style.Stroke({ color: '#000', width: 1 }) });
        return new ol.style.Style({ stroke: stroke, fill: fill, image: point });
    }

    function load() {
        return app.getJson('api/overlays').then(function (body) {
            state.overlays = body.overlays;
            // Layers of files that are gone, or have changed (a new id), are taken off the chart.
            Object.keys(state.layers).forEach(function (id) {
                if (!state.overlays.some(function (o) { return o.id === id; })) {
                    app.map.removeLayer(state.layers[id]);
                    delete state.layers[id];
                    delete state.shown[id];
                }
            });
            render();
            // Overlays switched on before stay on, if their file is still there.
            state.overlays.forEach(function (o) { if (state.shown[o.id] || stored().indexOf(o.id) >= 0) { show(o, true, false); } });
        }).catch(function () { /* the list stays empty */ });
    }

    function stored() {
        try { return JSON.parse(app.storedGet('navnotam.overlays') || '[]'); } catch (e) { return []; }
    }

    function remember() {
        app.storedSet('navnotam.overlays', JSON.stringify(Object.keys(state.shown).filter(function (id) { return state.shown[id]; })));
    }

    function render() {
        var box = $('overlayList');
        box.textContent = '';
        $('overlayBox').hidden = !state.overlays.length;
        state.overlays.forEach(function (o, index) {
            var check = app.el('input', { type: 'checkbox', id: 'overlay-' + o.id });
            check.checked = !!state.shown[o.id];
            check.addEventListener('change', function () { show(o, check.checked, true); });
            var swatch = app.el('span', { 'class': 'overlay-swatch' });
            swatch.style.background = colorFor(index);
            box.appendChild(app.el('div', { 'class': 'map-item' + (check.checked ? ' on' : '') }, [check, app.el('div', {}, [
                app.el('label', { 'class': 'map-name', 'for': 'overlay-' + o.id }, [swatch, document.createTextNode(o.name)]),
                app.el('div', { 'class': 'map-facts', text: (o.kind === 'GEOJSON' ? 'GeoJSON' : 'Shapefile') + ', ' + o.features.toLocaleString() + ' ' + o.shapes
                    + (o.fields.length ? ', attributes: ' + o.fields.slice(0, 6).join(', ') + (o.fields.length > 6 ? '…' : '') : '') + (o.note ? '. ' + o.note : '') }),
                check.checked ? app.el('button', { type: 'button', 'class': 'link-btn', text: 'Zoom to these shapes', onclick: function () { zoomTo(o); } }) : null
            ])]));
        });
    }

    function zoomTo(o) {
        var b = o.bounds;
        app.fitExtent(ol.proj.transformExtent([b[0], b[1], b[2], b[3]], 'EPSG:4326', 'EPSG:3857'));
    }

    function show(o, on, zoom) {
        state.shown[o.id] = on;
        remember();
        var layer = state.layers[o.id];
        if (!on) {
            if (layer) { layer.setVisible(false); }
            render();
            return;
        }
        if (!layer) {
            var index = state.overlays.indexOf(o);
            layer = new ol.layer.Vector({
                source: new ol.source.Vector({ url: 'api/overlays/' + encodeURIComponent(o.id), format: new ol.format.GeoJSON() }),
                style: styleFor(colorFor(index)),
                zIndex: 5
            });
            layer.set('overlay', o);
            layer.set('globe', true);
            layer.getSource().on('featuresloaderror', function () { app.toast('The shapes of ' + o.name + ' could not be loaded.', 'error'); });
            state.layers[o.id] = layer;
            app.map.addLayer(layer);
        }
        layer.setVisible(true);
        render();
        if (zoom) { zoomTo(o); }
    }

    function onMapClick(event) {
        var hit = null;
        var owner = null;
        var near = app.map.getView().getResolution() * 6;
        app.map.forEachFeatureAtPixel(event.pixel, function (feature, layer) {
            var geometry = feature.getGeometry();
            var type = geometry.getType();
            // An area answers only near its outline, so warnings inside a large area can still be clicked.
            if (type === 'Polygon' || type === 'MultiPolygon') {
                var closest = geometry.getClosestPoint(event.coordinate);
                var dx = closest[0] - event.coordinate[0];
                var dy = closest[1] - event.coordinate[1];
                if (Math.sqrt(dx * dx + dy * dy) > near) { return false; }
            }
            hit = feature;
            owner = layer.get('overlay');
            return true;
        }, { hitTolerance: 4, layerFilter: function (l) { return !!l.get('overlay') && l.getVisible(); } });
        if (!hit) { return false; }
        var props = hit.getProperties();
        var names = Object.keys(props).filter(function (k) { return k !== 'geometry' && props[k] !== null && props[k] !== ''; });
        var title = owner.name;
        var label = ['name', 'NAME', 'Name', 'label', 'LABEL', 'title', 'id', 'ID'].filter(function (k) { return props[k]; })[0];
        if (label) { title = String(props[label]) + ' · ' + owner.name; }
        var facts = names.slice(0, MAX_ATTRIBUTES).map(function (k) { return k + ': ' + String(props[k]).slice(0, 80); }).join('\n');
        window.NavPick.show(app.map, event.pixel, title, facts || 'No attributes', [
            { label: 'Zoom to this shape', run: function () { app.fitExtent(hit.getGeometry().getExtent()); } }
        ]);
        return true;
    }

    function start() {
        app = window.NavApp;
        app.onMapClick(onMapClick);
        document.addEventListener('navapp:overlay-added', function (e) {
            state.shown[e.detail.id] = true;
            load().then(function () {
                var o = state.overlays.filter(function (x) { return x.id === e.detail.id; })[0];
                if (o) { zoomTo(o); }
            });
        });
        document.addEventListener('navapp:maps-refreshed', load);
        load();
    }

    if (window.NavApp) { start(); } else { document.addEventListener('navapp:ready', start, { once: true }); }
}());
