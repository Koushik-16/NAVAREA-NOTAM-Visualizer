/*
 * Draws vector-tile base maps (PBF tiles, from MBTiles, PMTiles or a tile folder) in the browser.
 *
 * The tiles carry only shapes and names, so this file supplies the look. It follows the OpenMapTiles
 * schema used by the OpenStreetMap downloads from MapTiler and by OpenMapTiles/Planetiler builds:
 * water, landcover, landuse, park, waterway, aeroway, building, transportation, boundary, place,
 * water_name, transportation_name and aerodrome_label. Layers from other schemas are drawn plainly by
 * their geometry (genericStyle), so any vector map shows something useful.
 *
 * Tiles stop at the file's top zoom (usually 14). Past that the same shapes are scaled up, which stays
 * sharp because they are lines and polygons rather than pictures.
 */
window.NavVectorBasemap = (function () {
    'use strict';

    var PALETTES = {
        dark: {
            land: '#24303b', water: '#0b1a2b', waterLine: '#1b4064',
            wood: '#1b3326', grass: '#1e3529', park: '#1f3b2a', sand: '#2f2d22', ice: '#26323e', wetland: '#1b322f',
            residential: '#1d2833', industrial: '#252536', commercial: '#29252e', cemetery: '#1e3328', military: '#2d2426',
            building: '#283542', buildingLine: '#33424f',
            motorway: '#a4606f', trunk: '#946150', primary: '#7c6942', secondary: '#626241', minor: '#38475a', casing: '#0b131b',
            rail: '#56657a', path: '#6d5149', ferry: '#3d6f99', runway: '#4a5568', aerodrome: '#202d3a',
            country: '#9a86c0', state: '#5d5579', maritime: 'rgba(122, 150, 190, 0.45)',
            label: '#d4dee8', minorLabel: '#9fb0c2', halo: 'rgba(11, 21, 32, 0.9)', waterLabel: '#73a5cf', airport: '#e0a95b'
        },
        light: {
            land: '#f2efe9', water: '#aad3df', waterLine: '#8cbfd0',
            wood: '#add19e', grass: '#cdebb0', park: '#c8facc', sand: '#f5e9c6', ice: '#ffffff', wetland: '#d6e9d0',
            residential: '#e3e1de', industrial: '#ebdbe8', commercial: '#f2dad9', cemetery: '#aacbaf', military: '#f3e3dd',
            building: '#d9d0c9', buildingLine: '#c4b6ab',
            motorway: '#e892a2', trunk: '#f9b29c', primary: '#fcd6a4', secondary: '#f7fabf', minor: '#ffffff', casing: '#b9ada3',
            rail: '#8f8f8f', path: '#d47f6d', ferry: '#6c8fc7', runway: '#bbbbcc', aerodrome: '#e9e7e2',
            country: '#8d6fa0', state: '#b9a3c6', maritime: 'rgba(70, 110, 160, 0.5)',
            label: '#2b2b2b', minorLabel: '#555555', halo: 'rgba(255, 255, 255, 0.9)', waterLabel: '#3f6f93', airport: '#8a4d0f'
        }
    };

    var LANDCOVER = { wood: 'wood', forest: 'wood', grass: 'grass', farmland: 'grass', meadow: 'grass', scrub: 'grass',
        sand: 'sand', beach: 'sand', rock: 'sand', ice: 'ice', glacier: 'ice', wetland: 'wetland' };
    var LANDUSE = { residential: 'residential', suburb: 'residential', neighbourhood: 'residential', industrial: 'industrial',
        railway: 'industrial', commercial: 'commercial', retail: 'commercial', cemetery: 'cemetery', military: 'military',
        hospital: 'commercial', school: 'commercial', university: 'commercial', college: 'commercial', stadium: 'park', pitch: 'park', playground: 'park' };

    /** Width at view zoom 10, the zoom each class first appears, and its stacking rank. */
    var ROADS = {
        motorway: { width: 1.8, from: 5, rank: 9, colour: 'motorway' },
        trunk: { width: 1.6, from: 5, rank: 8, colour: 'trunk' },
        primary: { width: 1.4, from: 7, rank: 7, colour: 'primary' },
        secondary: { width: 1.2, from: 9, rank: 6, colour: 'secondary' },
        tertiary: { width: 1.0, from: 10, rank: 5, colour: 'minor' },
        minor: { width: 0.8, from: 12, rank: 4, colour: 'minor' },
        busway: { width: 0.8, from: 12, rank: 4, colour: 'minor' },
        service: { width: 0.6, from: 13, rank: 3, colour: 'minor' },
        track: { width: 0.6, from: 13, rank: 2, colour: 'path', dash: [4, 3] },
        path: { width: 0.6, from: 14, rank: 1, colour: 'path', dash: [2, 2] },
        rail: { width: 0.9, from: 10, rank: 10, colour: 'rail', dash: [6, 3] },
        transit: { width: 0.7, from: 12, rank: 10, colour: 'rail', dash: [4, 3] },
        ferry: { width: 1.0, from: 7, rank: 0, colour: 'ferry', dash: [6, 4] }
    };

    var PLACES = {
        continent: { from: 0, to: 3, size: 13, weight: 'bold', upper: true },
        country: { from: 2, to: 8, size: 13, weight: 'bold' },
        state: { from: 5, to: 9, size: 11, weight: 'normal', upper: true, minor: true },
        city: { from: 4, to: 99, size: 13, weight: 'bold' },
        town: { from: 8, to: 99, size: 12, weight: 'normal' },
        village: { from: 11, to: 99, size: 11, weight: 'normal' },
        island: { from: 9, to: 99, size: 11, weight: 'normal', minor: true },
        suburb: { from: 12, to: 99, size: 11, weight: 'normal', minor: true },
        hamlet: { from: 13, to: 99, size: 10, weight: 'normal', minor: true },
        neighbourhood: { from: 14, to: 99, size: 10, weight: 'normal', minor: true },
        quarter: { from: 14, to: 99, size: 10, weight: 'normal', minor: true },
        isolated_dwelling: { from: 15, to: 99, size: 10, weight: 'normal', minor: true },
        locality: { from: 15, to: 99, size: 10, weight: 'normal', minor: true }
    };

    var WATER_NAMES = { ocean: 1, sea: 4, bay: 8, strait: 8, lake: 9, river: 12, canal: 13 };
    var FONT = '"Segoe UI", Roboto, Arial, sans-serif';

    var palette = PALETTES.dark;
    var cache = {};

    function zoomOf(resolution) {
        return Math.log2(156543.03392804097 / resolution);
    }

    function cached(key, make) {
        var style = cache[key];
        if (!style) {
            style = make();
            cache[key] = style;
        }
        return style;
    }

    function fill(colourName, zIndex) {
        return cached('f:' + colourName + ':' + zIndex, function () {
            return new ol.style.Style({ fill: new ol.style.Fill({ color: palette[colourName] }), zIndex: zIndex });
        });
    }

    function stroke(colour, width, zIndex, dash) {
        var w = Math.round(width * 4) / 4;
        return cached('s:' + colour + ':' + w + ':' + zIndex + ':' + (dash || ''), function () {
            return new ol.style.Style({
                stroke: new ol.style.Stroke({ color: colour, width: w, lineDash: dash || undefined, lineCap: dash ? 'butt' : 'round', lineJoin: 'round' }),
                zIndex: zIndex
            });
        });
    }

    /** The English name where the map has one, since warnings are written in English. */
    function nameOf(feature) {
        return feature.get('name:en') || feature.get('name_en') || feature.get('name:latin') || feature.get('name') || '';
    }

    /** Label styles are shared and given each feature's text as it is drawn, which is how OpenLayers expects it. */
    function label(key, options, text) {
        var style = cached('t:' + key, function () {
            return new ol.style.Style({
                text: new ol.style.Text({
                    font: options.font,
                    fill: new ol.style.Fill({ color: options.colour }),
                    stroke: new ol.style.Stroke({ color: palette.halo, width: 3 }),
                    placement: options.line ? 'line' : 'point',
                    maxAngle: options.line ? Math.PI / 6 : undefined,
                    overflow: false,
                    offsetY: options.offsetY || 0,
                    padding: [2, 2, 2, 2]
                }),
                image: options.dot ? new ol.style.Circle({
                    radius: options.dot,
                    fill: new ol.style.Fill({ color: options.colour }),
                    stroke: new ol.style.Stroke({ color: palette.halo, width: 1.5 })
                }) : undefined,
                zIndex: options.zIndex
            });
        });
        style.getText().setText(text);
        return style;
    }

    /** Grows with zoom, but stops growing so close up streets do not swallow the blocks between them. */
    function roadWidth(road, zoom) {
        var width = road.width * Math.pow(1.45, zoom - 10);
        // Dashed lines (rail, tracks, paths, ferries) read as lines only while thin.
        return Math.min(width, road.dash ? 2.5 : road.width * 7);
    }

    function style(feature, resolution) {
        var z = zoomOf(resolution);
        var cls = feature.get('class');
        switch (feature.get('layer')) {
            case 'water':
                return fill('water', 5);
            case 'landcover':
                return LANDCOVER[cls] ? fill(LANDCOVER[cls], 1) : null;
            case 'landuse':
                return z >= 9 && LANDUSE[cls] ? fill(LANDUSE[cls], 2) : null;
            case 'park':
                return z >= 8 ? fill('park', 3) : null;
            case 'waterway':
                if (feature.get('brunnel') === 'tunnel') { return null; }
                if (cls === 'river') { return z >= 8 ? stroke(palette.water, Math.max(1, Math.pow(1.4, z - 10)), 6) : null; }
                return z >= 12 ? stroke(palette.water, Math.max(0.75, 0.6 * Math.pow(1.4, z - 12)), 6) : null;
            case 'aeroway':
                if (feature.getGeometry().getType().indexOf('Polygon') >= 0) {
                    return z >= 10 ? fill(cls === 'aerodrome' ? 'aerodrome' : 'runway', 7) : null;
                }
                if (cls === 'runway') { return z >= 9 ? stroke(palette.runway, Math.max(1.5, 3 * Math.pow(1.6, z - 12)), 7) : null; }
                if (cls === 'taxiway') { return z >= 12 ? stroke(palette.runway, Math.max(0.75, Math.pow(1.6, z - 13)), 7) : null; }
                return null;
            case 'building':
                return z >= 13.5 ? cached('building', function () {
                    return new ol.style.Style({
                        fill: new ol.style.Fill({ color: palette.building }),
                        stroke: new ol.style.Stroke({ color: palette.buildingLine, width: 0.5 }),
                        zIndex: 8
                    });
                }) : null;
            case 'transportation':
                return roadStyle(feature, cls, z);
            case 'boundary':
                return boundaryStyle(feature, z);
            case 'place':
                return placeLabel(feature, cls, z);
            case 'water_name': {
                var from = WATER_NAMES[cls] !== undefined ? WATER_NAMES[cls] : 10;
                var text = nameOf(feature);
                if (z < from || !text) { return null; }
                var line = feature.getGeometry().getType().indexOf('Line') >= 0;
                var size = cls === 'ocean' ? 14 : cls === 'sea' ? 12 : 11;
                return label('water:' + size + ':' + line, { font: 'italic ' + size + 'px ' + FONT, colour: palette.waterLabel, line: line, zIndex: 60 }, text);
            }
            case 'transportation_name':
                if (z < 13 || !nameOf(feature) || feature.getGeometry().getType().indexOf('Line') < 0) { return null; }
                return label('road', { font: '10px ' + FONT, colour: palette.minorLabel, line: true, zIndex: 55 }, nameOf(feature));
            case 'aerodrome_label': {
                var major = cls === 'international' || cls === 'military';
                if (z < (major ? 7 : 10)) { return null; }
                var code = feature.get('icao') || feature.get('iata') || '';
                var text2 = z >= 11 ? [code, nameOf(feature)].filter(Boolean).join(' ') : (code || nameOf(feature));
                return text2 ? label('airport', { font: 'bold 10px ' + FONT, colour: palette.airport, dot: 3, offsetY: -11, zIndex: 65 }, text2) : null;
            }
            default:
                // OpenMapTiles layers this style leaves out on purpose stay out. Any other layer, from a vector map
                // built with another schema (QGIS "Write vector tiles", tippecanoe, Planetiler profiles), is drawn
                // plainly by its geometry, so such a map is never blank.
                return OPENMAPTILES_LAYERS[feature.get('layer')] ? null : genericStyle(feature, z);
        }
    }

    /** OpenMapTiles layers, including those deliberately not drawn (house numbers, points of interest...). */
    var OPENMAPTILES_LAYERS = { water: 1, landcover: 1, landuse: 1, park: 1, waterway: 1, aeroway: 1, building: 1,
        transportation: 1, boundary: 1, place: 1, water_name: 1, transportation_name: 1, aerodrome_label: 1,
        housenumber: 1, poi: 1, mountain_peak: 1, globallandcover: 1 };

    /** A plain look for layers from other schemas: light fills, thin lines, small dots, and names where there are any. */
    function genericStyle(feature, z) {
        var type = feature.getGeometry().getType();
        var text = nameOf(feature);
        if (type.indexOf('Polygon') >= 0) {
            return cached('g:poly', function () {
                return new ol.style.Style({
                    fill: new ol.style.Fill({ color: palette.residential }),
                    stroke: new ol.style.Stroke({ color: palette.buildingLine, width: 0.6 }),
                    zIndex: 2
                });
            });
        }
        if (type.indexOf('Line') >= 0) {
            var line = cached('g:line', function () {
                return new ol.style.Style({ stroke: new ol.style.Stroke({ color: palette.minorLabel, width: 1 }), zIndex: 20 });
            });
            return text && z >= 11 ? [line, label('g:linelabel', { font: '10px ' + FONT, colour: palette.minorLabel, line: true, zIndex: 55 }, text)] : line;
        }
        if (text && z >= 4) {
            return label('g:point', { font: '11px ' + FONT, colour: palette.label, dot: 2.5, offsetY: -10, zIndex: 60 }, text);
        }
        return cached('g:dot', function () {
            return new ol.style.Style({
                image: new ol.style.Circle({ radius: 2.5, fill: new ol.style.Fill({ color: palette.minorLabel }) }),
                zIndex: 60
            });
        });
    }

    function roadStyle(feature, cls, z) {
        var road = ROADS[cls];
        if (!road || z < road.from) { return null; }
        if (feature.getGeometry().getType().indexOf('Line') < 0) { return null; }
        var width = roadWidth(road, z);
        var colour = palette[road.colour];
        var tunnel = feature.get('brunnel') === 'tunnel';
        var dash = road.dash || (tunnel ? [4, 4] : null);
        var fillStyle = stroke(colour, width, 20 + road.rank, dash);
        // Major roads get a dark edge once they are wide enough for it to show.
        if (!road.dash && width >= 2.5 && road.rank >= 3) {
            return [stroke(palette.casing, width + 1.5, 10 + road.rank), fillStyle];
        }
        return fillStyle;
    }

    function boundaryStyle(feature, z) {
        var level = feature.get('admin_level');
        var maritime = feature.get('maritime') === 1;
        var disputed = feature.get('disputed') === 1;
        // Sea borders stay faint and thin, so they mark limits at sea without drawing over the coast.
        if (maritime) {
            return level <= 2 ? stroke(palette.maritime, 0.8, 38, [6, 4]) : null;
        }
        if (level <= 2) {
            return stroke(palette.country, Math.max(0.8, Math.min(2.5, 0.6 * Math.pow(1.3, z - 2))), 40, disputed ? [3, 3] : null);
        }
        if (level <= 4 && z >= 5) {
            return stroke(palette.state, Math.max(0.6, Math.min(1.5, 0.5 * Math.pow(1.25, z - 5))), 39, [4, 2]);
        }
        return null;
    }

    function placeLabel(feature, cls, z) {
        var place = PLACES[cls];
        var text = nameOf(feature);
        if (!place || !text || z < place.from || z > place.to) { return null; }
        // Many cities share a zoom. The map ranks them, so the larger ones are named first.
        var rank = feature.get('rank');
        if (cls === 'city' && rank && z < 4 + rank / 2) { return null; }
        var size = place.size + (cls === 'city' && z >= 10 ? 2 : 0);
        var dot = cls === 'city' || cls === 'town' ? (z < 10 ? 2.5 : 0) : 0;
        return label('place:' + cls + ':' + size + ':' + dot,
            { font: place.weight + ' ' + size + 'px ' + FONT, colour: place.minor ? palette.minorLabel : palette.label,
              dot: dot, offsetY: dot ? -10 : 0, zIndex: 70 - (rank || 0) },
            place.upper ? text.toUpperCase() : text);
    }

    function themeName() {
        return document.documentElement.getAttribute('data-theme') === 'light' ? 'light' : 'dark';
    }

    return {
        /** A hidden layer, ready for a vector map to be loaded into it. */
        createLayer: function () {
            palette = PALETTES[themeName()];
            return new ol.layer.VectorTile({
                visible: false,
                declutter: true,
                background: palette.land,
                // 'vector', not 'hybrid': in hybrid mode the land, water and borders are cached as one image per
                // tile, and after zooming in and back out those images came back empty, leaving only the labels.
                // Drawing directly keeps the map complete at every zoom, and panning stays at the display's rate.
                renderMode: 'vector',
                preload: 0,
                style: style
            });
        },

        /** Tiles come from the server as stored; the view enlarges the top zoom's tiles past it. */
        createSource: function (url, info) {
            return new ol.source.VectorTile({
                format: new ol.format.MVT(),
                url: url,
                minZoom: info.minZoom,
                maxZoom: info.maxZoom,
                tileSize: info.tileSize,
                transition: 0
            });
        },

        /** Follows the page between its dark and light look. */
        applyTheme: function (layer) {
            palette = PALETTES[themeName()];
            cache = {};
            if (layer) {
                layer.setBackground(palette.land);
                layer.changed();
            }
        }
    };
}());
