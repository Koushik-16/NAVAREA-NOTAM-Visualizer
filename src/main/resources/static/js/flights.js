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
    var drawing = null;     // who paints the plan: the graphics card, GeoServer or the browser (js/drawmode.js)
    var layers = { plan: null, planSource: null, fly: null, flySource: null, trips: null, tripsSource: null, leg: null, legSource: null };
    var leg = { open: false, picking: 'from' };
    var places = { aerodromes: null, aerodromeSource: null, airways: null, airwaySource: null, request: null, airwayRequest: null };
    var MAX_STOPS = 8;
    var AERODROMES_MIN_ZOOM = 4;
    var AIRWAYS_MIN_ZOOM = 5;
    var suggestTimer = null;

    function blankFlight() {
        return { id: null, version: null, mine: true, owner: null, kind: 'PLANNED' };
    }

    // ---- Small helpers ----

    /** "20 Dec 0300Z": the date and time without the year, for tables. */
    function shortTime(iso) { return app.formatUtc(iso).replace(/ \d{4} /, ' '); }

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
            version: state.flight.version,
            stops: stops(),
            holds: $('flHolds').value.trim() || null
        };
    }

    // ---- Stops on the way: an aerodrome, the route to it, and the minutes on the ground there ----

    function addStop(stop) {
        var box = $('flStops');
        if (box.children.length >= MAX_STOPS) { app.toast('At most ' + MAX_STOPS + ' stops.', 'error'); return null; }
        stop = stop || {};
        var placeInput = app.el('input', { 'class': 'input', type: 'text', list: 'flPlaces', maxlength: '40', autocomplete: 'off', placeholder: 'VAAH',
            'aria-label': 'Stop ' + (box.children.length + 1), value: stop.place || '' });
        var route = app.el('input', { 'class': 'input mono', type: 'text', maxlength: '2000', autocomplete: 'off', placeholder: 'Route to it (DCT)',
            'aria-label': 'Route to the stop', value: stop.route || '' });
        var ground = app.el('input', { 'class': 'input num', type: 'number', min: '0', max: '1440', step: '5', value: stop.groundMinutes === undefined || stop.groundMinutes === null ? 45 : stop.groundMinutes,
            'aria-label': 'Minutes on the ground', title: 'Minutes on the ground, from landing to the next off-block time' });
        var row = app.el('div', { 'class': 'fl-stop' }, [placeInput, route, ground, app.el('span', { 'class': 'muted', text: 'min' }),
            app.el('button', { type: 'button', 'class': 'icon-btn small', 'aria-label': 'Remove this stop', title: 'Remove', onclick: function () { row.remove(); stopsChanged(); } }, [app.icon('close')])]);
        placeInput.addEventListener('input', function () { suggestPlaces(placeInput); });
        [placeInput, route, ground].forEach(function (el) { el.addEventListener('change', stopsChanged); });
        box.appendChild(row);
        stopsChanged();
        return placeInput;
    }

    function stops() {
        return Array.prototype.map.call($('flStops').children, function (row) {
            var inputs = row.querySelectorAll('input');
            var minutes = Number(inputs[2].value);
            return { place: inputs[0].value.trim(), route: inputs[1].value.trim(), groundMinutes: minutes >= 0 && minutes <= 1440 ? Math.round(minutes) : 45 };
        }).filter(function (s) { return s.place; });
    }

    function stopsChanged() {
        $('flRouteLabel').textContent = $('flStops').children.length ? 'Route of the last sector, from the last stop' : 'Route';
        changed();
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
        $('flHolds').value = i.holds || '';
        $('flStops').textContent = '';
        (i.stops || []).forEach(function (s) { addStop(s); });
        $('flRouteLabel').textContent = (i.stops || []).length ? 'Route of the last sector, from the last stop' : 'Route';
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
        var items = p.sectors ? [['Distance', fmt(p.distanceNm) + ' NM'], ['Flying', hhmm(p.flightMinutes)], ['Off block to landing', hhmm(p.journeyMinutes)],
            ['Stops', String(p.sectors.length - 1)], ['Landing', app.formatUtc(p.landing)], ['Fuel burnt', fmt(fuel.journeyBurn) + ' ' + fuel.unit],
            ['First block fuel', fmt(fuel.block) + ' ' + fuel.unit], ['Wind component', (p.averageWindComponentKn >= 0 ? '+' : '') + p.averageWindComponentKn + ' kn']]
            : [['Distance', fmt(p.distanceNm) + ' NM'], ['Flight time', hhmm(p.flightMinutes)], ['Block fuel', fmt(fuel.block) + ' ' + fuel.unit],
                ['Landing', app.formatUtc(p.landing)], ['Wind component', (p.averageWindComponentKn >= 0 ? '+' : '') + p.averageWindComponentKn + ' kn'],
                ['Top of climb', fmt(p.topOfClimbNm) + ' NM'], ['Top of descent', fmt(p.topOfDescentNm) + ' NM'], ['Endurance', hhmm(fuel.enduranceMinutes)]];
        items.forEach(function (item) {
            summary.appendChild(app.el('div', {}, [app.el('span', { 'class': 'muted', text: item[0] }), app.el('b', { text: item[1] })]));
        });

        var notes = $('flNotes');
        notes.textContent = '';
        (p.notes || []).forEach(function (n) { notes.appendChild(app.el('p', { 'class': 'notice-inline', text: n })); });

        $('flFuel').textContent = '';
        if (p.sectors) {
            renderSectors(p);
        } else {
            $('flFuel').appendChild(fuelList(p, fuel));
        }

        renderLog(p);
        renderNotams(p);
        renderWeather(p);
        $('flFpl').textContent = p.fpl;
    }

    /** Each sector of a flight with stops: times, distance, fuel and the time on the ground after it. */
    function renderSectors(p) {
        var box = $('flFuel');
        var table = app.el('table', { 'class': 'rt-table fl-sectors' });
        table.appendChild(app.el('thead', {}, [app.el('tr', {}, ['#', 'From – to', 'Off block', 'Landing', 'NM', 'Time', 'Trip', 'Block', 'Ground'].map(function (h) {
            return app.el('th', { text: h });
        }))]));
        var body = app.el('tbody');
        p.sectors.forEach(function (s) {
            body.appendChild(app.el('tr', {}, [
                app.el('td', { text: String(s.sector) }),
                app.el('td', { text: s.departure.ident + ' – ' + s.destination.ident }),
                app.el('td', { 'class': 'num', text: shortTime(s.offBlock) }),
                app.el('td', { 'class': 'num', text: shortTime(s.landing) }),
                app.el('td', { 'class': 'num', text: fmt(s.distanceNm) }),
                app.el('td', { 'class': 'num', text: hhmm(s.flightMinutes) }),
                app.el('td', { 'class': 'num', text: fmt(s.fuel.trip, 1) }),
                app.el('td', { 'class': 'num', text: fmt(s.fuel.block, 1) }),
                app.el('td', { 'class': 'num', text: s.groundMinutesAfter === undefined ? '' : hhmm(s.groundMinutesAfter) })
            ]));
        });
        table.appendChild(body);
        box.appendChild(app.el('div', { 'class': 'rt-table-wrap' }, [table]));
        box.appendChild(app.el('p', { 'class': 'muted', text: 'Fuel in ' + p.fuel.unit + '. Each sector carries its own reserves; the alternate is for the last sector. Open a sector below for its full fuel.' }));
        p.sectors.forEach(function (s) {
            var fold = app.el('details', { 'class': 'fold' }, [app.el('summary', {}, [app.el('h3', { text: 'Sector ' + s.sector + ': ' + s.departure.ident + ' – ' + s.destination.ident })])]);
            fold.appendChild(fuelList(s, s.fuel));
            box.appendChild(fold);
        });
    }

    function fuelList(p, fuel) {
        var u = ' ' + fuel.unit;
        return kvList([
            ['Taxi', fmt(fuel.taxi, 1) + u],
            ['Trip', fmt(fuel.trip, 1) + u],
            ['Contingency', fmt(fuel.contingency, 1) + u + ' (' + fuel.contingencyPct + ' % of trip, at least 5 min holding)'],
            ['Alternate', p.alternate ? fmt(fuel.alternate, 1) + u + ' (' + fmt(p.alternateNm) + ' NM to ' + p.alternate.ident + ')' : 'no alternate'],
            ['Final reserve', fmt(fuel.finalReserve, 1) + u + ' (' + fuel.finalReserveMinutes + ' min holding)'],
            ['Minimum required', fmt(fuel.minimumRequired, 1) + u],
            ['Extra', fmt(fuel.extra, 1) + u],
            ['Block fuel', fmt(fuel.block, 1) + u + ' of ' + fmt(fuel.usable) + u + ' usable'],
            ['At landing', fmt(fuel.landing, 1) + u]
        ]);
    }

    function renderWeather(p) {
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
    }

    function renderLog(p) {
        var table = $('flLog');
        table.textContent = '';
        var unit = p.fuel.unit;
        var heads = ['To', 'Via', 'Alt ft', 'TC', 'Var', 'MC', 'Wind', 'OAT', 'TAS', 'WCA', 'TH', 'MH', 'GS', 'Dist', 'Total', 'Min', 'ETA', 'Fuel ' + unit, 'Used'];
        table.appendChild(app.el('thead', {}, [app.el('tr', {}, heads.map(function (h) { return app.el('th', { text: h }); }))]));
        var body = app.el('tbody');
        var sector = null;
        p.navLog.forEach(function (r) {
            if (p.sectors && r.sector !== sector) {
                sector = r.sector;
                var s = p.sectors[sector - 1];
                body.appendChild(app.el('tr', { 'class': 'fl-sector-row' }, [app.el('td', { colspan: String(heads.length),
                    text: 'Sector ' + sector + ': ' + s.departure.ident + ' – ' + s.destination.ident + ', off block ' + app.formatUtc(s.offBlock) }) ]));
            }
            if (r.phase === 'HOLD' || r.phase === 'GROUND') {
                var what = r.phase === 'HOLD' ? 'Holding at ' + r.to + ', ' + fmt(r.altitudeFt) + ' ft' : 'On the ground at ' + r.to;
                var special = app.el('tr', { 'class': 'fl-special-row' }, [
                    app.el('td', { text: r.to }),
                    app.el('td', { text: r.via }),
                    app.el('td', { colspan: '13', text: what }),
                    app.el('td', { 'class': 'num', text: fmt(r.legMinutes) }),
                    app.el('td', { 'class': 'num', text: app.formatUtc(r.eta).slice(-5) }),
                    app.el('td', { 'class': 'num', text: fmt(r.legFuel, 1) }),
                    app.el('td', { 'class': 'num', text: fmt(r.fuelUsed) })
                ]);
                body.appendChild(special);
                return;
            }
            var tr = app.el('tr', {}, [
                app.el('td', { text: r.to, title: (r.toName || '') + ' ' + app.formatPosition(r.lat, r.lon) }),
                app.el('td', { text: r.via }),
                app.el('td', { 'class': 'num', text: String(r.altitudeFt) }),
                app.el('td', { 'class': 'num', text: three(r.trueCourse) }),
                app.el('td', { 'class': 'num', text: r.variation == null ? '–' : (r.variation >= 0 ? r.variation.toFixed(1) + 'E' : (-r.variation).toFixed(1) + 'W') }),
                app.el('td', { 'class': 'num', text: three(r.magneticCourse) }),
                app.el('td', { 'class': 'num', text: three(r.windFrom) + '/' + r.windKn }),
                app.el('td', { 'class': 'num', text: r.temperatureC == null ? '–' : String(r.temperatureC) }),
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

    /** NOTAMs not in force when the flight passes, but starting within the chosen hours after it has gone by. */
    function renderSoon(p) {
        var box = $('flSoon');
        var hours = Number($('flSoonHours').value) || 3;
        var soon = p.notams.filter(function (n) { return n.startsInHours !== undefined && n.startsInHours <= hours; })
            .sort(function (a, b) { return a.startsInHours - b.startsInHours; });
        box.textContent = '';
        $('flSoonCount').textContent = soon.length ? String(soon.length) : '';
        if (!soon.length) {
            box.appendChild(app.el('div', { 'class': 'empty', text: 'No NOTAM or warning near the route starts within ' + hours + ' h after the flight passes.' }));
            return;
        }
        soon.forEach(function (n) {
            var where = n.reason === 'ROUTE' ? fmt(n.alongNm) + ' NM along, at ' + fmt(n.altitudeFt) + ' ft' : n.reason.charAt(0) + n.reason.slice(1).toLowerCase() + ' ' + (n.location || '');
            var minutes = Math.round(n.startsInHours * 60);
            var card = app.el('button', { type: 'button', 'class': 'card fl-notam sev-' + n.severity }, [
                app.el('div', { 'class': 'row spread' }, [app.el('b', { text: n.identifier }),
                    app.el('span', { 'class': 'badge UPCOMING', text: 'starts ' + (minutes < 60 ? minutes + ' min' : Math.floor(minutes / 60) + ' h ' + String(minutes % 60).padStart(2, '0') + ' min') + ' after' })]),
                app.el('div', { 'class': 'muted', text: where + (n.sector ? ' · sector ' + n.sector : '') + ' · passed ' + app.formatUtc(n.eta) + ' · in force from ' + app.formatUtc(n.validFrom) }),
                app.el('div', { 'class': 'snippet', text: (n.snippet || '').replace(/\s+/g, ' ') })
            ]);
            card.addEventListener('click', function () { app.selectWarning(n.id, true); });
            box.appendChild(card);
        });
    }

    function renderNotams(p) {
        renderSoon(p);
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
            if (n.startsInHours !== undefined) { flags.push('starts ' + n.startsInHours.toFixed(1) + ' h after'); } else if (!n.inForceAtPass) { flags.push('not in force when passed'); }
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
            var points = [[p.path[0][0], p.path[0][1], p.departure.ident, 'point']].concat(p.navLog.filter(function (r) {
                return r.phase !== 'HOLD' && r.phase !== 'GROUND';
            }).map(function (r) {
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
        prepareFly();
    }

    // ---- Flying it: the aircraft moving along the plan (or a flown track with times), on the chart and the globe ----

    var fly = { hours: 0, playing: false, last: null, points: null, start: 0, duration: 0, key: 0, feature: null, heading: 0 };

    /** [lat, lon (continuous), altitude ft, hours from take-off, distance flown or null] for the plan or the track. */
    function prepareFly() {
        stopFly();
        fly.points = null;
        fly.hours = 0;
        fly.key++;
        if (state.plan) {
            fly.points = state.plan.path.map(function (q) { return [q[0], q[1], q[2], q[4], q[3]]; });
            fly.start = Date.parse(state.plan.takeOff);
            fly.kind = 'plan';
        } else if (state.track && state.track.length > 1 && state.track[0][3] !== null && state.track[state.track.length - 1][3] !== null) {
            var t0 = state.track[0][3];
            fly.points = state.track.filter(function (q) { return q[3] !== null; }).map(function (q) { return [q[0], q[1], q[2] || 0, (q[3] - t0) / 3600, null]; });
            fly.start = t0 * 1000;
            fly.kind = 'track';
        }
        if (fly.points) {
            var previous = null;
            fly.points.forEach(function (q) {
                if (previous !== null) { while (q[1] - previous > 180) { q[1] -= 360; } while (q[1] - previous < -180) { q[1] += 360; } }
                previous = q[1];
            });
            fly.duration = fly.points[fly.points.length - 1][3];
        }
        var ready = !!fly.points && fly.duration > 0;
        $('flPlay').disabled = !ready;
        $('flTimeSlider').disabled = !ready;
        $('flTimeSlider').value = 0;
        fly.feature = new ol.Feature({ geometry: new ol.geom.Point([0, 0]) });
        fly.feature.set('kind', 'aircraft');
        if (ready) {
            layers.flySource.clear(true);
            layers.flySource.addFeature(fly.feature);
            showFly();
        } else {
            layers.flySource.clear(true);
            $('flAircraftAt').textContent = '';
            if (window.NavGlobe) { window.NavGlobe.clearJourney('flights'); }
        }
    }

    function flyAt(hours) {
        var pts = fly.points;
        var lo = 0, hi = pts.length - 1;
        if (hours <= pts[0][3]) { hi = 1; } else if (hours >= pts[hi][3]) { lo = hi - 1; } else {
            while (hi - lo > 1) {
                var mid = (lo + hi) >> 1;
                if (pts[mid][3] <= hours) { lo = mid; } else { hi = mid; }
            }
        }
        var a = pts[lo], b = pts[hi];
        var span = b[3] - a[3];
        var f = span > 0 ? Math.max(0, Math.min(1, (hours - a[3]) / span)) : 1;
        var lat = a[0] + (b[0] - a[0]) * f;
        var lon = a[1] + (b[1] - a[1]) * f;
        var moved = Math.abs(b[0] - a[0]) + Math.abs(b[1] - a[1]) > 1e-7;
        if (moved) {
            var la1 = a[0] * Math.PI / 180, la2 = b[0] * Math.PI / 180, dl = (b[1] - a[1]) * Math.PI / 180;
            fly.heading = (Math.atan2(Math.sin(dl) * Math.cos(la2), Math.cos(la1) * Math.sin(la2) - Math.sin(la1) * Math.cos(la2) * Math.cos(dl)) * 180 / Math.PI + 360) % 360;
        }
        var nmAlong = a[4] !== null && b[4] !== null ? a[4] + (b[4] - a[4]) * f : null;
        var gs = span > 0 && a[4] !== null ? (b[4] - a[4]) / span : null;
        return { lat: lat, lon: lon, alt: a[2] + (b[2] - a[2]) * f, index: lo, along: nmAlong, gs: gs, moving: moved };
    }

    function showFly() {
        if (!fly.points) { return; }
        var at = flyAt(fly.hours);
        var onGlobe = window.NavGlobe && window.NavGlobe.isOn();
        if (!onGlobe || !fly.playing) {
            var here = ol.proj.fromLonLat([at.lon, at.lat]);
            fly.feature.set('heading', fly.heading, true);
            fly.feature.getGeometry().setCoordinates(here);
            if ($('flFollow').checked && fly.playing) { app.keepInView(here); }
        }
        var when = new Date(fly.start + fly.hours * 3600000).toISOString();
        var globe = window.NavGlobe;
        if (globe && globe.isOn() && app.currentPage() === 'flights') {
            var name = $('flName').value.trim() || (state.plan ? state.plan.departure.ident + ' – ' + state.plan.destination.ident : 'Flight');
            globe.setJourney({ owner: 'flights', kind: 'aircraft', name: name, color: '#ffe14d',
                key: 'flight-' + fly.key, points: function () { return fly.points.map(function (q) { return [q[0], q[1], q[2], q[3]]; }); } });
            globe.moveJourney({ lat: at.lat, lon: at.lon, altFt: at.alt, heading: fly.heading, hours: fly.hours,
                label: name + '  ' + app.formatUtc(when).slice(-5) + '  ' + Math.round(at.alt / 100) * 100 + ' ft',
                follow: $('flFollow').checked && fly.playing });
        }
        // Ten times a second is as fast as anyone reads.
        var now = performance.now();
        if (fly.playing && now - (fly.told || 0) < 100) { return; }
        fly.told = now;
        var box = $('flAircraftAt');
        box.textContent = '';
        [['Time', app.formatUtc(when)],
            ['Position', app.formatPosition(at.lat, ((at.lon + 540) % 360) - 180)],
            ['Altitude', Math.round(at.alt / 10) * 10 + ' ft' + (at.alt >= 5000 ? ' (FL' + String(Math.round(at.alt / 100)).padStart(3, '0') + ')' : '')],
            ['Track', three(fly.heading) + '°T'],
            at.gs !== null ? ['Ground speed', at.moving ? Math.round(at.gs) + ' kn' : 'on the ground or holding'] : null,
            at.along !== null ? ['Flown / to go', fmt(at.along) + ' / ' + fmt(Math.max(0, state.plan.distanceNm - at.along)) + ' NM'] : null
        ].forEach(function (row) {
            if (!row) { return; }
            box.appendChild(app.el('dt', { text: row[0] }));
            box.appendChild(app.el('dd', { text: row[1] }));
        });
    }

    function toggleFly() {
        if (!fly.points) { return; }
        if (fly.playing) { stopFly(); return; }
        if (fly.hours >= fly.duration) { fly.hours = 0; }
        fly.playing = true;
        if (!(window.NavGlobe && window.NavGlobe.isOn())) { app.bringIntoView(layers.planSource.getExtent()); }
        fly.last = null;
        $('flPlay').classList.add('active');
        $('flPlay').setAttribute('aria-label', 'Pause the flight');
        $('flPlay').querySelector('use').setAttribute('href', '#i-pause');
        requestAnimationFrame(flyTick);
    }

    function stopFly() {
        fly.playing = false;
        var button = $('flPlay');
        if (!button) { return; }
        button.classList.remove('active');
        button.setAttribute('aria-label', 'Play the flight');
        button.querySelector('use').setAttribute('href', '#i-play');
        if (fly.points) { showFly(); }
    }

    function flyTick(time) {
        if (!fly.playing || !fly.points) { return; }
        if (fly.last !== null) {
            fly.hours += (time - fly.last) / 1000 * (Number($('flRate').value) || 300) / 3600;
        }
        fly.last = time;
        if (fly.hours >= fly.duration) {
            fly.hours = fly.duration;
            stopFly();
        }
        $('flTimeSlider').value = fly.duration ? Math.round(fly.hours / fly.duration * 1000) : 0;
        showFly();
        if (fly.playing) { requestAnimationFrame(flyTick); }
    }

    function planStyle(feature) {
        var kind = feature.get('kind');
        if (kind === 'aircraft') {
            return new ol.style.Style({ image: window.NavIcons.style('aircraft', '#ffffff', feature.get('heading'), 36) });
        }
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
        ['flNotes', 'flFuel', 'flLog', 'flNotams', 'flWeather', 'flFpl', 'flSoon'].forEach(function (id) { $(id).textContent = ''; });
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
        ['flSummary', 'flNotes', 'flFuel', 'flLog', 'flNotams', 'flWeather', 'flFpl', 'flSoon'].forEach(function (id) { $(id).textContent = ''; });
        layers.planSource.clear(true);
        prepareFly();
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

    // ---- Aerodromes and airways on the chart ----

    function viewBox() {
        var extent = app.map.getView().calculateExtent(app.map.getSize());
        var sw = ol.proj.toLonLat([extent[0], extent[1]]);
        var ne = ol.proj.toLonLat([extent[2], extent[3]]);
        var west = sw[0], east = ne[0];
        if (east - west >= 360) { west = -180; east = 180; }
        west = ((west + 540) % 360) - 180;
        east = ((east + 540) % 360) - 180;
        return { west: west, south: Math.max(-90, sw[1]), east: east, north: Math.min(90, ne[1]) };
    }

    function loadAerodromes() {
        if (!places.aerodromes.getVisible()) { return; }
        if (places.request) { places.request.abort(); }
        var zoom = app.map.getView().getZoom();
        if (zoom < AERODROMES_MIN_ZOOM) { places.aerodromeSource.clear(true); return; }
        places.request = new AbortController();
        var box = viewBox();
        box.small = zoom >= 8 ? 'true' : 'false';
        app.getJson(API + 'aerodromes/map?' + new URLSearchParams(box), places.request.signal).then(function (found) {
            places.aerodromeSource.clear(true);
            places.aerodromeSource.addFeatures(found.map(function (a) {
                var f = new ol.Feature({ geometry: new ol.geom.Point(ol.proj.fromLonLat([a.lon, a.lat])) });
                f.set('aerodrome', a);
                return f;
            }));
        }).catch(function (error) { if (error.name !== 'AbortError') { app.toast(error.message, 'error'); } });
    }

    function loadAirways() {
        if (!places.airways.getVisible()) { return; }
        if (places.airwayRequest) { places.airwayRequest.abort(); }
        if (app.map.getView().getZoom() < AIRWAYS_MIN_ZOOM) { places.airwaySource.clear(true); return; }
        places.airwayRequest = new AbortController();
        app.getJson(API + 'airways/map?' + new URLSearchParams(viewBox()), places.airwayRequest.signal).then(function (segments) {
            places.airwaySource.clear(true);
            places.airwaySource.addFeatures(segments.map(function (s) {
                var b = s.toLon;
                while (b - s.fromLon > 180) { b -= 360; }
                while (b - s.fromLon < -180) { b += 360; }
                var f = new ol.Feature({ geometry: new ol.geom.LineString([ol.proj.fromLonLat([s.fromLon, s.fromLat]), ol.proj.fromLonLat([b, s.toLat])]) });
                f.set('segment', s);
                return f;
            }));
        }).catch(function (error) { if (error.name !== 'AbortError') { app.toast(error.message, 'error'); } });
    }

    var AERODROME_COLORS = { large_airport: '#ff5fa2', medium_airport: '#ff9fc8', small_airport: '#ffd1e6' };

    function aerodromeStyle(feature, resolution) {
        var a = feature.get('aerodrome');
        var zoom = app.map.getView().getZoomForResolution(resolution);
        var big = a.type === 'large_airport';
        return new ol.style.Style({
            image: new ol.style.Circle({ radius: big ? 5.5 : 4, fill: new ol.style.Fill({ color: AERODROME_COLORS[a.type] || '#ffe4f0' }),
                stroke: new ol.style.Stroke({ color: '#3a0a22', width: 1.5 }) }),
            text: zoom >= (big ? 5 : 8) ? new ol.style.Text({ text: a.icao, offsetY: -12, font: (big ? 'bold ' : '') + '11px sans-serif',
                fill: new ol.style.Fill({ color: '#fff' }), stroke: new ol.style.Stroke({ color: '#3a0a22', width: 3 }) }) : undefined
        });
    }

    function airwayStyle(feature, resolution) {
        var s = feature.get('segment');
        var zoom = app.map.getView().getZoomForResolution(resolution);
        var high = s.level === 'H';
        return new ol.style.Style({
            stroke: new ol.style.Stroke({ color: high ? 'rgba(120, 200, 255, 0.75)' : 'rgba(170, 230, 170, 0.75)', width: 1.4, lineDash: s.direction === 'F' ? [6, 4] : undefined }),
            text: zoom >= 7 ? new ol.style.Text({ text: s.airway, placement: 'line', font: '10px sans-serif',
                fill: new ol.style.Fill({ color: '#fff' }), stroke: new ol.style.Stroke({ color: '#000', width: 3 }) }) : undefined
        });
    }

    function setAerodromes(on) {
        places.aerodromes.setVisible(on);
        $('layerAerodromes').checked = on;
        app.storedSet('navnotam.aerodromes', on ? 'on' : 'off');
        if (on) {
            if (app.map.getView().getZoom() < AERODROMES_MIN_ZOOM) { app.toast('Zoom in to see the aerodromes.', ''); }
            loadAerodromes();
        } else {
            places.aerodromeSource.clear(true);
        }
    }

    function setAirways(on) {
        places.airways.setVisible(on);
        $('layerAirways').checked = on;
        app.storedSet('navnotam.airways', on ? 'on' : 'off');
        if (on) {
            if (app.map.getView().getZoom() < AIRWAYS_MIN_ZOOM) { app.toast('Zoom in to see the airways.', ''); }
            loadAirways();
        } else {
            places.airwaySource.clear(true);
        }
    }

    /** An aerodrome on the chart as the departure, a stop, the destination or the alternate. */
    function useAerodrome(a, role) {
        app.showPage('flights');
        if (role === 'stop') {
            var input = addStop({ place: a.icao });
            if (input) { input.nextSibling.focus(); }
        } else {
            $({ from: 'flDep', to: 'flDest', alternate: 'flAlt' }[role]).value = a.icao;
            changed();
        }
        app.toast(a.icao + ' ' + a.name + ' is the ' + ({ from: 'departure', to: 'destination', alternate: 'alternate', stop: 'next stop' }[role]) + '.', 'success');
    }

    function onMapClick(event) {
        if (!leg.open && places.aerodromes.getVisible()) {
            var hit = null;
            app.map.forEachFeatureAtPixel(event.pixel, function (feature) { hit = feature.get('aerodrome'); return true; },
                { hitTolerance: 5, layerFilter: function (l) { return l === places.aerodromes; } });
            if (hit) {
                var a = hit;
                window.NavPick.show(app.map, event.pixel, a.icao + ' ' + a.name, (a.iata ? a.iata + ' · ' : '') + (a.elevationFt !== null ? fmt(a.elevationFt) + ' ft · ' : '')
                    + app.formatPosition(a.lat, a.lon), [
                    { label: 'Fly from here', run: function () { useAerodrome(a, 'from'); } },
                    { label: 'Stop here on the way', run: function () { useAerodrome(a, 'stop'); } },
                    { label: 'Fly to here', run: function () { useAerodrome(a, 'to'); } },
                    { label: 'Alternate', run: function () { useAerodrome(a, 'alternate'); } },
                    { label: 'Shortest leg from here', run: function () { setLegPanel(true); $('legFrom').value = a.icao; leg.picking = 'to'; } }
                ]);
                return true;
            }
        }
        if (!leg.open && places.airways.getVisible()) {
            var segment = null;
            app.map.forEachFeatureAtPixel(event.pixel, function (feature) { segment = feature.get('segment'); return true; },
                { hitTolerance: 4, layerFilter: function (l) { return l === places.airways; } });
            if (segment) {
                app.toast('Airway ' + segment.airway + ': ' + segment.fromIdent + ' – ' + segment.toIdent
                    + (segment.direction === 'F' ? ' (one way)' : '') + (segment.lowerFl || segment.upperFl ? ', FL' + (segment.lowerFl || 0) + ' to FL' + (segment.upperFl || '…') : ''), '');
                return true;
            }
        }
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
        $('flAddStop').addEventListener('click', function () { var input = addStop({}); if (input) { input.focus(); } });
        $('flPlay').addEventListener('click', toggleFly);
        $('flTimeSlider').addEventListener('input', function () {
            if (!fly.points) { return; }
            fly.hours = Number($('flTimeSlider').value) / 1000 * fly.duration;
            showFly();
        });
        $('flFollow').addEventListener('change', function () { if (fly.points) { showFly(); } });
        document.addEventListener('navglobe:open', function () { if (app.currentPage() === 'flights' && fly.points) { showFly(); } });
        $('flHolds').addEventListener('change', changed);
        $('flSoonHours').addEventListener('change', function () {
            app.storedSet('navnotam.soonHours', $('flSoonHours').value);
            if (state.plan) { renderSoon(state.plan); }
        });
        if (/^[1-5]$/.test(app.storedGet('navnotam.soonHours') || '')) { $('flSoonHours').value = app.storedGet('navnotam.soonHours'); }
        $('layerAerodromes').addEventListener('change', function () { setAerodromes($('layerAerodromes').checked); });
        $('layerAirways').addEventListener('change', function () { setAirways($('layerAirways').checked); });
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
        layers.flySource = new ol.source.Vector();
        layers.fly = new ol.layer.Vector({ source: layers.flySource, style: planStyle, zIndex: 16, visible: false, updateWhileAnimating: true, updateWhileInteracting: true });
        layers.tripsSource = new ol.source.Vector();
        layers.trips = new ol.layer.Vector({ source: layers.tripsSource, style: tripStyle, zIndex: 7, visible: false });
        layers.legSource = new ol.source.Vector();
        layers.leg = new ol.layer.Vector({ source: layers.legSource, style: legStyle, zIndex: 16, visible: false });
        places.aerodromeSource = new ol.source.Vector();
        places.aerodromes = new ol.layer.Vector({ source: places.aerodromeSource, style: aerodromeStyle, zIndex: 18, visible: false, declutter: true });
        places.airwaySource = new ol.source.Vector();
        places.airways = new ol.layer.Vector({ source: places.airwaySource, style: airwayStyle, zIndex: 6, visible: false });
        [layers.trips, layers.plan, layers.fly, layers.leg, places.aerodromes, places.airways].forEach(function (l) { app.map.addLayer(l); });
        var isLine = function (f) { return f.get('kind') === 'path' || f.get('kind') === 'track'; };
        drawing = window.NavDraw.create(app, { zIndex: 15, parts: [{
            layer: layers.plan, style: planStyle, labels: function (f) { return isLine(f) ? null : planStyle(f); },
            shape: function (f) {
                var kind = f.get('kind');
                return { kind: kind === 'path' ? 'plan' : kind === 'track' ? 'track' : kind === 'pseudo' ? 'pseudo' : 'fix', label: f.get('label') };
            },
            flat: [
                { style: { 'stroke-color': [0, 0, 0, 0.6], 'stroke-width': 5, 'stroke-line-cap': 'round', 'stroke-line-join': 'round' } },
                { filter: ['==', ['get', 'kind'], 'track'], style: { 'stroke-color': FLOWN_COLOR, 'stroke-width': 2.5 } },
                { filter: ['!=', ['get', 'kind'], 'track'], style: { 'stroke-color': CURRENT_COLOR, 'stroke-width': 2.5 } }
            ]
        }] });
        // Drawn on the 3D globe too; saved trips have their own drawing there (at their altitudes).
        [layers.plan, layers.leg, places.aerodromes, places.airways].forEach(function (l) { l.set('globe', true); });
        var moveTimer = null;
        app.map.on('moveend', function () {
            clearTimeout(moveTimer);
            moveTimer = setTimeout(function () { loadAerodromes(); loadAirways(); }, 250);
        });
        wire();
        app.onMapClick(onMapClick);
        app.onPageShown(function (name) {
            var on = name === 'flights';
            layers.plan.setVisible(on);
            layers.fly.setVisible(on);
            drawing.show(on);
            if (!on) {
                stopFly();
                if (window.NavGlobe) { window.NavGlobe.clearJourney('flights'); }
            } else if (fly.points) {
                showFly();
            }
            if (on && !start.loaded) {
                start.loaded = true;
                loadAircraft();
                loadTrips();
            }
        });
        if (app.storedGet('navnotam.flights') === 'on') { setTripsOnMap(true); }
        if (app.storedGet('navnotam.aerodromes') === 'on') { setAerodromes(true); }
        if (app.storedGet('navnotam.airways') === 'on') { setAirways(true); }
        var wanted = /^\d{1,18}$/.test(app.hashParam('flight') || '') ? app.hashParam('flight') : null;
        if (app.currentPage() === 'flights' || wanted) {
            start.loaded = true;
            loadAircraft().then(function () {
                loadTrips();
                if (wanted) { openFlight(wanted); }
            });
            layers.plan.setVisible(app.currentPage() === 'flights');
            layers.fly.setVisible(app.currentPage() === 'flights');
            drawing.show(app.currentPage() === 'flights');
        }
    }

    if (window.NavApp) { start(); } else { document.addEventListener('navapp:ready', start, { once: true }); }
}());
