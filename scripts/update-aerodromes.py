"""Rebuilds src/main/resources/data/aerodromes.tsv.gz from an OurAirports airports.csv (public domain).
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
        rows[icao] = (icao, name, f'{float(row["latitude_deg"]):.5f}', f'{float(row["longitude_deg"]):.5f}', row["iso_country"])

with gzip.open(output, "wt", encoding="utf-8", newline="\n") as out:
    for key in sorted(rows):
        out.write("\t".join(rows[key]) + "\n")
print(f"{len(rows)} aerodromes written to {output}")
