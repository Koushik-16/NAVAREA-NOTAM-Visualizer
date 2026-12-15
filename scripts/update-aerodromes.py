"""Rebuilds src/main/resources/data/aerodromes.tsv.gz from an OurAirports airports.csv (public domain):
ICAO code, name, latitude, longitude, country, elevation (ft), type, IATA code, tab-separated.
Usage: python scripts/update-aerodromes.py <airports.csv> <output.tsv.gz>
Download: https://davidmegginson.github.io/ourairports-data/airports.csv
"""
import csv
import gzip
import re
import sys

source, output = sys.argv[1], sys.argv[2]
code = re.compile(r"^[A-Z]{4}$")
rows = {}
with open(source, newline="", encoding="utf-8") as f:
    for row in csv.DictReader(f):
        if row["type"] == "closed":
            continue
        icao = row.get("icao_code") or row.get("gps_code") or ""
        if not code.match(icao) or icao in rows:
            continue
        name = row["name"].replace("\t", " ").strip()
        # Columns 6-8 (elevation in feet, OurAirports type, IATA code) are for the flight planner; older readers
        # use only the first five.
        elevation = row.get("elevation_ft") or ""
        rows[icao] = (icao, name, f'{float(row["latitude_deg"]):.5f}', f'{float(row["longitude_deg"]):.5f}', row["iso_country"],
                      elevation if re.match(r"^-?\d+$", elevation) else "", row["type"], (row.get("iata_code") or "").strip())

with gzip.open(output, "wt", encoding="utf-8", newline="\n") as out:
    for key in sorted(rows):
        out.write("\t".join(rows[key]) + "\n")
print(f"{len(rows)} aerodromes written to {output}")
