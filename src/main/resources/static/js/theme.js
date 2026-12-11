// Applies the saved light or dark theme before the page is drawn, so it never flashes the other one.
// Shared by the sign-in, map and admin pages. A separate file, since the Content Security Policy allows no inline script.
(function () {
    'use strict';
    try {
        var theme = localStorage.getItem('navnotam.theme');
        if (theme === 'light' || theme === 'dark') { document.documentElement.setAttribute('data-theme', theme); }
    } catch (e) { /* preference only */ }
}());
