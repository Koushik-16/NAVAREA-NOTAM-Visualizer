"""Reads every file in the originals folder back into a running application, with no downloads.

Use it after a parser improvement or on a new database: empty the navnotam schema, start the
application, then run this. Files already stored are skipped, so running it twice is harmless.

    python scripts/reingest-originals.py "C:/Users/koush/Downloads/DPL Project/warning-files"

Storing needs an administrator account: set NAVNOTAM_USER and NAVNOTAM_PASSWORD, or answer the prompts.
"""
import re
import sys
import urllib.parse
from collections import Counter
from pathlib import Path

# The helper sits next to this script. Added explicitly, since python -I leaves the script's folder off the path.
sys.path.insert(0, str(Path(__file__).resolve().parent))
from navnotam_client import Client, default_base  # noqa: E402

BASE = (sys.argv[2] if len(sys.argv) > 2 else default_base()).rstrip("/") + "/"
PAKISTAN_FILES = "https://hydrography.paknavy.gov.pk/wp-content/plugins/navarea-warnings/custom_uploaded_warnings_for_navarea/"
INDIA_PAGE = "https://hydrobharat.gov.in/navarea-warnings"


def source_url(folder, file):
    if folder.startswith("pakistan"):
        return PAKISTAN_FILES + urllib.parse.quote(file.name)
    if folder.startswith("india"):
        return INDIA_PAGE
    if folder.startswith("china"):
        found = re.search(r"^Source (\S+)", file.read_text(encoding="utf-8", errors="replace"), re.M)
        return found.group(1) if found else ""
    return ""


def send(client, file, folder):
    query = {"source": folder}
    url = source_url(folder, file)
    if url:
        query["sourceUrl"] = url
    name = file.name.encode("ascii", "replace").decode()
    return client.upload("api/documents?" + urllib.parse.urlencode(query), name, file.read_bytes())[0]


def main():
    root = Path(sys.argv[1])
    client = Client(BASE)
    for folder in sorted(p for p in root.iterdir() if p.is_dir()):
        tally = Counter()
        for file in sorted(p for p in folder.iterdir() if p.is_file()):
            result = send(client, file, folder.name)
            tally[result["status"]] += 1
            tally["new"] += result["created"]
            tally["updated"] += result["updated"]
            if result["status"] not in ("INGESTED", "DUPLICATE_FILE"):
                print("  NOT STORED", file.name, result["message"])
        print(folder.name, dict(tally))


if __name__ == "__main__":
    main()
