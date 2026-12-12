"""Downloads land heights and sea depths for the 3D globe: ETOPO1 (1 arc-minute, NOAA, public domain) from the NOAA
CoastWatch ERDDAP server, band by band, and writes maps/terrain/<name>.dem (int16 little-endian, rows from north
to south) with <name>.json describing it. The application reads every .dem + .json pair in that folder, finest first.

    python.bat scripts\\get-terrain.py world                      whole world, 2 arc-minutes (117 MB)
    python.bat scripts\\get-terrain.py south-asia 55 -5 105 40 1  a region at 1 arc-minute: west south east north step

Needs the internet once; copy the files in maps\\terrain to an offline computer afterwards.
"""
import array
import json
import os
import sys
import time
import urllib.request

LAT_POINTS, LON_POINTS = 10801, 21601  # etopo180: latitude -90..90, longitude -180..180, every arc-minute
BAND_ROWS = 540


def main():
    args = sys.argv[1:]
    if not args or args[0] in ("-h", "--help"):
        sys.exit(__doc__)
    name = args[0]
    if len(args) == 1:
        west, south, east, north, step = -180, -90, 180, 90, 2
    elif len(args) == 6:
        west, south, east, north = (float(a) for a in args[1:5])
        step = int(args[5])
    else:
        sys.exit(__doc__)
    if not (-180 <= west < east <= 180 and -90 <= south < north <= 90 and 1 <= step <= 60):
        sys.exit("The area must be west < east within -180..180, south < north within -90..90, step 1 to 60.")
    if not all(c.isalnum() or c in "-_" for c in name):
        sys.exit("The name may hold only letters, digits, - and _.")

    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    out_dir = os.path.join(root, "maps", "terrain")
    os.makedirs(out_dir, exist_ok=True)

    # Grid indices: latitude index 0 is -90, longitude index 0 is -180, one per arc-minute.
    i_west, i_east = round((west + 180) * 60), round((east + 180) * 60)
    j_south, j_north = round((south + 90) * 60), round((north + 90) * 60)
    i_east = i_west + (i_east - i_west) // step * step
    j_south = j_north - (j_north - j_south) // step * step
    cols = (i_east - i_west) // step + 1
    rows = (j_north - j_south) // step + 1

    data = array.array("h")
    top = j_north
    while top >= j_south:
        bottom = max(j_south, top - (BAND_ROWS - 1) * step)
        url = ("https://coastwatch.pfeg.noaa.gov/erddap/griddap/etopo180.esriAscii?altitude"
               "%%5B%d:%d:%d%%5D%%5B%d:%d:%d%%5D" % (bottom, step, top, i_west, step, i_east))
        for attempt in range(6):
            try:
                text = urllib.request.urlopen(url, timeout=600).read().decode("ascii")
                break
            except Exception as error:  # a broken connection is retried
                print("rows %d..%d, attempt %d failed: %s" % (top, bottom, attempt + 1, error), flush=True)
                time.sleep(10 * (attempt + 1))
        else:
            sys.exit("Could not download rows %d..%d." % (top, bottom))
        lines = text.split("\n")
        header = {}
        for line in lines[:6]:
            key, value = line.split()
            header[key.lower()] = float(value)
        ncols, nrows, nodata = int(header["ncols"]), int(header["nrows"]), header["nodata_value"]
        if ncols != cols:
            sys.exit("Unexpected answer: %d columns, expected %d." % (ncols, cols))
        band = array.array("h")
        for line in lines[6:]:
            for value in line.split():
                x = float(value)
                band.append(0 if x == nodata else int(round(max(-32768, min(32767, x)))))
        if len(band) != ncols * nrows:
            sys.exit("Unexpected answer: %d values, expected %d." % (len(band), ncols * nrows))
        data.extend(band)
        print("%s: %d of %d rows" % (name, len(data) // cols, rows), flush=True)
        top = bottom - step
    if len(data) != rows * cols:
        sys.exit("Got %d values, expected %d." % (len(data), rows * cols))
    if sys.byteorder != "little":
        data.byteswap()
    with open(os.path.join(out_dir, name + ".dem.part"), "wb") as f:
        data.tofile(f)
    os.replace(os.path.join(out_dir, name + ".dem.part"), os.path.join(out_dir, name + ".dem"))
    meta = {
        "name": name,
        "source": "ETOPO1 Ice Surface, 1 arc-minute (NOAA National Centers for Environmental Information)"
                  + ("" if step == 1 else ", every %d points" % step) + ", via NOAA CoastWatch ERDDAP dataset etopo180",
        "license": "Public domain (US Government work). Cite: Amante, C. and B.W. Eakins, 2009. ETOPO1 1 Arc-Minute Global "
                   "Relief Model. NOAA Technical Memorandum NESDIS NGDC-24. doi:10.7289/V5C8276M",
        "credit": "Heights and depths: ETOPO1, NOAA NCEI",
        "format": "int16 little-endian, metres above (+) or below (-) sea level, rows from north to south, cell centres",
        "cols": cols, "rows": rows,
        "westCentre": i_west / 60 - 180, "southCentre": j_south / 60 - 90,
        "northCentre": j_north / 60 - 90, "eastCentre": i_east / 60 - 180,
        "cellDegrees": step / 60, "min": min(data), "max": max(data),
    }
    with open(os.path.join(out_dir, name + ".json"), "w") as f:
        json.dump(meta, f, indent=2)
    print("Done: maps/terrain/%s.dem, %d x %d points, %d to %d m." % (name, cols, rows, meta["min"], meta["max"]), flush=True)


if __name__ == "__main__":
    main()
