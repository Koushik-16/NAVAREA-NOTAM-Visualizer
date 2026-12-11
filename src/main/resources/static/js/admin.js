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

    var SECTIONS = ['users', 'log'];
    state.section = 'database';

    function showSection(name) {
        state.section = name;
        document.querySelectorAll('.section-btn').forEach(function (b) { b.classList.toggle('on', b.dataset.section === name); });
        $('section-database').hidden = name !== 'database';
        $('section-users').hidden = name !== 'users';
        $('section-log').hidden = name !== 'log';
        if (name === 'users') { loadUsers(); history.replaceState(null, '', '#users'); }
        if (name === 'log') { loadLog(false); history.replaceState(null, '', '#log'); }
        if (name === 'database' && state.table) { history.replaceState(null, '', '#' + encodeURIComponent(state.table)); }
    }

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
