/*
 * The features around the warnings: the time slider, alerts from watches, the briefing PDF, AIS ships from a local
 * receiver, and weather from GRIB2 forecast files. Everything here comes from this server; nothing needs the internet.
 */
(function () {
    'use strict';

    var API = 'api/';
    var HOUR_MS = 3600000;
    var ALERT_POLL_MS = 60000;
    var AIS_POLL_MS = 10000;
    var AIS_STALE_MS = 10 * 60000;

    var app = null;
    var map = null;
    var $ = function (id) { return document.getElementById(id); };

    function typing(e) {
        return /INPUT|TEXTAREA|SELECT/.test(e.target.tagName) || e.ctrlKey || e.metaKey || e.altKey || !!document.querySelector('dialog[open]');
    }

    // ---- Time slider: the warnings in force at one moment ----

    var time = { base: 0, playing: false, timer: null, applyTimer: null };

    function hourNow() {
        return Math.floor(Date.now() / HOUR_MS) * HOUR_MS;
    }

    function isoAt(ms) {
        return new Date(ms).toISOString().slice(0, 16) + ':00Z';
    }

    function sliderMs() {
        return time.base + Number($('timeRange').value) * HOUR_MS;
    }

    function renderTimeText() {
        var hours = Number($('timeRange').value);
        var relative = hours === 0 ? 'now' : (hours > 0 ? '+' : '−') + (Math.abs(hours) >= 48 ? (Math.abs(hours) / 24).toFixed(Math.abs(hours) % 24 ? 1 : 0) + ' d' : Math.abs(hours) + ' h');
        $('timeText').textContent = app.formatUtc(new Date(sliderMs()).toISOString()) + ' (' + relative + ')';
    }

    function openTimeBar(atIso) {
        time.base = hourNow();
        var range = $('timeRange');
        var hours = 0;
        if (atIso) {
            hours = Math.round((Date.parse(atIso) - time.base) / HOUR_MS);
            if (hours < Number(range.min)) { range.min = String(hours); }
            if (hours > Number(range.max)) { range.max = String(hours); }
        }
        range.value = String(hours);
        $('timeBar').hidden = false;
        $('timeBtn').setAttribute('aria-pressed', 'true');
        $('timeBtn').classList.add('on');
        renderTimeText();
        if (!atIso) { app.setTimeAt(isoAt(sliderMs())); }
    }

    function closeTimeBar(keepFilter) {
        stopTimePlay();
        $('timeBar').hidden = true;
        $('timeBtn').setAttribute('aria-pressed', 'false');
        $('timeBtn').classList.remove('on');
        if (!keepFilter) { app.setTimeAt(''); }
    }

    function timeChanged(immediately) {
        renderTimeText();
        clearTimeout(time.applyTimer);
        var apply = function () { app.setTimeAt(isoAt(sliderMs())); };
        if (immediately) { apply(); } else { time.applyTimer = setTimeout(apply, 250); }
    }

    function stopTimePlay() {
        time.playing = false;
        clearInterval(time.timer);
        $('timePlay').firstElementChild.firstElementChild.setAttribute('href', '#i-play');
    }

    function toggleTimePlay() {
        if (time.playing) { stopTimePlay(); return; }
        time.playing = true;
        $('timePlay').firstElementChild.firstElementChild.setAttribute('href', '#i-pause');
        time.timer = setInterval(function () {
            var range = $('timeRange');
            var next = Number(range.value) + Number($('timeStep').value);
            if (next > Number(range.max)) { stopTimePlay(); return; }
            range.value = String(next);
            timeChanged(true);
        }, 1500);
    }

    function wireTime() {
        $('timeBtn').addEventListener('click', function () {
            if ($('timeBar').hidden) { openTimeBar(null); } else { closeTimeBar(false); }
        });
        $('timeRange').addEventListener('input', function () { stopTimePlay(); timeChanged(false); });
        $('timeNow').addEventListener('click', function () { stopTimePlay(); $('timeRange').value = '0'; time.base = hourNow(); timeChanged(true); });
        $('timePlay').addEventListener('click', toggleTimePlay);
        $('timeClose').addEventListener('click', function () { closeTimeBar(false); });
        // The time can also be removed as a filter chip: the bar then closes too.
        app.onFiltersApplied(function () {
            if (!app.timeAt() && !$('timeBar').hidden) { closeTimeBar(true); }
        });
        if (app.timeAt()) { openTimeBar(app.timeAt()); }
    }

    // ---- Alerts and watches ----

    var alerts = { unseen: -1, timer: null, items: [] };
    var draw = { interaction: null, layer: null };

    function loadAlerts() {
        return app.getJson(API + 'alerts?limit=50').then(function (result) {
            var before = alerts.unseen;
            alerts.unseen = result.unseen;
            alerts.items = result.items;
            $('alertsCount').textContent = result.unseen > 99 ? '99+' : String(result.unseen);
            $('alertsCount').hidden = !result.unseen;
            if (before >= 0 && result.unseen > before) {
                var fresh = result.unseen - before;
                app.toast(fresh + ' new alert' + (fresh === 1 ? '' : 's') + ' from your watches. See the bell.', 'success');
            }
            if (!$('alertsPanel').hidden) { renderAlerts(); }
        }).catch(function () { /* polled again later */ });
    }

    function renderAlerts() {
        var list = $('alertsList');
        list.textContent = '';
        if (!alerts.items.length) {
            list.appendChild(app.el('div', { 'class': 'empty', text: 'No alerts yet.' }));
            return;
        }
        alerts.items.forEach(function (a) {
            var item = app.el('button', { type: 'button', 'class': 'alert-item' + (a.seen ? '' : ' unseen'), title: 'Open this warning' }, [
                app.el('i', { 'class': 'dot ' + String(a.severity || 'info').toLowerCase() }),
                app.el('span', { 'class': 'alert-main' }, [
                    app.el('b', { text: a.identifier + (a.revision > 1 ? ' (changed)' : '') }),
                    app.el('span', { text: ' ' + (a.place || '') }),
                    app.el('span', { 'class': 'muted alert-sub', text: a.watchName + ' · ' + app.formatUtc(a.createdAt) })
                ])
            ]);
            item.addEventListener('click', function () {
                app.selectWarning(a.warningId);
                if (!a.seen) {
                    app.postJson(API + 'alerts/seen', { ids: [a.id] }).then(loadAlerts).catch(app.reportUnlessAborted);
                }
            });
            list.appendChild(item);
        });
    }

    function loadWatches() {
        return app.getJson(API + 'watches').then(function (watches) {
            var box = $('watchList');
            box.textContent = '';
            if (!watches.length) {
                box.appendChild(app.el('div', { 'class': 'empty', text: 'No watches.' }));
                return;
            }
            watches.forEach(function (w) {
                var toggle = app.el('input', { type: 'checkbox', title: 'On or off', 'aria-label': 'Watch ' + w.name + ' on' });
                toggle.checked = w.enabled;
                toggle.addEventListener('change', function () {
                    app.postJson(API + 'watches/' + w.id + '/enabled', { enabled: toggle.checked }).catch(function (error) {
                        toggle.checked = !toggle.checked;
                        app.reportUnlessAborted(error);
                    });
                });
                var remove = app.el('button', { type: 'button', 'class': 'icon-btn small', title: 'Delete this watch', 'aria-label': 'Delete watch ' + w.name }, [app.icon('close')]);
                remove.addEventListener('click', function () {
                    if (!confirm('Delete the watch "' + w.name + '" and its alerts?')) { return; }
                    app.apiFetch(API + 'watches/' + w.id, { method: 'DELETE' }).then(app.readJson).then(function () {
                        loadWatches();
                        loadAlerts();
                    }).catch(app.reportUnlessAborted);
                });
                var what = (w.kind === 'ROUTE' ? 'Route ' + (w.routeName || '') : 'Area') +
                    (w.bufferNm ? ', within ' + w.bufferNm + ' NM' : '') + ', ' + String(w.minSeverity).toLowerCase() + ' and above';
                box.appendChild(app.el('div', { 'class': 'watch-row' }, [
                    app.el('label', {}, [toggle, app.el('span', { text: ' ' + w.name })]),
                    app.el('span', { 'class': 'muted', text: what }),
                    remove
                ]));
            });
        }).catch(app.reportUnlessAborted);
    }

    function setAlertsOpen(open) {
        $('alertsPanel').hidden = !open;
        $('alertsBtn').setAttribute('aria-expanded', String(open));
        if (open) {
            renderAlerts();
            loadAlerts();
            loadWatches();
        }
    }

    function startDrawing() {
        setAlertsOpen(false);
        stopDrawing();
        var source = new ol.source.Vector();
        draw.layer = new ol.layer.Vector({ source: source, zIndex: 30, style: new ol.style.Style({
            fill: new ol.style.Fill({ color: 'rgba(80,170,255,0.15)' }),
            stroke: new ol.style.Stroke({ color: '#50aaff', width: 2, lineDash: [6, 4] })
        }) });
        map.addLayer(draw.layer);
        draw.interaction = new ol.interaction.Draw({ source: source, type: 'Polygon' });
        draw.interaction.on('drawend', function (event) {
            var geometry = new ol.format.GeoJSON().writeGeometryObject(event.feature.getGeometry(), { featureProjection: 'EPSG:3857', dataProjection: 'EPSG:4326' });
            var name = prompt('A name for this watch', 'Area ' + new Date().toISOString().slice(0, 10));
            if (name === null) { setTimeout(stopDrawing, 0); return; }
            app.postJson(API + 'watches', {
                name: name.trim() || 'Area', kind: 'AREA', geometry: geometry,
                bufferNm: Number($('drawBuffer').value) || 0, minSeverity: $('drawSeverity').value, types: []
            }).then(function (created) {
                app.toast('Watching "' + created.name + '". New or changed warnings there will appear under the bell.', 'success');
                loadWatches();
            }).catch(app.reportUnlessAborted).finally(function () { setTimeout(stopDrawing, 0); });
        });
        map.addInteraction(draw.interaction);
        $('drawBar').hidden = false;
        app.showMapOnPhone();
    }

    function stopDrawing() {
        if (draw.interaction) { map.removeInteraction(draw.interaction); draw.interaction = null; }
        if (draw.layer) { map.removeLayer(draw.layer); draw.layer = null; }
        $('drawBar').hidden = true;
    }

    function wireAlerts() {
        $('alertsBtn').addEventListener('click', function (event) {
            event.stopPropagation();
            setAlertsOpen($('alertsPanel').hidden);
        });
        document.addEventListener('click', function (event) {
            if (!$('alertsPanel').hidden && !$('alertsPanel').contains(event.target) && document.body.contains(event.target)) { setAlertsOpen(false); }
        });
        $('alertsSeen').addEventListener('click', function () {
            app.postJson(API + 'alerts/seen', { ids: [] }).then(loadAlerts).catch(app.reportUnlessAborted);
        });
        $('watchAreaBtn').addEventListener('click', startDrawing);
        $('drawCancel').addEventListener('click', stopDrawing);
        app.onMapClick(function () { return !!draw.interaction; });
        document.addEventListener('navapp:watches-changed', function () { loadWatches(); });
        document.addEventListener('keydown', function (e) {
            if (e.key !== 'Escape') { return; }
            if (draw.interaction) { stopDrawing(); e.stopPropagation(); }
            else if (!$('alertsPanel').hidden) { setAlertsOpen(false); e.stopPropagation(); }
        }, true);
        loadAlerts();
        alerts.timer = setInterval(function () { if (!document.hidden) { loadAlerts(); } }, ALERT_POLL_MS);
        document.addEventListener('visibilitychange', function () { if (!document.hidden) { loadAlerts(); } });
    }

    // ---- Briefing PDF: these warnings, with the chart as it is now ----

    /** The 2D map as one picture: every layer canvas drawn in place, as OpenLayers shows them. */
    function mapPicture() {
        return new Promise(function (resolve) {
            map.once('rendercomplete', function () {
                var size = map.getSize();
                var ratio = window.devicePixelRatio || 1;
                var canvas = document.createElement('canvas');
                canvas.width = Math.round(size[0] * ratio);
                canvas.height = Math.round(size[1] * ratio);
                var context = canvas.getContext('2d');
                context.fillStyle = getComputedStyle($('map')).backgroundColor || '#0b2236';
                context.fillRect(0, 0, canvas.width, canvas.height);
                Array.prototype.forEach.call(map.getViewport().querySelectorAll('.ol-layer canvas, canvas.ol-layer'), function (layerCanvas) {
                    if (!layerCanvas.width) { return; }
                    var opacity = layerCanvas.parentNode.style.opacity || layerCanvas.style.opacity;
                    context.globalAlpha = opacity === '' ? 1 : Number(opacity);
                    // Each canvas carries a CSS transform from its own pixels to the map's CSS pixels.
                    var matrix = (layerCanvas.style.transform.match(/^matrix\(([^(]*)\)$/) || [null, (1 / ratio) + ',0,0,' + (1 / ratio) + ',0,0'])[1].split(',').map(Number);
                    context.setTransform(ratio, 0, 0, ratio, 0, 0);
                    context.transform(matrix[0], matrix[1], matrix[2], matrix[3], matrix[4], matrix[5]);
                    try { context.drawImage(layerCanvas, 0, 0); } catch (ignored) { /* a layer that cannot be read is left out */ }
                });
                context.setTransform(1, 0, 0, 1, 0, 0);
                canvas.toBlob(function (blob) { resolve(blob); }, 'image/png');
            });
            map.renderSync();
        });
    }

    function makeBriefing() {
        var button = $('briefingBtn');
        if (button.disabled) { return; }
        button.disabled = true;
        button.textContent = 'Making the PDF…';
        var picture = window.NavGlobe && window.NavGlobe.isOn() ? window.NavGlobe.capture() : mapPicture();
        picture.then(function (blob) {
            var form = new FormData();
            if (blob) { form.append('chart', blob, 'chart.png'); }
            form.append('title', 'Navigational warnings briefing');
            form.append('filterText', app.filterText() || 'All warnings');
            var query = app.exportParams().toString();
            return app.apiFetch(API + 'briefing' + (query ? '?' + query : ''), { method: 'POST', body: form });
        }).then(function (response) {
            if (!response.ok) { return app.readJson(response); }
            return response.blob().then(function (pdf) {
                var link = document.createElement('a');
                link.href = URL.createObjectURL(pdf);
                link.download = 'briefing-' + new Date().toISOString().slice(0, 16).replace(/[-:]/g, '').replace('T', '-') + 'Z.pdf';
                document.body.appendChild(link);
                link.click();
                setTimeout(function () { URL.revokeObjectURL(link.href); link.remove(); }, 1000);
            });
        }).catch(app.reportUnlessAborted).finally(function () {
            button.disabled = false;
            button.textContent = 'Briefing PDF';
        });
    }

    // ---- AIS ships from a local receiver ----

    var ais = { layer: null, source: null, timer: null, request: null, overlay: null, styles: {} };

    function shipStyle(feature, resolution) {
        var ship = feature.get('ship');
        var kind = ship.inWarnings && ship.inWarnings.length ? 'danger' : (Date.now() - Date.parse(ship.positionAt) > AIS_STALE_MS ? 'stale' : 'ok');
        var direction = ship.heading != null ? ship.heading : ship.cog;
        var moving = direction != null && (ship.sog == null || ship.sog > 0.5);
        var key = kind + (moving ? Math.round(direction / 5) * 5 : 'x');
        if (!ais.styles[key]) {
            var color = kind === 'danger' ? '#ff3b3b' : kind === 'stale' ? '#8a96a3' : '#2ee6d6';
            ais.styles[key] = new ol.style.Style({
                image: moving
                    ? new ol.style.RegularShape({ points: 3, radius: 8, rotation: direction * Math.PI / 180,
                        fill: new ol.style.Fill({ color: color }), stroke: new ol.style.Stroke({ color: '#000', width: 1 }) })
                    : new ol.style.Circle({ radius: 4.5, fill: new ol.style.Fill({ color: color }), stroke: new ol.style.Stroke({ color: '#000', width: 1 }) }),
                zIndex: kind === 'danger' ? 2 : 1
            });
        }
        var styles = [ais.styles[key]];
        if (resolution < 120 && ship.name) {
            styles.push(new ol.style.Style({ text: new ol.style.Text({ text: ship.name, offsetY: 16, font: '11px sans-serif',
                fill: new ol.style.Fill({ color: '#fff' }), stroke: new ol.style.Stroke({ color: '#000', width: 3 }) }) }));
        }
        return styles;
    }

    function trackStyle() {
        return new ol.style.Style({ stroke: new ol.style.Stroke({ color: 'rgba(46,230,214,0.55)', width: 1.5, lineDash: [3, 3] }) });
    }

    function loadShips() {
        if (ais.request) { ais.request.abort(); }
        ais.request = new AbortController();
        app.getJson(API + 'ais', ais.request.signal).then(function (result) {
            ais.request = null;
            var status = result.status || {};
            var listening = (status.udp && status.udp !== 'off') || (status.tcp && status.tcp !== 'off');
            $('aisState').textContent = !listening ? '(no receiver set up)' : '(' + result.ships.length + ' ship' + (result.ships.length === 1 ? '' : 's') + ')';
            var features = [];
            result.ships.forEach(function (ship) {
                var f = new ol.Feature(new ol.geom.Point(ol.proj.fromLonLat([ship.lon, ship.lat])));
                f.set('ship', ship);
                f.setStyle(shipStyle);
                features.push(f);
                if (ship.track && ship.track.length > 1) {
                    var line = new ol.Feature(new ol.geom.LineString(ship.track.map(function (p) { return ol.proj.fromLonLat([p[1], p[0]]); })));
                    line.setStyle(trackStyle);
                    features.push(line);
                }
            });
            ais.source.clear(true);
            ais.source.addFeatures(features);
        }).catch(function (error) {
            ais.request = null;
            if (error.name !== 'AbortError') { $('aisState').textContent = '(not available)'; }
        });
    }

    function setAis(on) {
        $('layerAis').checked = on;
        app.storedSet('navnotam.ais', on ? 'on' : 'off');
        ais.layer.setVisible(on);
        clearInterval(ais.timer);
        if (on) {
            loadShips();
            ais.timer = setInterval(function () { if (!document.hidden) { loadShips(); } }, AIS_POLL_MS);
        } else {
            $('aisState').textContent = '';
            ais.source.clear(true);
            ais.overlay.setPosition(undefined);
        }
    }

    function showShip(ship, coordinate) {
        var box = ais.overlay.getElement();
        box.textContent = '';
        var rows = [
            ['MMSI', ship.mmsi], ['Call sign', ship.callsign], ['Destination', ship.destination],
            ['Position', app.formatPosition(ship.lat, ship.lon)],
            ['Speed', ship.sog != null ? ship.sog.toFixed(1) + ' kn' : null],
            ['Course', ship.cog != null ? app.threeDigits(ship.cog) + '°T' : null],
            ['Heading', ship.heading != null ? app.threeDigits(ship.heading) + '°T' : null],
            ['Heard', app.formatUtc(ship.positionAt)]
        ];
        box.appendChild(app.el('b', { text: ship.name || 'MMSI ' + ship.mmsi }));
        var list = app.el('dl', { 'class': 'kv' });
        rows.forEach(function (row) {
            if (row[1] == null || row[1] === '') { return; }
            list.appendChild(app.el('dt', { text: row[0] }));
            list.appendChild(app.el('dd', { text: String(row[1]) }));
        });
        box.appendChild(list);
        if (ship.inWarnings && ship.inWarnings.length) {
            box.appendChild(app.el('div', { 'class': 'field-error', text: 'Inside ' + ship.inWarnings.length + ' warning area' + (ship.inWarnings.length === 1 ? '' : 's') + ' in force:' }));
            ship.inWarnings.forEach(function (id) {
                box.appendChild(app.el('button', { type: 'button', 'class': 'link-btn', text: 'Open warning ' + id, onclick: function () { app.selectWarning(id); } }));
            });
        }
        box.appendChild(app.el('button', { type: 'button', 'class': 'link-btn', text: 'Close', onclick: function () { ais.overlay.setPosition(undefined); } }));
        ais.overlay.setPosition(coordinate);
    }

    function wireAis() {
        ais.source = new ol.source.Vector();
        ais.layer = new ol.layer.Vector({ source: ais.source, zIndex: 20, visible: false, updateWhileAnimating: true });
        map.addLayer(ais.layer);
        ais.overlay = new ol.Overlay({ element: app.el('div', { 'class': 'popup ship-popup' }), positioning: 'bottom-center', offset: [0, -14], autoPan: { margin: 40 } });
        map.addOverlay(ais.overlay);
        app.onMapClick(function (event) {
            if (!ais.layer.getVisible()) { return false; }
            var hit = null;
            map.forEachFeatureAtPixel(event.pixel, function (feature) { hit = feature.get('ship') ? feature : null; return hit; },
                { layerFilter: function (layer) { return layer === ais.layer; }, hitTolerance: 5 });
            if (!hit) { ais.overlay.setPosition(undefined); return false; }
            showShip(hit.get('ship'), hit.getGeometry().getCoordinates());
            return true;
        });
        $('layerAis').addEventListener('change', function () { setAis($('layerAis').checked); });
        if (app.storedGet('navnotam.ais') === 'on') { setAis(true); }
    }

    // ---- Weather from GRIB2 forecast files ----

    /** Colour ramps: [value, colour] stops in each layer's own unit. */
    var RAMPS = {
        wind10m: [[0, '#3b6fd8'], [10, '#36c3c9'], [20, '#4fd06a'], [30, '#f2d33b'], [40, '#f2793b'], [50, '#d83b8f'], [65, '#8f3bd8']],
        gust: [[0, '#3b6fd8'], [15, '#36c3c9'], [25, '#4fd06a'], [35, '#f2d33b'], [45, '#f2793b'], [60, '#d83b8f'], [80, '#8f3bd8']],
        mslp: [[970, '#8f3bd8'], [990, '#3b6fd8'], [1005, '#36c3c9'], [1013, '#4fd06a'], [1020, '#f2d33b'], [1035, '#f2793b']],
        t2m: [[-20, '#8f3bd8'], [0, '#3b6fd8'], [10, '#36c3c9'], [20, '#4fd06a'], [28, '#f2d33b'], [35, '#f2793b'], [45, '#d83b3b']],
        waves: [[0, '#3b6fd8'], [1, '#36c3c9'], [2, '#4fd06a'], [3.5, '#f2d33b'], [5, '#f2793b'], [8, '#d83b8f'], [12, '#8f3bd8']],
        windwaves: [[0, '#3b6fd8'], [1, '#36c3c9'], [2, '#4fd06a'], [3, '#f2d33b'], [4.5, '#f2793b'], [7, '#d83b8f']],
        period: [[0, '#3b6fd8'], [5, '#36c3c9'], [8, '#4fd06a'], [11, '#f2d33b'], [14, '#f2793b'], [20, '#d83b8f']],
        wavedir: [[0, '#cfe3ff'], [360, '#cfe3ff']]
    };
    var ARROW_LAYERS = { wind10m: true, wavedir: true };
    // Upper levels: winds up to jet-stream speeds, and temperatures well below freezing.
    var UPPER_WIND = [[0, '#3b6fd8'], [20, '#36c3c9'], [40, '#4fd06a'], [60, '#f2d33b'], [90, '#f2793b'], [120, '#d83b8f'], [160, '#8f3bd8']];
    var UPPER_TEMP = [[-70, '#8f3bd8'], [-50, '#3b6fd8'], [-30, '#36c3c9'], [-10, '#4fd06a'], [0, '#f2d33b'], [15, '#f2793b'], [30, '#d83b3b']];

    function rampFor(key) {
        if (RAMPS[key]) { return RAMPS[key]; }
        if (/^wind\d+$/.test(key)) { return UPPER_WIND; }
        if (/^t\d+$/.test(key)) { return UPPER_TEMP; }
        return RAMPS.wind10m;
    }

    function isArrowLayer(key) { return !!ARROW_LAYERS[key] || /^wind\d+$/.test(key); }

    var weather = { catalog: null, layer: null, source: null, request: null, timer: null, icons: {} };

    function hexToRgb(hex) {
        var n = parseInt(hex.slice(1), 16);
        return [(n >> 16) & 255, (n >> 8) & 255, n & 255];
    }

    function rampColor(key, value) {
        var ramp = rampFor(key);
        if (value <= ramp[0][0]) { return hexToRgb(ramp[0][1]); }
        for (var i = 1; i < ramp.length; i++) {
            if (value <= ramp[i][0]) {
                var t = (value - ramp[i - 1][0]) / (ramp[i][0] - ramp[i - 1][0]);
                var a = hexToRgb(ramp[i - 1][1]);
                var b = hexToRgb(ramp[i][1]);
                return [0, 1, 2].map(function (k) { return Math.round(a[k] + (b[k] - a[k]) * t); });
            }
        }
        return hexToRgb(ramp[ramp.length - 1][1]);
    }

    /** An arrow drawn once per colour, pointing up (north); the style turns it. */
    function arrowIcon(rgb, length) {
        var key = rgb.join(',') + '/' + length;
        if (!weather.icons[key]) {
            var canvas = document.createElement('canvas');
            canvas.width = 14;
            canvas.height = length + 4;
            var c = canvas.getContext('2d');
            c.lineWidth = 2;
            c.strokeStyle = 'rgb(' + rgb.join(',') + ')';
            c.fillStyle = c.strokeStyle;
            c.shadowColor = 'rgba(0,0,0,0.9)';
            c.shadowBlur = 2;
            c.beginPath();
            c.moveTo(7, length + 2);
            c.lineTo(7, 7);
            c.stroke();
            c.beginPath();
            c.moveTo(7, 1);
            c.lineTo(12, 9);
            c.lineTo(2, 9);
            c.closePath();
            c.fill();
            weather.icons[key] = canvas;
        }
        return weather.icons[key];
    }

    function viewBbox() {
        var extent = ol.proj.transformExtent(map.getView().calculateExtent(map.getSize()), 'EPSG:3857', 'EPSG:4326');
        var west = extent[0];
        var east = extent[2];
        if (east - west >= 360) { west = -180; east = 180; }
        else {
            west = ((west + 180) % 360 + 360) % 360 - 180;
            east = ((east + 180) % 360 + 360) % 360 - 180;
        }
        return [west, Math.max(extent[1], -90), east, Math.min(extent[3], 90)].map(function (v) { return v.toFixed(3); }).join(',');
    }

    function selectedWeatherLayer() {
        var key = $('weatherLayer').value;
        return weather.catalog && weather.catalog.layers.filter(function (l) { return l.key === key; })[0];
    }

    function nearestTime(times, targetMs) {
        var best = times[0];
        times.forEach(function (t) { if (Math.abs(Date.parse(t) - targetMs) < Math.abs(Date.parse(best) - targetMs)) { best = t; } });
        return best;
    }

    function fillTimes() {
        var layer = selectedWeatherLayer();
        var select = $('weatherTime');
        select.textContent = '';
        $('weatherTimeRow').hidden = !layer;
        if (!layer) { return; }
        layer.times.forEach(function (t) { select.appendChild(app.el('option', { value: t, text: app.formatUtc(t) })); });
        select.value = nearestTime(layer.times, app.timeAt() ? Date.parse(app.timeAt()) : Date.now());
    }

    function renderLegend(layer) {
        var box = $('weatherLegend');
        box.textContent = '';
        box.hidden = !layer || layer.key === 'wavedir';
        if (box.hidden) { return; }
        var ramp = rampFor(layer.key);
        ramp.forEach(function (stop) {
            box.appendChild(app.el('span', {}, [app.el('i', { 'class': 'swatch', 'data-color': stop[1] }), app.el('span', { text: String(stop[0]) })]));
        });
        box.appendChild(app.el('span', { 'class': 'muted', text: layer.unit }));
        // Colours are set through the CSS object model, which the page's style rules allow.
        Array.prototype.forEach.call(box.querySelectorAll('.swatch'), function (swatch) { swatch.style.background = swatch.getAttribute('data-color'); });
    }

    function loadWeatherGrid() {
        var layer = selectedWeatherLayer();
        if (weather.request) { weather.request.abort(); weather.request = null; }
        if (!layer) { weather.source.clear(true); renderLegend(null); return; }
        renderLegend(layer);
        var arrows = isArrowLayer(layer.key);
        var params = new URLSearchParams({ layer: layer.key, time: $('weatherTime').value, bbox: viewBbox(), max: arrows ? 32 : 70 });
        weather.request = new AbortController();
        app.getJson(API + 'weather/grid?' + params, weather.request.signal).then(function (grid) {
            weather.request = null;
            drawWeather(layer, grid);
            $('weatherHint').textContent = layer.name + ', ' + app.formatUtc(grid.time) + ' (forecast from ' + app.formatUtc(grid.reference) + ')';
        }).catch(function (error) {
            weather.request = null;
            if (error.name !== 'AbortError') { $('weatherHint').textContent = error.message; weather.source.clear(true); }
        });
    }

    function drawWeather(layer, grid) {
        var features = [];
        var half = grid.stepDegrees / 2;
        var arrows = isArrowLayer(layer.key);
        grid.lats.forEach(function (lat, r) {
            grid.lons.forEach(function (lon, c) {
                if (arrows) {
                    var speed;
                    var toward;
                    if (layer.key === 'wavedir') {
                        var from = grid.values[r][c];
                        if (from == null) { return; }
                        speed = 20;
                        toward = (from + 180) % 360;
                    } else {
                        var u = grid.u[r][c];
                        var v = grid.v[r][c];
                        if (u == null || v == null) { return; }
                        speed = Math.sqrt(u * u + v * v);
                        toward = (Math.atan2(u, v) * 180 / Math.PI + 360) % 360;
                    }
                    var rgb = layer.key === 'wavedir' ? hexToRgb('#cfe3ff') : rampColor(layer.key, speed);
                    var length = layer.key === 'wavedir' ? 18 : Math.round(Math.min(30, 10 + speed * 0.5));
                    var f = new ol.Feature(new ol.geom.Point(ol.proj.fromLonLat([lon, lat])));
                    f.setStyle(new ol.style.Style({ image: new ol.style.Icon({ img: arrowIcon(rgb, length), size: [14, length + 4], rotation: toward * Math.PI / 180, rotateWithView: true }) }));
                    features.push(f);
                } else {
                    var value = grid.values[r][c];
                    if (value == null) { return; }
                    var color = rampColor(layer.key, value);
                    var cell = ol.geom.Polygon.fromExtent([lon - half, Math.max(lat - half, -85), lon + half, Math.min(lat + half, 85)]);
                    cell.transform('EPSG:4326', 'EPSG:3857');
                    var g = new ol.Feature(cell);
                    g.set('value', value);
                    g.setStyle(new ol.style.Style({ fill: new ol.style.Fill({ color: 'rgba(' + color.join(',') + ',0.45)' }) }));
                    features.push(g);
                }
            });
        });
        weather.source.clear(true);
        weather.source.addFeatures(features);
    }

    function loadWeatherCatalog() {
        return app.getJson(API + 'weather').then(function (catalog) {
            weather.catalog = catalog;
            var select = $('weatherLayer');
            var current = select.value || app.storedGet('navnotam.weather') || '';
            select.textContent = '';
            select.appendChild(app.el('option', { value: '', text: 'Off' }));
            var usable = catalog.layers.filter(function (l) { return l.times.length; });
            usable.forEach(function (l) { select.appendChild(app.el('option', { value: l.key, text: l.name + ' (' + l.unit + ')' })); });
            select.value = usable.some(function (l) { return l.key === current; }) ? current : '';
            select.disabled = !usable.length;
            $('weatherHint').textContent = usable.length ? '' : 'No forecast files yet. GRIB2 files (GFS, ECMWF open data, WAVEWATCH III) copied into the server\'s weather folder appear here.';
            fillTimes();
            loadWeatherGrid();
        }).catch(function () { $('weatherHint').textContent = 'Weather is not available.'; });
    }

    function wireWeather() {
        weather.source = new ol.source.Vector();
        weather.layer = new ol.layer.Vector({ source: weather.source, zIndex: 2, opacity: 0.95 });
        map.addLayer(weather.layer);
        $('weatherLayer').addEventListener('change', function () {
            app.storedSet('navnotam.weather', $('weatherLayer').value);
            fillTimes();
            loadWeatherGrid();
        });
        $('weatherTime').addEventListener('change', loadWeatherGrid);
        map.on('moveend', function () {
            if (!selectedWeatherLayer()) { return; }
            clearTimeout(weather.timer);
            weather.timer = setTimeout(loadWeatherGrid, 300);
        });
        // The time slider also moves the forecast to the nearest time there is.
        app.onFiltersApplied(function () {
            var layer = selectedWeatherLayer();
            if (!layer || !app.timeAt()) { return; }
            var wanted = nearestTime(layer.times, Date.parse(app.timeAt()));
            if (wanted !== $('weatherTime').value) { $('weatherTime').value = wanted; loadWeatherGrid(); }
        });
        $('layersBtn').addEventListener('click', function () { if (!$('layersPanel').hidden) { loadWeatherCatalog(); } });
        loadWeatherCatalog();
    }

    // ---- Start ----

    function start() {
        app = window.NavApp;
        map = app.map;
        wireTime();
        wireAlerts();
        wireAis();
        wireWeather();
        $('briefingBtn').addEventListener('click', makeBriefing);
        document.addEventListener('keydown', function (e) {
            if (typing(e)) { return; }
            if (e.key === 't' || e.key === 'T') { $('timeBtn').click(); }
        });
    }

    if (window.NavApp) { start(); } else { document.addEventListener('navapp:ready', start, { once: true }); }
}());
