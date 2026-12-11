(function () {
    'use strict';

    var API = 'api/';
    // Held only in memory, so a forced change right after signing in does not ask for it twice.
    var typedPassword = null;

    function $(id) { return document.getElementById(id); }

    function csrfToken() {
        var match = document.cookie.match(/(?:^|;\s*)XSRF-TOKEN=([^;]+)/);
        return match ? decodeURIComponent(match[1]) : '';
    }

    function send(path, body, contentType) {
        return fetch(API + path, {
            method: 'POST',
            credentials: 'same-origin',
            headers: { 'Content-Type': contentType, 'X-XSRF-TOKEN': csrfToken(), Accept: 'application/json' },
            body: body
        }).then(function (response) {
            return response.json().catch(function () { return {}; }).then(function (data) {
                if (!response.ok) {
                    var error = new Error(data.error || 'The server answered ' + response.status + '.');
                    error.status = response.status;
                    throw error;
                }
                return data;
            });
        });
    }

    function show(form) {
        $('status').hidden = true;
        $('signIn').hidden = form !== 'signIn';
        $('choose').hidden = form !== 'choose';
        (form === 'signIn' ? $('username') : (typedPassword ? $('fresh') : $('current'))).focus();
    }

    function fail(id, message) {
        $(id).textContent = message;
        $(id).hidden = false;
    }

    function enter() {
        location.replace('./');
    }

    function chooseOrEnter(user) {
        if (user.mustChangePassword) {
            $('accountName').value = user.username;
            $('currentRow').hidden = !!typedPassword;
            $('chooseReason').textContent = user.passwordBelowPolicy
                ? 'Your password does not meet the current password rules. Choose a new one before you continue.'
                : 'Your password was set by an administrator. Choose your own before you continue.';
            updateRules();
            show('choose');
        } else {
            enter();
        }
    }

    /** The same rules the server applies; the server has the final word. */
    function ruleResults(password, again, username) {
        var upper = false, lower = false, digit = false, special = false;
        for (var i = 0; i < password.length; i++) {
            var c = password.charAt(i);
            if (c !== c.toLowerCase()) { upper = true; }
            else if (c !== c.toUpperCase()) { lower = true; }
            else if (c >= '0' && c <= '9') { digit = true; }
            else if (!/\s/.test(c)) { special = true; }
        }
        var name = (username || '').toLowerCase();
        return {
            length: password.length >= 12 && password.length <= 64,
            upper: upper,
            lower: lower,
            digit: digit,
            special: special,
            name: password.length > 0 && !(name.length >= 3 && password.toLowerCase().indexOf(name) >= 0),
            same: password.length > 0 && password === again
        };
    }

    function updateRules() {
        var results = ruleResults($('fresh').value, $('again').value, $('accountName').value);
        var items = $('rules').getElementsByTagName('li');
        for (var i = 0; i < items.length; i++) {
            var ok = results[items[i].getAttribute('data-rule')];
            items[i].className = ok ? 'ok' : '';
        }
    }

    $('fresh').addEventListener('input', updateRules);
    $('again').addEventListener('input', updateRules);

    $('signIn').addEventListener('submit', function (event) {
        event.preventDefault();
        $('signInError').hidden = true;
        var username = $('username').value.trim();
        var password = $('password').value;
        if (!username || !password) {
            fail('signInError', 'Enter your user name and password.');
            return;
        }
        $('signInBtn').disabled = true;
        var body = new URLSearchParams({ username: username, password: password }).toString();
        send('auth/login', body, 'application/x-www-form-urlencoded').then(function (user) {
            typedPassword = password;
            $('password').value = '';
            chooseOrEnter(user);
        }).catch(function (error) {
            $('password').value = '';
            $('password').focus();
            fail('signInError', error.status === 403 ? 'This page was open too long. Reload it and try again.' : error.message);
        }).finally(function () {
            $('signInBtn').disabled = false;
        });
    });

    $('choose').addEventListener('submit', function (event) {
        event.preventDefault();
        $('chooseError').hidden = true;
        var current = typedPassword || $('current').value;
        if (!current) {
            fail('chooseError', 'Enter your current password.');
            return;
        }
        if ($('fresh').value !== $('again').value) {
            fail('chooseError', 'The two new passwords are not the same.');
            return;
        }
        $('chooseBtn').disabled = true;
        send('auth/password', JSON.stringify({ currentPassword: current, newPassword: $('fresh').value }), 'application/json').then(function () {
            typedPassword = null;
            enter();
        }).catch(function (error) {
            fail('chooseError', error.message);
        }).finally(function () {
            $('chooseBtn').disabled = false;
        });
    });

    $('chooseSignOut').addEventListener('click', function () {
        typedPassword = null;
        send('auth/logout', '', 'application/x-www-form-urlencoded').catch(function () { return null; }).then(function () { location.reload(); });
    });

    // Already signed in: go straight on, or finish the required password change. Also fetches the CSRF cookie.
    fetch(API + 'auth/me', { credentials: 'same-origin', headers: { Accept: 'application/json' } }).then(function (response) {
        return response.json().then(function (me) {
            if (me.signedIn) {
                chooseOrEnter(me);
            } else {
                show('signIn');
            }
        });
    }).catch(function () {
        $('status').textContent = 'Cannot reach the server.';
    });
}());
