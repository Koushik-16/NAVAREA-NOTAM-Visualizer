(function () {
    'use strict';

    // All URLs are relative, so the application works under any context path.
    var API = 'api/';
    var PAGE_SIZE = 50;
    var HOME = { center: [75, 12], zoom: 2 };
    var SEVERITIES = ['CRITICAL', 'HIGH', 'MEDIUM', 'LOW', 'INFO'];
    var SEVERITY_COLORS = { CRITICAL: '#e5484d', HIGH: '#f5820b', MEDIUM: '#f2c94c', LOW: '#35b6c9', INFO: '#8aa0b8' };
    var STATUSES = ['ACTIVE', 'UPCOMING', 'PERMANENT', 'EXPIRED', 'CANCELLED', 'UNDATED'];
    var CATEGORIES = {
        MILITARY: 'Military', AIRSPACE: 'Airspace', AERODROME: 'Aerodrome', NAV_AID: 'Navigation aid',
        OFFSHORE: 'Offshore', HAZARD: 'Hazard', PORT_SAR: 'Port and SAR', GENERAL: 'General'
    };
    var DATE_LABELS = { today: 'Today', next7: 'Next 7 days' };

    var state = {
        type: '', countries: [], severities: [], statuses: [], categories: [],
        dateMode: '', date: '', from: '', to: '', q: '', withinView: false, sort: 'recent',
        nextCursor: null, loading: false, selectedId: null, countryNames: {}, wms: false, measuring: false,
        facets: null, docCursor: null, plotted: [], maps: [], activeMapId: null, defaultMap: null, maxMapBytes: 0,
        hiddenWarnings: [], hiddenAreas: [], onlyWarning: null, showAll: false, uploadWarnings: [], at: ''
    };
    var filterHooks = [];

    var $ = function (id) { return document.getElementById(id); };

    /** Builds an element. Text always goes through textContent, so document content can never inject markup. */
    function el(tag, attrs, children) {
        var node = document.createElement(tag);
        Object.keys(attrs || {}).forEach(function (key) {
            if (key === 'text') { node.textContent = attrs[key]; }
            else if (key === 'class') { node.className = attrs[key]; }
            else if (key.indexOf('on') === 0) { node.addEventListener(key.slice(2), attrs[key]); }
            else { node.setAttribute(key, attrs[key]); }
        });
        (children || []).forEach(function (child) { if (child) { node.appendChild(child); } });
        return node;
    }

    function icon(name) {
        var svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
        svg.setAttribute('class', 'icon');
        var use = document.createElementNS('http://www.w3.org/2000/svg', 'use');
        use.setAttribute('href', '#i-' + name);
        svg.appendChild(use);
        return svg;
    }

    function toast(message, kind) {
        // The same message is not shown twice at once.
        if (Array.prototype.some.call($('toasts').children, function (n) { return n.textContent === message; })) { return; }
        var node = el('div', { 'class': 'toast ' + (kind || ''), text: message });
        $('toasts').appendChild(node);
        setTimeout(function () { node.remove(); }, kind === 'error' ? 8000 : 3500);
    }

    function storedGet(key) {
        try { return localStorage.getItem(key); } catch (e) { return null; }
    }

    function storedSet(key, value) {
        try { localStorage.setItem(key, value); } catch (e) { /* preference only */ }
    }

    /** navigator.clipboard only exists on HTTPS and localhost, and hosted servers may be plain HTTP. */
    function copyText(text, what) {
        var done = function () { toast(what + ' copied', 'success'); };
        var legacy = function () {
            var area = el('textarea', { 'class': 'offscreen', 'aria-hidden': 'true' });
            area.value = text;
            document.body.appendChild(area);
            area.select();
            var ok = false;
            try { ok = document.execCommand('copy'); } catch (e) { ok = false; }
            area.remove();
            if (ok) { done(); } else { toast('Could not copy here. Select the text and copy it by hand.', 'error'); }
        };
        if (navigator.clipboard && window.isSecureContext) {
            navigator.clipboard.writeText(text).then(done, legacy);
        } else {
            legacy();
        }
    }

    /** The CSRF token the server keeps in a cookie. Changes send it back, which a page on another site cannot do. */
    function csrfToken() {
        var match = document.cookie.match(/(?:^|;\s*)XSRF-TOKEN=([^;]+)/);
        return match ? decodeURIComponent(match[1]) : '';
    }

    function signedOutError() {
        var error = new Error('Signed out');
        error.name = 'AbortError';
        return error;
    }

    function toSignIn() {
        location.replace('login.html');
    }

    /**
     * fetch for this application. Changes carry the CSRF token, and an ended session or a password that
     * must be replaced first leads back to the sign-in page instead of a half-working screen.
     */
    function apiFetch(url, options) {
        var opts = Object.assign({ credentials: 'same-origin' }, options || {});
        var method = (opts.method || 'GET').toUpperCase();
        opts.headers = Object.assign({ Accept: 'application/json' }, opts.headers || {});
        if (method !== 'GET' && method !== 'HEAD') { opts.headers['X-XSRF-TOKEN'] = csrfToken(); }
        return fetchWithRetry(url, opts, method).then(function (response) {
            if (response.status === 401) {
                toSignIn();
                throw signedOutError();
            }
            if (response.status === 403) {
                return response.clone().json().catch(function () { return {}; }).then(function (body) {
                    if (body.passwordChangeRequired) {
                        toSignIn();
                        throw signedOutError();
                    }
                    return response;
                });
            }
            return response;
        });
    }

    /**
     * Reading requests are tried again when the server could not be reached or answered that it is briefly
     * unavailable (502, 503, 504), as during a restart or when a load balancer moves to another server.
     * Changes are never repeated automatically, since the first attempt may already have taken effect.
     */
    var RETRY_DELAYS = [600, 1500, 3500];

    function fetchWithRetry(url, opts, method) {
        var reading = method === 'GET' || method === 'HEAD';
        function attempt(n) {
            return fetch(url, opts).then(function (response) {
                if (reading && n < RETRY_DELAYS.length && (response.status === 502 || response.status === 503 || response.status === 504)) {
                    return later(n);
                }
                connectionRestored();
                return response;
            }, function (error) {
                if (!reading || n >= RETRY_DELAYS.length || (error && error.name === 'AbortError')) { throw error; }
                return later(n);
            });
        }
        function later(n) {
            connectionTrouble();
            return new Promise(function (resolve) { setTimeout(resolve, RETRY_DELAYS[n]); }).then(function () {
                if (opts.signal && opts.signal.aborted) {
                    var aborted = new Error('Aborted');
                    aborted.name = 'AbortError';
                    throw aborted;
                }
                return attempt(n + 1);
            });
        }
        return attempt(0);
    }

    var connectionNoticeShown = false;

    function connectionTrouble() {
        if (!connectionNoticeShown) {
            connectionNoticeShown = true;
            toast('The server is not answering. Retrying…', 'error');
        }
    }

    function connectionRestored() {
        if (connectionNoticeShown) {
            connectionNoticeShown = false;
            toast('Connected again.', 'success');
        }
    }

    /** The answer as JSON, or an Error carrying the server's own message. */
    function readJson(response) {
        if (response.status === 204) { return null; }
        if (!response.ok) {
            return response.json().catch(function () { return {}; }).then(function (body) {
                throw new Error(body.error || ('The server answered ' + response.status));
            });
        }
        return response.json();
    }

    function getJson(url, signal) {
        return apiFetch(url, { signal: signal }).then(readJson);
    }

    function postJson(url, body) {
        return apiFetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) }).then(readJson);
    }

    /** Only ordinary web addresses become links, so stored text can never turn into a script link. */
    function safeWebUrl(value) {
        return typeof value === 'string' && /^https?:\/\//i.test(value) ? value : null;
    }

    function reportUnlessAborted(error) {
        if (error.name !== 'AbortError') {
            toast(error.message === 'Failed to fetch' ? 'Cannot reach the server. Check that it is running.' : error.message, 'error');
        }
    }

    // ---- Filters ----

    function isoDate(offsetDays) {
        var d = new Date(Date.now() + (offsetDays || 0) * 86400000);
        return d.toISOString().slice(0, 10);
    }

    function filterParams() {
        var p = new URLSearchParams();
        if (state.type) { p.set('type', state.type); }
        if (state.countries.length) { p.set('country', state.countries.join(',')); }
        if (state.severities.length) { p.set('severity', state.severities.join(',')); }
        if (state.statuses.length) { p.set('status', state.statuses.join(',')); }
        if (state.categories.length) { p.set('category', state.categories.join(',')); }
        if (state.dateMode === 'today') { p.set('date', isoDate(0)); }
        if (state.dateMode === 'next7') { p.set('from', isoDate(0)); p.set('to', isoDate(7)); }
        if (state.dateMode === 'on' && state.date) { p.set('date', state.date); }
        if (state.dateMode === 'range') {
            if (state.from) { p.set('from', state.from); }
            if (state.to) { p.set('to', state.to); }
        }
        if (state.q.trim()) { p.set('q', state.q.trim()); }
        if (state.at) { p.set('at', state.at); }
        return p;
    }

    function listParams() {
        var p = filterParams();
        if (state.withinView && map) {
            var extent = ol.proj.transformExtent(map.getView().calculateExtent(map.getSize()), 'EPSG:3857', 'EPSG:4326');
            p.set('within', [Math.max(extent[0], -180), Math.max(extent[1], -90), Math.min(extent[2], 180), Math.min(extent[3], 90)].join(','));
        }
        return p;
    }

    /** Filters live in the URL hash, so a filtered view can be bookmarked or shared. */
    function writeHash() {
        var p = new URLSearchParams();
        var f = filterParams();
        ['type', 'country', 'severity', 'status', 'category', 'q', 'at'].forEach(function (key) {
            if (f.get(key)) { p.set(key, f.get(key)); }
        });
        if (state.dateMode) { p.set('mode', state.dateMode); }
        if (state.dateMode === 'on' && state.date) { p.set('date', state.date); }
        if (state.dateMode === 'range') {
            if (state.from) { p.set('from', state.from); }
            if (state.to) { p.set('to', state.to); }
        }
        if (state.sort !== 'recent') { p.set('sort', state.sort); }
        Object.keys(hashExtras).forEach(function (key) { p.set(key, hashExtras[key]); });
        var text = p.toString();
        history.replaceState(null, '', text ? '#' + text : location.pathname + location.search);
    }

    function readHash() {
        var p = new URLSearchParams(location.hash.slice(1));
        var list = function (name) { return (p.get(name) || '').split(',').filter(Boolean); };
        state.type = p.get('type') || '';
        state.countries = list('country');
        state.severities = list('severity');
        state.statuses = list('status');
        state.categories = list('category');
        state.date = p.get('date') || '';
        state.from = p.get('from') || '';
        state.to = p.get('to') || '';
        state.dateMode = p.get('mode') || (state.date ? 'on' : (state.from || state.to ? 'range' : ''));
        state.q = p.get('q') || '';
        state.sort = p.get('sort') || 'recent';
        state.at = /^\d{4}-\d\d-\d\dT\d\d:\d\d(:\d\d)?Z$/.test(p.get('at') || '') ? p.get('at') : '';
        ['page', 'route', 'flight'].forEach(function (key) { if (p.get(key)) { hashExtras[key] = p.get(key); } });
    }

    function setSegment(container, value) {
        Array.prototype.forEach.call(container.children, function (button) {
            var on = button.dataset.value === value;
            button.classList.toggle('on', on);
            button.setAttribute('aria-pressed', on);
        });
    }

    function title(value) {
        return value.charAt(0) + value.slice(1).toLowerCase();
    }

    function syncControls() {
        setSegment($('typeFilter'), state.type);
        setSegment($('dateMode'), state.dateMode);
        $('date').hidden = state.dateMode !== 'on';
        $('dateRange').hidden = state.dateMode !== 'range';
        $('date').value = state.date;
        $('from').value = state.from;
        $('to').value = state.to;
        $('q').value = state.q;
        $('sort').value = state.sort;
        $('withinView').checked = state.withinView;
        renderOptionLists();
        renderActiveFilters();
        renderQuickViews();
        renderFoldCounts();
    }

    /** A folded group still shows how many of its options are chosen. */
    function renderFoldCounts() {
        [['foldSeverity', state.severities], ['foldStatus', state.statuses], ['foldCountry', state.countries], ['foldCategory', state.categories]].forEach(function (pair) {
            $(pair[0]).querySelector('.fold-count').textContent = pair[1].length ? String(pair[1].length) : '';
        });
    }

    function optionRow(label, checked, count, onChange, dotClass) {
        var input = el('input', { type: 'checkbox', onchange: function () { onChange(input.checked); } });
        input.checked = checked;
        var known = count !== undefined;
        return el('label', { 'class': 'option' + (known && !count && !checked ? ' none' : '') }, [
            input,
            dotClass ? el('i', { 'class': 'dot ' + dotClass }) : null,
            el('span', { 'class': 'label', text: label, title: label }),
            el('span', { 'class': 'count', text: state.facets ? String(count || 0) : '' })
        ]);
    }

    function toggleIn(list, value, on) {
        var index = list.indexOf(value);
        if (on && index < 0) { list.push(value); }
        if (!on && index >= 0) { list.splice(index, 1); }
        applyFilters();
    }

    function renderOptions(container, values, selected, labelFor, counts, dot) {
        container.textContent = '';
        values.forEach(function (value) {
            container.appendChild(optionRow(labelFor(value), selected.indexOf(value) >= 0, counts ? counts[value] : undefined,
                function (on) { toggleIn(selected, value, on); }, dot ? value.toLowerCase() : null));
        });
    }

    function renderOptionLists() {
        var f = state.facets || {};
        renderOptions($('severityFilter'), SEVERITIES, state.severities, title, f.severity, true);
        renderOptions($('statusFilter'), STATUSES, state.statuses, title, f.status);
        renderOptions($('categoryFilter'), Object.keys(CATEGORIES), state.categories, function (c) { return CATEGORIES[c]; }, f.category);
        renderCountries();
    }

    function renderCountries() {
        var counts = (state.facets && state.facets.country) || {};
        var codes = Object.keys(state.countryNames);
        var needle = $('countrySearch').value.trim().toLowerCase();
        codes = codes.filter(function (code) {
            return !needle || state.countryNames[code].toLowerCase().indexOf(needle) >= 0 || state.countries.indexOf(code) >= 0;
        });
        // Selected first, then the countries with the most warnings.
        codes.sort(function (a, b) {
            var selected = (state.countries.indexOf(b) >= 0) - (state.countries.indexOf(a) >= 0);
            return selected || (counts[b] || 0) - (counts[a] || 0) || state.countryNames[a].localeCompare(state.countryNames[b]);
        });
        var box = $('countryFilter');
        box.textContent = '';
        if (!codes.length) {
            box.appendChild(el('span', { 'class': 'muted', text: needle ? 'No match' : 'None yet' }));
        }
        codes.forEach(function (code) {
            box.appendChild(optionRow(state.countryNames[code], state.countries.indexOf(code) >= 0, counts[code],
                function (on) { toggleIn(state.countries, code, on); }));
        });
    }

    /** The filters in force, each with a one-click way to remove it. */
    function activeFilterList() {
        var items = [];
        var removeFrom = function (list, value) { return function () { toggleIn(list, value, false); }; };
        if (state.type) { items.push([state.type, function () { state.type = ''; syncControls(); applyFilters(); }]); }
        state.severities.forEach(function (v) { items.push([title(v), removeFrom(state.severities, v)]); });
        state.statuses.forEach(function (v) { items.push([title(v), removeFrom(state.statuses, v)]); });
        state.countries.forEach(function (v) { items.push([state.countryNames[v] || v, removeFrom(state.countries, v)]); });
        state.categories.forEach(function (v) { items.push([CATEGORIES[v] || v, removeFrom(state.categories, v)]); });
        var dateLabel = DATE_LABELS[state.dateMode];
        if (state.dateMode === 'on' && state.date) { dateLabel = 'On ' + state.date; }
        if (state.dateMode === 'range' && (state.from || state.to)) { dateLabel = (state.from || '…') + ' to ' + (state.to || '…'); }
        if (dateLabel) { items.push([dateLabel, function () { state.dateMode = ''; syncControls(); applyFilters(); }]); }
        if (state.q.trim()) { items.push(['"' + state.q.trim() + '"', function () { state.q = ''; syncControls(); applyFilters(); }]); }
        if (state.at) { items.push(['In force at ' + formatUtc(state.at), function () { setTimeAt(''); }]); }
        if (state.withinView) { items.push(['In map view', function () { state.withinView = false; syncControls(); applyFilters(); }]); }
        return items;
    }

    function renderActiveFilters() {
        var box = $('activeFilters');
        box.textContent = '';
        var items = activeFilterList();
        items.forEach(function (item) {
            box.appendChild(el('button', { type: 'button', text: item[0] + ' ✕', title: 'Remove this filter', onclick: item[1] }));
        });
        $('filterCount').textContent = String(items.length);
        $('filterCount').hidden = !items.length;
    }

    function sameMembers(a, b) {
        return a.length === b.length && a.every(function (v) { return b.indexOf(v) >= 0; });
    }

    var QUICK_VIEWS = {
        all: { severities: [], statuses: [] },
        inforce: { severities: [], statuses: ['ACTIVE', 'PERMANENT'] },
        priority: { severities: ['CRITICAL', 'HIGH'], statuses: ['ACTIVE', 'PERMANENT', 'UPCOMING'] },
        upcoming: { severities: [], statuses: ['UPCOMING'] }
    };

    function renderQuickViews() {
        Array.prototype.forEach.call($('quickViews').children, function (button) {
            var view = QUICK_VIEWS[button.dataset.view];
            var on = sameMembers(view.severities, state.severities) && sameMembers(view.statuses, state.statuses);
            button.classList.toggle('on', on);
            button.setAttribute('aria-pressed', on);
        });
    }

    var facetRequest = null;
    var listRequest = null;

    function loadFacets() {
        if (facetRequest) { facetRequest.abort(); }
        facetRequest = new AbortController();
        var facetParams = listParams();
        if (mapBoundsParam()) { facetParams.set('mapBounds', mapBoundsParam()); }
        getJson(API + 'warnings/facets?' + facetParams, facetRequest.signal).then(function (facets) {
            state.facets = facets;
            renderOptionLists();
            var total = (facets.total && facets.total.all) || 0;
            var mapped = (facets.total && facets.total.mapped) || 0;
            $('resultCount').textContent = total.toLocaleString() + ' warning' + (total === 1 ? '' : 's') + ', ' + (warningsOnMap() ? mapped.toLocaleString() + ' on this map' : 'none on the map yet');
        }).catch(reportUnlessAborted);
    }

    function loadList(append) {
        if (listRequest) { listRequest.abort(); }
        listRequest = new AbortController();
        state.loading = true;
        var box = $('resultItems');
        if (!append && !box.children.length) {
            for (var i = 0; i < 6; i++) { box.appendChild(el('div', { 'class': 'skeleton' })); }
        }
        var params = listParams();
        params.set('sort', state.sort);
        params.set('size', PAGE_SIZE);
        if (append && state.nextCursor) { params.set('cursor', state.nextCursor); }
        getJson(API + 'warnings?' + params, listRequest.signal).then(function (page) {
            if (!append) {
                box.textContent = '';
                $('results').scrollTop = 0;
            }
            page.items.forEach(function (item) { box.appendChild(warningCard(item)); });
            if (!append && !page.items.length) { box.appendChild(emptyState()); }
            state.nextCursor = page.nextCursor;
            state.loading = false;
        }).catch(function (error) {
            state.loading = false;
            if (error.name !== 'AbortError' && !append) { box.textContent = ''; }
            reportUnlessAborted(error);
        });
    }

    function emptyState() {
        if (activeFilterList().length) {
            return el('div', { 'class': 'empty' }, [
                el('div', { text: 'No warnings match these filters.' }),
                el('button', { type: 'button', 'class': 'btn', text: 'Clear filters', onclick: clearFilters })
            ]);
        }
        return el('div', { 'class': 'empty' }, [
            el('div', { text: 'No warnings stored yet. Upload a NAVAREA or NOTAM file to begin.' }),
            el('button', { type: 'button', 'class': 'btn primary', text: 'Upload files', onclick: function () { $('fileInput').click(); } })
        ]);
    }

    function relativeTime(item) {
        if (item.status === 'CANCELLED') { return item.cancelledBy ? 'Cancelled by ' + item.cancelledBy : 'Cancelled'; }
        if (item.permanent) { return 'Permanent'; }
        var now = Date.now();
        var day = 86400000;
        var span = function (ms) {
            var days = Math.round(ms / day);
            if (days >= 1) { return days + ' day' + (days === 1 ? '' : 's'); }
            var hours = Math.max(1, Math.round(ms / 3600000));
            return hours + ' hour' + (hours === 1 ? '' : 's');
        };
        if (item.status === 'UPCOMING' && item.validFrom) { return 'Starts in ' + span(new Date(item.validFrom) - now); }
        if (item.status === 'ACTIVE' && item.validTo) { return 'Ends in ' + span(new Date(item.validTo) - now); }
        if (item.status === 'EXPIRED' && item.validTo) { return 'Ended ' + formatUtc(item.validTo); }
        return '';
    }

    function warningCard(item) {
        var where = item.place || item.locationName || item.generalArea || item.locationIcao || '';
        var countries = (item.countries || []).map(function (c) { return state.countryNames[c] || c; }).join(', ');
        var time = relativeTime(item);
        var endingSoon = item.status === 'ACTIVE' && item.validTo && new Date(item.validTo) - Date.now() < 3 * 86400000;
        var card = el('button', {
            type: 'button',
            'class': 'card sev-' + item.severity + (item.id === state.selectedId ? ' selected' : ''),
            'data-id': item.id,
            onclick: function () { selectWarning(item.id); },
            onmouseenter: function () { previewWarning(item.id); },
            onmouseleave: clearPreview
        }, [
            el('div', { 'class': 'card-top' }, [
                el('span', { 'class': 'card-id', text: item.identifier }),
                el('span', { 'class': 'badge ' + item.status, text: item.status })
            ]),
            el('div', { 'class': 'card-meta', text: [item.navtexIds ? 'NAVTEX ' + item.navtexIds : '', where, countries, item.areaCount ? (insideLoadedMap(item.extent) ? '' : 'Outside this map') : 'No position'].filter(Boolean).join(' · ') }),
            time ? el('div', { 'class': 'card-time' + (endingSoon ? ' soon' : ''), text: time }) : null,
            item.snippet ? el('div', { 'class': 'card-text', text: item.snippet }) : null
        ]);
        if (!item.areaCount) { return el('div', { 'class': 'card-wrap-plain' }, [card]); }
        var wrap = el('div', { 'class': 'card-wrap' + (insideLoadedMap(item.extent) ? '' : ' outside'), 'data-warning': item.id }, [
            card,
            el('button', { type: 'button', 'class': 'eye', onclick: function () { toggleWarningOnMap(item.id); } })
        ]);
        paintEye(wrap, item.id);
        return wrap;
    }

    function applyFilters() {
        writeHash();
        renderFoldCounts();
        renderActiveFilters();
        renderQuickViews();
        state.nextCursor = null;
        loadList(false);
        loadFacets();
        refreshWarningLayer();
        updateExportLinks();
        filterHooks.forEach(function (hook) { hook(); });
    }

    /** The time slider: warnings in force at one moment (UTC, ISO text), or '' for no such filter. */
    function setTimeAt(iso) {
        if (state.at === iso) { return; }
        state.at = iso;
        applyFilters();
    }

    function clearFilters() {
        Object.assign(state, { showAll: false, uploadWarnings: [], type: '', countries: [], severities: [], statuses: [], categories: [], dateMode: '', date: '', from: '', to: '', q: '', withinView: false, at: '' });
        $('countrySearch').value = '';
        syncControls();
        applyFilters();
    }

    var debounceTimer = null;
    function debounced(fn, delay) {
        clearTimeout(debounceTimer);
        debounceTimer = setTimeout(fn, delay);
    }

    function updateExportLinks() {
        var query = listParams().toString();
        $('exportXlsx').href = API + 'warnings/export.xlsx' + (query ? '?' + query : '');
        $('exportCsv').href = API + 'warnings/export.csv' + (query ? '?' + query : '');
        $('exportGeoJson').href = API + 'warnings/export.geojson' + (query ? '?' + query : '');
        $('exportS124').href = API + 'warnings/export.s124.gml' + (query ? '?' + query : '');
    }

    // ---- Dates and coordinates ----

    var MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];

    function pad(n) { return (n < 10 ? '0' : '') + n; }

    function formatUtc(iso) {
        if (!iso) { return ''; }
        var d = new Date(iso);
        return pad(d.getUTCDate()) + ' ' + MONTHS[d.getUTCMonth()] + ' ' + d.getUTCFullYear() + ' ' +
            pad(d.getUTCHours()) + pad(d.getUTCMinutes()) + 'Z';
    }

    function formatCoordinate(value, isLat) {
        var format = $('coordFormat').value;
        var hemisphere = isLat ? (value >= 0 ? 'N' : 'S') : (value >= 0 ? 'E' : 'W');
        var abs = Math.abs(value);
        if (abs > 180 && !isLat) { abs = 360 - abs; hemisphere = 'W'; }
        var width = isLat ? 2 : 3;
        if (format === 'DD') { return abs.toFixed(5) + '° ' + hemisphere; }
        // Round first, in the smallest unit shown, so a value can never display as 60.0 seconds.
        if (format === 'DDM') {
            var thousandths = Math.round(abs * 60000);
            var wholeMinutes = Math.floor(thousandths / 60000);
            return String(wholeMinutes).padStart(width, '0') + '° ' +
                ((thousandths - wholeMinutes * 60000) / 1000).toFixed(3).padStart(6, '0') + "' " + hemisphere;
        }
        var tenths = Math.round(abs * 36000);
        var degrees = Math.floor(tenths / 36000);
        var minutes = Math.floor((tenths - degrees * 36000) / 600);
        var seconds = (tenths - degrees * 36000 - minutes * 600) / 10;
        return String(degrees).padStart(width, '0') + '° ' + pad(minutes) + "' " + seconds.toFixed(1).padStart(4, '0') + '" ' + hemisphere;
    }

    function formatPosition(lat, lon) {
        return formatCoordinate(lat, true) + '  ' + formatCoordinate(lon, false);
    }

    // ---- Map ----

    /**
     * A WebGL context, the kind OpenLayers draws with, or null when this browser would not really draw on a graphics card.
     * A software-emulated context counts as none, because it is slower than ordinary drawing.
     */
    function gpuContext() {
        var preference = storedGet('navnotam.gpu');
        if (preference === 'off') { return null; }
        return document.createElement('canvas').getContext('webgl', {
            failIfMajorPerformanceCaveat: preference !== 'force'
        });
    }

    function onGpuLost() {
        setTimeout(dropGpu, 0);
    }

    /**
     * Every graphics context the map opens asks for the stronger of two chips, and reports its own loss.
     * Windows browsers ignore the request, which is why start.ps1 launches with a flag.
     */
    function prepareGpuContexts() {
        var original = HTMLCanvasElement.prototype.getContext;
        HTMLCanvasElement.prototype.getContext = function (type, attributes) {
            if (type !== 'webgl' && type !== 'experimental-webgl') { return original.call(this, type, attributes); }
            this.addEventListener('webglcontextlost', onGpuLost);
            return original.call(this, type, Object.assign({ powerPreference: 'high-performance' }, attributes));
        };
    }

    /** The graphics card's name, such as "Intel(R) UHD Graphics 620", when the browser reveals it. */
    function gpuName(context) {
        var info = context.getExtension('WEBGL_debug_renderer_info');
        if (!info) { return ''; }
        var name = context.getParameter(info.UNMASKED_RENDERER_WEBGL) || '';
        // Windows reports "ANGLE (Intel, Intel(R) UHD Graphics (0x0000A78B) Direct3D11 vs_5_0 ps_5_0, D3D11)".
        var parts = name.split(', ');
        return name.indexOf('ANGLE') === 0 && parts.length > 1 ? parts[1].replace(/\s*(\(0x|Direct3D).*$/, '') : name;
    }

    function colorWithAlpha(color, alpha) {
        return ol.color.asArray(color).slice(0, 3).concat(alpha);
    }

    function severityExpression(alpha) {
        var expression = ['match', ['get', 'severity']];
        Object.keys(SEVERITY_COLORS).forEach(function (severity) {
            expression.push(severity, colorWithAlpha(SEVERITY_COLORS[severity], alpha));
        });
        expression.push(colorWithAlpha(SEVERITY_COLORS.INFO, alpha));
        return expression;
    }

    // These match warningStyle, manualStyle, previewShapeStyle and selectedStyle, for the graphics card.
    /**
     * Two passes: a dark casing first, then the coloured shape. Where areas overlap, every outline keeps a
     * dark edge, so the borders stay apart, and the lighter fill keeps stacked areas readable.
     */
    function gpuWarningStyle() {
        return [
            { 'stroke-color': CASING, 'stroke-width': 4 },
            {
                'fill-color': severityExpression(0.18),
                'stroke-color': severityExpression(1),
                'stroke-width': 2,
                'circle-radius': ['match', ['get', 'locationSource'], 'AERODROME', 3.5, 5],
                'circle-fill-color': severityExpression(1),
                'circle-stroke-color': '#ffffff',
                'circle-stroke-width': 1
            }
        ];
    }

    var CASING = [11, 21, 32, 0.55];

    /** Uploaded files that are not stored: the severity colour with a dashed outline, so they never pass for stored ones. */
    function gpuUploadStyle() {
        return [
            { 'stroke-color': CASING, 'stroke-width': 4 },
            {
                'fill-color': severityExpression(0.14),
                'stroke-color': severityExpression(1),
                'stroke-width': 2.5,
                'stroke-line-dash': [8, 5],
                'circle-radius': 6,
                'circle-fill-color': severityExpression(0.35),
                'circle-stroke-color': severityExpression(1),
                'circle-stroke-width': 2.5
            }
        ];
    }

    /** Large areas first, so smaller ones inside or across them are drawn on top and stay clickable. */
    function largestFirst(features) {
        return features.sort(function (a, b) { return drawSize(b) - drawSize(a); });
    }

    function drawSize(feature) {
        var geometry = feature.getGeometry();
        return geometry && typeof geometry.getArea === 'function' ? geometry.getArea() : 0;
    }

    var GPU_MANUAL_STYLE = {
        'fill-color': [255, 122, 61, 0.2],
        'stroke-color': '#ff7a3d',
        'stroke-width': 2,
        'stroke-line-dash': [6, 4],
        'circle-radius': 5,
        'circle-fill-color': '#ff7a3d',
        'circle-stroke-color': '#ffffff',
        'circle-stroke-width': 1
    };

    var GPU_PREVIEW_STYLE = {
        'fill-color': [127, 220, 255, 0.15],
        'stroke-color': '#7fdcff',
        'stroke-width': 3,
        'circle-radius': 8,
        'circle-fill-color': [127, 220, 255, 0],
        'circle-stroke-color': '#7fdcff',
        'circle-stroke-width': 3
    };

    var GPU_SELECTED_STYLE = {
        'fill-color': [255, 255, 255, 0.12],
        'stroke-color': '#ffffff',
        'stroke-width': 3,
        'circle-radius': 8,
        'circle-fill-color': [255, 255, 255, 0.3],
        'circle-stroke-color': '#ffffff',
        'circle-stroke-width': 3
    };

    var shapeLayers = [];
    var uploadSource = null;
    var map, warningLayer, serverLayer, selectedSource, selectedShapeSource, previewSource, manualSource, gotoSource, measureSource, drawInteraction, popupOverlay;
    var pointerPosition = null;

    function initMap(config) {
        var layers = [];
        prepareGpuContexts();
        var gpu = gpuContext();
        state.gpu = !!gpu;
        state.maxMapFeatures = config.maxMapFeatures;
        state.wms = config.wmsAvailable;
        renderGpuOption(gpu);

        imageryLayer = gpu ? new ol.layer.WebGLTile({ preload: 1 }) : new ol.layer.Tile({ preload: 1 });
        layers.push(imageryLayer);
        // A single georeferenced picture (PNG or JPEG with its world file) is shown whole, reprojected if needed.
        imageBaseLayer = new ol.layer.Image({ visible: false });
        layers.push(imageBaseLayer);
        // Vector maps are drawn from their shapes here, in place of the picture layer above.
        vectorBaseLayer = NavVectorBasemap.createLayer();
        layers.push(vectorBaseLayer);

        // GeoServer draws for browsers without a graphics card, and for more warnings than one browser should hold.
        if (state.wms) {
            serverLayer = new ol.layer.Image({
                visible: false,
                source: new ol.source.ImageWMS({
                    url: 'gis/wms',
                    params: wmsParams(),
                    ratio: 1.2,
                    hidpi: false,
                    serverType: 'geoserver'
                })
            });
            serverLayer.getSource().on('imageloaderror', dropGeoServer);
            layers.push(serverLayer);
        }
        if (gpu) {
            warningLayer = new ol.layer.WebGLVector({ source: new ol.source.Vector(), style: gpuWarningStyle() });
        } else if (!state.wms) {
            warningLayer = canvasWarningLayer(new ol.source.Vector());
        }
        if (warningLayer) { layers.push(warningLayer); }
        if (gpu) { gpuLabel = gpuName(gpu); }
        renderLayerMode(false);

        previewSource = new ol.source.Vector();
        selectedSource = new ol.source.Vector();
        selectedShapeSource = gpu ? new ol.source.Vector() : selectedSource;
        manualSource = new ol.source.Vector();
        gotoSource = new ol.source.Vector();
        measureSource = new ol.source.Vector();
        uploadSource = new ol.source.Vector();
        shapeLayers = [
            { source: uploadSource, gpuStyle: gpuUploadStyle(), style: uploadStyle, zIndex: 3, upload: true },
            { source: manualSource, gpuStyle: GPU_MANUAL_STYLE, style: manualStyle, zIndex: 0 },
            { source: previewSource, gpuStyle: GPU_PREVIEW_STYLE, style: previewStyle, zIndex: 4 }
        ];
        if (gpu) { shapeLayers.push({ source: selectedShapeSource, gpuStyle: GPU_SELECTED_STYLE, style: selectedStyle, zIndex: 5 }); }
        shapeLayers.forEach(function (shape) {
            var options = { source: shape.source, zIndex: shape.zIndex };
            shape.layer = gpu
                ? new ol.layer.WebGLVector(Object.assign(options, { style: shape.gpuStyle }))
                : new ol.layer.Vector(Object.assign(options, { style: shape.style }));
            layers.push(shape.layer);
        });
        // Text cannot be drawn on the graphics card, so labels and vertex marks stay here and follow the view as it moves.
        layers.push(new ol.layer.Vector({ source: selectedSource, style: selectedStyle, zIndex: 5, updateWhileAnimating: true, updateWhileInteracting: true }));
        layers.push(new ol.layer.Vector({ source: gotoSource, style: gotoStyle, zIndex: 6 }));
        layers.push(new ol.layer.Vector({ source: measureSource, style: measureStyle, zIndex: 7 }));

        map = new ol.Map({
            target: 'map',
            layers: layers,
            controls: ol.control.defaults.defaults({ attribution: false, rotate: false }).extend([
                new ol.control.ScaleLine({ units: 'nautical' })
            ]),
            view: new ol.View({
                center: ol.proj.fromLonLat(HOME.center),
                zoom: HOME.zoom,
                minZoom: 2,
                maxZoom: 14
            })
        });

        popupOverlay = new ol.Overlay({ element: $('popup'), autoPan: { animation: { duration: 150 } }, offset: [0, 8] });
        map.addOverlay(popupOverlay);

        map.on('pointermove', function (event) {
            if (event.dragging) { return; }
            var lonLat = ol.proj.toLonLat(event.coordinate);
            pointerPosition = [lonLat[1], wrapLon(lonLat[0])];
            $('coordText').textContent = formatPosition(pointerPosition[0], pointerPosition[1]) + '   Z' + map.getView().getZoom().toFixed(1);
        });

        map.on('singleclick', onMapClick);
        map.on('moveend', function () {
            updateCoverageNotice();
            if (state.withinView) {
                state.nextCursor = null;
                loadList(false);
                loadFacets();
                updateExportLinks();
            }
        });

        // A pointer cursor needs a hit test, which is only free when the features are in the browser.
        map.on('pointermove', function (event) {
            if (!event.dragging && !state.measuring) {
                map.getTargetElement().style.cursor = warningLayer && map.hasFeatureAtPixel(event.pixel, { layerFilter: function (l) { return l === warningLayer; } }) ? 'pointer' : '';
            }
        });

        if (gpu) {
            window.addEventListener('error', function (event) {
                if (/webgl|shader/i.test(event.message || '')) { dropGpu(); }
            });
        }
    }

    function canvasWarningLayer(source) {
        return new ol.layer.Vector({ source: source, style: warningStyle, updateWhileInteracting: false, renderOrder: largerFirst });
    }

    function largerFirst(a, b) {
        return drawSize(b) - drawSize(a);
    }

    function uploadStyle(feature) {
        var color = SEVERITY_COLORS[feature.get('severity')] || SEVERITY_COLORS.INFO;
        var key = 'upload' + color + feature.getGeometry().getType();
        if (styleCache[key]) { return styleCache[key]; }
        var style = [
            new ol.style.Style({ stroke: new ol.style.Stroke({ color: CASING, width: 4 }) }),
            new ol.style.Style({
                stroke: new ol.style.Stroke({ color: color, width: 2.5, lineDash: [8, 5] }),
                fill: new ol.style.Fill({ color: ol.color.asString(ol.color.asArray(color).slice(0, 3).concat(0.14)) }),
                image: new ol.style.Circle({ radius: 6, fill: new ol.style.Fill({ color: ol.color.asString(ol.color.asArray(color).slice(0, 3).concat(0.35)) }),
                    stroke: new ol.style.Stroke({ color: color, width: 2.5 }) })
            })
        ];
        styleCache[key] = style;
        return style;
    }

    /** A layer whose graphics context is gone can fail while cleaning up, which must not stop the move to ordinary drawing. */
    function disposeLostLayer(layer) {
        try {
            layer.dispose();
        } catch (e) {
            console.warn('Ignored while removing a graphics card layer:', e);
        }
    }

    /** The graphics card failed, so everything moves to ordinary drawing without losing the view or the warnings. */
    function dropGpu() {
        if (!state.gpu) { return; }
        state.gpu = false;
        var layers = map.getLayers();
        function swap(from, to) {
            layers.setAt(layers.getArray().indexOf(from), to);
            disposeLostLayer(from);
        }
        var imagery = new ol.layer.Tile({
            preload: 1,
            source: imageryLayer.getSource(),
            extent: imageryLayer.getExtent(),
            minZoom: imageryLayer.getMinZoom()
        });
        swap(imageryLayer, imagery);
        imageryLayer = imagery;
        shapeLayers.forEach(function (shape) {
            var layer = new ol.layer.Vector({ source: shape.source, style: shape.style, zIndex: shape.zIndex, renderOrder: shape.upload ? largerFirst : undefined });
            swap(shape.layer, layer);
            shape.layer = layer;
        });
        if (serverLayer) {
            layers.remove(warningLayer);
            disposeLostLayer(warningLayer);
            warningLayer = null;
        } else {
            var canvas = canvasWarningLayer(warningLayer.getSource());
            swap(warningLayer, canvas);
            warningLayer = canvas;
        }
        setWarningOpacity(Number($('opacity').value));
        $('useGpu').checked = false;
        toast('The graphics card stopped responding, so the map switched to ordinary drawing. Reload the page to try the card again.', 'error');
        renderLayerMode(false);
        refreshWarningLayer();
        drawModeHooks.forEach(function (hook) { hook(); });
    }

    var drawModeHooks = [];
    /** 'gpu', 'server' (GeoServer) or 'browser': how everything on the chart is drawn at the moment. */
    function drawMode() { return state.gpu ? 'gpu' : state.wms && serverLayer ? 'server' : 'browser'; }

    /** GeoServer failed, so the warnings are drawn in the browser from here on. */
    function dropGeoServer() {
        if (!serverLayer) { return; }
        map.removeLayer(serverLayer);
        serverLayer = null;
        state.wms = false;
        if (!warningLayer) {
            warningLayer = canvasWarningLayer(new ol.source.Vector());
            map.getLayers().insertAt(1, warningLayer);
        }
        setWarningOpacity(Number($('opacity').value));
        toast('GeoServer is not answering, so warnings are now drawn directly in the browser.', 'error');
        renderLayerMode(false);
        refreshWarningLayer();
        drawModeHooks.forEach(function (hook) { hook(); });
    }

    function wrapLon(lon) {
        var value = lon;
        while (value > 180) { value -= 360; }
        while (value < -180) { value += 360; }
        return value;
    }

    // ---- Base map: exactly one at a time ----

    var imageryLayer = null;
    var imageBaseLayer = null;
    var vectorBaseLayer = null;
    /** Vector maps stay sharp when enlarged, so the view may go this far past the file's own detail. */
    var VECTOR_OVERZOOM = 6;

    function isVectorMap(info) {
        return !!info && info.format === 'VECTOR';
    }

    function isImageMap(info) {
        return !!info && info.format === 'IMAGE';
    }

    /** The layer that shows a map: vector tiles, a single picture, or picture tiles. */
    function baseLayerFor(info) {
        return isVectorMap(info) ? vectorBaseLayer : isImageMap(info) ? imageBaseLayer : imageryLayer;
    }

    function activeMap() {
        return state.maps.find(function (m) { return m.id === state.activeMapId; }) || null;
    }

    /** The view zoom at which a tile of zoom z shows at its true size. A 512 px tile sits one level above a 256 px one. */
    function viewZoomFor(info, z) {
        return z + Math.log2(info.tileSize / 256);
    }

    function crossesDateLine(info) {
        return info.bounds[0] > info.bounds[2];
    }

    function coversWholeWorld(info) {
        return info.bounds[2] - info.bounds[0] >= 350;
    }

    function mapExtent(info) {
        var b = info.bounds;
        return ol.proj.transformExtent([b[0], Math.max(b[1], -85), b[2], Math.min(b[3], 85)], 'EPSG:4326', 'EPSG:3857');
    }

    /** The loaded map's area for the server, or nothing when it has no edges to apply. */
    function mapBoundsParam() {
        var info = activeMap();
        return info && !crossesDateLine(info) && !coversWholeWorld(info) ? info.bounds.join(',') : '';
    }

    /** Whether a [west, south, east, north] box touches the loaded map. */
    function insideLoadedMap(box) {
        var info = activeMap();
        if (!info || !box || crossesDateLine(info) || coversWholeWorld(info)) { return true; }
        var b = info.bounds;
        return box[0] <= b[2] && box[2] >= b[0] && box[1] <= b[3] && box[3] >= b[1];
    }

    function viewOutsideMap(info) {
        var b = info.bounds;
        if (crossesDateLine(info)) { return false; }
        var view = ol.proj.transformExtent(map.getView().calculateExtent(map.getSize()), 'EPSG:3857', 'EPSG:4326');
        return view[2] < b[0] || view[0] > b[2] || view[3] < b[1] || view[1] > b[3];
    }

    function belowMapZoom(info) {
        return map.getView().getZoom() <= baseLayerFor(info).getMinZoom();
    }

    /** Every map opens at this zoom, centred on its own area. */
    var MAP_START_ZOOM = 2;
    var EARTH_CIRCUMFERENCE_M = 40075016.686;
    /** A map whose lowest-zoom tiles over its area number no more than this is drawn even when the view is further out. */
    var MAX_TILES_WHEN_ZOOMED_OUT = 256;

    /** The middle of the map's area, also for an area that crosses the date line. */
    function mapCenter(info) {
        var b = info.bounds;
        var east = b[2] < b[0] ? b[2] + 360 : b[2];
        var x = ol.proj.fromLonLat([wrapLon((b[0] + east) / 2), 0])[0];
        var south = ol.proj.fromLonLat([0, Math.max(b[1], -85)])[1];
        var north = ol.proj.fromLonLat([0, Math.min(b[3], 85)])[1];
        return [x, (south + north) / 2];
    }

    function showMapStart(info, animate) {
        var view = map.getView();
        var center = info ? mapCenter(info) : ol.proj.fromLonLat(HOME.center);
        if (animate) {
            view.animate({ center: center, zoom: MAP_START_ZOOM, duration: 400 });
        } else {
            view.setCenter(center);
            view.setZoom(MAP_START_ZOOM);
        }
    }

    /** How many of the map's lowest-zoom tiles cover its area. */
    function tilesAtLowestZoom(info) {
        var b = info.bounds;
        var tile = EARTH_CIRCUMFERENCE_M / Math.pow(2, info.minZoom);
        var width = ((b[2] < b[0] ? b[2] + 360 : b[2]) - b[0]) / 360 * EARTH_CIRCUMFERENCE_M;
        var height = ol.proj.fromLonLat([0, Math.min(b[3], 85)])[1] - ol.proj.fromLonLat([0, Math.max(b[1], -85)])[1];
        return (Math.ceil(width / tile) + 1) * (Math.ceil(height / tile) + 1);
    }

    /**
     * Loads one map in place of the current one. Its tile grid, zoom limits and area all come from the
     * file. It is clipped to that area, since low-zoom tiles often span far more than the map really covers.
     */
    function loadMap(id, moveToIt) {
        // Loading a map starts clean: warnings return only through a filter, a search or an upload.
        if (moveToIt) {
            state.showAll = false;
            state.uploadWarnings = [];
            if (!$('detail').hidden) { closeDetail(); }
        }
        state.activeMapId = id || null;
        storedSet('navnotam.map', id || 'none');
        var info = activeMap();
        imageryLayer.setSource(null);
        imageryLayer.setExtent(undefined);
        imageBaseLayer.setSource(null);
        imageBaseLayer.setVisible(false);
        vectorBaseLayer.setSource(null);
        vectorBaseLayer.setVisible(false);
        if (info) {
            var url = 'maps/' + encodeURIComponent(info.id) + '/{z}/{x}/{y}';
            var layer = baseLayerFor(info);
            if (isVectorMap(info)) {
                vectorBaseLayer.setSource(NavVectorBasemap.createSource(url, info));
                vectorBaseLayer.setVisible(true);
            } else if (isImageMap(info)) {
                imageBaseLayer.setSource(new ol.source.ImageStatic({
                    url: 'maps/' + encodeURIComponent(info.id) + '/image',
                    imageExtent: info.imageExtent,
                    projection: info.projection
                }));
                imageBaseLayer.setVisible(true);
            } else {
                imageryLayer.setSource(new ol.source.XYZ({
                    url: url,
                    tileSize: info.tileSize,
                    minZoom: info.minZoom,
                    maxZoom: info.maxZoom,
                    transition: 150
                }));
            }
            layer.setExtent(crossesDateLine(info) || coversWholeWorld(info) ? undefined : mapExtent(info));
            // Further out than its lowest zoom, a large map would need a huge number of tiles, so it waits until the
            // view is close enough. A small map needs only a few, so it shows at any distance, including the start view.
            layer.setMinZoom(isImageMap(info) || tilesAtLowestZoom(info) <= MAX_TILES_WHEN_ZOOMED_OUT ? -Infinity : viewZoomFor(info, info.minZoom) - 1);
            // Allow some magnification past the file's own detail, and more for shapes than for pictures.
            map.getView().setMaxZoom(Math.max(14, viewZoomFor(info, info.maxZoom) + (isVectorMap(info) ? VECTOR_OVERZOOM : 3)));
        }
        renderMapList();
        if (moveToIt && info) { showMapStart(info, true); }
        updateCoverageNotice();
        if (map) { applyFilters(); }
        if (currentWarning) {
            drawSelection(currentWarning, true);
            renderDetail(currentWarning);
        }
    }

    /** Frames the map's area, but never further out than the zoom levels the file actually has. */
    function showWholeMap(info) {
        var view = map.getView();
        var extent = mapExtent(info);
        var fitted = view.getZoomForResolution(view.getResolutionForExtent(extent, map.getSize()));
        var zoom = Math.min(Math.max(fitted - 0.2, viewZoomFor(info, info.minZoom)), viewZoomFor(info, info.maxZoom) + 1);
        view.animate({ center: ol.extent.getCenter(extent), zoom: zoom, duration: 400 });
    }

    function hemisphere(value, positive, negative) {
        return Math.abs(value).toFixed(1) + '°' + (value >= 0 ? positive : negative);
    }

    function coverageText(info) {
        var b = info.bounds;
        return hemisphere(b[0], 'E', 'W') + ' to ' + hemisphere(b[2], 'E', 'W') + ', ' + hemisphere(b[1], 'N', 'S') + ' to ' + hemisphere(b[3], 'N', 'S');
    }

    function formatBytes(bytes) {
        if (bytes >= 1073741824) { return (bytes / 1073741824).toFixed(1) + ' GB'; }
        if (bytes >= 1048576) { return (bytes / 1048576).toFixed(1) + ' MB'; }
        return Math.max(1, Math.round(bytes / 1024)) + ' KB';
    }

    /** The file name, because export tools often write the same internal name into every file. */
    function mapLabel(info) {
        return info.filename.replace(/\.(mbtiles|pmtiles|png|jpe?g)$/i, '');
    }

    function containerLabel(info) {
        return ({ MBTILES: 'MBTiles, ', PMTILES: 'PMTiles, ', FOLDER: 'Tile folder, ', IMAGE: '' })[info.container] || '';
    }

    function renderMapList() {
        var box = $('mapList');
        box.textContent = '';
        var row = function (id, label, facts, info) {
            var radio = el('input', { type: 'radio', name: 'baseMap', id: 'map-' + (id || 'none'), onchange: function () { loadMap(id, true); } });
            radio.checked = state.activeMapId === id;
            box.appendChild(el('div', { 'class': 'map-item' + (radio.checked ? ' on' : '') }, [
                radio,
                el('div', {}, [
                    el('label', { 'class': 'map-name', 'for': 'map-' + (id || 'none'), text: label }),
                    facts ? el('div', { 'class': 'map-facts', text: facts }) : null,
                    info && radio.checked ? el('button', { type: 'button', 'class': 'link-btn', text: 'Zoom to this map', onclick: function () { showWholeMap(info); } }) : null
                ])
            ]));
        };
        state.maps.forEach(function (info) {
            row(info.id, mapLabel(info) + (info.id === state.defaultMap ? ' (default)' : ''),
                containerLabel(info) + (isImageMap(info)
                    ? 'single picture placed by its world file (' + info.projection + '), full detail at zoom ' + info.maxZoom
                    : isVectorMap(info)
                        ? 'vector, zoom ' + info.minZoom + ' to ' + info.maxZoom + ' (sharp to ' + (viewZoomFor(info, info.maxZoom) + VECTOR_OVERZOOM) + ')'
                        : 'zoom ' + info.minZoom + ' to ' + info.maxZoom + ', ' + info.tileSize + ' px ' + info.format)
                + ', ' + formatBytes(info.sizeBytes) + '. Covers ' + coverageText(info) + '.' + (info.note ? ' ' + info.note : ''), info);
        });
        row(null, 'No base map', 'Plain background, with every warning shown.', null);
    }

    function applyMapCatalog(catalog) {
        state.maps = catalog.maps;
        state.defaultMap = catalog.defaultMap;
        state.maxMapBytes = catalog.maxUploadBytes;
        $('mapsFolder').textContent = catalog.mapsFolder || '';
        var problems = $('mapProblems');
        problems.textContent = '';
        catalog.problems.forEach(function (p) {
            problems.appendChild(el('div', { 'class': 'map-problem', text: p.filename + ': ' + p.reason }));
        });
        renderMapList();
    }

    /** The browser's last choice if it still exists, otherwise the server's default. */
    function chooseInitialMap(catalog) {
        var stored = storedGet('navnotam.map');
        var known = catalog.maps.some(function (m) { return m.id === stored; });
        state.activeMapId = known ? stored : (stored === 'none' ? null : catalog.defaultMap);
        var chosen = state.activeMapId;
        loadMap(chosen, false);
        showMapStart(activeMap(), false);
    }

    function refreshMaps() {
        apiFetch(API + 'maps/refresh', { method: 'POST' }).then(readJson).then(function (catalog) {
            var before = state.activeMapId;
            applyMapCatalog(catalog);
            var stillThere = catalog.maps.some(function (m) { return m.id === before; });
            loadMap(stillThere ? before : catalog.defaultMap, false);
            toast(catalog.maps.length + ' map(s) available' + (catalog.problems.length ? ', ' + catalog.problems.length + ' could not be used' : ''),
                catalog.problems.length ? 'error' : 'success');
            if (catalog.problems.length) { $('mapProblems').closest('details').open = true; }
            document.dispatchEvent(new CustomEvent('navapp:maps-refreshed'));
        }).catch(reportUnlessAborted);
    }

    var mapUploadRequest = null;

    /** Sends the raw file with progress. A map can be many gigabytes, which a normal form upload could not take. */
    function uploadMap(file) {
        if (mapUploadRequest) { toast('Another map is still uploading.', 'error'); return; }
        openLayersPanel();
        showMapOnPhone();
        var sameFile = state.maps.find(function (m) { return m.filename === file.name.replace(/[^A-Za-z0-9._-]/g, '_') && m.sizeBytes === file.size; });
        if (sameFile) {
            loadMap(sameFile.id, true);
            toast('This map was already on the server, so it is now loaded.', 'success');
            return;
        }
        if (state.maxMapBytes && file.size > state.maxMapBytes) {
            toast('This map is over the ' + formatBytes(state.maxMapBytes) + ' upload limit. Copy it into the maps folder on the server instead.', 'error');
            $('mapsFolder').closest('details').open = true;
            return;
        }
        $('mapUpload').hidden = false;
        $('mapUploadName').textContent = file.name;
        $('mapUploadBar').value = 0;
        $('mapUploadText').textContent = 'Starting…';

        var xhr = new XMLHttpRequest();
        mapUploadRequest = xhr;
        var finish = function () {
            mapUploadRequest = null;
            $('mapUpload').hidden = true;
        };
        xhr.upload.onprogress = function (event) {
            if (!event.lengthComputable) { return; }
            var percent = event.loaded / event.total * 100;
            $('mapUploadBar').value = percent;
            $('mapUploadText').textContent = percent >= 100
                ? 'Checking the map…'
                : formatBytes(event.loaded) + ' of ' + formatBytes(event.total);
        };
        xhr.onload = function () {
            finish();
            var body = {};
            try { body = JSON.parse(xhr.responseText); } catch (e) { /* reported below */ }
            if (xhr.status === 401) { toSignIn(); return; }
            if (xhr.status < 200 || xhr.status >= 300) {
                toast(body.error || 'The map could not be added (' + xhr.status + ').', 'error');
                return;
            }
            applyMapCatalog(body);
            if (body.addedOverlay) {
                // Shapes go over the base map: the overlays list shows them, switched on.
                document.dispatchEvent(new CustomEvent('navapp:overlay-added', { detail: body.addedOverlay }));
                toast('Shapes added: ' + body.addedOverlay.name + ' (' + body.addedOverlay.features + ' ' + body.addedOverlay.shapes + ')', 'success');
                return;
            }
            loadMap(body.added.id, true);
            toast('Map loaded: ' + mapLabel(body.added), 'success');
        };
        xhr.onerror = function () {
            finish();
            toast('The upload stopped before it finished. Check the connection and try again.', 'error');
        };
        xhr.onabort = function () {
            finish();
            toast('Upload cancelled.');
        };
        xhr.open('POST', API + 'maps?name=' + encodeURIComponent(file.name));
        xhr.setRequestHeader('Content-Type', 'application/octet-stream');
        xhr.setRequestHeader('X-XSRF-TOKEN', csrfToken());
        xhr.send(file);
    }

    function openLayersPanel() {
        closePopovers();
        $('layersPanel').hidden = false;
        $('layersBtn').setAttribute('aria-expanded', 'true');
    }

    function updateCoverageNotice() {
        var notice = $('mapNotice');
        var info = activeMap();
        if (!state.maps.length) {
            notice.textContent = 'No base map loaded. Add a map under Layers.';
            notice.hidden = false;
            return;
        }
        if (!info) { notice.hidden = true; return; }
        if (viewOutsideMap(info)) {
            notice.textContent = '"' + mapLabel(info) + '" only covers ' + coverageText(info) + '. Use Zoom to this map under Layers.';
            notice.hidden = false;
        } else if (belowMapZoom(info)) {
            notice.textContent = '"' + mapLabel(info) + '" starts at a closer zoom. Zoom in to see it.';
            notice.hidden = false;
        } else {
            notice.hidden = true;
        }
    }

    // ---- Switching warnings and shapes on and off on the map ----

    var MAX_HIDDEN = 1000;

    function loadIdSet(key) {
        try { return JSON.parse(storedGet(key) || '[]').filter(Number.isInteger); } catch (e) { return []; }
    }

    function saveHidden() {
        storedSet('navnotam.hiddenWarnings', JSON.stringify(state.hiddenWarnings));
        storedSet('navnotam.hiddenAreas', JSON.stringify(state.hiddenAreas));
    }

    /** The map starts empty. Warnings appear once the viewer asks for them. */
    function warningsOnMap() {
        return state.showAll || state.uploadWarnings.length > 0 || state.onlyWarning !== null || activeFilterList().length > 0;
    }

    function renderMapScope() {
        var text = 'Map is empty. Filter, search or upload to show warnings.';
        var button = 'Show all';
        var action = function () { state.showAll = true; applyFilters(); };
        if (upload.warnings.length) {
            text = 'On the map: your files, not stored (' + upload.warnings.length + ' warnings, dashed outlines)';
            button = 'Clear';
            action = function () { clearUpload(true); };
        } else if (state.uploadWarnings.length) {
            text = 'On the map: your upload (' + state.uploadWarnings.length + ' warnings)';
            button = 'Clear';
            action = function () { state.uploadWarnings = []; applyFilters(); };
        } else if (state.showAll) {
            text = 'On the map: all warnings';
            button = 'Hide';
            action = function () { state.showAll = false; applyFilters(); };
        } else if (state.onlyWarning !== null) {
            text = 'On the map: one warning';
            button = '';
        } else if (activeFilterList().length) {
            text = 'On the map: warnings matching your filters';
            button = '';
        }
        $('mapScopeText').textContent = text;
        $('mapScopeBtn').textContent = button;
        $('mapScopeBtn').hidden = !button;
        $('mapScopeBtn').onclick = action;
        $('results').classList.toggle('map-empty', !warningsOnMap());
    }

    function addExclusions(params) {
        if (state.uploadWarnings.length) { params.set('onlyWarnings', state.uploadWarnings.join(',')); }
        if (mapBoundsParam()) { params.set('mapBounds', mapBoundsParam()); }
        if (state.onlyWarning) { params.set('onlyWarning', state.onlyWarning); }
        if (state.hiddenWarnings.length) { params.set('hideWarnings', state.hiddenWarnings.join(',')); }
        if (state.hiddenAreas.length) { params.set('hideAreas', state.hiddenAreas.join(',')); }
        return params;
    }

    function hiddenChanged() {
        saveHidden();
        renderHiddenBar();
        refreshWarningLayer();
        document.querySelectorAll('.card-wrap').forEach(function (wrap) { paintEye(wrap, Number(wrap.dataset.warning)); });
        if (currentWarning) {
            drawSelection(currentWarning, true);
            renderDetail(currentWarning);
        }
    }

    function isWarningOff(id) {
        return state.hiddenWarnings.indexOf(id) >= 0 || (state.onlyWarning !== null && state.onlyWarning !== id);
    }

    function toggleWarningOnMap(id) {
        var index = state.hiddenWarnings.indexOf(id);
        if (index >= 0) {
            state.hiddenWarnings.splice(index, 1);
        } else {
            if (state.hiddenWarnings.length + state.hiddenAreas.length >= MAX_HIDDEN) {
                toast('Too many items are switched off. Use Show all on map, or narrow the filters instead.', 'error');
                return;
            }
            state.hiddenWarnings.push(id);
        }
        hiddenChanged();
    }

    function toggleAreaOnMap(id, on) {
        var index = state.hiddenAreas.indexOf(id);
        if (on && index >= 0) { state.hiddenAreas.splice(index, 1); }
        if (!on && index < 0) { state.hiddenAreas.push(id); }
        hiddenChanged();
    }

    function renderHiddenBar() {
        var parts = [];
        if (state.onlyWarning !== null) { parts.push('Showing one warning only'); }
        if (state.hiddenWarnings.length) { parts.push(state.hiddenWarnings.length + ' warning(s) off'); }
        if (state.hiddenAreas.length) { parts.push(state.hiddenAreas.length + ' area(s) off'); }
        $('hiddenText').textContent = parts.join(', ');
        $('hiddenBar').hidden = !parts.length;
    }

    function paintEye(wrap, id) {
        var off = isWarningOff(id);
        wrap.classList.toggle('off', off);
        var eye = wrap.querySelector('.eye');
        eye.textContent = '';
        eye.appendChild(icon(off ? 'eye-off' : 'eye'));
        eye.title = off ? 'Off on the map. Click to switch on.' : 'On the map. Click to switch off.';
        eye.setAttribute('aria-pressed', String(!off));
    }

    function wmsParams() {
        // Every filter key is always sent, so removing a filter also clears it from the layer.
        var p = addExclusions(filterParams());
        return {
            LAYERS: 'warnings',
            mapBounds: p.get('mapBounds') || '', onlyWarning: p.get('onlyWarning') || '', onlyWarnings: p.get('onlyWarnings') || '', hideWarnings: p.get('hideWarnings') || '', hideAreas: p.get('hideAreas') || '',
            type: p.get('type') || '', country: p.get('country') || '', severity: p.get('severity') || '',
            status: p.get('status') || '', category: p.get('category') || '', date: p.get('date') || '',
            from: p.get('from') || '', to: p.get('to') || '', q: p.get('q') || '', at: p.get('at') || ''
        };
    }

    var vectorRequest = null;

    function refreshWarningLayer() {
        renderMapScope();
        if (vectorRequest) { vectorRequest.abort(); vectorRequest = null; }
        if (!warningsOnMap()) {
            showWarningsFrom(null);
            if (warningLayer) { warningLayer.getSource().clear(true); }
            return;
        }
        if (!warningLayer) {
            drawOnServer();
            return;
        }
        vectorRequest = new AbortController();
        getJson(API + 'warnings/geojson?' + addExclusions(filterParams()), vectorRequest.signal).then(function (collection) {
            var features = largestFirst(new ol.format.GeoJSON().readFeatures(collection, { featureProjection: 'EPSG:3857' }));
            var complete = features.length < state.maxMapFeatures;
            var source = warningLayer.getSource();
            source.clear(true);
            if (!complete && serverLayer) {
                drawOnServer();
                return;
            }
            source.addFeatures(features);
            showWarningsFrom(warningLayer);
            renderLayerMode(false, complete);
        }).catch(function (error) {
            if (error.name !== 'AbortError' && serverLayer) {
                drawOnServer();
                return;
            }
            reportUnlessAborted(error);
        });
    }

    function drawOnServer() {
        serverLayer.getSource().updateParams(wmsParams());
        showWarningsFrom(serverLayer);
        renderLayerMode(true);
    }

    function showWarningsFrom(layer) {
        var on = $('layerWarnings').checked;
        if (warningLayer) { warningLayer.setVisible(on && layer === warningLayer); }
        if (serverLayer) { serverLayer.setVisible(on && layer === serverLayer); }
    }

    function setWarningOpacity(value) {
        if (warningLayer) { warningLayer.setOpacity(value); }
        if (serverLayer) { serverLayer.setOpacity(value); }
    }

    var gpuLabel = '';

    /** The bottom bar says what is really drawing, so a slow machine can be told from a missing graphics card. */
    function renderLayerMode(fromServer, complete) {
        var text = 'GeoServer offline, drawing directly';
        if (state.gpu) {
            text = fromServer
                ? 'Base map on the graphics card, warnings from GeoServer'
                : 'Drawn on the graphics card' + (gpuLabel ? ': ' + gpuLabel : '');
        } else if (state.wms) {
            text = 'Layer served by GeoServer';
        }
        if (complete === false) { text += '. Showing the ' + state.maxMapFeatures + ' most severe'; }
        $('layerMode').textContent = text;
    }

    function renderGpuOption(gpu) {
        var box = $('useGpu');
        box.checked = !!gpu;
        if (!gpu && storedGet('navnotam.gpu') !== 'off') {
            box.disabled = true;
            $('useGpuRow').title = 'This browser has no hardware graphics available. Turn on hardware acceleration in its settings.';
        }
    }

    /** Room the map should keep clear when fitting, because the detail panel covers its right side. */
    function fitPadding() {
        var detailOpen = !$('detail').hidden && window.innerWidth > 760;
        return [60, detailOpen ? 480 : 70, 60, 70];
    }

    /** Small shapes zoom in to fill the view. A lone point stays far enough out to show its surroundings. */
    function fitExtent(extent) {
        var isPoint = ol.extent.getWidth(extent) === 0 && ol.extent.getHeight(extent) === 0;
        map.getView().fit(extent, { padding: fitPadding(), maxZoom: isPoint ? 9 : 11, duration: 350 });
    }

    /**
     * Follows something that moves. On the graphics card the chart moves with it. Otherwise the chart stays still until it
     * nears the edge and then glides on: redrawing the whole chart, or asking GeoServer for a new picture, for every
     * step would be far too slow.
     */
    function keepInView(coordinate) {
        var view = map.getView();
        if (drawMode() === 'gpu') { view.setCenter(coordinate); return; }
        var size = map.getSize();
        var pixel = map.getPixelFromCoordinate(coordinate);
        if (view.getAnimating() || !size) { return; }
        var edge = 0.22;
        if (pixel && pixel[0] > size[0] * edge && pixel[0] < size[0] * (1 - edge) && pixel[1] > size[1] * edge && pixel[1] < size[1] * (1 - edge)) { return; }
        view.animate({ center: coordinate, duration: 500 });
    }

    /** Before something is played: a journey that is tiny on the chart, or out of sight, is brought into view. */
    function bringIntoView(extent) {
        var size = map.getSize();
        if (!size || ol.extent.isEmpty(extent)) { return; }
        var view = map.getView();
        var share = Math.max(ol.extent.getWidth(extent) / size[0], ol.extent.getHeight(extent) / size[1]) / view.getResolution();
        if (share > 0.25 && ol.extent.intersects(extent, view.calculateExtent(size))) { return; }
        view.cancelAnimations();
        view.fit(extent, { padding: fitPadding(), maxZoom: 11 });
    }

    function fitResults() {
        if (!warningsOnMap()) { toast('Nothing is on the map yet. Filter, search or upload first.'); return; }
        getJson(API + 'warnings/extent?' + addExclusions(filterParams())).then(function (box) {
            if (!box) { toast('The current results have no positions on this map.'); return; }
            fitExtent(ol.proj.transformExtent(box, 'EPSG:4326', 'EPSG:3857'));
            showMapOnPhone();
        }).catch(reportUnlessAborted);
    }

    var styleCache = {};

    function severityStyle(severity, shape, small) {
        var key = severity + shape + small;
        if (styleCache[key]) { return styleCache[key]; }
        var color = SEVERITY_COLORS[severity] || SEVERITY_COLORS.INFO;
        var style = shape === 'POINT'
            ? new ol.style.Style({
                image: new ol.style.Circle({
                    radius: small ? 3.5 : 5,
                    fill: new ol.style.Fill({ color: color }),
                    stroke: new ol.style.Stroke({ color: '#fff', width: 1 })
                })
            })
            : [new ol.style.Style({ stroke: new ol.style.Stroke({ color: CASING, width: 4 }) }),
                new ol.style.Style({
                    stroke: new ol.style.Stroke({ color: color, width: 2 }),
                    fill: new ol.style.Fill({ color: ol.color.asString(ol.color.asArray(color).slice(0, 3).concat(0.18)) })
                })];
        styleCache[key] = style;
        return style;
    }

    function warningStyle(feature) {
        return severityStyle(feature.get('severity'), feature.get('shape'), feature.get('locationSource') === 'AERODROME');
    }

    function manualStyle() {
        return new ol.style.Style({
            stroke: new ol.style.Stroke({ color: '#ff7a3d', width: 2, lineDash: [6, 4] }),
            fill: new ol.style.Fill({ color: 'rgba(255,122,61,.2)' }),
            image: new ol.style.Circle({ radius: 5, fill: new ol.style.Fill({ color: '#ff7a3d' }), stroke: new ol.style.Stroke({ color: '#fff', width: 1 }) })
        });
    }

    var previewShapeStyle = new ol.style.Style({
        stroke: new ol.style.Stroke({ color: '#7fdcff', width: 3 }),
        fill: new ol.style.Fill({ color: 'rgba(127,220,255,.15)' }),
        image: new ol.style.Circle({ radius: 8, stroke: new ol.style.Stroke({ color: '#7fdcff', width: 3 }) })
    });

    function previewStyle() { return previewShapeStyle; }

    function gotoStyle() {
        return new ol.style.Style({
            image: new ol.style.RegularShape({
                points: 4, radius: 13, radius2: 0, angle: 0,
                stroke: new ol.style.Stroke({ color: '#fff', width: 2 })
            })
        });
    }

    function selectedStyle(feature, resolution) {
        if (feature.get('areaLabel')) {
            if (feature.get('labelRoom') / resolution < 40) { return null; }
            return new ol.style.Style({
                text: new ol.style.Text({
                    text: feature.get('areaLabel'),
                    font: '700 13px "Segoe UI", sans-serif',
                    fill: new ol.style.Fill({ color: '#fff' }),
                    backgroundFill: new ol.style.Fill({ color: 'rgba(8,20,32,.85)' }),
                    padding: [2, 6, 2, 6]
                })
            });
        }
        if (feature.get('edgeLabel')) {
            // A label on an edge too short to hold it would only cover the shape.
            if (!$('edgeLabels').checked || feature.get('edgeLength') / resolution < 70) { return null; }
            return new ol.style.Style({
                text: new ol.style.Text({
                    text: feature.get('edgeLabel'),
                    rotation: feature.get('rotation'),
                    font: '600 11px Consolas, monospace',
                    fill: new ol.style.Fill({ color: '#fff' }),
                    backgroundFill: new ol.style.Fill({ color: 'rgba(8,20,32,.85)' }),
                    padding: [1, 4, 1, 4]
                })
            });
        }
        if (feature.get('vertex')) {
            return new ol.style.Style({
                image: new ol.style.Circle({ radius: 3.5, fill: new ol.style.Fill({ color: '#fff' }), stroke: new ol.style.Stroke({ color: '#111', width: 1 }) })
            });
        }
        return new ol.style.Style({
            stroke: new ol.style.Stroke({ color: '#ffffff', width: 3 }),
            fill: new ol.style.Fill({ color: 'rgba(255,255,255,.12)' }),
            image: new ol.style.Circle({ radius: 8, fill: new ol.style.Fill({ color: 'rgba(255,255,255,.3)' }), stroke: new ol.style.Stroke({ color: '#fff', width: 2 }) })
        });
    }

    // ---- Great circles: the shortest path over the Earth, as the server draws every edge ----

    var EARTH_RADIUS_NM = 3440.065;
    var GREAT_CIRCLE_STEP_NM = 10;

    function rad(d) { return d * Math.PI / 180; }
    function deg(r) { return r * 180 / Math.PI; }

    /** Distance in nautical miles between [lat, lon] positions (haversine). */
    function gcDistanceNm(a, b) {
        var dLat = rad(b[0] - a[0]);
        var dLon = rad(b[1] - a[1]);
        var h = Math.pow(Math.sin(dLat / 2), 2) + Math.cos(rad(a[0])) * Math.cos(rad(b[0])) * Math.pow(Math.sin(dLon / 2), 2);
        return 2 * EARTH_RADIUS_NM * Math.atan2(Math.sqrt(h), Math.sqrt(1 - h));
    }

    /** Initial true course from a to b, 0 to 360 degrees. */
    function gcBearing(a, b) {
        var lat1 = rad(a[0]);
        var lat2 = rad(b[0]);
        var dLon = rad(b[1] - a[1]);
        var y = Math.sin(dLon) * Math.cos(lat2);
        var x = Math.cos(lat1) * Math.sin(lat2) - Math.sin(lat1) * Math.cos(lat2) * Math.cos(dLon);
        return (deg(Math.atan2(y, x)) + 360) % 360;
    }

    /** The point a fraction f of the way from a to b along their great circle. */
    function gcPoint(a, b, f) {
        var p1 = rad(a[0]), l1 = rad(a[1]), p2 = rad(b[0]), l2 = rad(b[1]);
        var ax = Math.cos(p1) * Math.cos(l1), ay = Math.cos(p1) * Math.sin(l1), az = Math.sin(p1);
        var bx = Math.cos(p2) * Math.cos(l2), by = Math.cos(p2) * Math.sin(l2), bz = Math.sin(p2);
        var cx = ay * bz - az * by, cy = az * bx - ax * bz, cz = ax * by - ay * bx;
        var angle = Math.atan2(Math.sqrt(cx * cx + cy * cy + cz * cz), ax * bx + ay * by + az * bz);
        if (angle < 1e-12 || Math.PI - angle < 1e-9) {
            return [a[0] + (b[0] - a[0]) * f, a[1] + (b[1] - a[1]) * f];
        }
        var wa = Math.sin((1 - f) * angle) / Math.sin(angle);
        var wb = Math.sin(f * angle) / Math.sin(angle);
        var x = wa * ax + wb * bx, y = wa * ay + wb * by, z = wa * az + wb * bz;
        var lon = deg(Math.atan2(y, x));
        // Stay on the same side of the antimeridian as the start, so the path does not jump across the map.
        while (lon - a[1] > 180) { lon -= 360; }
        while (lon - a[1] < -180) { lon += 360; }
        return [deg(Math.atan2(z, Math.sqrt(x * x + y * y))), lon];
    }

    /** Map coordinates of the great circle from a to b, no more than GREAT_CIRCLE_STEP_NM apart. */
    function gcProjected(a, b) {
        var steps = Math.min(400, Math.max(1, Math.ceil(gcDistanceNm(a, b) / GREAT_CIRCLE_STEP_NM)));
        var out = [];
        for (var k = 0; k <= steps; k++) {
            var p = gcPoint(a, b, k / steps);
            out.push(ol.proj.fromLonLat([p[1], p[0]]));
        }
        return out;
    }

    function latLonOf(coordinate) {
        var lonLat = ol.proj.toLonLat(coordinate);
        return [lonLat[1], lonLat[0]];
    }

    /** A drawn ruler line, every segment along its great circle. */
    function greatCircleLine(coordinates) {
        var path = [coordinates[0]];
        for (var i = 1; i < coordinates.length; i++) {
            var leg = gcProjected(latLonOf(coordinates[i - 1]), latLonOf(coordinates[i]));
            // Each leg continues from where the last ended, so a ruler across the antimeridian stays one line.
            var shift = path[path.length - 1][0] - leg[0][0];
            for (var k = 1; k < leg.length; k++) { path.push([leg[k][0] + shift, leg[k][1]]); }
        }
        return new ol.geom.LineString(path);
    }

    function measureLabel(text, extra) {
        return new ol.style.Text(Object.assign({
            text: text,
            font: '600 11px Consolas, monospace',
            fill: new ol.style.Fill({ color: '#fff' }),
            backgroundFill: new ol.style.Fill({ color: 'rgba(8,20,32,.88)' }),
            padding: [2, 5, 2, 5],
            overflow: true
        }, extra || {}));
    }

    function threeDigits(degrees) {
        var value = Math.round(degrees * 10) / 10 % 360;
        var whole = Math.floor(value);
        return ('00' + whole).slice(-3) + '.' + Math.round((value - whole) * 10) % 10;
    }

    /** The ruler: each leg along its great circle, labelled with its length and true course, and the total. */
    function measureStyle(feature, resolution) {
        var geometry = feature.getGeometry();
        var styles = [new ol.style.Style({
            image: new ol.style.Circle({ radius: 4, fill: new ol.style.Fill({ color: '#4db5e8' }) })
        })];
        if (geometry.getType() !== 'LineString') { return styles; }
        var coordinates = geometry.getCoordinates();
        styles.push(new ol.style.Style({
            geometry: function () { return greatCircleLine(coordinates); },
            stroke: new ol.style.Stroke({ color: '#4db5e8', width: 2.5, lineDash: [8, 5] })
        }));
        styles.push(new ol.style.Style({
            geometry: new ol.geom.MultiPoint(coordinates),
            image: new ol.style.Circle({ radius: 4, fill: new ol.style.Fill({ color: '#4db5e8' }), stroke: new ol.style.Stroke({ color: '#fff', width: 1 }) })
        }));
        for (var i = 1; i < coordinates.length; i++) {
            var a = latLonOf(coordinates[i - 1]);
            var b = latLonOf(coordinates[i]);
            var nm = gcDistanceNm(a, b);
            var pixels = Math.hypot(coordinates[i][0] - coordinates[i - 1][0], coordinates[i][1] - coordinates[i - 1][1]) / resolution;
            if (nm < 0.005 || pixels < 24) { continue; }
            var middle = gcPoint(a, b, 0.5);
            styles.push(new ol.style.Style({
                geometry: new ol.geom.Point(ol.proj.fromLonLat([middle[1], middle[0]])),
                text: measureLabel(nm.toFixed(2) + ' NM  ' + threeDigits(gcBearing(a, b)) + '°T', { offsetY: -13 })
            }));
        }
        if (coordinates.length > 2 || (coordinates.length === 2 && measureTotalNm(coordinates) >= 0.005)) {
            styles.push(new ol.style.Style({
                geometry: new ol.geom.Point(coordinates[coordinates.length - 1]),
                text: measureLabel('Total ' + measureTotalNm(coordinates).toFixed(2) + ' NM', { offsetY: 15 })
            }));
        }
        return styles;
    }

    function measureTotalNm(coordinates) {
        var total = 0;
        for (var i = 1; i < coordinates.length; i++) { total += gcDistanceNm(latLonOf(coordinates[i - 1]), latLonOf(coordinates[i])); }
        return total;
    }

    function lengthText(geometry) {
        var coordinates = geometry.getCoordinates();
        var nm = measureTotalNm(coordinates);
        var legs = 0;
        for (var i = 1; i < coordinates.length; i++) {
            if (gcDistanceNm(latLonOf(coordinates[i - 1]), latLonOf(coordinates[i])) >= 0.005) { legs++; }
        }
        return 'Total ' + nm.toFixed(2) + ' NM  ' + (nm * 1.852).toFixed(2) + ' km' + (legs > 1 ? '  ·  ' + legs + ' legs' : '')
            + '  ·  great-circle distance';
    }

    function setMeasuring(on) {
        state.measuring = on;
        $('measureBtn').classList.toggle('active', on);
        $('measureBar').hidden = !on;
        map.getTargetElement().style.cursor = '';
        if (on) {
            closePopovers();
            closePopup();
            measureSource.clear();
            $('measureText').textContent = 'Click to add points. Double-click to finish.';
            drawInteraction = new ol.interaction.Draw({ source: measureSource, type: 'LineString', style: measureStyle, stopClick: true });
            drawInteraction.on('drawstart', function (event) {
                measureSource.clear();
                event.feature.getGeometry().on('change', function (change) {
                    $('measureText').textContent = lengthText(change.target);
                });
            });
            map.addInteraction(drawInteraction);
            showMapOnPhone();
        } else {
            if (drawInteraction) { map.removeInteraction(drawInteraction); }
            drawInteraction = null;
            measureSource.clear();
        }
    }

    // ---- Selecting warnings ----

    var detailCache = {};

    function fetchDetail(id) {
        if (!detailCache[id]) {
            detailCache[id] = getJson(API + 'warnings/' + id).catch(function (error) {
                delete detailCache[id];
                throw error;
            });
        }
        return detailCache[id];
    }

    var previewTimer = null;

    function previewWarning(id) {
        clearTimeout(previewTimer);
        previewTimer = setTimeout(function () {
            if (id === state.selectedId) { return; }
            fetchDetail(id).then(function (warning) {
                previewSource.clear();
                var format = new ol.format.GeoJSON();
                warning.areas.filter(areaInsideMap).forEach(function (area) {
                    previewSource.addFeature(format.readFeature(JSON.parse(area.geometry), { featureProjection: 'EPSG:3857' }));
                });
            }).catch(function () { /* a preview is only a convenience */ });
        }, 120);
    }

    function clearPreview() {
        clearTimeout(previewTimer);
        previewSource.clear();
    }

    /** Other parts of the page (the route planner) may take a click on the map before it selects warnings. */
    var mapClickHooks = [];
    var pageHooks = [];

    function onMapClick(event) {
        if (state.measuring) { return; }
        for (var i = 0; i < mapClickHooks.length; i++) {
            if (mapClickHooks[i](event)) { return; }
        }
        closePopovers();
        if (showUploadHits(event)) { return; }
        if (!warningsOnMap()) { closePopup(); return; }
        var lonLat = ol.proj.toLonLat(event.coordinate);
        // 8 pixels of tolerance, expressed in degrees at the current zoom.
        var resolution = ol.proj.getPointResolution('EPSG:3857', map.getView().getResolution(), event.coordinate);
        var tolerance = Math.max(resolution * 8 / 111320, 0.0005);
        var params = addExclusions(filterParams());
        params.set('lon', wrapLon(lonLat[0]));
        params.set('lat', lonLat[1]);
        params.set('tolerance', tolerance);
        getJson(API + 'warnings/at?' + params).then(function (items) {
            if (!items.length) { closePopup(); return; }
            if (items.length === 1) { closePopup(); selectWarning(items[0].id, true); return; }
            var box = $('popup');
            box.textContent = '';
            box.appendChild(el('h3', { text: items.length + ' warnings here' }));
            items.forEach(function (item) { box.appendChild(warningCard(item)); });
            box.hidden = false;
            popupOverlay.setPosition(event.coordinate);
        }).catch(reportUnlessAborted);
    }

    function closePopup() {
        $('popup').hidden = true;
        popupOverlay.setPosition(undefined);
    }

    function selectWarning(id, keepView) {
        closePopup();
        clearPreview();
        state.selectedId = id;
        document.querySelectorAll('.card.selected').forEach(function (c) { c.classList.remove('selected'); });
        var card = document.querySelector('#resultItems .card[data-id="' + id + '"]');
        if (card) {
            card.classList.add('selected');
            card.scrollIntoView({ block: 'nearest' });
        }
        fetchDetail(id).then(function (warning) {
            renderDetail(warning);
            drawSelection(warning, keepView);
        }).catch(reportUnlessAborted);
    }

    /** Square kilometres, with precision that suits the size. */
    function formatArea(km2) {
        var value = Number(km2);
        var digits = value >= 100 ? 0 : (value >= 1 ? 1 : 3);
        return value.toLocaleString(undefined, { minimumFractionDigits: digits, maximumFractionDigits: digits }) + ' km²';
    }

    function areaInsideMap(area) {
        var geometry = new ol.format.GeoJSON().readGeometry(JSON.parse(area.geometry));
        var e = geometry.getExtent();
        return insideLoadedMap([e[0], e[1], e[2], e[3]]);
    }

    function clearSelection() {
        selectedSource.clear();
        selectedShapeSource.clear();
    }

    function selectionExtent() {
        var extent = ol.extent.createEmpty();
        selectedSource.getFeatures().concat(selectedShapeSource === selectedSource ? [] : selectedShapeSource.getFeatures()).forEach(function (feature) {
            ol.extent.extend(extent, feature.getGeometry().getExtent());
        });
        return extent;
    }

    function drawSelection(warning, keepView) {
        clearSelection();
        var format = new ol.format.GeoJSON();
        if (isWarningOff(warning.id)) { return; }
        var visible = warning.areas.filter(function (area) { return state.hiddenAreas.indexOf(area.id) < 0 && areaInsideMap(area); });
        visible.forEach(function (area) {
            var feature = format.readFeature(JSON.parse(area.geometry), { featureProjection: 'EPSG:3857' });
            selectedShapeSource.addFeature(feature);
            addVertexAndEdgeFeatures(area);
            if (area.areaKm2) {
                var box = feature.getGeometry().getExtent();
                selectedSource.addFeature(new ol.Feature({
                    geometry: new ol.geom.Point(ol.extent.getCenter(box)),
                    areaLabel: formatArea(area.areaKm2),
                    labelRoom: Math.min(ol.extent.getWidth(box), ol.extent.getHeight(box))
                }));
            }
        });
        if (!keepView && visible.length) { fitExtent(selectionExtent()); }
    }

    function addVertexAndEdgeFeatures(area) {
        if (area.shape !== 'POLYGON' && area.shape !== 'LINE') { return; }
        var vertices = JSON.parse(area.vertices);
        var count = area.shape === 'POLYGON' ? vertices.length : vertices.length - 1;
        vertices.forEach(function (v) {
            selectedSource.addFeature(new ol.Feature({ geometry: new ol.geom.Point(ol.proj.fromLonLat([v[1], v[0]])), vertex: true }));
        });
        // Arcs interpolate many short edges, and labelling each of them would only add clutter.
        if (count > 24) { return; }
        // Edges are drawn along great circles, except a band of latitudes, which the server leaves with its
        // corners only. The label then sits on the drawn edge: on the curve's middle, turned along it.
        var curved = geometryPointCount(area.geometry) > vertices.length + 1;
        for (var i = 0; i < count; i++) {
            var a = vertices[i];
            var b = vertices[(i + 1) % vertices.length];
            var pa = ol.proj.fromLonLat([a[1], a[0]]);
            var pb = ol.proj.fromLonLat([b[1], b[0]]);
            var middle = curved ? gcPoint(a, b, 0.5) : [(a[0] + b[0]) / 2, (a[1] + b[1]) / 2];
            var before = curved ? gcPoint(a, b, 0.49) : a;
            var after = curved ? gcPoint(a, b, 0.51) : b;
            var p1 = ol.proj.fromLonLat([before[1], before[0]]);
            var p2 = ol.proj.fromLonLat([after[1], after[0]]);
            var angle = Math.atan2(p2[1] - p1[1], p2[0] - p1[0]);
            if (angle > Math.PI / 2) { angle -= Math.PI; }
            if (angle < -Math.PI / 2) { angle += Math.PI; }
            var nm = curved ? gcDistanceNm(a, b) : alongParallelNm(a, b);
            selectedSource.addFeature(new ol.Feature({
                geometry: new ol.geom.Point(curved ? ol.proj.fromLonLat([middle[1], middle[0]]) : [(pa[0] + pb[0]) / 2, (pa[1] + pb[1]) / 2]),
                edgeLabel: nm.toFixed(1) + ' NM',
                edgeLength: Math.hypot(pb[0] - pa[0], pb[1] - pa[1]),
                rotation: -angle
            }));
        }
    }

    function geometryPointCount(geometryJson) {
        var count = 0;
        (function walk(value) {
            if (typeof value[0] === 'number') { count++; return; }
            for (var i = 0; i < value.length; i++) { walk(value[i]); }
        }(JSON.parse(geometryJson).coordinates || []));
        return count;
    }

    /** Length of an edge of a latitude band: along the parallel when both ends share a latitude. */
    function alongParallelNm(a, b) {
        if (Math.abs(a[0] - b[0]) < 1e-9) {
            var dLon = Math.abs(b[1] - a[1]) % 360;
            return EARTH_RADIUS_NM * Math.cos(rad(a[0])) * rad(Math.min(dLon, 360 - dLon));
        }
        return gcDistanceNm(a, b);
    }

    function closeDetail() {
        $('detail').hidden = true;
        $('mapWrap').classList.remove('detail-open');
        clearSelection();
        state.selectedId = null;
        currentWarning = null;
        document.querySelectorAll('.card.selected').forEach(function (c) { c.classList.remove('selected'); });
    }

    /** Steps through the result list. The list's own scrolling loads more pages as it nears the end. */
    function stepSelection(direction) {
        var cards = Array.prototype.slice.call(document.querySelectorAll('#resultItems .card'));
        if (!cards.length) { return; }
        var index = cards.findIndex(function (c) { return Number(c.dataset.id) === state.selectedId; });
        var next = index < 0 ? 0 : index + direction;
        if (next >= 0 && next < cards.length) { selectWarning(Number(cards[next].dataset.id)); }
    }

    function kvRow(list, key, value) {
        if (value === null || value === undefined || value === '') { return; }
        list.appendChild(el('dt', { text: key }));
        list.appendChild(el('dd', { text: String(value) }));
    }

    var currentWarning = null;

    function allPositionsText(w) {
        return w.areas.map(function (area, index) {
            var heading = (area.label ? 'Area ' + area.label : 'Area ' + (index + 1)) + (area.radiusNm ? ' (radius ' + Number(area.radiusNm).toFixed(1) + ' NM)' : '');
            var lines = JSON.parse(area.vertices).map(function (v) { return formatPosition(v[0], v[1]); });
            return heading + '\n' + lines.join('\n');
        }).join('\n\n');
    }

    function actionButton(iconName, text, onclick) {
        return el('button', { type: 'button', 'class': 'action', onclick: onclick }, [icon(iconName), el('span', { text: text })]);
    }

    function renderDetail(w) {
        currentWarning = w;
        $('detailTitle').textContent = w.identifier;

        var actions = $('detailActions');
        actions.textContent = '';
        if (w.areas.length) {
            actions.appendChild(actionButton('fit', 'Zoom to', function () { fitExtent(selectionExtent()); showMapOnPhone(); }));
        }
        actions.appendChild(actionButton('copy', 'Copy text', function () { copyText(w.identifier + '\n' + w.body, 'Warning text'); }));
        if (w.areas.length) {
            actions.appendChild(actionButton('copy', 'Copy positions', function () { copyText(allPositionsText(w), 'Positions'); }));
        }
        if (w.sources.length) {
            actions.appendChild(actionButton('doc', 'Source', function () { showSource(w.sources[0]); }));
        }
        if (w.preview && w.storedId) {
            actions.appendChild(actionButton('doc', 'Stored version', function () { selectWarning(w.storedId); }));
        }
        if (w.areas.length && !w.preview) {
            var off = state.hiddenWarnings.indexOf(w.id) >= 0;
            actions.appendChild(actionButton(off ? 'eye' : 'eye-off', off ? 'Show on map' : 'Hide on map', function () { toggleWarningOnMap(w.id); }));
            var solo = state.onlyWarning === w.id;
            actions.appendChild(actionButton('eye', solo ? 'Show others too' : 'Only this', function () {
                state.onlyWarning = solo ? null : w.id;
                hiddenChanged();
            }));
        }

        var body = $('detailBody');
        body.textContent = '';
        body.scrollTop = 0;

        body.appendChild(el('div', { 'class': 'tags' }, [
            el('span', { 'class': 'badge ' + w.status, text: w.status }),
            el('span', { 'class': 'tag', title: 'Worked out from the wording. These documents do not publish a severity.' }, [
                el('i', { 'class': 'dot ' + w.severity.toLowerCase() }), el('span', { text: title(w.severity) + ' (derived)' })
            ]),
            el('span', { 'class': 'tag', text: CATEGORIES[w.category] || w.category }),
            w.preview ? el('span', { 'class': 'tag not-stored', text: STORE_ACTIONS[w.storeAction] || 'Not stored' }) : null
        ]));

        var kv = el('dl', { 'class': 'kv' });
        kvRow(kv, 'Type', w.type + (w.series && w.type === 'NOTAM' ? ', series ' + w.series : ''));
        kvRow(kv, 'NAVTEX', navtexText(w.navtexIds));
        kvRow(kv, 'Charts', w.charts);
        kvRow(kv, 'NAVAREA', w.navarea);
        kvRow(kv, 'Subject', w.subject);
        kvRow(kv, 'Place', w.place);
        kvRow(kv, 'General area', w.generalArea);
        kvRow(kv, 'Location', w.locationIcao);
        kvRow(kv, 'FIR / office', w.fir);
        kvRow(kv, 'Q code', w.qCode);
        kvRow(kv, 'Countries', (w.countries || []).map(function (c) { return state.countryNames[c] || c; }).join(', '));
        kvRow(kv, 'Issued', formatUtc(w.issuedAt));
        kvRow(kv, 'Valid from', formatUtc(w.validFrom));
        kvRow(kv, 'Valid to', w.permanent ? 'Permanent' : (formatUtc(w.validTo) + (w.validToEstimated ? ' (estimated)' : '')));
        kvRow(kv, 'Schedule', w.schedule);
        if (w.lowerLimit || w.upperLimit) { kvRow(kv, 'Limits', (w.lowerLimit || '?') + ' to ' + (w.upperLimit || '?')); }
        if (w.cancelledBy) { kvRow(kv, 'Cancelled by', w.cancelledBy + (w.cancelledAt ? ' on ' + formatUtc(w.cancelledAt) : '')); }
        kvRow(kv, 'Revision', w.revision > 1 ? w.revision : null);
        var totalKm2 = w.areas.reduce(function (sum, a) { return sum + (Number(a.areaKm2) || 0); }, 0);
        if (totalKm2) { kvRow(kv, 'Total area', formatArea(totalKm2)); }
        if (w.areas.length && !w.areas.some(areaInsideMap)) { kvRow(kv, 'On the map', 'Not shown: outside the loaded map'); }
        body.appendChild(kv);

        body.appendChild(el('div', {}, [
            el('h3', { 'class': 'section-title', text: 'Warning text' }),
            el('pre', { 'class': 'body-text', text: w.body })
        ]));

        var areas = el('div', {}, [el('h3', { 'class': 'section-title', text: 'Geometry (' + w.areas.length + ')' })]);
        if (!w.areas.length) {
            areas.appendChild(el('div', { 'class': 'muted', text: 'This warning gives no position, so it is not drawn on the map.' }));
        }
        // One labelled section can hold several rings, so repeated labels get a running letter.
        var labelUses = {};
        w.areas.forEach(function (area) { if (area.label) { labelUses[area.label] = (labelUses[area.label] || 0) + 1; } });
        var labelSeen = {};
        w.areas.forEach(function (area, index) {
            var suffix = '';
            if (area.label && labelUses[area.label] > 1) {
                labelSeen[area.label] = (labelSeen[area.label] || 0) + 1;
                suffix = String.fromCharCode(96 + labelSeen[area.label]);
            }
            areas.appendChild(areaBlock(area, index, suffix, w.areas.length <= 3, w.preview));
        });
        body.appendChild(areas);

        var sources = el('div', {}, [el('h3', { 'class': 'section-title', text: 'Found in (' + (w.preview ? 1 : w.sources.length) + ')' })]);
        if (w.preview) {
            sources.appendChild(el('div', { 'class': 'source-row' }, [el('span', { text: w.fileName + ' (your file, not stored)' })]));
        }
        w.sources.forEach(function (source) {
            sources.appendChild(el('div', { 'class': 'source-row' }, [
                el('span', { text: source.filename }),
                el('span', { 'class': 'doc-links' }, [
                    el('button', { type: 'button', 'class': 'link-btn', text: 'View', onclick: function () { showSource(source); } }),
                    source.hasOriginal ? el('a', { 'class': 'link-btn', text: 'Original', href: API + 'documents/' + source.documentId + '/original' }) : null
                ])
            ]));
        });
        body.appendChild(sources);

        if (w.revisions && w.revisions.length) {
            var revisions = el('div', {}, [el('h3', { 'class': 'section-title', text: 'Earlier versions' })]);
            w.revisions.forEach(function (revision) {
                revisions.appendChild(el('details', {}, [
                    el('summary', { text: 'Revision ' + revision.revision + ', replaced ' + formatUtc(revision.replacedAt) }),
                    el('pre', { 'class': 'body-text', text: revision.body })
                ]));
            });
            body.appendChild(revisions);
        }

        $('detail').hidden = false;
        $('mapWrap').classList.add('detail-open');
        showMapOnPhone();
    }

    /**
     * NAVTEX message identifiers B1B2B3B4: transmitter, subject and serial number. Station names are those of the
     * Indian coast, as the National Hydrographic Office lists them; other letters are shown as letters.
     */
    var NAVTEX_STATIONS = { H: 'Mumbai', J: 'Goa', L: 'Kochi', O: 'Chennai', Q: 'Visakhapatnam', S: 'Paradip', V: 'Port Blair' };
    var NAVTEX_SUBJECTS = {
        A: 'navigational warning', B: 'meteorological warning', C: 'ice report', D: 'search and rescue',
        E: 'meteorological forecast', F: 'pilot service', G: 'AIS', H: 'LORAN', J: 'satellite navigation',
        K: 'other navaid', L: 'navigational warning', T: 'test', Z: 'no message on hand'
    };

    function navtexText(ids) {
        if (!ids) { return null; }
        return ids.split(/\s+/).map(function (id) {
            var station = NAVTEX_STATIONS[id.charAt(0)];
            var subject = NAVTEX_SUBJECTS[id.charAt(1)];
            return id + ' (' + (station ? station : 'station ' + id.charAt(0)) + (subject ? ', ' + subject : '') + ' ' + id.slice(2) + ')';
        }).join(', ');
    }

    function areaBlock(area, index, suffix, open, preview) {
        var vertices = JSON.parse(area.vertices);
        var name = area.label ? 'Area ' + area.label + suffix : 'Area ' + (index + 1);
        var description = title(area.shape);
        if (area.radiusNm) { description += ', radius ' + Number(area.radiusNm).toFixed(1) + ' NM'; }
        if (area.shape === 'POLYGON' || area.shape === 'LINE') { description += ', ' + vertices.length + ' points'; }
        if (area.locationSource === 'AERODROME') { description += ', aerodrome reference position'; }
        if (area.locationSource === 'Q_LINE') { description += ', from the Q line'; }
        var block = el('details', { 'class': 'area-block' }, [
            el('summary', {}, [el('b', { text: name }), el('span', { text: ': ' + description })]),
            el('div', { 'class': 'vertices', text: vertices.map(function (v) { return formatPosition(v[0], v[1]); }).join('\n') })
        ]);
        if (area.note) { block.insertBefore(el('p', { 'class': 'notice-inline', text: area.note }), block.lastChild); }
        if (area.areaKm2) { block.querySelector('summary').appendChild(el('span', { 'class': 'area-size', text: 'Area ' + formatArea(area.areaKm2) })); }
        block.open = open;
        var on = el('input', { type: 'checkbox', title: 'Show this area on the map', 'aria-label': 'Show ' + name + ' on the map',
            onchange: function () { toggleAreaOnMap(area.id, on.checked); } });
        on.checked = state.hiddenAreas.indexOf(area.id) < 0;
        // Switching areas off is remembered by id, which only stored warnings have.
        if (preview) { on.hidden = true; }
        if (!areaInsideMap(area)) {
            on.disabled = true;
            on.checked = false;
            on.title = 'Outside the loaded map';
        }
        return el('div', { 'class': 'area-row' + (on.checked ? '' : ' off') }, [on, block]);
    }

    function showSource(source) {
        getJson(API + 'documents/' + source.documentId).then(function (doc) {
            openSourceView(doc, source.startOffset, source.endOffset);
        }).catch(reportUnlessAborted);
    }

    function openSourceView(doc, start, end) {
        $('sourceTitle').textContent = doc.filename;
        var pre = $('sourceText');
        pre.textContent = '';
        $('sourceDialog').showModal();
        if (start === undefined) {
            pre.textContent = doc.text;
            pre.scrollTop = 0;
            return;
        }
        var mark = el('mark', { text: doc.text.substring(start, end) });
        pre.appendChild(document.createTextNode(doc.text.substring(0, start)));
        pre.appendChild(mark);
        pre.appendChild(document.createTextNode(doc.text.substring(end)));
        mark.scrollIntoView({ block: 'center' });
    }

    // ---- Upload: everyone can read files and see them on the map; only an administrator can store them ----

    var UPLOAD_CONCURRENCY = 2;
    var STORE_ACTIONS = {
        NEW: 'Not in the database',
        UPDATE: 'Newer than the stored version',
        UNCHANGED: 'Already stored',
        OLDER: 'A newer version is stored'
    };
    var upload = { entries: [], warnings: [] };

    /** Runs one request per file, a few at a time, and calls done when all have answered. */
    function eachFile(files, work, done) {
        var queue = files.slice();
        var running = 0;
        function next() {
            while (running < UPLOAD_CONCURRENCY && queue.length) {
                running++;
                work(queue.shift()).finally(function () {
                    running--;
                    next();
                });
            }
            if (!running && !queue.length) { done(); }
        }
        next();
    }

    /** Files that can hold warnings, by name. Inside a folder, anything else is passed over and counted. */
    var DOCUMENT_FILE = /\.(pdf|docx|txt|text|msg|notam|navtex|nav|tlx|xml|gml|png|jpe?g|tiff?)$/i;
    var MAX_FOLDER_FILES = 2000;

    function pathOf(file) {
        return file.relativePath || file.webkitRelativePath || file.name;
    }

    /**
     * Administrators only: every warning file in a folder and its subfolders is read and shown, as for single files,
     * and can then be saved to the database in one go. Hidden and temporary files are left out.
     */
    function uploadFolder(files) {
        if (!state.isAdmin) {
            toast('Only an administrator can upload a whole folder.', 'error');
            return;
        }
        var all = Array.prototype.slice.call(files);
        var hidden = function (file) { return /(^|\/)[.~]/.test(pathOf(file)) || /^~\$/.test(file.name); };
        var usable = all.filter(function (file) { return !hidden(file) && DOCUMENT_FILE.test(file.name); });
        var skipped = all.length - usable.length;
        if (!usable.length) {
            toast('This folder holds no warning files (PDF, DOCX, text, S-124 or scanned pictures)' + (all.length ? ' (' + all.length + ' other files).' : '.'), 'error');
            return;
        }
        usable.sort(function (a, b) { return pathOf(a).localeCompare(pathOf(b), undefined, { numeric: true, sensitivity: 'base' }); });
        if (usable.length > MAX_FOLDER_FILES) {
            toast('This folder holds ' + usable.length + ' files. The first ' + MAX_FOLDER_FILES + ' are read; upload the rest separately.', 'error');
            skipped += usable.length - MAX_FOLDER_FILES;
            usable = usable.slice(0, MAX_FOLDER_FILES);
        }
        var folder = pathOf(usable[0]).split('/')[0];
        uploadFiles(usable, { folder: folder, skipped: skipped });
    }

    /** The files of a dropped folder, read entry by entry, each with its path inside the folder. */
    function filesOfEntries(entries) {
        var files = [];
        function walk(entry) {
            if (entry.isFile) {
                return new Promise(function (resolve) {
                    entry.file(function (file) {
                        try { file.relativePath = entry.fullPath.replace(/^\//, ''); } catch (e) { /* the name is enough */ }
                        files.push(file);
                        resolve();
                    }, function () { resolve(); });
                });
            }
            if (!entry.isDirectory) { return Promise.resolve(); }
            var reader = entry.createReader();
            // A directory reader returns its entries in batches, until an empty one.
            return new Promise(function (resolve) {
                var children = [];
                (function more() {
                    reader.readEntries(function (batch) {
                        if (!batch.length) {
                            Promise.all(children.map(walk)).then(resolve);
                            return;
                        }
                        children = children.concat(Array.prototype.slice.call(batch));
                        if (files.length + children.length > MAX_FOLDER_FILES * 5) { Promise.all(children.map(walk)).then(resolve); return; }
                        more();
                    }, function () { Promise.all(children.map(walk)).then(resolve); });
                }());
            });
        }
        return Promise.all(entries.map(walk)).then(function () { return files; });
    }

    function setUploadProgress(done, total, verb) {
        var bar = $('uploadProgress');
        bar.hidden = total < 2 || done >= total;
        bar.max = total;
        bar.value = done;
        $('uploadProgressText').hidden = bar.hidden;
        $('uploadProgressText').textContent = verb + ' ' + done + ' of ' + total + ' files…';
    }

    function uploadFiles(files, folderInfo) {
        // A map dropped or chosen with the documents goes to the map list, not the warning parser.
        var isMap = function (file) { return /\.(mbtiles|pmtiles)$/i.test(file.name); };
        var all = Array.prototype.slice.call(files);
        var mapFiles = all.filter(isMap);
        var documents = all.filter(function (file) { return !isMap(file); });
        if (mapFiles.length) {
            if (!state.isAdmin) {
                toast('Only an administrator can add maps.', 'error');
            } else {
                uploadMap(mapFiles[0]);
                if (mapFiles.length > 1) { toast('Maps are added one at a time, so only the first was started.'); }
            }
        }
        if (!documents.length) { return; }
        showPage('documents');
        clearUpload(false);
        $('uploadPanel').hidden = false;
        upload.folder = folderInfo || null;
        $('uploadHeading').textContent = folderInfo
            ? 'Folder ' + folderInfo.folder + ': ' + documents.length + ' file' + (documents.length === 1 ? '' : 's')
                + (folderInfo.skipped ? ' (' + folderInfo.skipped + ' other files left out)' : '')
            : 'Your files';
        var rows = $('uploadResults');
        upload.entries = documents.map(function (file) {
            var path = folderInfo ? pathOf(file) : null;
            var row = el('div', { 'class': 'upload-row' }, [el('b', { text: path || file.name }), el('span', { text: 'Waiting…' })]);
            rows.appendChild(row);
            return { file: file, path: path, row: row, result: null };
        });
        var read = 0;
        setUploadProgress(0, upload.entries.length, 'Reading');
        eachFile(upload.entries, function (entry) {
            entry.row.lastChild.textContent = 'Reading…';
            var form = new FormData();
            form.append('files', entry.file);
            return apiFetch(API + 'documents/preview', { method: 'POST', body: form }).then(readJson).then(function (results) {
                entry.result = results[0];
                showPreviewRow(entry.row, entry.result);
            }).catch(function (error) {
                if (error.name === 'AbortError') { return; }
                entry.row.classList.add('bad');
                entry.row.lastChild.textContent = error.message === 'Failed to fetch' ? 'Could not reach the server.' : error.message;
            }).finally(function () {
                setUploadProgress(++read, upload.entries.length, 'Reading');
            });
        }, showUpload);
    }

    function showPreviewRow(row, result) {
        var text = result.message || '';
        if (result.status === 'READY' || result.status === 'ALREADY_STORED') {
            text = result.found + ' warning' + (result.found === 1 ? '' : 's') + ': ' + result.newCount + ' not in the database, '
                + result.updateCount + ' newer than stored, ' + result.unchangedCount + ' already stored'
                + (result.status === 'ALREADY_STORED' ? '. This file is already in the database.' : '')
                + (result.message && result.status === 'READY' ? ' ' + result.message : '');
            row.classList.add('ok');
        } else {
            row.classList.add('bad');
        }
        row.lastChild.textContent = text;
    }

    /** Draws every warning read from the files, and lists them. Nothing here touches the database. */
    function showUpload() {
        upload.warnings = [];
        upload.entries.forEach(function (entry) {
            if (!entry.result) { return; }
            entry.result.warnings.forEach(function (w) {
                w.fileName = entry.result.filename;
                upload.warnings.push(w);
            });
        });
        drawUpload();
        renderUploadList();
        renderStoreButton();
        renderMapScope();
        var counts = { found: 0, fresh: 0 };
        upload.entries.forEach(function (entry) {
            if (entry.result) {
                counts.found += entry.result.found;
                counts.fresh += entry.result.newCount + entry.result.updateCount;
            }
        });
        toast(counts.found + ' warning' + (counts.found === 1 ? '' : 's') + ' read, ' + counts.fresh + ' not yet in the database. '
            + (state.isAdmin ? 'Nothing is stored until you choose Save to database.' : 'Nothing was stored.'), 'success');
        var extent = uploadSource.getExtent();
        if (!ol.extent.isEmpty(extent)) { fitExtent(extent); }
    }

    function drawUpload() {
        uploadSource.clear(true);
        var format = new ol.format.GeoJSON();
        var features = [];
        upload.warnings.forEach(function (w, index) {
            w.areas.forEach(function (area) {
                if (!areaInsideMap(area)) { return; }
                var feature = format.readFeature(JSON.parse(area.geometry), { featureProjection: 'EPSG:3857' });
                feature.set('severity', w.severity);
                feature.set('uploadIndex', index);
                features.push(feature);
            });
        });
        uploadSource.addFeatures(largestFirst(features));
    }

    function renderUploadList() {
        var list = $('uploadList');
        list.textContent = '';
        upload.warnings.forEach(function (w) {
            list.appendChild(el('button', {
                type: 'button',
                'class': 'card sev-' + w.severity,
                onclick: function () { selectUploadWarning(w); }
            }, [
                el('div', { 'class': 'card-top' }, [
                    el('span', { 'class': 'card-id', text: w.identifier }),
                    el('span', { 'class': 'badge store-' + w.storeAction, text: STORE_ACTIONS[w.storeAction] })
                ]),
                el('div', { 'class': 'card-meta', text: [w.place || w.locationName || w.generalArea || w.locationIcao || '', w.fileName,
                    w.areaCount ? (insideLoadedMap(w.extent) ? '' : 'Outside this map') : 'No position'].filter(Boolean).join(' · ') }),
                w.snippet ? el('div', { 'class': 'card-text', text: w.snippet }) : null
            ]));
        });
        $('clearUploadBtn').hidden = !upload.warnings.length && !upload.entries.length;
    }

    /** Only administrators see this, and only files with something new can be stored. */
    function renderStoreButton() {
        var button = $('storeUploadBtn');
        var storable = storableEntries();
        var changes = storable.reduce(function (sum, entry) { return sum + entry.result.newCount + entry.result.updateCount; }, 0);
        button.hidden = !state.isAdmin || !upload.entries.length;
        button.disabled = !changes;
        button.textContent = changes ? 'Save to database (' + changes + ' new or newer)' : 'Nothing new to save';
    }

    function storableEntries() {
        return upload.entries.filter(function (entry) {
            return entry.result && entry.result.status === 'READY' && entry.result.newCount + entry.result.updateCount > 0;
        });
    }

    function selectUploadWarning(w) {
        closePopup();
        clearPreview();
        state.selectedId = w.id;
        document.querySelectorAll('.card.selected').forEach(function (c) { c.classList.remove('selected'); });
        renderDetail(w);
        drawSelection(w, false);
    }

    /** A click on a shape from the files being looked at opens that warning, or lists them where several overlap. */
    function showUploadHits(event) {
        if (!upload.warnings.length) { return false; }
        var hits = [];
        map.forEachFeatureAtPixel(event.pixel, function (feature) {
            var index = feature.get('uploadIndex');
            if (index !== undefined && hits.indexOf(index) < 0) { hits.push(index); }
        }, { layerFilter: function (layer) { return layer.getSource() === uploadSource; }, hitTolerance: 4 });
        if (!hits.length) { return false; }
        if (hits.length === 1) {
            selectUploadWarning(upload.warnings[hits[0]]);
            return true;
        }
        var box = $('popup');
        box.textContent = '';
        box.appendChild(el('h3', { text: hits.length + ' warnings from your files here' }));
        hits.forEach(function (index) {
            var w = upload.warnings[index];
            box.appendChild(el('button', { type: 'button', 'class': 'card sev-' + w.severity, onclick: function () { selectUploadWarning(w); } }, [
                el('div', { 'class': 'card-top' }, [el('span', { 'class': 'card-id', text: w.identifier }), el('span', { 'class': 'badge ' + w.status, text: w.status })]),
                el('div', { 'class': 'card-meta', text: w.fileName })
            ]));
        });
        box.hidden = false;
        popupOverlay.setPosition(event.coordinate);
        return true;
    }

    function clearUpload(hidePanel) {
        upload.entries = [];
        upload.warnings = [];
        if (uploadSource) { uploadSource.clear(true); }
        $('uploadResults').textContent = '';
        $('uploadList').textContent = '';
        $('uploadProgress').hidden = true;
        $('uploadProgressText').hidden = true;
        $('storeUploadBtn').hidden = true;
        $('clearUploadBtn').hidden = true;
        $('showNew').hidden = true;
        if (hidePanel) { $('uploadPanel').hidden = true; }
        if (currentWarning && currentWarning.preview) { closeDetail(); }
        renderMapScope();
    }

    /**
     * Administrators only. The same files are sent again to be stored; the server reads them afresh and
     * applies its own duplicate checks, so nothing previewed here is trusted as it stands.
     */
    function storeUpload() {
        var entries = storableEntries();
        if (!state.isAdmin || !entries.length) { return; }
        $('storeUploadBtn').disabled = true;
        $('uploadHeading').textContent = 'Saving to the database';
        var totals = { created: 0, updated: 0, duplicates: 0, failed: 0, documents: [], mapLayer: null };
        var saved = 0;
        setUploadProgress(0, entries.length, 'Saving');
        eachFile(entries, function (entry) {
            entry.row.classList.remove('ok', 'bad');
            entry.row.lastChild.textContent = 'Saving…';
            var form = new FormData();
            form.append('files', entry.file);
            if (entry.path) { form.append('paths', entry.path); }
            return apiFetch(API + 'documents', { method: 'POST', body: form }).then(readJson).then(function (results) {
                var result = results[0];
                showStoreResult(entry.row, result);
                if (result.documentId) { totals.documents.push(result.documentId); }
                totals.created += result.created;
                totals.updated += result.updated;
                totals.duplicates += result.duplicates;
                if (result.mapLayer && totals.mapLayer !== 'PENDING') { totals.mapLayer = result.mapLayer; }
                if (result.status !== 'INGESTED' && result.status !== 'DUPLICATE_FILE') { totals.failed++; }
            }).catch(function (error) {
                if (error.name === 'AbortError') { return; }
                totals.failed++;
                entry.row.classList.add('bad');
                entry.row.lastChild.textContent = error.message === 'Failed to fetch' ? 'Could not reach the server.' : error.message;
            }).finally(function () {
                setUploadProgress(++saved, entries.length, 'Saving');
            });
        }, function () {
            detailCache = {};
            var layerNote = totals.mapLayer === 'UPDATED' ? '. GeoServer map layer updated.'
                : totals.mapLayer === 'PENDING' ? '. The GeoServer map layer will update as soon as GeoServer is reachable.' : '';
            toast('Saved: ' + totals.created + ' new, ' + totals.updated + ' updated, ' + totals.duplicates + ' already stored' +
                (totals.failed ? ', ' + totals.failed + ' file(s) not saved' : '') + layerNote, totals.failed ? 'error' : 'success');
            $('uploadHeading').textContent = 'Saved to the database';
            // The map now shows what these files contained, from the database.
            upload.warnings = [];
            uploadSource.clear(true);
            $('uploadList').textContent = '';
            $('storeUploadBtn').hidden = true;
            if (currentWarning && currentWarning.preview) { closeDetail(); }
            var ids = totals.documents.length ? getJson(API + 'documents/warning-ids?ids=' + totals.documents.join(',')) : Promise.resolve([]);
            ids.then(function (warningIds) {
                state.uploadWarnings = warningIds;
                return loadConfigCountries();
            }).then(function () {
                applyFilters();
                if (state.uploadWarnings.length) { fitResults(); }
            }).catch(reportUnlessAborted);
            loadDocuments(false);
        });
    }

    function showStoreResult(row, result) {
        var text;
        if (result.status === 'INGESTED') {
            text = result.found + ' found: ' + result.created + ' new, ' + result.updated + ' updated, ' + result.duplicates + ' already stored';
            row.classList.add('ok');
        } else {
            text = result.message;
            if (result.status !== 'DUPLICATE_FILE') { row.classList.add('bad'); }
        }
        row.lastChild.textContent = text;
    }

    // ---- The signed-in account ----

    function applyUser(user) {
        state.user = user;
        state.isAdmin = user.role === 'ADMIN';
        $('userName').textContent = user.username;
        $('userRole').textContent = state.isAdmin ? 'Administrator' : 'User';
        document.querySelectorAll('[data-admin]').forEach(function (node) { node.hidden = !state.isAdmin; });
        $('dropHint').textContent = state.isAdmin
            ? 'PDF (also scanned), DOCX, text, S-124 GML or scanned pictures, up to 50 MB each. Files are read and shown first; you then choose whether to save them to the database. Repeats are never stored twice.'
            : 'PDF (also scanned), DOCX, text, S-124 GML or scanned pictures, up to 50 MB each. Files are read and shown on the map only. Nothing is stored.';
    }

    function signOut() {
        apiFetch(API + 'auth/logout', { method: 'POST' }).catch(function () { return null; }).then(toSignIn);
    }

    function changePassword(event) {
        event.preventDefault();
        var error = $('passwordError');
        error.hidden = true;
        if ($('newPassword').value !== $('confirmPassword').value) {
            error.textContent = 'The two new passwords are not the same.';
            error.hidden = false;
            return;
        }
        postJson(API + 'auth/password', { currentPassword: $('currentPassword').value, newPassword: $('newPassword').value }).then(function () {
            $('passwordForm').reset();
            $('passwordDialog').close();
            toast('Your password was changed. Your other sessions were signed out.', 'success');
        }).catch(function (e) {
            if (e.name === 'AbortError') { return; }
            error.textContent = e.message;
            error.hidden = false;
        });
    }

    function wireAccount() {
        $('userBtn').addEventListener('click', function (event) {
            event.stopPropagation();
            var panel = $('userPanel');
            panel.hidden = !panel.hidden;
            $('userBtn').setAttribute('aria-expanded', String(!panel.hidden));
        });
        document.addEventListener('click', function (event) {
            if (!$('userPanel').hidden && !$('userPanel').contains(event.target)) {
                $('userPanel').hidden = true;
                $('userBtn').setAttribute('aria-expanded', 'false');
            }
        });
        $('changePasswordBtn').addEventListener('click', function () {
            $('userPanel').hidden = true;
            $('passwordError').hidden = true;
            $('passwordDialog').showModal();
        });
        $('passwordCancel').addEventListener('click', function () { $('passwordForm').reset(); $('passwordDialog').close(); });
        $('passwordForm').addEventListener('submit', changePassword);
        $('logoutBtn').addEventListener('click', signOut);
        $('storeUploadBtn').addEventListener('click', storeUpload);
        $('clearUploadBtn').addEventListener('click', function () { clearUpload(true); });
    }

    var documentRequest = null;

    function loadDocuments(append) {
        if (documentRequest) { documentRequest.abort(); }
        documentRequest = new AbortController();
        var params = new URLSearchParams({ size: 30 });
        if ($('documentSearch').value.trim()) { params.set('q', $('documentSearch').value.trim()); }
        if (append && state.docCursor) { params.set('cursor', state.docCursor); }
        getJson(API + 'documents?' + params, documentRequest.signal).then(function (page) {
            var box = $('documentList');
            if (!append) { box.textContent = ''; }
            if (!append && !page.items.length) {
                box.appendChild(el('div', { 'class': 'empty', text: $('documentSearch').value.trim() ? 'No file name matches.' : 'No documents yet.' }));
            }
            page.items.forEach(function (doc) { box.appendChild(documentRow(doc)); });
            state.docCursor = page.nextCursor;
            $('moreDocuments').hidden = !page.nextCursor;
        }).catch(reportUnlessAborted);
    }

    function documentRow(doc) {
        return el('div', { 'class': 'doc-row' }, [
            el('b', { 'class': 'doc-name', text: doc.folderPath || doc.filename, title: doc.filename }),
            el('span', { text: doc.source + ' · ' + doc.format + ' · ' + doc.found + ' found, ' + doc.created + ' new, ' + doc.updated + ' updated · ' + formatUtc(doc.ingestedAt) }),
            el('div', { 'class': 'doc-links' }, [
                el('button', { type: 'button', 'class': 'link-btn', text: 'View text', onclick: function () {
                    getJson(API + 'documents/' + doc.id).then(function (d) { openSourceView(d); }).catch(reportUnlessAborted);
                } }),
                doc.hasOriginal ? el('a', { 'class': 'link-btn', text: 'Download original', href: API + 'documents/' + doc.id + '/original' }) : null,
                safeWebUrl(doc.sourceUrl) ? el('a', { 'class': 'link-btn', text: 'Source page', href: safeWebUrl(doc.sourceUrl), target: '_blank', rel: 'noopener noreferrer' }) : null
            ])
        ]);
    }

    function loadConfigCountries() {
        return getJson(API + 'config').then(function (config) {
            state.countryNames = {};
            config.countries.forEach(function (c) { state.countryNames[c.code] = c.name; });
            $('brandSummary').textContent = 'Warning database';
            // A map may have been added elsewhere since this page loaded.
            if (map) { applyMapCatalog(config); }
            $('archiveFolder').textContent = config.archiveFolder || '';
            return config;
        });
    }

    // ---- Plotting and going to a position ----

    function parsePositions(text) {
        return postJson(API + 'preview', { text: text });
    }

    function plotManual() {
        var text = $('manualText').value.trim();
        if (!text) { $('manualText').focus(); return; }
        parsePositions(text).then(function (areas) {
            manualSource.clear();
            state.plotted = areas;
            renderPlotResult();
            if (!areas.length) { return; }
            var wkt = new ol.format.WKT();
            areas.forEach(function (area) {
                manualSource.addFeature(wkt.readFeature(area.wkt, { dataProjection: 'EPSG:4326', featureProjection: 'EPSG:3857' }));
            });
            fitExtent(manualSource.getExtent());
            showMapOnPhone();
        }).catch(function (error) { toast(error.message, 'error'); });
    }

    function renderPlotResult() {
        var box = $('plotResult');
        box.textContent = '';
        $('copyPlotBtn').hidden = !state.plotted.length;
        if (!state.plotted.length) {
            if ($('manualText').value.trim()) {
                box.appendChild(el('div', { 'class': 'field-error', text: 'No coordinates were recognised in that text.' }));
            }
            return;
        }
        state.plotted.forEach(function (area) {
            var description = title(area.shape) + (area.radiusNm ? ', radius ' + Number(area.radiusNm).toFixed(1) + ' NM' : '');
            if (area.shape === 'POLYGON' || area.shape === 'CIRCLE') {
                var shape = new ol.format.WKT().readGeometry(area.wkt, { dataProjection: 'EPSG:4326', featureProjection: 'EPSG:3857' });
                description += ', area ' + formatArea(ol.sphere.getArea(shape) / 1000000);
            }
            box.appendChild(el('div', { 'class': 'plot-item' }, [
                el('b', { text: (area.label ? area.label + ': ' : '') + description }),
                el('div', { 'class': 'vertices', text: area.vertices.map(function (v) { return formatPosition(v[0], v[1]); }).join('\n') })
            ]));
        });
    }

    function goTo(event) {
        event.preventDefault();
        var error = $('gotoError');
        error.hidden = true;
        var text = $('gotoInput').value.trim();
        if (!text) { return; }
        parsePositions(text).then(function (areas) {
            if (!areas.length) {
                error.textContent = 'That position was not recognised.';
                error.hidden = false;
                return;
            }
            var vertex = areas[0].vertices[0];
            var point = ol.proj.fromLonLat([vertex[1], vertex[0]]);
            gotoSource.clear();
            gotoSource.addFeature(new ol.Feature({ geometry: new ol.geom.Point(point) }));
            map.getView().animate({ center: point, zoom: Math.max(map.getView().getZoom(), 8), duration: 400 });
            $('gotoPanel').hidden = true;
            $('gotoBtn').setAttribute('aria-expanded', 'false');
            toast(formatPosition(vertex[0], vertex[1]));
        }).catch(function (e) { toast(e.message, 'error'); });
    }

    // ---- Wiring ----

    function closePopovers() {
        $('gotoPanel').hidden = true;
        $('layersPanel').hidden = true;
        $('gotoBtn').setAttribute('aria-expanded', 'false');
        $('layersBtn').setAttribute('aria-expanded', 'false');
    }

    function togglePopover(panel, button, focus) {
        var opening = panel.hidden;
        closePopovers();
        panel.hidden = !opening;
        button.setAttribute('aria-expanded', String(opening));
        if (opening && focus) { focus.focus(); focus.select(); }
    }

    function showPage(name) {
        document.querySelectorAll('.nav-btn').forEach(function (t) {
            var on = t.dataset.tab === name;
            t.classList.toggle('active', on);
            t.setAttribute('aria-selected', on);
        });
        document.querySelectorAll('.page').forEach(function (p) { p.classList.toggle('active', p.id === 'page-' + name); });
        setSideOpen(true);
        showListOnPhone();
        if (name === 'documents') { loadDocuments(false); }
        state.page = name;
        // The planner's page is part of the address, so it can be opened in a tab of its own and bookmarked.
        setHashParam('page', name === 'warnings' ? null : name);
        pageHooks.forEach(function (hook) { hook(name); });
        resizeMapSoon();
    }

    /** Values other than the filters that the address keeps: the open page and the open route. */
    var hashExtras = {};

    function setHashParam(key, value) {
        if (value === null || value === undefined || value === '') { delete hashExtras[key]; } else { hashExtras[key] = String(value); }
        writeHash();
    }

    function setSideOpen(open) {
        $('side').classList.toggle('closed', !open);
        resizeMapSoon();
    }

    function setFiltersOpen(open) {
        $('filters').classList.toggle('closed', !open);
        $('filtersToggle').classList.toggle('active', open);
        $('filtersToggle').setAttribute('aria-expanded', String(open));
        // On a phone the filters cover the list, so that choice should not carry over to other screens.
        if (!isPhone()) { storedSet('navnotam.filters', open ? 'open' : 'closed'); }
        resizeMapSoon();
    }

    // ---- Resizing the filters and the side panel ----

    /**
     * Usual, smallest and largest width of each part that can be resized. The handle on the side panel's edge
     * resizes the page that is open, and each page keeps its own width. Widths are remembered in this browser.
     */
    var PANEL_SIZES = {
        filters: { min: 180, max: 480, normal: 250 },
        warnings: { min: 260, max: 760, normal: 350 },
        documents: { min: 300, max: 800, normal: 400 },
        plot: { min: 300, max: 800, normal: 400 },
        routes: { min: 480, max: 1100, normal: 640 },
        flights: { min: 480, max: 1200, normal: 680 }
    };
    /** However wide the panels are made, the map keeps at least this much room. */
    var MIN_MAP_WIDTH = 320;

    function panelElement(key) {
        if (key === 'filters') { return $('filters'); }
        if (key === 'warnings') { return document.querySelector('.results-col'); }
        return $('page-' + key);
    }

    function sidePanelKey() {
        var page = state.page || 'warnings';
        return PANEL_SIZES[page] ? page : 'warnings';
    }

    function applyPanelWidth(key, width) {
        if (width === null) {
            $('side').style.removeProperty('--w-' + key);
        } else {
            $('side').style.setProperty('--w-' + key, Math.round(width) + 'px');
        }
    }

    function clampPanelWidth(key, width) {
        var size = PANEL_SIZES[key];
        var element = panelElement(key);
        var current = element ? element.getBoundingClientRect().width : 0;
        // What the window has left once the other panels and the map's minimum are taken out.
        var others = $('side').getBoundingClientRect().width - current;
        var room = window.innerWidth - others - MIN_MAP_WIDTH;
        return Math.max(size.min, Math.min(size.max, room, width));
    }

    function setPanelWidth(key, width, save) {
        applyPanelWidth(key, clampPanelWidth(key, width));
        var shown = Math.round(panelElement(key).getBoundingClientRect().width);
        var handle = key === 'filters' ? $('filtersResizer') : $('sideResizer');
        handle.setAttribute('aria-valuenow', shown);
        handle.setAttribute('aria-valuemin', PANEL_SIZES[key].min);
        handle.setAttribute('aria-valuemax', PANEL_SIZES[key].max);
        if (save) { storedSet('navnotam.width.' + key, String(shown)); }
        resizeMapSoon();
    }

    function resetPanelWidth(key) {
        applyPanelWidth(key, null);
        try { localStorage.removeItem('navnotam.width.' + key); } catch (e) { /* preference only */ }
        resizeMapSoon();
    }

    /** Widths remembered from an earlier visit, kept within limits for this window. */
    function restorePanelWidths() {
        Object.keys(PANEL_SIZES).forEach(function (key) {
            var saved = Number(storedGet('navnotam.width.' + key));
            if (saved > 0) {
                applyPanelWidth(key, Math.max(PANEL_SIZES[key].min, Math.min(PANEL_SIZES[key].max, saved)));
            }
        });
    }

    /** After the window has become narrower, a wide panel gives way so the map stays usable. */
    function fitPanelsToWindow() {
        if (isPhone()) { return; }
        Object.keys(PANEL_SIZES).forEach(function (key) {
            var element = panelElement(key);
            if (!$('side').style.getPropertyValue('--w-' + key) || !element || !element.offsetWidth) { return; }
            var width = element.getBoundingClientRect().width;
            var clamped = clampPanelWidth(key, width);
            if (Math.abs(clamped - width) > 1) { applyPanelWidth(key, clamped); }
        });
    }

    /** Dragging the handle sideways, the arrow keys (Shift for bigger steps), and a double-click for the usual width. */
    function wireResizer(handle, keyOf) {
        var drag = null;
        handle.addEventListener('pointerdown', function (e) {
            if (e.button !== 0) { return; }
            var key = keyOf();
            drag = { key: key, x: e.clientX, width: panelElement(key).getBoundingClientRect().width };
            handle.setPointerCapture(e.pointerId);
            handle.classList.add('dragging');
            document.body.classList.add('resizing');
            e.preventDefault();
        });
        handle.addEventListener('pointermove', function (e) {
            if (drag) { setPanelWidth(drag.key, drag.width + e.clientX - drag.x, false); }
        });
        var finish = function () {
            if (!drag) { return; }
            var key = drag.key;
            drag = null;
            handle.classList.remove('dragging');
            document.body.classList.remove('resizing');
            setPanelWidth(key, panelElement(key).getBoundingClientRect().width, true);
        };
        handle.addEventListener('pointerup', finish);
        handle.addEventListener('pointercancel', finish);
        handle.addEventListener('lostpointercapture', finish);
        handle.addEventListener('dblclick', function () { resetPanelWidth(keyOf()); });
        handle.addEventListener('keydown', function (e) {
            var step = e.shiftKey ? 64 : 16;
            var delta = e.key === 'ArrowLeft' ? -step : e.key === 'ArrowRight' ? step : 0;
            if (e.key === 'Home' || e.key === 'Enter') { e.preventDefault(); resetPanelWidth(keyOf()); return; }
            if (!delta) { return; }
            e.preventDefault();
            var key = keyOf();
            setPanelWidth(key, panelElement(key).getBoundingClientRect().width + delta, true);
        });
    }

    function isPhone() { return window.innerWidth <= 760; }

    function showMapOnPhone() {
        if (!isPhone()) { return; }
        $('app').classList.add('show-map');
        $('mobileMap').classList.add('on');
        $('mobileList').classList.remove('on');
        resizeMapSoon();
    }

    function showListOnPhone() {
        $('app').classList.remove('show-map');
        $('mobileList').classList.add('on');
        $('mobileMap').classList.remove('on');
    }

    function resizeMapSoon() {
        setTimeout(function () { if (map) { map.updateSize(); } }, 0);
    }

    function segmentClicks(container, onChange) {
        container.addEventListener('click', function (event) {
            var button = event.target.closest('button');
            if (button) { onChange(button.dataset.value); }
        });
    }

    function applyTheme(theme) {
        document.documentElement.setAttribute('data-theme', theme);
        storedSet('navnotam.theme', theme);
        NavVectorBasemap.applyTheme(vectorBaseLayer);
    }

    function wireEvents() {
        document.querySelectorAll('.nav-btn').forEach(function (tab) {
            tab.addEventListener('click', function () { showPage(tab.dataset.tab); });
        });
        $('q').addEventListener('input', function () {
            state.q = $('q').value;
            if (!$('page-warnings').classList.contains('active')) { showPage('warnings'); }
            debounced(applyFilters, 220);
        });
        segmentClicks($('typeFilter'), function (value) {
            state.type = value;
            setSegment($('typeFilter'), value);
            applyFilters();
        });
        segmentClicks($('dateMode'), function (value) {
            state.dateMode = value;
            syncControls();
            // "On date" and "Range" wait for a date to be chosen, unless one is already there.
            if (value === 'on' && !state.date) { $('date').focus(); }
            if (value === 'range' && !state.from && !state.to) { $('from').focus(); }
            applyFilters();
        });
        ['date', 'from', 'to'].forEach(function (id) {
            $(id).addEventListener('change', function () {
                state[id] = $(id).value;
                if (state.from && state.to && state.from > state.to) {
                    toast('The From date is after the To date, so they were swapped.');
                    var earlier = state.to;
                    state.to = state.from;
                    state.from = earlier;
                    $('from').value = state.from;
                    $('to').value = state.to;
                }
                applyFilters();
            });
        });
        $('countrySearch').addEventListener('input', renderCountries);
        document.querySelectorAll('.fold').forEach(function (fold) {
            var saved = storedGet('navnotam.' + fold.id);
            if (saved) { fold.open = saved === 'open'; }
            fold.addEventListener('toggle', function () { storedSet('navnotam.' + fold.id, fold.open ? 'open' : 'closed'); });
        });
        $('quickViews').addEventListener('click', function (event) {
            var button = event.target.closest('button');
            if (!button) { return; }
            var view = QUICK_VIEWS[button.dataset.view];
            state.severities = view.severities.slice();
            state.statuses = view.statuses.slice();
            renderOptionLists();
            applyFilters();
        });
        $('sort').addEventListener('change', function () {
            state.sort = $('sort').value;
            writeHash();
            state.nextCursor = null;
            loadList(false);
        });
        $('withinView').addEventListener('change', function () {
            state.withinView = $('withinView').checked;
            applyFilters();
        });
        $('clearFilters').addEventListener('click', clearFilters);
        $('filtersToggle').addEventListener('click', function () {
            setFiltersOpen($('filters').classList.contains('closed'));
        });
        $('filtersDone').addEventListener('click', function () { setFiltersOpen(false); });
        $('copyLink').addEventListener('click', function () { copyText(location.href, 'Link'); });

        new IntersectionObserver(function (entries) {
            if (entries[0].isIntersecting && state.nextCursor && !state.loading) { loadList(true); }
        }, { root: $('results'), rootMargin: '300px' }).observe($('resultSentinel'));

        $('fileInput').addEventListener('change', function () {
            uploadFiles($('fileInput').files);
            $('fileInput').value = '';
        });
        $('folderInput').addEventListener('change', function () {
            uploadFolder($('folderInput').files);
            $('folderInput').value = '';
        });
        $('showNew').addEventListener('click', function () {
            showPage('warnings');
        });

        var dragDepth = 0;
        var isFileDrag = function (e) { return e.dataTransfer && Array.prototype.indexOf.call(e.dataTransfer.types, 'Files') >= 0; };
        window.addEventListener('dragenter', function (e) {
            if (isFileDrag(e)) { e.preventDefault(); dragDepth++; $('dropOverlay').hidden = false; }
        });
        window.addEventListener('dragleave', function (e) {
            if (isFileDrag(e) && --dragDepth <= 0) { dragDepth = 0; $('dropOverlay').hidden = true; }
        });
        window.addEventListener('dragover', function (e) { if (isFileDrag(e)) { e.preventDefault(); } });
        window.addEventListener('drop', function (e) {
            if (isFileDrag(e)) {
                e.preventDefault();
                dragDepth = 0;
                $('dropOverlay').hidden = true;
                // A dropped folder is read whole, by an administrator; files dropped with it come along.
                var entries = Array.prototype.map.call(e.dataTransfer.items || [], function (item) {
                    return item.kind === 'file' && item.webkitGetAsEntry ? item.webkitGetAsEntry() : null;
                }).filter(Boolean);
                if (entries.some(function (entry) { return entry.isDirectory; })) {
                    if (!state.isAdmin) {
                        toast('Only an administrator can upload a whole folder. Drop the files themselves instead.', 'error');
                        return;
                    }
                    filesOfEntries(entries).then(uploadFolder);
                    return;
                }
                uploadFiles(e.dataTransfer.files);
            }
        });

        $('documentSearch').addEventListener('input', function () { debounced(function () { loadDocuments(false); }, 220); });
        $('moreDocuments').addEventListener('click', function () { loadDocuments(true); });

        $('plotBtn').addEventListener('click', plotManual);
        $('manualText').addEventListener('keydown', function (e) {
            if (e.key === 'Enter' && (e.ctrlKey || e.metaKey)) { plotManual(); }
        });
        $('plotExamples').addEventListener('click', function (e) {
            var chip = e.target.closest('[data-example]');
            if (chip) {
                $('manualText').value = chip.dataset.example;
                plotManual();
            }
        });
        $('clearPlotBtn').addEventListener('click', function () {
            manualSource.clear();
            state.plotted = [];
            $('manualText').value = '';
            renderPlotResult();
        });
        $('copyPlotBtn').addEventListener('click', function () {
            copyText(state.plotted.map(function (a) {
                return a.vertices.map(function (v) { return formatPosition(v[0], v[1]); }).join('\n');
            }).join('\n\n'), 'Positions');
        });

        $('coordFormat').addEventListener('change', function () {
            storedSet('navnotam.coordFormat', $('coordFormat').value);
            if (currentWarning) { renderDetail(currentWarning); }
            renderPlotResult();
        });
        $('opacity').addEventListener('input', function () {
            setWarningOpacity(Number($('opacity').value));
            storedSet('navnotam.opacity', $('opacity').value);
        });
        $('edgeLabels').addEventListener('change', function () {
            storedSet('navnotam.edgeLabels', $('edgeLabels').checked ? 'on' : 'off');
            selectedSource.changed();
        });
        $('layerWarnings').addEventListener('change', refreshWarningLayer);
        $('useGpu').addEventListener('change', function () {
            storedSet('navnotam.gpu', $('useGpu').checked ? 'on' : 'off');
            location.reload();
        });
        $('showAllHidden').addEventListener('click', function () {
            state.hiddenWarnings = [];
            state.hiddenAreas = [];
            state.onlyWarning = null;
            hiddenChanged();
        });
        $('mapFile').addEventListener('change', function () {
            if ($('mapFile').files.length) { uploadMap($('mapFile').files[0]); }
            $('mapFile').value = '';
        });
        $('mapUploadCancel').addEventListener('click', function () { if (mapUploadRequest) { mapUploadRequest.abort(); } });
        $('mapRefresh').addEventListener('click', refreshMaps);

        $('homeBtn').addEventListener('click', function () {
            showMapStart(activeMap(), true);
        });
        $('fitBtn').addEventListener('click', fitResults);
        $('gotoBtn').addEventListener('click', function () { togglePopover($('gotoPanel'), $('gotoBtn'), $('gotoInput')); });
        $('gotoPanel').addEventListener('submit', goTo);
        $('layersBtn').addEventListener('click', function () { togglePopover($('layersPanel'), $('layersBtn')); });
        $('measureBtn').addEventListener('click', function () { setMeasuring(!state.measuring); });
        $('measureDone').addEventListener('click', function () { setMeasuring(false); });
        $('coordCopy').addEventListener('click', function () {
            if (pointerPosition) { copyText(formatPosition(pointerPosition[0], pointerPosition[1]), 'Position'); }
        });

        $('detailClose').addEventListener('click', closeDetail);
        $('detailPrev').addEventListener('click', function () { stepSelection(-1); });
        $('detailNext').addEventListener('click', function () { stepSelection(1); });
        $('sourceClose').addEventListener('click', function () { $('sourceDialog').close(); });
        $('helpBtn').addEventListener('click', function () { $('helpDialog').showModal(); });
        $('helpClose').addEventListener('click', function () { $('helpDialog').close(); });
        [$('sourceDialog'), $('helpDialog')].forEach(function (dialog) {
            dialog.addEventListener('click', function (e) { if (e.target === dialog) { dialog.close(); } });
        });

        $('sideToggle').addEventListener('click', function () { setSideOpen($('side').classList.contains('closed')); });
        $('themeBtn').addEventListener('click', function () {
            applyTheme(document.documentElement.getAttribute('data-theme') === 'light' ? 'dark' : 'light');
        });
        $('mobileList').addEventListener('click', showListOnPhone);
        $('mobileMap').addEventListener('click', showMapOnPhone);
        window.addEventListener('resize', function () { fitPanelsToWindow(); resizeMapSoon(); });
        wireResizer($('filtersResizer'), function () { return 'filters'; });
        wireResizer($('sideResizer'), sidePanelKey);

        document.addEventListener('keydown', onKeyDown);
    }

    function onKeyDown(e) {
        // An open dialog handles its own keys, including Esc.
        if (document.querySelector('dialog[open]')) { return; }
        if (e.key === 'Escape') {
            if (state.measuring) { setMeasuring(false); }
            else if (!$('gotoPanel').hidden || !$('layersPanel').hidden) { closePopovers(); }
            else if (!$('popup').hidden) { closePopup(); }
            else if (!$('detail').hidden) { closeDetail(); }
            else if (document.activeElement === $('q')) { $('q').blur(); }
            return;
        }
        if (/INPUT|TEXTAREA|SELECT/.test(e.target.tagName) || e.ctrlKey || e.metaKey || e.altKey) { return; }
        var key = e.key.toLowerCase();
        if (key === '/') { e.preventDefault(); $('q').focus(); $('q').select(); }
        else if (key === 'j') { stepSelection(1); }
        else if (key === 'k') { stepSelection(-1); }
        else if (key === 'h') { if (state.selectedId && currentWarning && currentWarning.areas.length) { toggleWarningOnMap(state.selectedId); } }
        else if (key === 'f') { setFiltersOpen($('filters').classList.contains('closed')); }
        else if (key === 'm') { setSideOpen($('side').classList.contains('closed')); }
        else if (key === 'g') { e.preventDefault(); togglePopover($('gotoPanel'), $('gotoBtn'), $('gotoInput')); }
        else if (key === 'u') { $('fileInput').click(); }
        else if (e.key === '?') { $('helpDialog').showModal(); }
    }

    function restorePreferences() {
        // The theme itself is applied by js/theme.js before the page is drawn.
        state.hiddenWarnings = loadIdSet('navnotam.hiddenWarnings');
        state.hiddenAreas = loadIdSet('navnotam.hiddenAreas');
        var format = storedGet('navnotam.coordFormat');
        if (format) { $('coordFormat').value = format; }
        var opacity = storedGet('navnotam.opacity');
        if (opacity) { $('opacity').value = opacity; }
        if (storedGet('navnotam.edgeLabels') === 'off') { $('edgeLabels').checked = false; }
        restorePanelWidths();
        // Filters start open on large screens, and closed where they would crowd out the map or list.
        var filters = storedGet('navnotam.filters');
        setFiltersOpen(!isPhone() && (filters ? filters === 'open' : window.innerWidth > 1180));
    }

    /**
     * What js/routes.js uses of this page: the map, requests with the session's protection, the shared formats, and
     * the warning details. Published once the map exists, with an event for scripts that load first.
     */
    function exposeInterface() {
        window.NavApp = {
            map: map,
            el: el,
            icon: icon,
            toast: toast,
            copyText: copyText,
            apiFetch: apiFetch,
            getJson: getJson,
            postJson: postJson,
            readJson: readJson,
            reportUnlessAborted: reportUnlessAborted,
            formatUtc: formatUtc,
            formatPosition: formatPosition,
            formatCoordinate: formatCoordinate,
            threeDigits: threeDigits,
            severityColors: SEVERITY_COLORS,
            selectWarning: selectWarning,
            closeDetail: closeDetail,
            showPage: showPage,
            fitExtent: fitExtent,
            showMapOnPhone: showMapOnPhone,
            closePopup: closePopup,
            closePopovers: closePopovers,
            storedGet: storedGet,
            storedSet: storedSet,
            user: function () { return state.user; },
            isAdmin: function () { return !!state.isAdmin; },
            isMeasuring: function () { return !!state.measuring; },
            onMapClick: function (hook) { mapClickHooks.push(hook); },
            onPageShown: function (hook) { pageHooks.push(hook); },
            setHashParam: setHashParam,
            hashParam: function (key) { return hashExtras[key] || null; },
            currentPage: function () { return state.page || 'warnings'; },
            filterParams: function () { return addExclusions(filterParams()); },
            exportParams: function () { return listParams(); },
            filterText: function () { return activeFilterList().map(function (item) { return item[0]; }).join(', '); },
            warningsShown: warningsOnMap,
            onFiltersApplied: function (hook) { filterHooks.push(hook); },
            setTimeAt: setTimeAt,
            timeAt: function () { return state.at; },
            maps: function () { return state.maps.slice(); },
            activeMap: function () { return state.maps.filter(function (m) { return m.id === state.activeMapId; })[0] || null; },
            refreshWarnings: applyFilters,
            drawMode: drawMode,
            onDrawModeChanged: function (hook) { drawModeHooks.push(hook); },
            keepInView: keepInView,
            bringIntoView: bringIntoView
        };
        document.dispatchEvent(new CustomEvent('navapp:ready'));
    }

    function start() {
        restorePreferences();
        readHash();
        getJson(API + 'auth/me').then(function (user) {
            if (!user.signedIn || user.mustChangePassword) {
                toSignIn();
                throw signedOutError();
            }
            applyUser(user);
            wireAccount();
            return loadConfigCountries();
        }).then(function (config) {
            initMap(config);
            setWarningOpacity(Number($('opacity').value));
            wireEvents();
            applyMapCatalog(config);
            chooseInitialMap(config);
            renderHiddenBar();
            syncControls();
            applyFilters();
            exposeInterface();
            if (hashExtras.page && document.getElementById('page-' + hashExtras.page)) { showPage(hashExtras.page); }
        }).catch(function (error) {
            if (error.name === 'AbortError') { return; }
            $('brandSummary').textContent = 'Cannot reach the server';
            toast(error.message, 'error');
        });
    }

    start();
}());
