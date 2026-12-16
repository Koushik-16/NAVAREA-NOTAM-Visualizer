"""Downloads free high-resolution elevation tiles for the 3D globe into the terrain import folder
(maps\\terrain\\import, or TERRAIN_DIR\\import from devices.ini). The running application converts each file
there into a terrain grid within a minute; files left there while it is stopped are converted at its next start.

    python.bat scripts\\get-dem.py cop90                       Copernicus GLO-90 (3 arc-seconds, about 90 m), South Asia
    python.bat scripts\\get-dem.py cop90 66 5 98 37            the same for an area: west south east north (degrees)
    python.bat scripts\\get-dem.py cop30 72 15 74 19           Copernicus GLO-30 (1 arc-second, about 30 m)
    python.bat scripts\\get-dem.py etopo15 60 0 105 30         ETOPO 2022 (15 arc-seconds, about 450 m), land and sea floor
    python.bat scripts\\get-dem.py cop90 --list                 how many tiles and how much, without downloading
    python.bat scripts\\get-dem.py cop30 60 5 98 26 --coast      only the tiles on a coast (land with sea beside it)

Options: --list (count only), --jobs N (downloads at once, default 4), --to FOLDER (somewhere else, for example a
USB stick for an offline computer: copy its files into that computer's maps\\terrain\\import), --coast (Copernicus
only: just the tiles along the coast, where the warnings are, for 30 m detail without the whole interior).

Copernicus DEM is land only: its sea is at 0 m, so the globe shows the sea depths of a coarser grid there
(ETOPO1 is already installed; etopo15 is finer). Tiles already converted, or already waiting, are skipped,
and an interrupted download continues where it stopped when run again.

Copernicus DEM: © DLR e.V. 2010-2014 and © Airbus Defence and Space GmbH 2014-2018 provided under COPERNICUS by the
European Union and ESA; all rights reserved. Free to use, also commercially, with this notice
(https://spacedata.copernicus.eu/documents/20123/121286/CSCDA_ESA_Mission-specific+Annex_31_Oct_22.pdf).
The tiles come from the public copy on Amazon Web Services (registry.opendata.aws/copernicus-dem).
ETOPO 2022: NOAA National Centers for Environmental Information, public domain (doi:10.25921/fd45-gt74).
"""
import concurrent.futures
import json
import math
import os
import shutil
import sys
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path

USER_AGENT = "terrain-download/1.0 (Python urllib)"
SOUTH_ASIA = (60.0, 5.0, 98.0, 37.0)

COPERNICUS_LICENSE = ("Copernicus DEM: © DLR e.V. 2010-2014 and © Airbus Defence and Space GmbH 2014-2018 provided under "
                      "COPERNICUS by the European Union and ESA; all rights reserved. Free to use with this notice.")
SOURCES = {
    "cop90": {
        "base": "https://copernicus-dem-90m.s3.amazonaws.com/",
        "code": "30", "title": "Copernicus GLO-90", "arc": "3 arc-seconds, about 90 m",
        "credit": "Heights: Copernicus DEM GLO-90 © DLR e.V. 2010-2014 and © Airbus Defence and Space GmbH 2014-2018 "
                  "provided under COPERNICUS by the European Union and ESA",
    },
    "cop30": {
        "base": "https://copernicus-dem-30m.s3.amazonaws.com/",
        "code": "10", "title": "Copernicus GLO-30", "arc": "1 arc-second, about 30 m",
        "credit": "Heights: Copernicus DEM GLO-30 © DLR e.V. 2010-2014 and © Airbus Defence and Space GmbH 2014-2018 "
                  "provided under COPERNICUS by the European Union and ESA",
    },
    "etopo15": {
        "base": "https://www.ngdc.noaa.gov/mgg/global/relief/ETOPO2022/data/15s/15s_surface_elev_gtif/",
        "title": "ETOPO 2022", "arc": "15 arc-seconds, about 450 m",
        "credit": "Heights and depths: ETOPO 2022, NOAA NCEI",
    },
}


def project_folder(key, default):
    project = Path(__file__).resolve().parent.parent
    folder = default
    try:
        for line in (project / "devices.ini").read_text(encoding="utf-8").splitlines():
            name, _, value = line.partition("=")
            if name.strip() == key and value.strip():
                folder = value.strip()
    except OSError:
        pass
    path = Path(folder)
    return path if path.is_absolute() else project / path


def fetch(url, timeout=60, attempts=4):
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    for attempt in range(1, attempts + 1):
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                return response.read()
        except (urllib.error.URLError, OSError) as e:
            if attempt == attempts:
                sys.exit("Could not read %s: %s" % (url, getattr(e, "reason", e)))
            time.sleep(5 * attempt)


def hemi(value, positive, negative, width):
    return (positive if value >= 0 else negative) + str(abs(value)).zfill(width)


def copernicus_tiles(source, west, south, east, north, cache, coast=False):
    """Every land tile of the area, from the list of tiles that exist (sea-only tiles are not made). coast: only the
    tiles with a sea-only tile beside them (including diagonally), which hold the coastline."""
    spec = SOURCES[source]

    def name_of(lat, lon):
        lon = ((lon + 180) % 360) - 180
        return "Copernicus_DSM_COG_%s_%s_00_%s_00_DEM" % (spec["code"], hemi(lat, "N", "S", 2), hemi(lon, "E", "W", 3))
    list_file = cache / (source + "-tileList.txt")
    if not list_file.exists() or time.time() - list_file.stat().st_mtime > 30 * 86400:
        list_file.write_bytes(fetch(spec["base"] + "tileList.txt"))
    existing = set(list_file.read_text(encoding="utf-8").split())
    tiles = []
    for lat in range(math.floor(south), math.ceil(north)):
        for lon in range(math.floor(west), math.ceil(east)):
            ns, ew = hemi(lat, "N", "S", 2), hemi(lon, "E", "W", 3)
            name = "Copernicus_DSM_COG_%s_%s_00_%s_00_DEM" % (spec["code"], ns, ew)
            if name not in existing:
                continue
            if coast and all(name_of(lat + dy, lon + dx) in existing or abs(lat + dy) > 89
                             for dy in (-1, 0, 1) for dx in (-1, 0, 1)):
                continue
            tiles.append({
                "id": "%s-%s%s" % (source, ns.lower(), ew.lower()),
                "url": spec["base"] + name + "/" + name + ".tif",
                "about": {"name": "%s %s %s" % (spec["title"], ns, ew),
                          "source": "Copernicus DEM %s (%s), tile %s" % (spec["title"].split()[-1], spec["arc"], name),
                          "license": COPERNICUS_LICENSE, "credit": spec["credit"], "landOnly": True},
            })
    return tiles


def etopo_tiles(west, south, east, north):
    """15 x 15 degree tiles named after their north-west corner."""
    spec = SOURCES["etopo15"]
    tiles = []
    top = math.ceil(north / 15) * 15
    while top > south and top > -90:
        left = math.floor(west / 15) * 15
        while left < east and left < 180:
            ns, ew = hemi(top, "N", "S", 2), hemi(left, "E", "W", 3)
            name = "ETOPO_2022_v1_15s_%s%s_surface" % (ns, ew)
            tiles.append({
                "id": "etopo15-%s%s" % (ns.lower(), ew.lower()),
                "url": spec["base"] + name + ".tif",
                "about": {"name": "ETOPO 2022 %s %s" % (ns, ew),
                          "source": "ETOPO 2022 15 arc-second surface elevation (NOAA NCEI), tile " + name,
                          "license": "Public domain (US Government work). Cite: NOAA National Centers for Environmental "
                                     "Information, 2022: ETOPO 2022 15 Arc-Second Global Relief Model. doi:10.25921/fd45-gt74",
                          "credit": spec["credit"], "landOnly": False},
            })
            left += 15
        top -= 15
    return tiles


def remote_size(url):
    request = urllib.request.Request(url, method="HEAD", headers={"User-Agent": USER_AGENT})
    try:
        with urllib.request.urlopen(request, timeout=60) as response:
            return int(response.headers.get("Content-Length") or 0)
    except (urllib.error.URLError, OSError, ValueError):
        return 0


class Progress:
    def __init__(self, count):
        self.count, self.done, self.failed, self.bytes = count, 0, 0, 0
        self.started = time.time()
        self.lock = threading.Lock()

    def add(self, n):
        with self.lock:
            self.bytes += n

    def finished(self, tile, ok, note=""):
        with self.lock:
            self.done += 1
            if not ok:
                self.failed += 1
            rate = self.bytes / max(1.0, time.time() - self.started) / 1e6
            print("[%d/%d] %s %s %s(%.1f MB/s)" % (self.done, self.count, tile["id"], "ok" if ok else "FAILED", note, rate),
                  flush=True)


def download(tile, folder, progress, attempts=4):
    """Downloads to a hidden .part file (resuming one that is there), then puts the description beside it and
    renames, so the application sees the elevation file only when it is whole and described."""
    final = folder / (tile["id"] + ".tif")
    part = folder / ("." + tile["id"] + ".tif.part")
    for attempt in range(1, attempts + 1):
        try:
            have = part.stat().st_size if part.exists() else 0
            headers = {"User-Agent": USER_AGENT}
            if have:
                headers["Range"] = "bytes=%d-" % have
            request = urllib.request.Request(tile["url"], headers=headers)
            with urllib.request.urlopen(request, timeout=120) as response:
                if have and response.status != 206:
                    have = 0  # the server sent the whole file again
                total = response.headers.get("Content-Range", "").rpartition("/")[2] if response.status == 206 \
                    else response.headers.get("Content-Length")
                total = int(total) if total and total.isdigit() else None
                with open(part, "ab" if have else "wb") as out:
                    while True:
                        chunk = response.read(1 << 20)
                        if not chunk:
                            break
                        out.write(chunk)
                        progress.add(len(chunk))
            size = part.stat().st_size
            if total is not None and size != total:
                raise OSError("got %d of %d bytes" % (size, total))
            with open(part, "rb") as f:
                head = f.read(4)
            if head not in (b"II*\x00", b"MM\x00*", b"II+\x00", b"MM\x00+"):
                part.unlink()
                raise OSError("the server did not send a GeoTIFF")
            about = folder / (tile["id"] + ".json")
            about.write_text(json.dumps(tile["about"], ensure_ascii=False, indent=2), encoding="utf-8")
            os.replace(part, final)
            progress.finished(tile, True, "%.1f MB " % (size / 1e6))
            return True
        except urllib.error.HTTPError as e:
            if e.code == 416 and part.exists():
                part.unlink()  # what was there is longer than the file: start again
            elif e.code == 404:
                progress.finished(tile, False, "(not on the server) ")
                return False
            note = "HTTP %d" % e.code
        except (urllib.error.URLError, OSError, TimeoutError) as e:
            note = str(getattr(e, "reason", e))
        if attempt < attempts:
            time.sleep(5 * attempt)
    progress.finished(tile, False, "(%s) " % note)
    return False


def main():
    args = sys.argv[1:]
    if not args or args[0] in ("-h", "--help") or args[0] not in SOURCES:
        sys.exit(__doc__)
    source = args.pop(0)
    list_only = "--list" in args
    coast = "--coast" in args
    jobs, target = 4, None
    rest = []
    i = 0
    while i < len(args):
        if args[i] in ("--list", "--coast"):
            pass
        elif args[i] == "--jobs" and i + 1 < len(args):
            jobs = max(1, min(8, int(args[i + 1])))
            i += 1
        elif args[i] == "--to" and i + 1 < len(args):
            target = Path(args[i + 1])
            i += 1
        else:
            rest.append(args[i])
        i += 1
    if rest and len(rest) != 4:
        sys.exit(__doc__)
    west, south, east, north = (float(v) for v in rest) if rest else SOUTH_ASIA
    if not (-180 <= west < east <= 180 and -90 <= south < north <= 90):
        sys.exit("The area must be west < east within -180..180 and south < north within -90..90.")

    terrain = project_folder("TERRAIN_DIR", "maps/terrain")
    folder = target or terrain / "import"
    folder.mkdir(parents=True, exist_ok=True)
    cache = terrain / ".download-cache"
    cache.mkdir(parents=True, exist_ok=True)

    tiles = etopo_tiles(west, south, east, north) if source == "etopo15" else \
        copernicus_tiles(source, west, south, east, north, cache, coast)
    failed_folder = terrain / "import" / "failed"
    wanted = []
    for tile in tiles:
        if (terrain / (tile["id"] + ".json")).exists() or (folder / (tile["id"] + ".tif")).exists():
            continue  # converted already, or waiting to be
        if (failed_folder / (tile["id"] + ".tif")).exists():
            print("%s failed before (see %s); delete it there to try again" % (tile["id"], failed_folder))
            continue
        wanted.append(tile)
    print("%s, %g..%g E, %g..%g N: %d tiles, %d still to download, into %s"
          % (SOURCES[source]["title"], west, east, south, north, len(tiles), len(wanted), folder))
    if not wanted:
        return
    if list_only:
        sample = wanted[:: max(1, len(wanted) // 12)][:12]
        sizes = [s for s in (remote_size(t["url"]) for t in sample) if s]
        if sizes:
            print("About %.1f GB to download (from %d sample tiles)." % (sum(sizes) / len(sizes) * len(wanted) / 1e9, len(sizes)))
        return
    free = shutil.disk_usage(folder).free
    if free < 4 * 1024 ** 3:
        sys.exit("Less than 4 GB free in %s: stopping." % folder)

    progress = Progress(len(wanted))
    with concurrent.futures.ThreadPoolExecutor(max_workers=jobs) as pool:
        results = list(pool.map(lambda t: download(t, folder, progress), wanted))
    took = time.time() - progress.started
    print("Done: %d downloaded, %d failed, %.2f GB in %d min. The application converts them in the background "
          "(Admin > Terrain shows the progress)." % (results.count(True), results.count(False), progress.bytes / 1e9, took // 60))
    if results.count(False):
        print("Run the same command again to retry the failed tiles.")
        sys.exit(1)


if __name__ == "__main__":
    main()
