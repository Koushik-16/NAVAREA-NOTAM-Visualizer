(function () {
    'use strict';

    var API = 'api/admin/database';
    var ADMIN = 'api/admin/';
    var $ = function (id) { return document.getElementById(id); };
    var state = { table: null, offset: 0, sort: null, descending: false, tab: 'data', maxCell: 2000, columnsFor: null };
    var debounce = null;

    /** Text always goes through textContent, so stored values can never act as markup. */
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

    function showError(message) {
        $('error').textContent = message;
        $('error').hidden = !message;
    }

    function csrfToken() {
        var match = document.cookie.match(/(?:^|;\s*)XSRF-TOKEN=([^;]+)/);
        return match ? decodeURIComponent(match[1]) : '';
    }

    /** Changes carry the CSRF token. An ended session, or an account that lost its rights, goes back to sign-in. */
    function request(url, method, body) {
        var options = { method: method || 'GET', credentials: 'same-origin', headers: { Accept: 'application/json' } };
        if (options.method !== 'GET') {
            options.headers['X-XSRF-TOKEN'] = csrfToken();
            if (body !== undefined) {
                options.headers['Content-Type'] = 'application/json';
                options.body = JSON.stringify(body);
            }
        }
        return fetch(url, options).then(function (response) {
            if (response.status === 401) {
                location.replace('login.html');
                throw new Error('Signed out');
            }
            if (response.status === 204) { showError(''); return null; }
            if (!response.ok) {
                return response.json().catch(function () { return {}; }).then(function (data) {
                    if (data.passwordChangeRequired) { location.replace('login.html'); }
                    throw new Error(data.error || 'The server answered ' + response.status);
                });
            }
            showError('');
            return response.json();
        });
    }

    function getJson(url) {
        return request(url);
    }

    function tableUrl(suffix) {
        return API + '/tables/' + encodeURIComponent(state.table) + (suffix || '');
    }

    function loadOverview() {
        getJson(API).then(function (db) {
            $('summary').textContent = db.database + ' / ' + db.schema + ' · ' + db.size + ' · ' + db.version;
            var list = $('tableList');
            list.textContent = '';
            db.tables.forEach(function (t) {
                var view = t.kind !== 'BASE TABLE';
                list.appendChild(el('button', {
                    type: 'button', 'class': 'table-btn', 'data-table': t.name,
                    onclick: function () { selectTable(t.name); }
                }, [
                    el('span', { text: t.name }),
                    el('small', { text: (view ? 'View · ' : '') + Number(t.rows).toLocaleString() + ' rows · ' + t.columns + ' columns' + (t.size ? ' · ' + t.size : '') })
                ]));
            });
            var wanted = SECTIONS.indexOf(location.hash.slice(1)) >= 0 ? '' : decodeURIComponent(location.hash.slice(1));
            var preferred = db.tables.some(function (t) { return t.name === wanted; }) ? wanted : 'warning';
            selectTable(db.tables.some(function (t) { return t.name === preferred; }) ? preferred : (db.tables[0] || {}).name);
        }).catch(function (e) { showError(e.message); });
    }

    function selectTable(name) {
        if (!name) { return; }
        state.table = name;
        state.offset = 0;
        state.sort = null;
        state.descending = false;
        $('filterText').value = '';
        $('tableName').textContent = name;
        if (state.section === 'database') { history.replaceState(null, '', '#' + encodeURIComponent(name)); }
        document.querySelectorAll('.table-btn').forEach(function (b) { b.classList.toggle('on', b.dataset.table === name); });
        loadStructure();
        loadRows();
    }

    function cellNode(value, column, shown) {
        if (value === null) { return el('td', { 'class': 'null', text: 'NULL' }); }
        var isLong = value.length > 60 || value.indexOf('\n') >= 0;
        var cut = value.length > state.maxCell;
        var text = cut ? value.slice(0, state.maxCell) : value;
        if (!isLong) { return el('td', { text: value }); }
        return el('td', {
            'class': 'long', text: text.replace(/\s+/g, ' ').slice(0, 80) + '…', title: 'Show the whole value',
            onclick: function () {
                $('cellTitle').textContent = state.table + '.' + column + (cut ? ' (first ' + state.maxCell + ' characters)' : '');
                $('cellText').textContent = text;
                $('cellDialog').showModal();
            }
        });
    }

    function loadRows() {
        var params = new URLSearchParams({ offset: state.offset, limit: $('pageSize').value });
        if (state.sort) {
            params.set('sort', state.sort);
            params.set('descending', state.descending);
        }
        if ($('filterText').value.trim()) {
            params.set('q', $('filterText').value.trim());
            if ($('filterColumn').value) { params.set('column', $('filterColumn').value); }
        }
        var table = state.table;
        getJson(tableUrl('/rows?' + params)).then(function (page) {
            if (table !== state.table) { return; }
            state.maxCell = page.maxCellChars;
            renderColumnChoices(page.columns);
            var head = el('tr', {}, page.columns.map(function (c) {
                var mark = state.sort === c ? (state.descending ? ' ▼' : ' ▲') : '';
                return el('th', {
                    'class': 'sortable', text: c + mark, title: 'Sort by ' + c,
                    onclick: function () {
                        state.descending = state.sort === c ? !state.descending : false;
                        state.sort = c;
                        state.offset = 0;
                        loadRows();
                    }
                });
            }));
            var table_ = $('rows');
            table_.textContent = '';
            table_.appendChild(el('thead', {}, [head]));
            table_.appendChild(el('tbody', {}, page.rows.map(function (row) {
                return el('tr', {}, row.map(function (value, i) { return cellNode(value, page.columns[i]); }));
            })));
            var last = Math.min(page.offset + page.rows.length, page.total);
            $('rowInfo').textContent = page.total ? (page.offset + 1).toLocaleString() + ' to ' + last.toLocaleString() + ' of ' + Number(page.total).toLocaleString() : 'No rows';
            $('prev').disabled = page.offset === 0;
            $('next').disabled = last >= page.total;
        }).catch(function (e) { showError(e.message); });
    }

    function renderColumnChoices(columns) {
        if (state.columnsFor === state.table) { return; }
        state.columnsFor = state.table;
        var select = $('filterColumn');
        select.textContent = '';
        select.appendChild(el('option', { value: '', text: 'All columns' }));
        columns.forEach(function (c) { select.appendChild(el('option', { value: c, text: c })); });
    }

    function loadStructure() {
        var table = state.table;
        getJson(tableUrl()).then(function (s) {
            if (table !== state.table) { return; }
            var headers = ['#', 'Column', 'Type', 'Nullable', 'Key', 'Default', 'Generated from'];
            var box = $('columns');
            box.textContent = '';
            box.appendChild(el('thead', {}, [el('tr', {}, headers.map(function (h) { return el('th', { text: h }); }))]));
            box.appendChild(el('tbody', {}, s.columns.map(function (c) {
                var type = c.type + (c.length ? '(' + c.length + ')' : '');
                return el('tr', {}, [c.position, c.name, type, c.nullable === 'YES' ? 'Yes' : 'No', c.key_info, c.default_value, c.expression]
                    .map(function (v) {
                        return v === null || v === undefined
                            ? el('td', { 'class': 'null', text: '' })
                            : el('td', { text: String(v) });
                    }));
            })));

            var keys = $('keys');
            keys.textContent = '';
            var group = function (title, items) {
                keys.appendChild(el('div', { 'class': 'key-group' }, [el('h2', { text: title + ' (' + items.length + ')' })].concat(items.map(function (i) {
                    return el('div', { 'class': 'key-row' }, [el('b', { text: i.name }), el('code', { text: i.definition })]);
                }))));
            };
            group('Indexes', s.indexes);
            group('Constraints', s.constraints);
            if (s.viewDefinition) { group('View definition', [{ name: s.name, definition: s.viewDefinition }]); }
        }).catch(function (e) { showError(e.message); });
    }

    function showTab(name) {
        state.tab = name;
        document.querySelectorAll('.tab').forEach(function (t) { t.classList.toggle('on', t.dataset.tab === name); });
        ['data', 'columns', 'keys'].forEach(function (t) { $('tab-' + t).hidden = t !== name; });
    }

    // ---- Sections ----

    var SECTIONS = ['users', 'log', 'feeds', 'terrain', 'navdata'];
    state.section = 'database';

    // ---- Feeds: the status of everything that arrives on its own ----

    var FEED_NAMES = { navtex: 'NAVTEX receiver', ais: 'AIS receiver', inbox: 'Inbox folder', ocr: 'Text recognition (OCR)', weather: 'Weather (GRIB2)', terrain: 'Terrain for the 3D globe' };

    function words(key) {
        return key.replace(/([a-z])([A-Z])/g, '$1 $2').replace(/^./, function (c) { return c.toUpperCase(); });
    }

    function valueNode(value) {
        if (value === null || value === undefined || value === '') { return el('span', { 'class': 'muted', text: '—' }); }
        if (Array.isArray(value)) {
            if (!value.length) { return el('span', { 'class': 'muted', text: 'none' }); }
            if (typeof value[0] !== 'object' || value[0] === null) { return el('span', { text: value.join(', ') }); }
            var keys = Object.keys(value[0]);
            return el('table', { 'class': 'feed-sub' }, [
                el('thead', {}, [el('tr', {}, keys.map(function (k) { return el('th', { text: words(k) }); }))]),
                el('tbody', {}, value.slice(0, 50).map(function (row) {
                    return el('tr', {}, keys.map(function (k) { return el('td', {}, [valueNode(row[k])]); }));
                }))
            ]);
        }
        if (typeof value === 'object') { return feedTable(value); }
        if (typeof value === 'boolean') { return el('span', { text: value ? 'yes' : 'no' }); }
        return el('span', { text: String(value) });
    }

    function feedTable(object) {
        return el('table', { 'class': 'feed-table' }, [el('tbody', {}, Object.keys(object).map(function (key) {
            return el('tr', {}, [el('th', { text: words(key) }), el('td', {}, [valueNode(object[key])])]);
        }))]);
    }

    function loadFeeds() {
        getJson('api/admin/feeds').then(function (feeds) {
            var box = $('feeds');
            box.textContent = '';
            Object.keys(feeds).forEach(function (key) {
                box.appendChild(el('section', { 'class': 'feed' }, [el('h3', { text: FEED_NAMES[key] || words(key) }), valueNode(feeds[key])]));
            });
        }).catch(function (e) { showError(e.message); });
    }

    function showSection(name) {
        state.section = name;
        document.querySelectorAll('.section-btn').forEach(function (b) { b.classList.toggle('on', b.dataset.section === name); });
        $('section-database').hidden = name !== 'database';
        $('section-users').hidden = name !== 'users';
        $('section-log').hidden = name !== 'log';
        $('section-feeds').hidden = name !== 'feeds';
        $('section-terrain').hidden = name !== 'terrain';
        $('section-navdata').hidden = name !== 'navdata';
        clearInterval(state.feedsTimer);
        clearInterval(state.terrainTimer);
        if (name === 'terrain') {
            loadTerrain();
            state.terrainTimer = setInterval(function () { if (!document.hidden) { loadTerrain(); } }, 5000);
            history.replaceState(null, '', '#terrain');
        }
        if (name === 'feeds') {
            loadFeeds();
            state.feedsTimer = setInterval(loadFeeds, 10000);
            history.replaceState(null, '', '#feeds');
        }
        if (name === 'navdata') { loadNavData(); history.replaceState(null, '', '#navdata'); }
        if (name === 'users') { loadUsers(); history.replaceState(null, '', '#users'); }
        if (name === 'log') { loadLog(false); history.replaceState(null, '', '#log'); }
        if (name === 'database' && state.table) { history.replaceState(null, '', '#' + encodeURIComponent(state.table)); }
    }

    // ---- Terrain: elevation grids for the 3D globe ----

    function size(bytes) {
        if (bytes == null) { return '—'; }
        if (bytes >= 1073741824) { return (bytes / 1073741824).toFixed(1) + ' GB'; }
        if (bytes >= 1048576) { return (bytes / 1048576).toFixed(1) + ' MB'; }
        return Math.max(1, Math.round(bytes / 1024)) + ' kB';
    }

    function degrees(value, positive, negative) {
        return Math.abs(value).toFixed(2) + '°' + (value >= 0 ? positive : negative);
    }

    function loadTerrain() {
        return getJson(ADMIN + 'terrain').then(showTerrain).catch(function (e) { showError(e.message); });
    }

    function showTerrain(status) {
        state.terrainMax = status['import'].maxUploadBytes;
        var grids = status.grids;
        var total = grids.reduce(function (sum, g) { return sum + (g.bytes || 0); }, 0);
        $('terrainSummary').textContent = grids.length + (grids.length === 1 ? ' grid, ' : ' grids, ') + size(total) +
            ' in ' + status.folder + '. Finest first; the globe uses up to level ' + status.maxLevel + '.';
        showImport(status['import']);
        // The list can hold hundreds of grids: drawn again only when it changed or the filter did.
        var filter = $('terrainFilter').value.trim().toLowerCase();
        if (status.version === state.terrainVersion && filter === state.terrainFilter) { return; }
        state.terrainVersion = status.version;
        state.terrainFilter = filter;
        if (filter) {
            grids = grids.filter(function (g) { return (g.name + ' ' + g.id + ' ' + (g.source || '')).toLowerCase().indexOf(filter) >= 0; });
        }
        var table = $('terrainGrids');
        table.textContent = '';
        var headers = ['Name', 'Covers', 'Point spacing', 'Heights', 'Size', 'Land only', 'Source', ''];
        table.appendChild(el('thead', {}, [el('tr', {}, headers.map(function (h) { return el('th', { text: h }); }))]));
        table.appendChild(el('tbody', {}, grids.map(function (g) {
            var b = g.bounds;
            return el('tr', {}, [
                el('td', { text: g.name, title: g.id }),
                el('td', { text: degrees(b[1], 'N', 'S') + ' to ' + degrees(b[3], 'N', 'S') + ', ' + degrees(b[0], 'E', 'W') + ' to ' + degrees(b[2], 'E', 'W') }),
                el('td', { 'class': 'num', text: g.metres + ' m (' + g.arcSeconds + '″)' }),
                el('td', { 'class': 'num', text: g.min + ' to ' + g.max + ' m' }),
                el('td', { 'class': 'num', text: size(g.bytes) }),
                el('td', { text: g.landOnly ? 'yes' : 'no' }),
                el('td', { text: g.source || '', title: g.license || '' }),
                el('td', {}, [el('button', { type: 'button', 'class': 'danger small', text: 'Delete', onclick: function () {
                    if (!confirm('Delete the terrain grid "' + g.name + '"? Its converted file is removed from the server.')) { return; }
                    request(ADMIN + 'terrain/grids/' + encodeURIComponent(g.id), 'DELETE').then(showTerrain).catch(function (e) { showError(e.message); });
                } })])
            ]);
        })));
    }

    function showImport(imp) {
        var box = $('terrainImport');
        box.textContent = '';
        box.appendChild(el('div', { 'class': 'terrain-counts' }, [
            el('span', { text: imp.working ? 'Converting ' + imp.working : 'Nothing being converted' }),
            el('span', { text: 'Waiting: ' + imp.waiting }),
            el('span', { text: 'Imported: ' + imp.imported }),
            el('span', { text: 'Failed: ' + imp.failed }),
            el('span', { 'class': 'muted', text: 'Import folder: ' + imp.folder })
        ]));
        if (imp.recent.length) {
            box.appendChild(el('table', {}, [
                el('thead', {}, [el('tr', {}, ['When', 'File', 'Result'].map(function (h) { return el('th', { text: h }); }))]),
                el('tbody', {}, imp.recent.map(function (r) {
                    return el('tr', { 'class': r.grid ? '' : 'failed' }, [
                        el('td', { text: when(r.at) }),
                        el('td', { text: r.file }),
                        el('td', { text: r.grid ? 'Added as ' + r.grid : 'Not imported: ' + r.reason })
                    ]);
                }))
            ]));
        }
    }

    /** Sends one file as the raw request body, reporting progress; resolves to the server's status. */
    function sendTerrainFile(file, done, total) {
        return new Promise(function (resolve, reject) {
            var xhr = new XMLHttpRequest();
            xhr.open('PUT', ADMIN + 'terrain/files?name=' + encodeURIComponent(file.name));
            xhr.setRequestHeader('X-XSRF-TOKEN', csrfToken());
            xhr.setRequestHeader('Content-Type', 'application/octet-stream');
            xhr.setRequestHeader('Accept', 'application/json');
            xhr.upload.onprogress = function (e) {
                $('terrainProgress').value = (done + (e.lengthComputable ? e.loaded : 0)) / total;
            };
            xhr.onload = function () {
                if (xhr.status === 401) { location.replace('login.html'); return; }
                var data = null;
                try { data = JSON.parse(xhr.responseText); } catch (e) { data = null; }
                if (xhr.status >= 200 && xhr.status < 300 && data) { resolve(data); return; }
                reject(new Error(file.name + ': ' + (data && data.error ? data.error : 'the server answered ' + xhr.status)));
            };
            xhr.onerror = function () { reject(new Error(file.name + ': the upload stopped (connection lost).')); };
            xhr.send(file);
        });
    }

    function uploadTerrain() {
        var files = Array.prototype.slice.call($('terrainFiles').files);
        if (!files.length) { return; }
        var tooBig = files.filter(function (f) { return state.terrainMax && f.size > state.terrainMax; });
        if (tooBig.length) {
            showError(tooBig[0].name + ' is larger than the upload limit of ' + size(state.terrainMax) +
                '. Copy it into the import folder instead, or raise TERRAIN_MAX_UPLOAD_MB in devices.ini.');
            return;
        }
        var total = files.reduce(function (sum, f) { return sum + f.size; }, 0) || 1;
        var done = 0;
        var errors = [];
        $('terrainUpload').disabled = true;
        $('terrainFiles').disabled = true;
        $('terrainProgress').hidden = false;
        $('terrainProgress').value = 0;
        // Companions (.hdr, .prj, .tfw, .json) first, so they are there when their elevation file arrives.
        files.sort(function (a, b) { return main(a) - main(b); });
        var chain = Promise.resolve();
        files.forEach(function (file, i) {
            chain = chain.then(function () {
                $('terrainProgressText').textContent = 'Sending ' + file.name + ' (' + (i + 1) + ' of ' + files.length + ', ' + size(file.size) + ')';
                return sendTerrainFile(file, done, total).then(showTerrain, function (e) { errors.push(e.message); });
            }).then(function () { done += file.size; });
        });
        chain.then(function () {
            $('terrainProgress').value = 1;
            $('terrainProgressText').textContent = (files.length - errors.length) + ' of ' + files.length + ' sent; converting on the server.';
            showError(errors.join(' '));
            $('terrainFiles').value = '';
        }).finally(function () {
            $('terrainFiles').disabled = false;
            $('terrainUpload').disabled = !$('terrainFiles').files.length;
            setTimeout(function () { $('terrainProgress').hidden = true; }, 1500);
        });
    }

    function main(file) {
        return /\.(hdr|prj|tfw|tifw|json|xml|aux|blw|stx)$/i.test(file.name) ? 0 : 1;
    }

    $('terrainFilter').addEventListener('input', function () {
        clearTimeout(state.terrainFilterWait);
        state.terrainFilterWait = setTimeout(loadTerrain, 250);
    });
    $('terrainFiles').addEventListener('change', function () { $('terrainUpload').disabled = !this.files.length; });
    $('terrainUpload').addEventListener('click', uploadTerrain);
    $('terrainScan').addEventListener('click', function () {
        request(ADMIN + 'terrain/scan', 'POST', {}).then(showTerrain).catch(function (e) { showError(e.message); });
    });

    // ---- Navigation data: waypoints and airways for the flight planner ----

    var NAV_SOURCES = { XPLANE: 'X-Plane', ARINC424: 'ARINC 424' };

    function loadNavData() {
        return getJson(ADMIN + 'navdata').then(showNavData).catch(function (e) { showError(e.message); });
    }

    function showNavData(counts) {
        var table = $('navCounts');
        table.textContent = '';
        table.appendChild(el('thead', {}, [el('tr', {}, ['Source', 'Waypoints', 'Airway segments', 'Airways', ''].map(function (h) { return el('th', { text: h }); }))]));
        var rows = [el('tr', {}, [el('td', { text: 'Built in (radio navaids)' }), el('td', { 'class': 'num', text: String(counts.navaids) }),
            el('td', { text: '' }), el('td', { text: '' }), el('td', { text: '' })])];
        Object.keys(NAV_SOURCES).forEach(function (source) {
            var fixes = counts.fixes.filter(function (r) { return r.source === source; })[0];
            var airways = counts.airwaySegments.filter(function (r) { return r.source === source; })[0];
            if (!fixes && !airways) { return; }
            rows.push(el('tr', {}, [
                el('td', { text: NAV_SOURCES[source] }),
                el('td', { 'class': 'num', text: fixes ? String(fixes.n) : '0' }),
                el('td', { 'class': 'num', text: airways ? String(airways.n) : '0' }),
                el('td', { 'class': 'num', text: airways ? String(airways.airways) : '0' }),
                el('td', {}, [el('button', { type: 'button', 'class': 'danger small', text: 'Remove', onclick: function () {
                    if (!confirm('Remove all ' + NAV_SOURCES[source] + ' waypoints and airways? Routes that name them can no longer be planned.')) { return; }
                    request(ADMIN + 'navdata/' + source, 'DELETE').then(loadNavData).catch(function (e) { showError(e.message); });
                } })])
            ]));
        });
        table.appendChild(el('tbody', {}, rows));
    }

    function uploadNavData() {
        var file = $('navFile').files[0];
        if (!file) { return; }
        var form = new FormData();
        form.append('file', file);
        $('navUpload').disabled = true;
        $('navFile').disabled = true;
        $('navProgress').textContent = 'Importing ' + file.name + ' (' + size(file.size) + ')…';
        $('navResult').textContent = '';
        fetch(ADMIN + 'navdata', { method: 'POST', credentials: 'same-origin', body: form,
            headers: { Accept: 'application/json', 'X-XSRF-TOKEN': csrfToken() } }).then(function (response) {
            if (response.status === 401) { location.replace('login.html'); throw new Error('Signed out'); }
            return response.json().catch(function () { return {}; }).then(function (data) {
                if (!response.ok) { throw new Error(data.error || (response.status === 413 ? 'The file is too large: send it gzipped or zipped.' : 'The server answered ' + response.status)); }
                return data;
            });
        }).then(function (result) {
            showError('');
            $('navProgress').textContent = NAV_SOURCES[result.source] + ': ' + result.fixes + ' waypoints and ' + result.airwaySegments +
                ' airway segments imported' + (result.skipped ? ', ' + result.skipped + ' lines skipped' : '') + '.';
            (result.notes || []).forEach(function (n) { $('navResult').appendChild(el('p', { 'class': 'muted', text: n })); });
            $('navFile').value = '';
            return loadNavData();
        }).catch(function (e) {
            $('navProgress').textContent = '';
            showError(e.message);
        }).finally(function () {
            $('navFile').disabled = false;
            $('navUpload').disabled = !$('navFile').files.length;
        });
    }

    $('navFile').addEventListener('change', function () { $('navUpload').disabled = !this.files.length; });
    $('navUpload').addEventListener('click', uploadNavData);

    // ---- Users ----

    // No easily confused characters, such as 0 and O or 1 and l.
    var ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789';

    /** A random starting password from the browser's cryptographic generator, in groups of five. */
    function generatePassword() {
        // The dashes are the special character; drawing again until there is a capital, a small letter and a
        // number keeps every accepted password equally likely.
        while (true) {
            var candidate = randomGroups();
            if (/[A-Z]/.test(candidate) && /[a-z]/.test(candidate) && /[0-9]/.test(candidate)) { return candidate; }
        }
    }

    function randomGroups() {
        var limit = Math.floor(4294967296 / ALPHABET.length) * ALPHABET.length;
        var out = '';
        while (out.replace(/-/g, '').length < 20) {
            var value = crypto.getRandomValues(new Uint32Array(1))[0];
            // Values past the last whole round of the alphabet are skipped, so every character is equally likely.
            if (value >= limit) { continue; }
            if (out.length && out.replace(/-/g, '').length % 5 === 0) { out += '-'; }
            out += ALPHABET.charAt(value % ALPHABET.length);
        }
        return out;
    }

    function when(value) {
        return value ? new Date(value).toISOString().replace('T', ' ').slice(0, 16) + 'Z' : 'Never';
    }

    function loadUsers() {
        request(ADMIN + 'users').then(function (users) {
            var table = $('users');
            table.textContent = '';
            var headers = ['User name', 'Role', 'State', 'Last sign-in', 'Password set', 'Created', 'Sessions', ''];
            table.appendChild(el('thead', {}, [el('tr', {}, headers.map(function (h) { return el('th', { text: h }); }))]));
            table.appendChild(el('tbody', {}, users.map(userRow)));
        }).catch(function (e) { showError(e.message); });
    }

    function userRow(u) {
        var me = u.username === state.me;
        var states = [u.enabled ? 'Active' : 'Disabled'];
        if (u.lockedUntil) { states.push('Locked until ' + when(u.lockedUntil)); }
        if (u.mustChangePassword) { states.push('Must choose a password'); }
        var actions = el('td', { 'class': 'actions' }, [
            el('button', { type: 'button', text: 'New password', onclick: function () { openReset(u); } }),
            u.lockedUntil ? el('button', { type: 'button', text: 'Unlock', onclick: function () { act(ADMIN + 'users/' + u.id + '/unlock', 'POST', {}, u.username + ' unlocked'); } }) : null,
            me ? null : el('button', { type: 'button', text: u.enabled ? 'Disable' : 'Enable',
                onclick: function () { act(ADMIN + 'users/' + u.id + '/enabled', 'POST', { enabled: !u.enabled }, u.username + (u.enabled ? ' disabled' : ' enabled')); } }),
            me ? null : el('button', { type: 'button', text: u.role === 'ADMIN' ? 'Make user' : 'Make administrator',
                onclick: function () { act(ADMIN + 'users/' + u.id + '/role', 'POST', { role: u.role === 'ADMIN' ? 'USER' : 'ADMIN' }, u.username + ' changed'); } }),
            me ? el('span', { 'class': 'muted', text: 'You' }) : el('button', { type: 'button', 'class': 'danger', text: 'Delete',
                onclick: function () {
                    if (confirm('Delete the account "' + u.username + '"? This cannot be undone.')) {
                        act(ADMIN + 'users/' + u.id, 'DELETE', undefined, u.username + ' deleted');
                    }
                } })
        ]);
        return el('tr', { 'class': u.enabled ? '' : 'off' }, [
            el('td', { text: u.username }),
            el('td', { text: u.role === 'ADMIN' ? 'Administrator' : 'User' }),
            el('td', { text: states.join(', ') }),
            el('td', { text: when(u.lastLoginAt) }),
            el('td', { text: when(u.passwordChangedAt) }),
            el('td', { text: when(u.createdAt) + (u.createdBy ? ' by ' + u.createdBy : '') }),
            el('td', { text: String(u.activeSessions) }),
            actions
        ]);
    }

    function act(url, method, body, done) {
        request(url, method, body).then(function () {
            flash(done);
            loadUsers();
        }).catch(function (e) { showError(e.message); });
    }

    function flash(message) {
        $('summary').textContent = message;
    }

    var resetting = null;

    function openReset(u) {
        resetting = u;
        $('resetTitle').textContent = 'New password for ' + u.username;
        $('resetPassword').value = generatePassword();
        $('resetError').hidden = true;
        $('resetDialog').showModal();
        $('resetPassword').select();
    }

    $('resetForm').addEventListener('submit', function (event) {
        event.preventDefault();
        request(ADMIN + 'users/' + resetting.id + '/password', 'POST', { password: $('resetPassword').value }).then(function () {
            $('resetDialog').close();
            flash('New password set for ' + resetting.username + '. Give it to them; they must replace it when they sign in.');
            loadUsers();
        }).catch(function (e) {
            $('resetError').textContent = e.message;
            $('resetError').hidden = false;
        });
    });
    $('resetCancel').addEventListener('click', function () { $('resetDialog').close(); });
    $('generateReset').addEventListener('click', function () { $('resetPassword').value = generatePassword(); $('resetPassword').select(); });
    $('generateNew').addEventListener('click', function () { $('newPassword').value = generatePassword(); $('newPassword').select(); });

    $('createForm').addEventListener('submit', function (event) {
        event.preventDefault();
        $('createError').hidden = true;
        var username = $('newUsername').value.trim().toLowerCase();
        request(ADMIN + 'users', 'POST', { username: username, role: $('newRole').value, password: $('newPassword').value }).then(function () {
            flash('Created ' + username + '. Give them the user name and starting password.');
            $('createForm').reset();
            loadUsers();
        }).catch(function (e) {
            $('createError').textContent = e.message;
            $('createError').hidden = false;
        });
    });

    // ---- Security log ----

    var oldestLogId = null;

    function loadLog(older) {
        var params = new URLSearchParams({ limit: 100 });
        if (older && oldestLogId) { params.set('before', oldestLogId); }
        request(ADMIN + 'audit?' + params).then(function (events) {
            var table = $('log');
            if (!older) {
                table.textContent = '';
                table.appendChild(el('thead', {}, [el('tr', {}, ['Time (UTC)', 'Event', 'By', 'Account or file', 'Address', 'Detail'].map(function (h) { return el('th', { text: h }); }))]));
                table.appendChild(el('tbody'));
            }
            var tbody = table.querySelector('tbody');
            events.forEach(function (e) {
                tbody.appendChild(el('tr', { 'class': /FAILED|LOCKED/.test(e.event) ? 'warn' : '' }, [
                    el('td', { text: when(e.at) }), el('td', { text: e.event }), el('td', { text: e.actor || '' }),
                    el('td', { text: e.target || '' }), el('td', { text: e.address || '' }), el('td', { text: e.detail || '' })
                ]));
            });
            if (events.length) { oldestLogId = events[events.length - 1].id; }
            $('moreLog').hidden = events.length < 100;
        }).catch(function (e) { showError(e.message); });
    }

    $('moreLog').addEventListener('click', function () { loadLog(true); });
    document.querySelectorAll('.section-btn').forEach(function (b) {
        b.addEventListener('click', function () { showSection(b.dataset.section); });
    });
    $('themeBtn').addEventListener('click', function () {
        var theme = document.documentElement.getAttribute('data-theme') === 'light' ? 'dark' : 'light';
        document.documentElement.setAttribute('data-theme', theme);
        try { localStorage.setItem('navnotam.theme', theme); } catch (e) { /* preference only */ }
    });
    $('logout').addEventListener('click', function () {
        request('api/auth/logout', 'POST').catch(function () { return null; }).then(function () { location.replace('login.html'); });
    });

    document.querySelectorAll('.tab').forEach(function (t) {
        t.addEventListener('click', function () { showTab(t.dataset.tab); });
    });
    $('prev').addEventListener('click', function () {
        state.offset = Math.max(0, state.offset - Number($('pageSize').value));
        loadRows();
    });
    $('next').addEventListener('click', function () {
        state.offset += Number($('pageSize').value);
        loadRows();
    });
    $('pageSize').addEventListener('change', function () { state.offset = 0; loadRows(); });
    $('filterColumn').addEventListener('change', function () { state.offset = 0; loadRows(); });
    $('filterText').addEventListener('input', function () {
        clearTimeout(debounce);
        debounce = setTimeout(function () { state.offset = 0; loadRows(); }, 300);
    });
    $('cellClose').addEventListener('click', function () { $('cellDialog').close(); });

    request('api/auth/me').then(function (me) {
        if (!me.signedIn || me.mustChangePassword) {
            location.replace('login.html');
            return;
        }
        if (me.role !== 'ADMIN') {
            location.replace('./');
            return;
        }
        state.me = me.username;
        $('whoami').textContent = 'Signed in as ' + me.username;
        loadOverview();
        var wanted = location.hash.slice(1);
        if (SECTIONS.indexOf(wanted) >= 0) { showSection(wanted); }
    }).catch(function (e) { showError(e.message); });
}());
