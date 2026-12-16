/*
 * A small menu at a point of the chart, for places drawn on it (ports, aerodromes): what to do with the place, such
 * as "Depart from here". Text is set with textContent only. One menu at a time; Esc, a click elsewhere, or moving the
 * chart closes it.
 */
(function () {
    'use strict';

    var menu = null;

    function hide() {
        if (menu) {
            menu.remove();
            menu = null;
        }
    }

    /** title: the place's name; facts: a line under it; actions: [{label, run}]. pixel: where on the chart. */
    function show(map, pixel, title, facts, actions) {
        hide();
        var box = document.createElement('div');
        box.className = 'pick-menu';
        box.setAttribute('role', 'menu');
        var head = document.createElement('div');
        head.className = 'pick-title';
        head.textContent = title;
        box.appendChild(head);
        if (facts) {
            var line = document.createElement('div');
            line.className = 'pick-facts';
            line.textContent = facts;
            box.appendChild(line);
        }
        actions.forEach(function (a) {
            var button = document.createElement('button');
            button.type = 'button';
            button.className = 'link-btn';
            button.setAttribute('role', 'menuitem');
            button.textContent = a.label;
            button.addEventListener('click', function () { hide(); a.run(); });
            box.appendChild(button);
        });
        var host = map.getTargetElement();
        host.appendChild(box);
        var x = Math.min(pixel[0] + 8, host.clientWidth - box.offsetWidth - 8);
        var y = Math.min(pixel[1] + 8, host.clientHeight - box.offsetHeight - 8);
        box.style.left = Math.max(4, x) + 'px';
        box.style.top = Math.max(4, y) + 'px';
        menu = box;
        var first = box.querySelector('button');
        if (first) { first.focus({ preventScroll: true }); }
    }

    document.addEventListener('keydown', function (e) { if (e.key === 'Escape') { hide(); } });
    document.addEventListener('pointerdown', function (e) { if (menu && !menu.contains(e.target)) { hide(); } }, true);

    window.NavPick = { show: show, hide: hide };
}());
