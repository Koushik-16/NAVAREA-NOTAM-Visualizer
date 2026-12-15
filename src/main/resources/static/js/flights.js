/*
 * Flight planning: the Flights page (route, aircraft, level and time to a full operational flight plan with fuel,
 * winds aloft, magnetic headings, NOTAMs at the flight's levels and times, and the ICAO flight plan), saved and
 * flown trips drawn as great-circle curves, the quick "shortest leg" tool on the chart, and flights on the 3D globe.
 * Everything is worked out by the server; this page shows it.
 */
(function () {
    'use strict';

    var API = 'api/';
    var PLANNED_COLOR = '#4fb3ff';
    var FLOWN_COLOR = '#ff9f1c';
    var CURRENT_COLOR = '#7cf29c';
    var LEG_COLOR = '#ffe14d';

    var app = null;
    var $ = function (id) { return document.getElementById(id); };

    var state = { flight: blankFlight(), plan: null, track: null, aircraft: [], trips: [], dirty: false, request: null };
    var layers = { plan: null, planSource: null, trips: null, tripsSource: null, leg: null, legSource: null };
    var leg = { open: false, picking: 'from' };
    var suggestTimer = null;

    function blankFlight() {
        return { id: null, version: null, mine: true, owner: null, kind: 'PLANNED' };
    }

    // ---- Small helpers ----

    function fmt(v, digits) { return v === null || v === undefined || isNaN(v) ? '–' : Number(v).toFixed(digits || 0); }
    function hhmm(minutes) { return minutes === null || minutes === undefined ? '–' : Math.floor(minutes / 60) + ':' + String(Math.round(minutes % 60)).padStart(2, '0'); }
    function three(v) { return v === null || v === undefined ? '–' : String(Math.round(v) % 360).padStart(3, '0'); }
    function numberOrNull(id) { var v = $(id).value.trim(); return v === '' ? null : Number(v); }

    /** Longitudes made continuous along a line, so a flight across the date line is drawn as one curve. */
    function lineCoords(points, lonIndex, latIndex) {
        var out = [];
        var previous = null;
        points.forEach(function (p) {
            var lon = p[lonIndex];
            if (previous !== null) { while (lon - previous > 180) { lon -= 360; } while (lon - previous < -180) { lon += 360; } }
            previous = lon;
            out.push(ol.proj.fromLonLat([lon, p[latIndex]]));
        });
        return out;
    }

    function kvList(rows) {
        var dl = app.el('dl', { 'class': 'kv' });
        rows.forEach(function (r) {
            if (!r) { return; }
            dl.appendChild(app.el('dt', { text: r[0] }));
            dl.appendChild(app.el('dd', { text: r[1] }));
        });
        return dl;
    }

    // ---- The form ----

    function input() {
        var time = $('flTime').value;
        return {
            name: $('flName').value.trim(),
            departure: $('flDep').value.trim(),
            destination: $('flDest').value.trim(),
            alternate: $('flAlt').value.trim() || null,
            route: $('flRoute').value.trim(),
            departureTime: time ? new Date(time + 'Z').toISOString() : null,
            aircraft: $('flAircraft').value,
            cruiseFl: numberOrNull('flLevel'),
            cruiseTasKn: numberOrNull('flTas'),
            flightRules: $('flRules').value,
            flightType: $('flType').value,
            callsign: $('flCallsign').value.trim() || null,
            extraFuel: numberOrNull('flExtra'),
            contingencyPct: numberOrNull('flCont'),
            corridorNm: numberOrNull('flCorridor'),
            persons: numberOrNull('flPob'),
            remarks: $('flRemarks').value.trim() || null,
            shared: $('flShared').checked,
            version: state.flight.version
        };
    }

    function fill(i) {
        $('flName').value = i.name || '';
        $('flDep').value = i.departure || '';
        $('flDest').value = i.destination || '';
        $('flAlt').value = i.alternate || '';
        $('flRoute').value = i.route || '';
        $('flTime').value = i.departureTime ? new Date(i.departureTime).toISOString().slice(0, 16) : '';
        if (i.aircraft) { $('flAircraft').value = i.aircraft; }
        $('flLevel').value = i.cruiseFl || 100;
        $('flTas').value = i.cruiseTasKn || '';
        $('flRules').value = i.flightRules || 'I';
        $('flType').value = i.flightType || 'G';
        $('flCallsign').value = i.callsign && i.callsign !== 'ZZZZZ' ? i.callsign : '';
        $('flExtra').value = i.extraFuel || 0;
        $('flCont').value = i.contingencyPct === undefined || i.contingencyPct === null ? 5 : i.contingencyPct;
        $('flCorridor').value = i.corridorNm || 10;
        $('flPob').value = i.persons === null || i.persons === undefined ? '' : i.persons;
        $('flRemarks').value = i.remarks || '';
        $('flShared').checked = !!i.shared;
    }

    function renderState() {
        var f = state.flight;
        $('flTitle').textContent = f.id ? (f.kind === 'FLOWN' ? 'Flown: ' : '') + ($('flName').value || 'Flight') : 'New flight';
        $('flOwner').textContent = f.id && !f.mine ? 'Shared by ' + f.owner : '';
        $('flSave').hidden = f.kind === 'FLOWN' || (f.id && !f.mine);
        $('flSaveCopy').hidden = !f.id || f.kind === 'FLOWN';
        $('flDelete').hidden = !f.id || !(f.mine || app.isAdmin());
        $('flState').textContent = state.dirty ? 'Not saved' : (f.id ? 'Saved' : '');
        $('flOpen').value = f.id ? String(f.id) : '';
    }

    function changed() {
        state.dirty = true;
        renderState();
    }

    // ---- Planning ----

    function plan() {
        if (state.request) { state.request.abort(); }
        var body = input();
        if (!body.departure || !body.destination) { app.toast('Give a departure and a destination.', 'error'); return Promise.resolve(); }
        state.request = new AbortController();
        $('flPlan').disabled = true;
        $('flSummary').textContent = 'Planning…';
        return app.apiFetch(API + 'flights/plan', { method: 'POST', signal: state.request.signal, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) })
            .then(app.readJson).then(function (result) {
                state.plan = result;
                state.track = null;
                renderPlan();
                drawPlan();
            }).catch(function (error) {
                if (error.name === 'AbortError') { return; }
                $('flSummary').textContent = '';
                $('flSummary').appendChild(app.el('div', { 'class': 'field-error', text: error.message }));
            }).finally(function () { $('flPlan').disabled = false; });
    }

    function renderPlan() {
        var p = state.plan;
        var fuel = p.fuel;
        var summary = $('flSummary');
        summary.textContent = '';
        [['Distance', fmt(p.distanceNm) + ' NM'], ['Flight time', hhmm(p.flightMinutes)], ['Block fuel', fmt(fuel.block) + ' ' + fuel.unit],
            ['Landing', app.formatUtc(p.landing)], ['Wind component', (p.averageWindComponentKn >= 0 ? '+' : '') + p.averageWindComponentKn + ' kn'],
            ['Top of climb', fmt(p.topOfClimbNm) + ' NM'], ['Top of descent', fmt(p.topOfDescentNm) + ' NM'], ['Endurance', hhmm(fuel.enduranceMinutes)]
        ].forEach(function (item) {
            summary.appendChild(app.el('div', {}, [app.el('span', { 'class': 'muted', text: item[0] }), app.el('b', { text: item[1] })]));
        });

        var notes = $('flNotes');
        notes.textContent = '';
        (p.notes || []).forEach(function (n) { notes.appendChild(app.el('p', { 'class': 'notice-inline', text: n })); });

        $('flFuel').textContent = '';
        var u = ' ' + fuel.unit;
        $('flFuel').appendChild(kvList([
            ['Taxi', fmt(fuel.taxi, 1) + u],
            ['Trip', fmt(fuel.trip, 1) + u],
            ['Contingency', fmt(fuel.contingency, 1) + u + ' (' + fuel.contingencyPct + ' % of trip, at least 5 min holding)'],
            ['Alternate', p.alternate ? fmt(fuel.alternate, 1) + u + ' (' + fmt(p.alternateNm) + ' NM to ' + p.alternate.ident + ')' : 'no alternate'],
            ['Final reserve', fmt(fuel.finalReserve, 1) + u + ' (' + fuel.finalReserveMinutes + ' min holding)'],
            ['Minimum required', fmt(fuel.minimumRequired, 1) + u],
            ['Extra', fmt(fuel.extra, 1) + u],
            ['Block fuel', fmt(fuel.block, 1) + u + ' of ' + fmt(fuel.usable) + u + ' usable'],
            ['At landing', fmt(fuel.landing, 1) + u]
        ]));

        renderLog(p);
        renderNotams(p);

        var w = p.weather;
        var wx = $('flWeather');
        wx.textContent = '';
        function surface(label, s, ident) {
            if (!s) { return null; }
            var parts = [];
            if (s.windKn !== null) { parts.push('wind ' + three(s.windFrom) + '°/' + fmt(s.windKn) + ' kn' + (s.gustKn ? ' gusts ' + fmt(s.gustKn) : '')); }
            if (s.temperatureC !== null) { parts.push(fmt(s.temperatureC) + ' °C'); }
            if (s.pressureHpa !== null) { parts.push('MSL ' + fmt(s.pressureHpa) + ' hPa'); }
            return [label + ' ' + ident, parts.length ? parts.join(', ') + ' at ' + app.formatUtc(s.at) : 'no forecast'];
        }
        wx.appendChild(kvList([
            ['Upper winds', w.upperWinds ? 'from the loaded forecast, at each leg\'s level and time' : 'none loaded: headings and times are for still air'],
            surface('Departure', w.departure, p.departure.ident),
            surface('Destination', w.destination, p.destination.ident),
            w.alternate && p.alternate ? surface('Alternate', w.alternate, p.alternate.ident) : null,
            ['Magnetic model', p.magneticModel || 'not installed']
        ]));
        wx.appendChild(app.el('p', { 'class': 'muted', text: 'Forecast GRIB2 files with pressure levels (for example GFS from scripts/get-weather.py) go in the weather folder. There is no METAR/TAF without a network.' }));

        $('flFpl').textContent = p.fpl;
    }

    function renderLog(p) {
        var table = $('flLog');
        table.textContent = '';
        var unit = p.fuel.unit;
        var heads = ['To', 'Via', 'Alt ft', 'TC', 'Var', 'MC', 'Wind', 'OAT', 'TAS', 'WCA', 'TH', 'MH', 'GS', 'Dist', 'Total', 'Min', 'ETA', 'Fuel ' + unit, 'Used'];
        table.appendChild(app.el('thead', {}, [app.el('tr', {}, heads.map(function (h) { return app.el('th', { text: h }); }))]));
        var body = app.el('tbody');
        p.navLog.forEach(function (r) {
            var tr = app.el('tr', {}, [
                app.el('td', { text: r.to, title: (r.toName || '') + ' ' + app.formatPosition(r.lat, r.lon) }),
                app.el('td', { text: r.via }),
                app.el('td', { 'class': 'num', text: String(r.altitudeFt) }),
                app.el('td', { 'class': 'num', text: three(r.trueCourse) }),
                app.el('td', { 'class': 'num', text: r.variation === null ? '–' : (r.variation >= 0 ? r.variation.toFixed(1) + 'E' : (-r.variation).toFixed(1) + 'W') }),
                app.el('td', { 'class': 'num', text: three(r.magneticCourse) }),
                app.el('td', { 'class': 'num', text: three(r.windFrom) + '/' + r.windKn }),
                app.el('td', { 'class': 'num', text: r.temperatureC === null ? '–' : String(r.temperatureC) }),
                app.el('td', { 'class': 'num', text: String(r.tasKn) }),
                app.el('td', { 'class': 'num', text: (r.windCorrection > 0 ? '+' : '') + r.windCorrection }),
                app.el('td', { 'class': 'num', text: three(r.trueHeading) }),
                app.el('td', { 'class': 'num', text: three(r.magneticHeading) }),
                app.el('td', { 'class': 'num', text: String(r.groundSpeedKn) }),
                app.el('td', { 'class': 'num', text: fmt(r.distanceNm, 1) }),
                app.el('td', { 'class': 'num', text: fmt(r.cumulativeNm) }),
                app.el('td', { 'class': 'num', text: fmt(r.legMinutes) }),
                app.el('td', { 'class': 'num', text: app.formatUtc(r.eta).slice(-5) }),
                app.el('td', { 'class': 'num', text: fmt(r.legFuel, 1) }),
                app.el('td', { 'class': 'num', text: fmt(r.fuelUsed) })
            ]);
            tr.addEventListener('click', function () {
                app.map.getView().animate({ center: ol.proj.fromLonLat([r.lon, r.lat]), duration: 250 });
            });
            body.appendChild(tr);
        });
        table.appendChild(body);
    }

    function renderNotams(p) {
        var box = $('flNotams');
        box.textContent = '';
        var only = $('flOnlyAffecting').checked;
        var shown = p.notams.filter(function (n) { return !only || n.affects; });
        var affecting = p.notams.filter(function (n) { return n.affects; }).length;
        $('flNotamCount').textContent = String(affecting);
        if (!shown.length) {
            box.appendChild(app.el('div', { 'class': 'empty', text: p.notams.length ? 'None affect the flight; ' + p.notams.length + ' are near it at other times or levels.' : 'No NOTAMs or warnings near the route.' }));
            return;
        }
        shown.forEach(function (n) {
            var where = n.reason === 'ROUTE' ? fmt(n.alongNm) + ' NM along, at ' + fmt(n.altitudeFt) + ' ft' : n.reason.charAt(0) + n.reason.slice(1).toLowerCase() + ' ' + (n.location || '');
            var limits = n.lowerLimit || n.upperLimit ? (n.lowerLimit || '…') + ' – ' + (n.upperLimit || '…') : 'no limits given';
            var flags = [];
            if (!n.inForceAtPass) { flags.push('not in force when passed'); }
            if (n.atLevel === false) { flags.push('not at the flight\'s level'); }
            var card = app.el('button', { type: 'button', 'class': 'card fl-notam sev-' + n.severity + (n.affects ? '' : ' faded') }, [
                app.el('div', { 'class': 'row spread' }, [app.el('b', { text: n.identifier }), app.el('span', { 'class': 'badge', text: n.severity })]),
                app.el('div', { 'class': 'muted', text: where + ' · passed ' + app.formatUtc(n.eta) + ' · ' + limits + (flags.length ? ' · ' + flags.join(', ') : '') }),
                app.el('div', { 'class': 'snippet', text: (n.snippet || '').replace(/\s+/g, ' ') })
            ]);
            card.addEventListener('click', function () { app.selectWarning(n.id, true); });
            box.appendChild(card);
        });
    }

    // ---- The plan on the chart ----

    function drawPlan() {
        var source = layers.planSource;
        source.clear(true);
        if (state.plan) {
            var p = state.plan;
            var line = new ol.Feature({ geometry: new ol.geom.LineString(lineCoords(p.path, 1, 0)) });
            line.set('kind', 'path');
            source.addFeature(line);
            // Points in the same continuous longitudes as the drawn line.
            var points = [[p.path[0][0], p.path[0][1], p.departure.ident, 'point']].concat(p.navLog.map(function (r) {
                return [r.lat, r.lon, r.to, r.toKind === 'PSEUDO' ? 'pseudo' : 'point'];
            }));
            var coords = lineCoords(points, 1, 0);
            points.forEach(function (q, i) {
                var f = new ol.Feature({ geometry: new ol.geom.Point(coords[i]) });
                f.set('kind', q[3]);
                f.set('label', q[2]);
                source.addFeature(f);
            });
        } else if (state.track) {
            var t = new ol.Feature({ geometry: new ol.geom.LineString(lineCoords(state.track, 1, 0)) });
            t.set('kind', 'track');
            source.addFeature(t);
        }
    }

    function planStyle(feature) {
        var kind = feature.get('kind');
        if (kind === 'path' || kind === 'track') {
            var color = kind === 'track' ? FLOWN_COLOR : CURRENT_COLOR;
            return [new ol.style.Style({ stroke: new ol.style.Stroke({ color: 'rgba(0,0,0,0.6)', width: 5 }) }),
                new ol.style.Style({ stroke: new ol.style.Stroke({ color: color, width: 2.5 }) })];
        }
        var pseudo = kind === 'pseudo';
        return new ol.style.Style({
            image: pseudo ? new ol.style.RegularShape({ points: 4, radius: 5, angle: Math.PI / 4, fill: new ol.style.Fill({ color: '#fff' }), stroke: new ol.style.Stroke({ color: '#000', width: 1 }) })
                : new ol.style.Circle({ radius: 4.5, fill: new ol.style.Fill({ color: CURRENT_COLOR }), stroke: new ol.style.Stroke({ color: '#000', width: 1.5 }) }),
            text: new ol.style.Text({ text: feature.get('label'), offsetY: -13, font: (pseudo ? 'italic ' : '') + '11px sans-serif',
                fill: new ol.style.Fill({ color: '#fff' }), stroke: new ol.style.Stroke({ color: '#000', width: 3 }) })
        });
    }

    function fitPlan() {
        var extent = layers.planSource.getExtent();
        if (extent && isFinite(extent[0])) { app.fitExtent(extent); }
    }

    function showOnGlobe() {
        if (!window.NavGlobe) { return; }
        var list = [];
        if (state.plan) {
            list.push({ name: state.plan.departure.ident + ' – ' + state.plan.destination.ident, color: CURRENT_COLOR, curtain: true,
                points: state.plan.path.map(function (p) { return [p[0], p[1], p[2]]; }) });
        } else if (state.track) {
            list.push({ name: $('flName').value || 'Flown track', color: FLOWN_COLOR, curtain: true,
                points: state.track.map(function (p) { return [p[0], p[1], p[2] || 0]; }) });
        } else {
            app.toast('Plan or open a flight first.', 'error');
            return;
        }
        window.NavGlobe.setFlights(list, true);
    }

    // ---- Saved flights ----

    function loadAircraft() {
        return app.getJson(API + 'aircraft').then(function (list) {
            state.aircraft = list;
            var select = $('flAircraft');
            var current = select.value;
            select.textContent = '';
            var builtIn = app.el('optgroup', { label: 'Generic types' });
            var mine = app.el('optgroup', { label: 'Your aircraft' });
            list.forEach(function (a) {
                (a.builtIn ? builtIn : mine).appendChild(app.el('option', { value: a.id, text: a.name + ' · ' + a.typeDesignator + ' · ' + a.cruiseTasKn + ' kn' }));
            });
            if (mine.children.length) { select.appendChild(mine); }
            select.appendChild(builtIn);
            if (current) { select.value = current; }
            renderProfiles();
        }).catch(app.reportUnlessAborted);
    }

    function renderProfiles() {
        var box = $('acList');
        box.textContent = '';
        state.aircraft.filter(function (a) { return !a.builtIn; }).forEach(function (a) {
            box.appendChild(app.el('div', { 'class': 'row spread ac-row' }, [
                app.el('span', { text: a.name + ' (' + a.typeDesignator + '/' + a.wake + ') · ' + a.cruiseTasKn + ' kn · ' + a.cruiseFuelH + ' ' + a.fuelUnit + '/h · FL' + a.ceilingFl }),
                app.el('button', { type: 'button', 'class': 'link-btn', text: 'Delete', onclick: function () {
                    if (!window.confirm('Delete the aircraft profile "' + a.name + '"?')) { return; }
                    app.apiFetch(API + 'aircraft/' + a.id, { method: 'DELETE' }).then(app.readJson).then(loadAircraft).catch(app.reportUnlessAborted);
                } })
            ]));
        });
    }

    function addProfile(event) {
        event.preventDefault();
        var form = $('acForm');
        var body = {};
        Array.prototype.forEach.call(form.elements, function (el) {
            if (!el.name) { return; }
            body[el.name] = el.type === 'number' ? (el.value === '' ? null : Number(el.value)) : el.value.trim();
        });
        app.postJson(API + 'aircraft', body).then(function (saved) {
            app.toast('Aircraft "' + saved.name + '" added.', 'success');
            form.reset();
            return loadAircraft().then(function () { $('flAircraft').value = saved.id; changed(); });
        }).catch(app.reportUnlessAborted);
    }

    function loadTrips(select) {
        return app.getJson(API + 'flights').then(function (list) {
            state.trips = list;
            var open = $('flOpen');
            open.textContent = '';
            open.appendChild(app.el('option', { value: '', text: 'Open a saved flight…' }));
            list.forEach(function (f) {
                open.appendChild(app.el('option', { value: String(f.id), text: (f.kind === 'FLOWN' ? '✈ ' : '') + f.name + (f.mine ? '' : ' (' + f.owner + ')') }));
            });
            if (select) { open.value = String(select); }
            renderTrips();
            drawTrips();
        }).catch(app.reportUnlessAborted);
    }

    function renderTrips() {
        var box = $('flTrips');
        box.textContent = '';
        var kind = $('flTripKind').value;
        var shown = state.trips.filter(function (t) { return !kind || t.kind === kind; });
        $('flTripCount').textContent = String(shown.length);
        if (!shown.length) {
            box.appendChild(app.el('div', { 'class': 'empty', text: 'No saved flights yet. Plan one and save it, or import a flown track.' }));
            return;
        }
        shown.forEach(function (t) {
            var row = app.el('button', { type: 'button', 'class': 'card fl-trip' }, [
                app.el('div', { 'class': 'row spread' }, [
                    app.el('b', { text: t.name }),
                    app.el('span', { 'class': 'fl-kind ' + t.kind.toLowerCase(), text: t.kind === 'FLOWN' ? 'Flown' : 'Planned' })
                ]),
                app.el('div', { 'class': 'muted', text: (t.origin || '?') + ' → ' + (t.destination || '?') + ' · ' + fmt(t.distanceNm) + ' NM' +
                    (t.durationHours ? ' · ' + hhmm(t.durationHours * 60) : '') + (t.departure ? ' · ' + app.formatUtc(t.departure) : '') + (t.mine ? '' : ' · shared by ' + t.owner) })
            ]);
            row.addEventListener('click', function () { openFlight(t.id); });
            box.appendChild(row);
        });
    }

    function tripCoords(t) {
        if (!t.line) { return null; }
        var g = JSON.parse(t.line);
        return g && g.type === 'LineString' ? lineCoords(g.coordinates, 0, 1) : null;
    }

    function drawTrips() {
        layers.tripsSource.clear(true);
        var on = layers.trips.getVisible();
        tripsToGlobe(on);
        if (!on) { return; }
        state.trips.forEach(function (t) {
            var coords = tripCoords(t);
            if (!coords || coords.length < 2) { return; }
            var f = new ol.Feature({ geometry: new ol.geom.LineString(coords) });
            f.set('trip', t);
            layers.tripsSource.addFeature(f);
        });
    }

    function tripStyle(feature) {
        var t = feature.get('trip');
        var flown = t.kind === 'FLOWN';
        return [new ol.style.Style({ stroke: new ol.style.Stroke({ color: 'rgba(0,0,0,0.5)', width: 4 }) }),
            new ol.style.Style({ stroke: new ol.style.Stroke({ color: flown ? FLOWN_COLOR : PLANNED_COLOR, width: 2, lineDash: flown ? undefined : [8, 6] }),
                text: new ol.style.Text({ text: (t.origin || '') + '–' + (t.destination || ''), placement: 'line', font: '10px sans-serif',
                    fill: new ol.style.Fill({ color: '#fff' }), stroke: new ol.style.Stroke({ color: '#000', width: 3 }) }) })];
    }

    function setTripsOnMap(on) {
        layers.trips.setVisible(on);
        $('layerFlights').checked = on;
        $('flTripsOnMap').checked = on;
        app.storedSet('navnotam.flights', on ? 'on' : 'off');
        if (on && !state.trips.length) { loadTrips(); } else { drawTrips(); }
    }

    /** Saved trips on the 3D globe too (drawn on the ground; a flown track's heights are in the flight itself). */
    function tripsToGlobe(on) {
        if (!window.NavGlobe || (!on && !state.tripsOnGlobe)) { return; }
        state.tripsOnGlobe = on;
        window.NavGlobe.setFlights(on ? state.trips.map(function (t) {
            var g = t.line ? JSON.parse(t.line) : null;
            return g && g.type === 'LineString' ? { name: t.name, color: t.kind === 'FLOWN' ? FLOWN_COLOR : PLANNED_COLOR,
                points: g.coordinates.map(function (c) { return [c[1], c[0], 0]; }) } : null;
        }).filter(Boolean) : [], false);
    }

    function openFlight(id) {
        if (state.dirty && !window.confirm('Discard the changes to this flight?')) { return Promise.resolve(); }
        return app.getJson(API + 'flights/' + id).then(function (f) {
            state.flight = { id: f.id, version: f.version, mine: f.mine, owner: f.owner, kind: f.kind };
            state.dirty = false;
            app.setHashParam('flight', f.id);
            app.showPage('flights');
            if (f.kind === 'PLANNED') {
                fill(f.input);
                renderState();
                return plan().then(fitPlan);
            }
            // A flown track: its figures, and the track on the chart.
            fill({ name: f.name, departure: f.origin, destination: f.destination, departureTime: f.departure });
            state.plan = null;
            state.track = f.track;
            renderFlown(f);
            drawPlan();
            fitPlan();
            renderState();
        }).catch(function (error) {
            app.setHashParam('flight', null);
            app.reportUnlessAborted(error);
        });
    }

    function renderFlown(f) {
        var summary = $('flSummary');
        summary.textContent = '';
        var track = f.track || [];
        var maxAlt = track.reduce(function (m, p) { return p[2] !== null && p[2] > m ? p[2] : m; }, 0);
        [['Distance flown', fmt(f.distanceNm) + ' NM'], ['Time', f.durationHours ? hhmm(f.durationHours * 60) : '–'],
            ['Average ground speed', f.durationHours ? fmt(f.distanceNm / f.durationHours) + ' kn' : '–'], ['Highest', maxAlt ? fmt(maxAlt) + ' ft' : '–'],
            ['From', f.origin || '–'], ['To', f.destination || '–'], ['Departed', f.departure ? app.formatUtc(f.departure) : '–'], ['Positions', String(track.length)]
        ].forEach(function (item) {
            summary.appendChild(app.el('div', {}, [app.el('span', { 'class': 'muted', text: item[0] }), app.el('b', { text: item[1] })]));
        });
        ['flNotes', 'flFuel', 'flLog', 'flNotams', 'flWeather', 'flFpl'].forEach(function (id) { $(id).textContent = ''; });
    }

    function save(asCopy) {
        var body = input();
        if (!body.name) {
            body.name = window.prompt('Name this flight', (body.departure || '') + ' – ' + (body.destination || ''));
            if (!body.name) { return; }
            $('flName').value = body.name;
        }
        var f = state.flight;
        var updating = f.id && f.mine && f.kind === 'PLANNED' && !asCopy;
        if (asCopy && f.id) { body.name = (body.name + ' (copy)').slice(0, 120); }
        if (!updating) { body.version = null; }
        $('flSave').disabled = true;
        app.apiFetch(API + 'flights' + (updating ? '/' + f.id : ''), {
            method: updating ? 'PUT' : 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body)
        }).then(app.readJson).then(function (saved) {
            state.flight = { id: saved.id, version: saved.version, mine: true, owner: saved.owner, kind: 'PLANNED' };
            state.dirty = false;
            app.setHashParam('flight', saved.id);
            app.toast('Flight "' + saved.name + '" saved.', 'success');
            renderState();
            loadTrips(saved.id);
        }).catch(app.reportUnlessAborted).finally(function () { $('flSave').disabled = false; });
    }

    function remove() {
        var f = state.flight;
        if (!f.id || !window.confirm('Delete the flight "' + $('flName').value + '"? This cannot be undone.')) { return; }
        app.apiFetch(API + 'flights/' + f.id, { method: 'DELETE' }).then(app.readJson).then(function () {
            app.toast('Flight deleted.', 'success');
            newFlight(true);
            loadTrips();
        }).catch(app.reportUnlessAborted);
    }

    function newFlight(force) {
        if (!force && state.dirty && !window.confirm('Discard the changes to this flight?')) { return; }
        state.flight = blankFlight();
        state.plan = null;
        state.track = null;
        state.dirty = false;
        fill({});
        ['flSummary', 'flNotes', 'flFuel', 'flLog', 'flNotams', 'flWeather', 'flFpl'].forEach(function (id) { $(id).textContent = ''; });
        layers.planSource.clear(true);
        app.setHashParam('flight', null);
        renderState();
    }

    function importTrack(file) {
        var form = new FormData();
        form.append('file', file);
        form.append('shared', 'false');
        app.apiFetch(API + 'flights/import', { method: 'POST', body: form }).then(app.readJson).then(function (saved) {
            app.toast('Flown track "' + saved.name + '" imported.', 'success');
            state.dirty = false;
            return loadTrips(saved.id).then(function () { return openFlight(saved.id); });
        }).catch(app.reportUnlessAborted);
    }

    function downloadOfp() {
        var body = input();
        $('flOfp').disabled = true;
        app.apiFetch(API + 'flights/ofp', { method: 'POST', headers: { 'Content-Type': 'application/json', Accept: 'application/pdf' }, body: JSON.stringify(body) })
            .then(function (response) {
                if (!response.ok) { return app.readJson(response); }
                return response.blob().then(function (blob) {
                    var a = document.createElement('a');
                    a.href = URL.createObjectURL(blob);
                    a.download = 'ofp-' + (body.departure || '').toUpperCase() + '-' + (body.destination || '').toUpperCase() + '.pdf';
                    document.body.appendChild(a);
                    a.click();
                    setTimeout(function () { URL.revokeObjectURL(a.href); a.remove(); }, 1000);
                });
            }).catch(app.reportUnlessAborted).finally(function () { $('flOfp').disabled = false; });
    }

    // ---- Suggestions for places ----

    function suggestPlaces(field) {
        clearTimeout(suggestTimer);
        var q = field.value.trim();
        if (q.length < 2) { return; }
        suggestTimer = setTimeout(function () {
            app.getJson(API + 'nav/search?q=' + encodeURIComponent(q)).then(function (found) {
                var list = $('flPlaces');
                list.textContent = '';
                found.forEach(function (p) {
                    list.appendChild(app.el('option', { value: p.ident, label: p.ident + ' · ' + (p.name || p.kind.toLowerCase()) + (p.detail ? ' · ' + p.detail : '') }));
                });
            }).catch(function () { /* suggestions are optional */ });
        }, 250);
    }

    // ---- The shortest leg between two places, on the chart ----

    function setLegPanel(open) {
        leg.open = open;
        $('legPanel').hidden = !open;
        $('legBtn').setAttribute('aria-expanded', String(open));
        $('legBtn').classList.toggle('on', open);
        layers.leg.setVisible(open || layers.legSource.getFeatures().length > 0);
        if (open) {
            leg.picking = $('legFrom').value.trim() ? ($('legTo').value.trim() ? 'from' : 'to') : 'from';
            $('legFrom').focus();
        }
    }

    function showLeg() {
        var from = $('legFrom').value.trim();
        var to = $('legTo').value.trim();
        $('legError').hidden = true;
        if (!from || !to) { return; }
        var params = new URLSearchParams({ from: from, to: to });
        var speed = Number($('legSpeed').value);
        if (speed > 0) { params.set('speedKn', String(speed)); }
        app.getJson(API + 'nav/leg?' + params).then(function (r) {
            layers.legSource.clear(true);
            var line = new ol.Feature({ geometry: new ol.geom.LineString(lineCoords(r.path, 1, 0)) });
            line.set('label', fmt(r.distanceNm, 1) + ' NM · ' + three(r.initialTrueCourse) + '°T' + (r.initialMagneticCourse !== null ? ' / ' + three(r.initialMagneticCourse) + '°M' : ''));
            layers.legSource.addFeature(line);
            [[r.from, r.path[0]], [r.to, r.path[r.path.length - 1]]].forEach(function (end) {
                var f = new ol.Feature({ geometry: new ol.geom.Point(ol.proj.fromLonLat([end[1][1], end[1][0]])) });
                f.set('label', end[0].ident);
                layers.legSource.addFeature(f);
            });
            layers.leg.setVisible(true);
            var dl = $('legResult');
            dl.textContent = '';
            [['From', r.from.ident + (r.from.name ? ' · ' + r.from.name : '')],
                ['To', r.to.ident + (r.to.name ? ' · ' + r.to.name : '')],
                ['Great circle', fmt(r.distanceNm, 1) + ' NM (' + fmt(r.distanceKm, 1) + ' km)'],
                ['Initial course', three(r.initialTrueCourse) + '°T' + (r.initialMagneticCourse !== null ? ', ' + three(r.initialMagneticCourse) + '°M (variation ' + fmt(Math.abs(r.variationStart), 1) + (r.variationStart >= 0 ? 'E' : 'W') + ')' : '')],
                ['Final course', three(r.finalTrueCourse) + '°T' + (r.finalMagneticCourse !== null ? ', ' + three(r.finalMagneticCourse) + '°M' : '')],
                ['Rhumb line', fmt(r.rhumbLineNm, 1) + ' NM on ' + three(r.rhumbLineCourse) + '°T'],
                r.minutes !== undefined ? ['Time at ' + r.speedKn + ' kn', hhmm(r.minutes)] : null
            ].forEach(function (row) {
                if (!row) { return; }
                dl.appendChild(app.el('dt', { text: row[0] }));
                dl.appendChild(app.el('dd', { text: row[1] }));
            });
            app.fitExtent(layers.legSource.getExtent());
        }).catch(function (error) {
            $('legError').textContent = error.message;
            $('legError').hidden = false;
        });
    }

    function legStyle(feature) {
        var isLine = feature.getGeometry().getType() === 'LineString';
        if (isLine) {
            return [new ol.style.Style({ stroke: new ol.style.Stroke({ color: 'rgba(0,0,0,0.6)', width: 5 }) }),
                new ol.style.Style({ stroke: new ol.style.Stroke({ color: LEG_COLOR, width: 2.5 }),
                    text: new ol.style.Text({ text: feature.get('label'), placement: 'line', font: 'bold 12px sans-serif', overflow: true,
                        fill: new ol.style.Fill({ color: '#000' }), stroke: new ol.style.Stroke({ color: LEG_COLOR, width: 4 }) }) })];
        }
        return new ol.style.Style({ image: new ol.style.Circle({ radius: 5, fill: new ol.style.Fill({ color: LEG_COLOR }), stroke: new ol.style.Stroke({ color: '#000', width: 1.5 }) }),
            text: new ol.style.Text({ text: feature.get('label'), offsetY: -14, font: '12px sans-serif', fill: new ol.style.Fill({ color: '#fff' }), stroke: new ol.style.Stroke({ color: '#000', width: 3 }) }) });
    }

    function onMapClick(event) {
        if (!leg.open) { return false; }
        var p = ol.proj.toLonLat(event.coordinate);
        var lon = ((p[0] + 540) % 360) - 180;
        var text = p[1].toFixed(5) + ',' + lon.toFixed(5);
        if (leg.picking === 'from') {
            $('legFrom').value = text;
            $('legTo').value = '';
            leg.picking = 'to';
        } else {
            $('legTo').value = text;
            leg.picking = 'from';
            showLeg();
        }
        return true;
    }

    // ---- Start ----

    function wire() {
        $('flNew').addEventListener('click', function () { newFlight(false); });
        $('flOpen').addEventListener('change', function () { if ($('flOpen').value) { openFlight($('flOpen').value); } });
        $('flImport').addEventListener('change', function () {
            if ($('flImport').files.length) { importTrack($('flImport').files[0]); }
            $('flImport').value = '';
        });
        $('flPlan').addEventListener('click', plan);
        $('flSave').addEventListener('click', function () { save(false); });
        $('flSaveCopy').addEventListener('click', function () { save(true); });
        $('flDelete').addEventListener('click', remove);
        $('flOfp').addEventListener('click', downloadOfp);
        $('flFit').addEventListener('click', fitPlan);
        $('flGlobe').addEventListener('click', showOnGlobe);
        $('flCopyFpl').addEventListener('click', function () { if ($('flFpl').textContent) { app.copyText($('flFpl').textContent); } });
        $('flNow').addEventListener('click', function () {
            var t = new Date(Date.now() + 30 * 60000);
            t.setUTCSeconds(0, 0);
            $('flTime').value = t.toISOString().slice(0, 16);
            changed();
        });
        $('flOnlyAffecting').addEventListener('change', function () { if (state.plan) { renderNotams(state.plan); } });
        $('flTripKind').addEventListener('change', renderTrips);
        $('flTripsOnMap').addEventListener('change', function () { setTripsOnMap($('flTripsOnMap').checked); });
        $('layerFlights').addEventListener('change', function () { setTripsOnMap($('layerFlights').checked); });
        $('acForm').addEventListener('submit', addProfile);
        ['flDep', 'flDest', 'flAlt'].forEach(function (id) {
            $(id).addEventListener('input', function () { suggestPlaces($(id)); });
        });
        Array.prototype.forEach.call(document.querySelectorAll('#page-flights .input'), function (el) {
            if (el.closest('#acForm')) { return; }
            el.addEventListener('change', changed);
        });
        $('flRoute').addEventListener('keydown', function (e) { if (e.key === 'Enter' && (e.ctrlKey || e.metaKey)) { e.preventDefault(); plan(); } });

        $('legBtn').addEventListener('click', function () { setLegPanel(!leg.open); });
        $('legPanel').addEventListener('submit', function (e) { e.preventDefault(); showLeg(); });
        $('legClear').addEventListener('click', function () {
            layers.legSource.clear(true);
            $('legFrom').value = '';
            $('legTo').value = '';
            $('legResult').textContent = '';
            leg.picking = 'from';
        });
        document.addEventListener('keydown', function (e) {
            if (document.querySelector('dialog[open]')) { return; }
            if (e.key === 'Escape' && leg.open) { setLegPanel(false); return; }
            if (/INPUT|TEXTAREA|SELECT/.test(e.target.tagName) || e.ctrlKey || e.metaKey || e.altKey) { return; }
            if (e.key === 'l' || e.key === 'L') { setLegPanel(!leg.open); }
        });
        window.addEventListener('beforeunload', function (e) {
            if (state.dirty && state.flight.kind === 'PLANNED' && $('flDep').value) { e.preventDefault(); e.returnValue = ''; }
        });
    }

    function start() {
        app = window.NavApp;
        layers.planSource = new ol.source.Vector();
        layers.plan = new ol.layer.Vector({ source: layers.planSource, style: planStyle, zIndex: 15, visible: false });
        layers.tripsSource = new ol.source.Vector();
        layers.trips = new ol.layer.Vector({ source: layers.tripsSource, style: tripStyle, zIndex: 7, visible: false });
        layers.legSource = new ol.source.Vector();
        layers.leg = new ol.layer.Vector({ source: layers.legSource, style: legStyle, zIndex: 16, visible: false });
        [layers.trips, layers.plan, layers.leg].forEach(function (l) { app.map.addLayer(l); });
        wire();
        app.onMapClick(onMapClick);
        app.onPageShown(function (name) {
            var on = name === 'flights';
            layers.plan.setVisible(on);
            if (on && !start.loaded) {
                start.loaded = true;
                loadAircraft();
                loadTrips();
            }
        });
        if (app.storedGet('navnotam.flights') === 'on') { setTripsOnMap(true); }
        var wanted = /^\d{1,18}$/.test(app.hashParam('flight') || '') ? app.hashParam('flight') : null;
        if (app.currentPage() === 'flights' || wanted) {
            start.loaded = true;
            loadAircraft().then(function () {
                loadTrips();
                if (wanted) { openFlight(wanted); }
            });
            layers.plan.setVisible(app.currentPage() === 'flights');
        }
    }

    if (window.NavApp) { start(); } else { document.addEventListener('navapp:ready', start, { once: true }); }
}());
