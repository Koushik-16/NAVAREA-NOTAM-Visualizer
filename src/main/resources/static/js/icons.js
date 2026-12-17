/*
 * The ship and the aircraft as seen from above, for the 2D chart (and for the globe from far away). Drawn once for each
 * kind, colour and size on a canvas, pointing north; the chart turns them to the course.
 */
(function () {
    'use strict';

    var SIZE = 64;      // drawn at twice the largest size they are shown at, so they stay sharp on dense screens
    var made = {};

    function shade(color, amount) {
        var n = parseInt(color.slice(1), 16);
        var part = function (shift) {
            var c = (n >> shift) & 255;
            return Math.round(amount < 0 ? c * (1 + amount) : c + (255 - c) * amount);
        };
        return 'rgb(' + part(16) + ',' + part(8) + ',' + part(0) + ')';
    }

    /** A cargo ship: pointed bow, squared stern, hatches and the bridge aft. */
    function ship(g, color) {
        g.beginPath();
        g.moveTo(32, 3);
        g.bezierCurveTo(39, 10, 43, 18, 43, 27);
        g.lineTo(43, 55);
        g.quadraticCurveTo(43, 60, 39, 61);
        g.lineTo(25, 61);
        g.quadraticCurveTo(21, 60, 21, 55);
        g.lineTo(21, 27);
        g.bezierCurveTo(21, 18, 25, 10, 32, 3);
        g.closePath();
        g.fillStyle = color;
        g.fill();
        g.lineWidth = 3;
        g.strokeStyle = '#10181f';
        g.lineJoin = 'round';
        g.stroke();
        g.fillStyle = shade(color, -0.45);
        [20, 28, 36].forEach(function (y) { g.fillRect(26, y, 12, 6); });
        g.fillStyle = '#ffffff';
        g.fillRect(24, 46, 16, 7);
        g.lineWidth = 1.2;
        g.strokeRect(24, 46, 16, 7);
        g.fillStyle = '#c8452f';
        g.fillRect(29, 55, 6, 4);
    }

    /** An airliner: swept wings with engines, tailplane. */
    function aircraft(g, color) {
        g.lineJoin = 'round';
        g.strokeStyle = '#10181f';
        g.lineWidth = 3;
        g.fillStyle = color;
        // Engines under the wings' leading edges.
        [[19.5, 27], [40.5, 27]].forEach(function (p) {
            g.beginPath();
            g.rect(p[0], p[1], 4, 8);
            g.stroke();
            g.fill();
        });
        g.beginPath();
        g.moveTo(32, 2);
        g.bezierCurveTo(35, 5, 36, 10, 36, 15);
        g.lineTo(36, 24);
        g.lineTo(61, 41);
        g.lineTo(61, 46);
        g.lineTo(36, 38);
        g.lineTo(35, 51);
        g.lineTo(44, 57);
        g.lineTo(44, 61);
        g.lineTo(32, 58.5);
        g.lineTo(20, 61);
        g.lineTo(20, 57);
        g.lineTo(29, 51);
        g.lineTo(28, 38);
        g.lineTo(3, 46);
        g.lineTo(3, 41);
        g.lineTo(28, 24);
        g.lineTo(28, 15);
        g.bezierCurveTo(28, 10, 29, 5, 32, 2);
        g.closePath();
        g.stroke();
        g.fill();
        g.fillStyle = '#24313d';
        g.beginPath();
        g.moveTo(29.6, 10);
        g.quadraticCurveTo(32, 6.5, 34.4, 10);
        g.lineTo(33.8, 12);
        g.lineTo(30.2, 12);
        g.closePath();
        g.fill();
        g.strokeStyle = shade(color, -0.35);
        g.lineWidth = 1.4;
        g.beginPath();
        g.moveTo(32, 46);
        g.lineTo(32, 58);
        g.stroke();
    }

    /** The picture as a canvas: kind 'ship' or 'aircraft', color '#rrggbb'. */
    function canvas(kind, color) {
        var key = kind + color;
        if (!made[key]) {
            var c = document.createElement('canvas');
            c.width = SIZE;
            c.height = SIZE;
            (kind === 'aircraft' ? aircraft : ship)(c.getContext('2d'), color);
            made[key] = c;
        }
        return made[key];
    }

    window.NavIcons = {
        canvas: canvas,
        dataUrl: function (kind, color) { return canvas(kind, color).toDataURL('image/png'); },
        /** A style for the 2D chart: the icon turned to the course, size in pixels on the screen. */
        style: function (kind, color, course, size) {
            var key = 'icon' + kind + color + size;
            if (!made[key]) {
                made[key] = new ol.style.Icon({ img: canvas(kind, color), size: [SIZE, SIZE], scale: size / SIZE, rotateWithView: true });
            }
            var icon = made[key].clone();
            icon.setRotation((course || 0) * Math.PI / 180);
            return icon;
        }
    };
}());
