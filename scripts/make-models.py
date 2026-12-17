"""Makes the 3D objects shown on the globe: a container ship, an airliner, a port and an airport.

    python scripts/make-models.py

Writes glTF binary files (.glb) to src/main/resources/static/models. They are simple shapes designed for this
application, in metres, without pictures or outside parts, so they are small (a few tens of kilobytes), quick to draw
on weak graphics chips and free of any licence. Only the Python standard library is used.

In every model +Z is forward and +Y is up, as glTF asks; the origin is the waterline of the ship, the middle of the
aircraft, and the ground under the port and the airport.
"""
import json
import math
import struct
from pathlib import Path

OUT = Path(__file__).resolve().parent.parent / "src" / "main" / "resources" / "static" / "models"


def middle(points):
    return tuple(sum(p[k] for p in points) / len(points) for k in range(3))


class Model:
    def __init__(self, name):
        self.name = name
        self.parts = {}     # colour -> list of triangles

    def triangle(self, colour, a, b, c, inside):
        """Its corners are put in the order that makes it face away from the point inside the part it belongs to."""
        u, v, out = ([q[k] - p[k] for k in range(3)] for p, q in ((a, b), (a, c), (inside, a)))
        n = (u[1] * v[2] - u[2] * v[1], u[2] * v[0] - u[0] * v[2], u[0] * v[1] - u[1] * v[0])
        if sum(p * q for p, q in zip(n, out)) < 0:
            b, c = c, b
        self.parts.setdefault(colour, []).append((a, b, c))

    def quad(self, colour, a, b, c, d, inside):
        self.triangle(colour, a, b, c, inside)
        self.triangle(colour, a, c, d, inside)

    def box(self, colour, x0, x1, y0, y1, z0, z1):
        p = [(x, y, z) for x in (x0, x1) for y in (y0, y1) for z in (z0, z1)]
        for a, b, c, d in ((0, 1, 3, 2), (4, 6, 7, 5), (0, 4, 5, 1), (2, 3, 7, 6), (0, 2, 6, 4), (1, 5, 7, 3)):
            self.quad(colour, p[a], p[b], p[c], p[d], middle(p))

    def loft(self, colour, rings, ends=True):
        """A skin over rings of points, all with the same number of points, ordered along the body."""
        n = len(rings[0])
        for r, s in zip(rings, rings[1:]):
            for i in range(n):
                j = (i + 1) % n
                self.quad(colour, r[i], r[j], s[j], s[i], middle(r + s))
        if ends:
            for ring, following in ((rings[0], rings[1]), (rings[-1], rings[-2])):
                for i in range(n):
                    self.triangle(colour, middle(ring), ring[i], ring[(i + 1) % n], middle(following))

    def tube(self, colour, x, y, sections, sides=14):
        """Round body along Z; sections: (z, radius, rise of the middle)."""
        self.loft(colour, [[(x + r * math.cos(2 * math.pi * i / sides), y + up + r * math.sin(2 * math.pi * i / sides), z) for i in range(sides)]
                           for z, r, up in sections])

    def plate(self, colour, corners, thick, axis=1):
        """A flat part such as a wing: four corners (leading root, leading tip, trailing tip, trailing root) given a thickness."""
        low = [tuple(v - thick / 2 * (k == axis) for k, v in enumerate(p)) for p in corners]
        high = [tuple(v + thick / 2 * (k == axis) for k, v in enumerate(p)) for p in corners]
        inside = middle(low + high)
        self.quad(colour, *high, inside)
        self.quad(colour, *low, inside)
        for i in range(4):
            j = (i + 1) % 4
            self.quad(colour, low[i], low[j], high[j], high[i], inside)

    def write(self):
        binary = b""
        views, accessors, materials, primitives = [], [], [], []
        for colour, triangles in self.parts.items():
            positions, normals = [], []
            for t in triangles:
                u = [t[1][k] - t[0][k] for k in range(3)]
                v = [t[2][k] - t[0][k] for k in range(3)]
                n = (u[1] * v[2] - u[2] * v[1], u[2] * v[0] - u[0] * v[2], u[0] * v[1] - u[1] * v[0])
                length = math.sqrt(sum(k * k for k in n))
                if length < 1e-9:
                    continue
                for p in t:
                    positions.append(p)
                    normals.append(tuple(k / length for k in n))
            indices = []
            for data, target in ((positions, 34962), (normals, 34962)):
                raw = b"".join(struct.pack("<3f", *p) for p in data)
                views.append({"buffer": 0, "byteOffset": len(binary), "byteLength": len(raw), "target": target})
                binary += raw
                accessor = {"bufferView": len(views) - 1, "componentType": 5126, "count": len(data), "type": "VEC3"}
                if data is positions:
                    accessor["min"] = [min(p[k] for p in struct.iter_unpack("<3f", raw)) for k in range(3)]
                    accessor["max"] = [max(p[k] for p in struct.iter_unpack("<3f", raw)) for k in range(3)]
                accessors.append(accessor)
                indices.append(len(accessors) - 1)
            red, green, blue = (int(colour[i:i + 2], 16) / 255 for i in (1, 3, 5))
            materials.append({"name": colour, "doubleSided": True, "pbrMetallicRoughness": {
                # glTF colours are linear light, not the screen's.
                "baseColorFactor": [round(c ** 2.2, 4) for c in (red, green, blue)] + [1], "metallicFactor": 0, "roughnessFactor": 0.75}})
            primitives.append({"attributes": {"POSITION": indices[0], "NORMAL": indices[1]}, "material": len(materials) - 1, "mode": 4})
        tree = {"asset": {"version": "2.0", "generator": "NAVAREA / NOTAM Visualizer scripts/make-models.py"}, "scene": 0,
                "scenes": [{"nodes": [0]}], "nodes": [{"mesh": 0, "name": self.name}], "meshes": [{"name": self.name, "primitives": primitives}],
                "materials": materials, "accessors": accessors, "bufferViews": views, "buffers": [{"byteLength": len(binary)}]}
        text = json.dumps(tree, separators=(",", ":")).encode()
        text += b" " * (-len(text) % 4)
        OUT.mkdir(parents=True, exist_ok=True)
        body = struct.pack("<II", len(text), 0x4E4F534A) + text + struct.pack("<II", len(binary), 0x004E4942) + binary
        (OUT / (self.name + ".glb")).write_bytes(struct.pack("<4sII", b"glTF", 2, 12 + len(body)) + body)
        print("%-12s %6d triangles %8d bytes" % (self.name, sum(len(t) for t in self.parts.values()), 12 + len(body)))


def mirrored(points):
    return [(-x, y, z) for x, y, z in points]


def ship():
    """A 200 m container ship, waterline at 0."""
    m = Model("ship")
    stations = [(-100, 12, 8), (-92, 15, 13), (-70, 16, 15.5), (40, 16, 16), (66, 14.5, 12), (84, 10, 5.5), (95, 4.5, 1.6), (101, 0.6, 0.2)]

    def hull(low, high, share):
        return [[(-w0, low, z), (-w1, high + rise(z), z), (w1, high + rise(z), z), (w0, low, z)]
                for z, deck, water in stations for w0, w1 in [(water, water + (deck - water) * share)]]

    def rise(z):
        return max(0, (z - 60) / 41) * 4
    m.loft("#7d1f24", hull(-8, 1, 0.2))
    m.loft("#16324f", [[(-d * 0.2 - w * 0.8, 1, z), (-d, 11 + rise(z), z), (d, 11 + rise(z), z), (d * 0.2 + w * 0.8, 1, z)] for z, d, w in stations])
    for a, b in zip(stations, stations[1:]):
        m.quad("#8a4b32", (-a[1], 11.1 + rise(a[0]), a[0]), (-b[1], 11.1 + rise(b[0]), b[0]), (b[1], 11.1 + rise(b[0]), b[0]), (a[1], 11.1 + rise(a[0]), a[0]), (0, 0, a[0]))
    colours = ["#c8452f", "#2f74b5", "#3b9a63", "#d9a02b", "#8d99a6", "#e5e8ea", "#1f4e79"]
    pick = 0
    for bay in range(9):
        z = -56 + bay * 13.6
        wide = 12.6 if z < 46 else 9.6 if z < 62 else 7
        tiers = 4 if bay < 6 else 3 if bay < 8 else 2
        for row in range(int(2 * wide // 4.2)):
            x = -wide + row * 4.2
            height = tiers - (pick * 7 % 3 == 0)
            for tier in range(height):
                m.box(colours[(pick * 5 + tier * 3) % len(colours)], x + 0.1, x + 3.9, 11.6 + tier * 3.1, 14.5 + tier * 3.1, z, z + 12.4)
            pick += 1
    m.box("#f2f5f7", -14, 14, 11, 33, -78, -66)
    m.box("#f2f5f7", -17, 17, 33, 37, -76, -67)
    m.box("#1c2b39", -16.5, 16.5, 34.2, 35.9, -67.1, -66.8)
    for floor in range(4):
        m.box("#1c2b39", -12.5, 12.5, 17 + floor * 4, 18.4 + floor * 4, -66.1, -65.8)
    m.box("#c8452f", -4, 4, 11, 39, -90, -82)
    m.box("#f2f5f7", -4.1, 4.1, 32, 35, -90.1, -81.9)
    m.box("#dfe6ec", -0.5, 0.5, 37, 48, -72, -71)
    m.box("#dfe6ec", -5, 5, 44, 44.8, -72, -71)
    m.box("#dfe6ec", -0.5, 0.5, 14, 27, 91, 92)
    m.write()


def aircraft():
    """A 38 m airliner, middle of the body at 0."""
    m = Model("aircraft")
    white, blue, grey, dark = "#f4f7fa", "#1f6fc4", "#aeb9c4", "#24313d"
    body = [(-19, 0.25, 1.25), (-17, 0.75, 1.0), (-13.5, 1.35, 0.6), (-9, 1.9, 0.12), (-6, 2, 0), (11, 2, 0), (14, 1.82, -0.06), (16.4, 1.35, -0.22), (18, 0.75, -0.42),
            (18.9, 0.2, -0.55)]
    m.tube(white, 0, 0, body)
    for side in (-1, 1):
        x = 2.02 * side
        m.box(dark, min(x, x - 0.06 * side), max(x, x - 0.06 * side), 0.35, 0.75, -8, 11.5)
        m.box(blue, min(x, x - 0.08 * side), max(x, x - 0.08 * side), -0.35, 0.1, -8, 12)
    m.loft(dark, [[(-1.1, 0.35, 16.2), (1.1, 0.35, 16.2), (0.8, 1.0, 15.7), (-0.8, 1.0, 15.7)], [(-0.7, 0.1, 17.35), (0.7, 0.1, 17.35), (0.6, 0.72, 16.6), (-0.6, 0.72, 16.6)]])
    wing = [(1.6, -0.9, 4.6), (17, 0.5, -5), (17, 0.5, -6.6), (1.6, -0.9, -3.4)]
    tail = [(0.5, 1.2, -13.2), (6.2, 1.6, -17), (6.2, 1.6, -18.2), (0.5, 1.2, -17.2)]
    for part, thick in ((wing, 0.42), (tail, 0.25)):
        m.plate(grey, part, thick)
        m.plate(grey, list(reversed(mirrored(part))), thick)
    for side in (-1, 1):
        x = 17 * side
        m.plate(blue, [(x, 0.5, -5), (x + 0.5 * side, 2.6, -6.4), (x + 0.5 * side, 2.6, -7), (x, 0.5, -6.6)], 0.16, axis=0)
        m.tube(white, 5.8 * side, -1.95, [(6.1, 1.05, 0), (5.2, 1.2, 0), (2.6, 1.15, 0), (1.2, 0.75, 0.05)], 12)
        m.tube(dark, 5.8 * side, -1.95, [(6.14, 0.15, 0), (6.15, 0.92, 0)], 12)
        m.box(grey, 5.65 * side - 0.15, 5.65 * side + 0.15, -1.2, -0.45, 1.5, 4.6)
    m.plate(blue, [(0, 1.4, -11.2), (0, 7.4, -16.6), (0, 7.4, -18.6), (0, 1.4, -17.4)], 0.32, axis=0)
    m.write()


def port():
    """A container quay about 420 m long, the water on its +Z side."""
    m = Model("port")
    m.box("#9aa3a8", -210, 210, -12, 4, -150, 0)
    m.box("#6d767c", -210, 210, 4, 4.4, -22, -2)
    for x in (-120, 0, 120):
        for side in (-13, 13):
            m.box("#e8a317", x + side - 1.4, x + side + 1.4, 4, 48, -6, -3)
            m.box("#e8a317", x + side - 1.4, x + side + 1.4, 4, 48, -34, -31)
            m.box("#e8a317", x + side - 1.2, x + side + 1.2, 44, 47, -34, -3)
        m.box("#e8a317", x - 14, x + 14, 45, 48, -20, -17)
        m.box("#c98a0c", x - 3, x + 3, 47, 50, -52, 58)
        m.box("#e8a317", x - 1, x + 1, 48, 76, -19, -17)
        m.loft("#c98a0c", [[(x - 0.7, 74, -18), (x + 0.7, 74, -18), (x + 0.7, 76, -18), (x - 0.7, 76, -18)], [(x - 0.7, 49, 44), (x + 0.7, 49, 44), (x + 0.7, 51, 44), (x - 0.7, 51, 44)]])
        m.box("#f2f5f7", x - 3, x + 3, 41, 46, 14, 20)
    colours = ["#c8452f", "#2f74b5", "#3b9a63", "#d9a02b", "#8d99a6", "#1f4e79"]
    n = 0
    for x in range(-190, 180, 26):
        for z in range(-128, -44, 14):
            height = 3 + (n * 7 % 4) * 3
            m.box(colours[n * 5 % len(colours)], x, x + 22, 4, 4 + height, z, z + 10)
            n += 1
    m.box("#dfe6ec", -205, -130, 4, 22, -148, -134)
    m.box("#56616a", -207, -128, 22, 23.5, -149, -133)
    m.write()


def airport():
    """A 1.2 km runway (shortened for show), a terminal and a control tower."""
    m = Model("airport")
    m.box("#3c434a", -23, 23, -3, 1.2, -600, 600)
    for z in range(-560, 561, 80):
        m.box("#f2f5f7", -1.2, 1.2, 1.2, 1.5, z - 18, z + 18)
    for end in (-585, 585):
        for x in range(-18, 19, 6):
            m.box("#f2f5f7", x - 1.4, x + 1.4, 1.2, 1.5, end - 12, end + 12)
    m.box("#59636b", 60, 78, -3, 1, -520, 520)
    for z in (-480, 0, 480):
        m.box("#59636b", 20, 62, -3, 1, z - 9, z + 9)
    m.box("#7b858c", 78, 250, -3, 0.9, -210, 210)
    m.box("#dfe6ec", 190, 246, 0, 20, -170, 170)
    m.box("#2b4a66", 189.4, 190.2, 5, 15, -165, 165)
    m.box("#aeb9c4", 184, 250, 20, 22, -174, 174)
    for z in (-120, -40, 40, 120):
        m.box("#c3ccd4", 160, 190, 4, 10, z - 4, z + 4)
    for r0, r1, y0, y1, colour in ((7, 5.5, 0, 46, "#e4e9ed"), (8, 11.5, 46, 50, "#aeb9c4"), (11, 12.5, 50, 57, "#24435e"), (13, 9, 57, 60, "#e4e9ed")):
        low = [(215 + r0 * math.cos(math.pi * i / 6), y0, 215 + r0 * math.sin(math.pi * i / 6)) for i in range(12)]
        high = [(215 + r1 * math.cos(math.pi * i / 6), y1, 215 + r1 * math.sin(math.pi * i / 6)) for i in range(12)]
        m.loft(colour, [low, high])
    m.box("#c8452f", 214.5, 215.5, 60, 72, 214.5, 215.5)
    m.write()


if __name__ == "__main__":
    ship()
    aircraft()
    port()
    airport()
