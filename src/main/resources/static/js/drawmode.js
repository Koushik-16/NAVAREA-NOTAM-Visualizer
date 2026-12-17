/*
 * How routes and flight plans are drawn on the 2D chart:
 *
 *   gpu      on the graphics card (WebGL), labels on top of it;
 *   server   as a picture drawn by GeoServer (POST gis/route), for computers without a usable graphics card; what is
 *            being dragged or has just changed is drawn here until the new picture arrives;
 *   browser  by the browser itself, when there is neither, or when the one in use fails.
 *
 * The vector layers given here keep their features and stay clickable in every mode. Only who paints them changes.
 */
(function () {
    'use strict';

    var SETTLE_MS = 200;        // after the last change, before GeoServer is asked for a new picture
    var MAX_POINTS = 40000;     // the most the server takes in one drawing

    /**
     * group: {
     *   zIndex,
     *   parts: [{
     *     layer:  the vector layer,
     *     style:  its ordinary style function,
     *     flat:   the same for the graphics card (flat style rules), or null to leave it to the browser,
     *     labels: style function for what the graphics card cannot draw (text), or null,
     *     shape:  function (feature) giving { kind, label } for GeoServer, or null to keep drawing it here
     *     over:   function (feature): also drawn here, over GeoServer's picture (the selected waypoint), or null
     *   }]
     * }
     */
    function create(app, group) {
        var map = app.map;
        var self = { mode: 'browser', shown: false, ready: false, failed: false, version: 0, timer: null, picture: null, gpu: [] };

        function usable() {
            var mode = app.drawMode();
            return mode === 'server' && self.failed ? 'browser' : mode;
        }

        group.parts.forEach(function (part) {
            part.layer.set('plainStyle', part.style);
            part.layer.setStyle(function (feature, resolution) {
                if (self.mode === 'gpu' && part.flat) { return part.labels ? part.labels(feature, resolution) : null; }
                if (self.mode === 'server' && self.ready && part.shape && part.shape(feature) && !(part.over && part.over(feature))) { return null; }
                return part.style(feature, resolution);
            });
            part.layer.getSource().on('change', changed);
        });

        function repaint() {
            group.parts.forEach(function (part) { part.layer.changed(); });
        }

        function changed() {
            if (self.mode !== 'server') { return; }
            if (self.ready) { self.ready = false; self.picture.setVisible(false); repaint(); }
            clearTimeout(self.timer);
            if (self.shown) { self.timer = setTimeout(ask, SETTLE_MS); }
        }

        /** Everything shown, as the server takes it: kinds, labels and positions. */
        function shapes() {
            var list = [];
            var points = 0;
            group.parts.forEach(function (part) {
                if (!part.shape || !part.layer.getVisible()) { return; }
                part.layer.getSource().getFeatures().forEach(function (feature) {
                    var shape = part.shape(feature);
                    var geometry = feature.getGeometry();
                    if (!shape || !geometry) { return; }
                    var type = geometry.getType();
                    var lines = type === 'Point' ? [[geometry.getCoordinates()]] : type === 'Polygon' ? [geometry.getCoordinates()[0]]
                        : type === 'MultiLineString' ? geometry.getCoordinates() : [geometry.getCoordinates()];
                    lines.forEach(function (line) {
                        points += line.length;
                        list.push({ kind: shape.kind, label: shape.label || null, points: line.map(function (c) {
                            var p = ol.proj.toLonLat(c);
                            // toLonLat brings a longitude back within 180 degrees; a route across that line runs on.
                            return [Math.round((c[0] / 20037508.342789244 * 180) * 1e6) / 1e6, Math.round(p[1] * 1e6) / 1e6];
                        }) });
                    });
                });
            });
            return points > MAX_POINTS || list.length > 2000 ? null : list;
        }

        function ask() {
            if (self.mode !== 'server' || !self.shown) { return; }
            var list = shapes();
            if (!list || !list.length) { self.ready = false; self.picture.setVisible(false); repaint(); return; }
            self.body = JSON.stringify({ shapes: list });
            self.version++;
            self.wanted = self.version;
            self.picture.setVisible(true);
            self.picture.getSource().updateParams({ DRAWING: self.version });
        }

        function makePicture() {
            var source = new ol.source.ImageWMS({
                url: 'gis/route', params: { DRAWING: 0 }, ratio: 1.3, hidpi: false, serverType: 'geoserver',
                imageLoadFunction: function (image, src) {
                    var version = self.version;
                    var body = self.body;
                    var target = image.getImage();
                    if (!body) { return; }
                    app.apiFetch(src, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: body }).then(function (response) {
                        if (!response.ok) { throw new Error('GeoServer did not draw the route (' + response.status + ').'); }
                        return response.blob();
                    }).then(function (blob) {
                        var url = URL.createObjectURL(blob);
                        target.addEventListener('load', function () {
                            URL.revokeObjectURL(url);
                            if (version === self.version && self.mode === 'server' && !self.ready) { self.ready = true; repaint(); }
                        }, { once: true });
                        target.src = url;
                    }).catch(function (error) { fail(error); });
                }
            });
            self.picture = new ol.layer.Image({ source: source, zIndex: group.zIndex, visible: false });
            map.addLayer(self.picture);
        }

        function fail(error) {
            if (self.failed) { return; }
            self.failed = true;
            console.warn(error);
            app.toast('GeoServer could not draw the route, so the browser draws it.', 'error');
            apply();
        }

        function makeGpu() {
            group.parts.forEach(function (part) {
                if (!part.flat) { return; }
                var layer = new ol.layer.WebGLVector({ source: part.layer.getSource(), style: part.flat, zIndex: part.layer.getZIndex(), visible: false });
                // Beneath the ordinary layer, which holds the labels.
                map.getLayers().insertAt(Math.max(0, map.getLayers().getArray().indexOf(part.layer)), layer);
                self.gpu.push({ layer: layer, part: part });
            });
        }

        /** Sets up whatever the present mode needs, and takes the other away. */
        function apply() {
            var mode = usable();
            if (mode !== self.mode) {
                self.gpu.forEach(function (held) {
                    map.removeLayer(held.layer);
                    try { held.layer.dispose(); } catch (e) { console.warn('Ignored while removing a graphics card layer:', e); }
                });
                self.gpu = [];
                if (self.picture) { map.removeLayer(self.picture); self.picture = null; }
                clearTimeout(self.timer);
                self.ready = false;
                self.mode = mode;
                if (mode === 'gpu') { makeGpu(); }
                if (mode === 'server') { makePicture(); }
            }
            self.gpu.forEach(function (held) { held.layer.setVisible(held.part.layer.getVisible()); });
            if (mode === 'server') {
                if (self.shown) { ask(); } else { self.picture.setVisible(false); self.ready = false; }
            }
            repaint();
        }

        app.onDrawModeChanged(function () { self.failed = false; apply(); });
        apply();
        return {
            /** Called when the layers are shown or hidden. */
            show: function (on) { self.shown = on; apply(); },
            mode: function () { return self.mode; },
            /** For checks: whether the picture on the chart is GeoServer's, up to date. */
            drawnByServer: function () { return self.mode === 'server' && self.ready; }
        };
    }

    window.NavDraw = { create: create };
}());
