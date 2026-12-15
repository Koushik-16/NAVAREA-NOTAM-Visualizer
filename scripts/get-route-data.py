"""Downloads the reference data the ship and flight route planners use, and writes it, compact, into
src/main/resources/data/ so that it is built into the application and works offline:

  marnet.tsv.gz     the global sea-lane network (Eurostat SeaRoute "marnet", 5 km, EUPL-1.2), one lane segment a line:
                    passage name (suez, panama, malacca, ... or empty), then lon,lat points
  tss.tsv.gz        IMO routeing measures mapped in OpenStreetMap (ODbL): traffic separation lanes (drawn in the
                    direction of traffic), separation zones and lines, roundabouts, precautionary areas, inshore
                    traffic zones, deep-water and recommended routes. One feature a line: type, name, closed (1 for an
                    area), then lon,lat points
  ports.tsv.gz      sea ports from UN/LOCODE (UNECE, via the datasets/un-locode copy, PDDL): LOCODE, name, country,
                    lat, lon
  navaids.tsv.gz    VOR, NDB, DME and TACAN beacons from OurAirports (public domain): ident, name, type,
                    frequency (kHz), lat, lon, elevation (ft), country, magnetic variation (deg)
  aerodromes.tsv.gz rebuilt with elevation, type and IATA code (scripts/update-aerodromes.py)
  WMM.COF           the World Magnetic Model 2025 coefficients (NOAA NCEI, public domain)

    python.bat scripts\\get-route-data.py            everything
    python.bat scripts\\get-route-data.py tss        only some: marnet tss ports navaids aerodromes wmm

Needs the internet; run it on a computer with a network, then build. The OpenStreetMap part asks the public Overpass
API area by area and waits and retries when it is busy, so it can take some minutes.
"""
import csv
import gzip
import io
import json
import os
import re
import sqlite3
import struct
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from pathlib import Path

USER_AGENT = "route-data-download/1.0 (Python urllib)"
ROOT = Path(__file__).resolve().parent.parent
DATA = ROOT / "src" / "main" / "resources" / "data"
CACHE = ROOT / ".dev" / "route-data-cache"

MARNET_URL = "https://raw.githubusercontent.com/eurostat/searoute/master/modules/core/src/main/resources/marnet/marnet_plus_5km.gpkg"
LOCODE_URL = "https://raw.githubusercontent.com/datasets/un-locode/main/data/code-list.csv"
NAVAIDS_URL = "https://davidmegginson.github.io/ourairports-data/navaids.csv"
AIRPORTS_URL = "https://davidmegginson.github.io/ourairports-data/airports.csv"
WMM_URL = "https://www.ncei.noaa.gov/sites/default/files/2024-12/WMM2025COF.zip"
OVERPASS = ["https://z.overpass-api.de/api/interpreter", "https://overpass-api.de/api/interpreter",
            "https://lz4.overpass-api.de/api/interpreter"]
# IMO routeing measures. recommended_track is left out: in OpenStreetMap it is mostly national fairway tracks
# (over 20,000 along Norway's coast alone), which the routing and the Rule 10 check do not use.
TSS_TYPES = ("separation_lane|separation_zone|separation_line|separation_boundary|separation_roundabout|"
             "separation_crossing|precautionary_area|inshore_traffic_zone|deep_water_route_centreline|"
             "deep_water_route_part|recommended_route_centreline|two-way_route_part")


def fetch(url, cache_name=None, data=None, timeout=180, attempts=4):
    if cache_name:
        cached = CACHE / cache_name
        if cached.exists() and time.time() - cached.stat().st_mtime < 7 * 86400:
            return cached.read_bytes()
    body = urllib.parse.urlencode(data).encode() if data else None
    for attempt in range(1, attempts + 1):
        try:
            request = urllib.request.Request(url, data=body, headers={"User-Agent": USER_AGENT})
            with urllib.request.urlopen(request, timeout=timeout) as response:
                content = response.read()
            if cache_name:
                CACHE.mkdir(parents=True, exist_ok=True)
                (CACHE / cache_name).write_bytes(content)
            return content
        except (urllib.error.URLError, OSError) as e:
            if attempt == attempts:
                raise
            print("   retrying %s (%s)" % (url.split("/")[2], getattr(e, "reason", e)), flush=True)
            time.sleep(10 * attempt)


def write_gz(name, lines):
    DATA.mkdir(parents=True, exist_ok=True)
    with gzip.open(DATA / name, "wt", encoding="utf-8", newline="\n") as out:
        for line in lines:
            out.write(line + "\n")
    print("   %s: %d lines, %.0f kB" % (name, len(lines), (DATA / name).stat().st_size / 1024), flush=True)


def pt(lon, lat):
    return "%.5f,%.5f" % (lon, lat)


# ---- Sea-lane network ----

def gpkg_lines(blob):
    """The line strings in a GeoPackage geometry (header, then WKB LineString or MultiLineString)."""
    envelope = (blob[3] >> 1) & 7
    wkb = blob[8 + {0: 0, 1: 32, 2: 48, 3: 48, 4: 64}[envelope]:]

    def read(o):
        order = "<" if wkb[o] == 1 else ">"
        kind = struct.unpack(order + "I", wkb[o + 1:o + 5])[0] % 1000
        o += 5
        n = struct.unpack(order + "I", wkb[o:o + 4])[0]
        o += 4
        if kind == 2:
            return [[struct.unpack(order + "dd", wkb[o + 16 * i:o + 16 * i + 16]) for i in range(n)]], o + 16 * n
        if kind == 5:
            out = []
            for _ in range(n):
                part, o = read(o)
                out += part
            return out, o
        raise ValueError("geometry type %d" % kind)
    return read(0)[0]


def marnet():
    print("Sea-lane network (Eurostat SeaRoute marnet, 5 km)", flush=True)
    path = CACHE / "marnet_plus_5km.gpkg"
    fetch(MARNET_URL, "marnet_plus_5km.gpkg", timeout=300)
    db = sqlite3.connect(str(path))
    lines = []
    for blob, passage in db.execute("SELECT geometry, pass FROM type"):
        for line in gpkg_lines(blob):
            lines.append((passage or "") + "\t" + " ".join(pt(x, y) for x, y in line))
    db.close()
    write_gz("marnet.tsv.gz", lines)


# ---- IMO routeing measures from OpenStreetMap ----

def stitch(ways):
    """Joins way pieces (lists of points) that share ends into the longest lines possible: rings from multipolygons."""
    pieces = [list(w) for w in ways if len(w) >= 2]
    out = []
    while pieces:
        line = pieces.pop()
        grown = True
        while grown and line[0] != line[-1]:
            grown = False
            for i, p in enumerate(pieces):
                if p[0] == line[-1]:
                    line += p[1:]
                elif p[-1] == line[-1]:
                    line += p[::-1][1:]
                elif p[-1] == line[0]:
                    line = p[:-1] + line
                elif p[0] == line[0]:
                    line = p[::-1][:-1] + line
                else:
                    continue
                pieces.pop(i)
                grown = True
                break
        out.append(line)
    return out


def overpass(query):
    for round_ in range(6):
        for server in OVERPASS:
            try:
                text = fetch(server, data={"data": query}, timeout=240, attempts=1).decode("utf-8")
                if text.lstrip().startswith("{"):
                    return json.loads(text)
            except (urllib.error.URLError, OSError, ValueError):
                pass
        wait = 15 * 2 ** round_
        print("   Overpass busy, waiting %d s" % wait, flush=True)
        time.sleep(wait)
    raise SystemExit("The Overpass API did not answer; try again later.")


def tss():
    print("IMO routeing measures (OpenStreetMap seamarks, Overpass API)", flush=True)
    features, seen = [], set()
    for south in range(-90, 90, 30):
        for west in range(-180, 180, 45):
            box = "%d,%d,%d,%d" % (south, west, south + 30, west + 45)
            query = ('[out:json][timeout:180];(way["seamark:type"~"^(%s)$"](%s);relation["seamark:type"~"^(%s)$"](%s););out geom;'
                     % (TSS_TYPES, box, TSS_TYPES, box))
            result = overpass(query)
            count = 0
            for e in result.get("elements", []):
                key = (e["type"], e["id"])
                if key in seen:
                    continue
                seen.add(key)
                tags = e.get("tags", {})
                kind = tags.get("seamark:type", "")
                name = (tags.get("seamark:name") or tags.get("name") or "").replace("\t", " ")
                if e["type"] == "way":
                    parts = [[(p["lon"], p["lat"]) for p in e.get("geometry", [])]]
                else:
                    outer = [[(p["lon"], p["lat"]) for p in m.get("geometry", [])]
                             for m in e.get("members", []) if m.get("type") == "way" and m.get("role", "outer") in ("outer", "")]
                    parts = stitch(outer)
                for part in parts:
                    if len(part) < 2:
                        continue
                    closed = "1" if part[0] == part[-1] and len(part) >= 4 else "0"
                    features.append("%s\t%s\t%s\t%s" % (kind, name, closed, " ".join(pt(x, y) for x, y in part)))
                    count += 1
            if count:
                print("   %s: %d features" % (box, count), flush=True)
            time.sleep(2)
    write_gz("tss.tsv.gz", features)


# ---- Ports ----

def locode_position(text):
    m = re.match(r"^(\d{2})(\d{2})([NS])\s+(\d{3})(\d{2})([EW])$", (text or "").strip())
    if not m:
        return None
    lat = int(m.group(1)) + int(m.group(2)) / 60
    lon = int(m.group(4)) + int(m.group(5)) / 60
    return (-lat if m.group(3) == "S" else lat), (-lon if m.group(6) == "W" else lon)


def ports():
    print("Ports (UN/LOCODE)", flush=True)
    text = fetch(LOCODE_URL, "code-list.csv").decode("utf-8")
    rows = {}
    for row in csv.DictReader(io.StringIO(text)):
        function = row.get("Function") or ""
        position = locode_position(row.get("Coordinates"))
        if not function.startswith("1") or not position or not row.get("Location"):
            continue
        code = row["Country"] + row["Location"]
        name = (row.get("NameWoDiacritics") or row.get("Name") or "").replace("\t", " ").strip()
        rows[code] = "%s\t%s\t%s\t%.4f\t%.4f" % (code, name, row["Country"], position[0], position[1])
    write_gz("ports.tsv.gz", [rows[k] for k in sorted(rows)])


# ---- Beacons ----

def navaids():
    print("Navaids (OurAirports)", flush=True)
    text = fetch(NAVAIDS_URL, "navaids.csv").decode("utf-8")
    out = []
    for row in csv.DictReader(io.StringIO(text)):
        try:
            lat, lon = float(row["latitude_deg"]), float(row["longitude_deg"])
        except ValueError:
            continue
        ident = row["ident"].strip().upper()
        if not re.match(r"^[A-Z0-9]{1,5}$", ident):
            continue
        out.append("\t".join([ident, row["name"].replace("\t", " ").strip(), row["type"], row.get("frequency_khz") or "",
                              "%.5f" % lat, "%.5f" % lon, row.get("elevation_ft") or "", row.get("iso_country") or "",
                              row.get("magnetic_variation_deg") or ""]))
    write_gz("navaids.tsv.gz", sorted(out))


def aerodromes():
    print("Aerodromes (OurAirports)", flush=True)
    fetch(AIRPORTS_URL, "airports.csv", timeout=300)
    subprocess.run([sys.executable, str(ROOT / "scripts" / "update-aerodromes.py"), str(CACHE / "airports.csv"),
                    str(DATA / "aerodromes.tsv.gz")], check=True)


def wmm():
    print("World Magnetic Model 2025 (NOAA NCEI)", flush=True)
    archive = zipfile.ZipFile(io.BytesIO(fetch(WMM_URL, "WMM2025COF.zip")))
    name = next(n for n in archive.namelist() if n.upper().endswith("WMM.COF"))
    (DATA / "WMM.COF").write_bytes(archive.read(name))
    print("   WMM.COF written", flush=True)


STEPS = {"marnet": marnet, "tss": tss, "ports": ports, "navaids": navaids, "aerodromes": aerodromes, "wmm": wmm}

if __name__ == "__main__":
    wanted = sys.argv[1:] or list(STEPS)
    if any(w not in STEPS for w in wanted):
        sys.exit(__doc__)
    CACHE.mkdir(parents=True, exist_ok=True)
    for step in wanted:
        STEPS[step]()
    print("Done. Build the application to include the new data.")
