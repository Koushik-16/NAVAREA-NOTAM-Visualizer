"""Imports 2026 warnings from public websites into a running application. Safe to re-run: the
application refuses repeats, and warnings that changed are updated.

    python scripts/import-sources.py pakistan china india
    python scripts/import-sources.py pakistan --base http://localhost:8095/navnotam --year 26
    (without --base: the application on this computer, at APP_PORT from services.ini)

Storing needs an administrator account: set NAVNOTAM_USER and NAVNOTAM_PASSWORD, or answer the prompts.
Or, on the computer that runs the application, add --inbox: the files are put into its inbox folder
(INBOX_DIR in devices.ini) and the application reads them itself, so no sign-in is needed.

India's warnings exist only inside its page's app, so "india" also needs:
    pip install playwright    (it drives the Edge browser already on Windows)

The program names itself in its User-Agent and pauses between requests. China's text comes from
SeaLagom, an aggregator: see its terms at https://www.sealagom.com/terms/agents/ before using this
for an organisation. Nothing from any of these sources should be used for navigation.
"""
import argparse
import base64
import html
import http.client
import json
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from collections import Counter
from pathlib import Path

# The helper sits next to this script. Added explicitly, since python -I leaves the script's folder off the path.
sys.path.insert(0, str(Path(__file__).resolve().parent))
from navnotam_client import Client, default_base  # noqa: E402

USER_AGENT = "NavNotamImporter/1.0 (user-run import for a private warning database)"
PAUSE_SECONDS = 2.0
DOWNLOAD_LIMIT_SECONDS = 150

sys.stdout.reconfigure(encoding="utf-8", errors="replace")


def fetch(url, pause=PAUSE_SECONDS):
    time.sleep(pause)
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    for attempt in range(4):
        try:
            with urllib.request.urlopen(request, timeout=60) as response:
                # The socket timeout only notices silence, so a page that trickles needs its own limit.
                deadline = time.monotonic() + DOWNLOAD_LIMIT_SECONDS
                chunks = []
                while True:
                    chunk = response.read(65536)
                    if not chunk:
                        return b"".join(chunks)
                    chunks.append(chunk)
                    if time.monotonic() > deadline:
                        raise TimeoutError(f"gave up after {DOWNLOAD_LIMIT_SECONDS} s")
        except urllib.error.HTTPError:
            raise
        except (urllib.error.URLError, http.client.HTTPException, OSError) as e:
            if attempt == 3:
                raise
            wait = 30 * (attempt + 1)
            print(f"  connection problem ({e}), trying again in {wait} s")
            time.sleep(wait)


class Uploader:
    def __init__(self, base):
        self.client = Client(base)
        self.tally = Counter()
        self.problems = []

    def send(self, filename, data, source, source_url):
        query = urllib.parse.urlencode({"source": source, "sourceUrl": source_url})
        result = self.client.upload("api/documents?" + query, filename, data)[0]
        self.tally["files"] += 1
        self.tally[result["status"]] += 1
        self.tally["new"] += result["created"]
        self.tally["updated"] += result["updated"]
        if result["status"] not in ("INGESTED", "DUPLICATE_FILE"):
            self.problems.append(f"{filename}: {result['message']}")

    def report(self, label):
        print(f"{label}: {dict(self.tally)}")
        for problem in self.problems:
            print("  NOT STORED", problem)
        self.tally = Counter()
        self.problems = []


def project_inbox():
    """The inbox folder of the application on this computer: INBOX_DIR from devices.ini, else <project>/inbox."""
    project = Path(__file__).resolve().parent.parent
    folder = "inbox"
    try:
        for line in (project / "devices.ini").read_text(encoding="utf-8").splitlines():
            key, _, value = line.partition("=")
            if key.strip() == "INBOX_DIR" and value.strip():
                folder = value.strip()
    except OSError:
        pass
    path = Path(folder)
    return path if path.is_absolute() else project / path


class InboxWriter:
    """Puts each file into the application's inbox folder, in a subfolder named after its source, instead of
    uploading it. No sign-in is needed: the running application reads the inbox every 15 seconds, refuses
    repeats, and moves each file to inbox/done/DATE/ or, with the reason beside it, to inbox/failed/DATE/."""

    WAIT_SECONDS = 1800

    def __init__(self, folder):
        self.folder = Path(folder)
        self.written = []
        self.problems = []

    def send(self, filename, data, source, source_url):
        subfolder = self.folder / re.sub(r"[^A-Za-z0-9._-]", "_", source)
        subfolder.mkdir(parents=True, exist_ok=True)
        name = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", filename)
        target = subfolder / name
        if target.exists():
            return
        # The inbox skips *.part files, so it never reads one that is still being written.
        partial = subfolder / (name + ".part")
        partial.write_bytes(data)
        partial.replace(target)
        self.written.append(target)

    def report(self, label):
        print(f"{label}: {len(self.written)} files put into {self.folder}, waiting for the application to read them")
        deadline = time.monotonic() + self.WAIT_SECONDS
        while any(path.exists() for path in self.written) and time.monotonic() < deadline:
            time.sleep(5)
        waiting = [path for path in self.written if path.exists()]
        failed = []
        for path in self.written:
            relative = path.relative_to(self.folder).as_posix()
            for reason in sorted((self.folder / "failed").glob("*/" + relative + ".reason.txt")):
                failed.append(f"{relative}: {reason.read_text(encoding='utf-8', errors='replace').strip()}")
        print(f"{label}: {len(self.written) - len(waiting) - len(failed)} read, {len(failed)} not stored, {len(waiting)} still waiting")
        for problem in self.problems + failed:
            print("  NOT STORED", problem)
        if waiting:
            print("  Is the application running? Files still in the inbox are read when it starts.")
        self.written = []
        self.problems = []


# ---- Pakistan: a table of .txt files ----

def import_pakistan(uploader, year):
    page_url = "https://hydrography.paknavy.gov.pk/navarea-ix-warnings/"
    page = fetch(page_url).decode("utf-8", "replace")
    table = re.search(r"(?s)<table.*?</table>", page).group(0)
    wanted = []
    for row in re.findall(r"(?s)<tr>.*?</tr>", table):
        cells = [re.sub(r"\s+", " ", re.sub(r"<[^>]+>", " ", c)).strip() for c in re.findall(r"(?s)<td.*?</td>", row)]
        link = re.search(r"""href=["']([^"']+)""", row)
        if len(cells) >= 5 and link and re.search(rf"/(?:20)?{year}$", cells[3]):
            wanted.append((cells[3], html.unescape(link.group(1))))
    print(f"Pakistan: {len(wanted)} warnings listed for 20{year}")
    for number, link in wanted:
        url = urllib.parse.urljoin(page_url, urllib.parse.quote(link, safe="/:%"))
        try:
            uploader.send(link.rsplit("/", 1)[1], fetch(url, 1.0), f"pakistan-navarea-20{year}", url)
        except urllib.error.URLError as e:
            uploader.problems.append(f"{number} {url}: {e}")
    uploader.report("Pakistan")


# ---- China: in-force feeds, and archive pages of 50 ----

CHINA_REGIONS = {"Fujian": 158, "Guangdong": 165, "Guangxi": 166, "Hainan": 167, "Hebei": 163, "Jiangsu": 159, "Lianyungang": 160,
                 "Liaoning": 162, "Shandong": 164, "Shanghai": 156, "Shenzhen": 168, "Tianjin": 161, "Zhejiang": 157}


def china_file(title, published, region, status, url, text):
    lines = [title, f"Date {published}", f"General Area China Coastal {region}"]
    if status:
        lines.append(f"Status {status}")
    lines += [f"Source {url} (SeaLagom, not an official source)", "Message:", text.strip(), ""]
    return "\n".join(lines).encode("utf-8")


def china_name(region, title, suffix=""):
    number = re.search(r"(\d+)/(\d+)", title)
    return f"CN-{region}-{number.group(1)}-{number.group(2)}{suffix}.txt"


def archive_items(page, region_id):
    for li in re.findall(r'(?s)<li class="group px-5 py-4.*?</li>', page):
        head = re.search(rf'href="(/coastal/{region_id}/message/\d+/[^"]*)">([^<]+)<', li)
        content = re.search(r'(?s)<(\w+)[^>]*id="content-\d+"[^>]*>(.*?)</\1>', li)
        stamp = re.search(r"(\d{2})/(\d{2})/(\d{4}),? ?(\d{2}):(\d{2})", li)
        if not (head and content and stamp):
            continue
        text = html.unescape(re.sub(r"<[^>]+>", "", content.group(2)))
        day, month, yr, hour, minute = stamp.groups()
        yield html.unescape(head.group(2)).strip(), head.group(1), f"{yr}-{month}-{day}T{hour}:{minute}:00Z", text


def import_china(uploader, year, only_regions=None):
    site = "https://www.sealagom.com"
    source = f"china-coastal-20{year}"
    title_year = re.compile(rf"航警\s*\d+/(?:20)?{year}$")
    for region, region_id in CHINA_REGIONS.items():
        if only_regions and region not in only_regions:
            continue
        feed = json.loads(fetch(f"{site}/feeds/coastal/{region_id}.json"))
        in_force = 0
        for item in feed["items"]:
            title = re.sub(rf"^China Coastal {region}\s*", "", item["title"]).strip()
            if title_year.search(title):
                in_force += 1
                uploader.send(china_name(region, title), china_file(title, item["date_published"], region, None, item["url"], item["content_text"]),
                              source, item["url"])
        archived = 0
        page_number = 1
        while True:
            url = f"{site}/coastal/{region_id}/messages/archive/" + (f"?page={page_number}" if page_number > 1 else "")
            try:
                page = fetch(url).decode("utf-8", "replace")
            except urllib.error.HTTPError as e:
                if e.code == 404:
                    break
                raise
            items = list(archive_items(page, region_id))
            if not items:
                break
            for title, path, published, text in items:
                if title_year.search(title):
                    archived += 1
                    uploader.send(china_name(region, title, "-archived"), china_file(title, published, region, "No longer in force", site + path, text),
                                  source, site + path)
            if len(items) < 50:
                break
            page_number += 1
        print(f"China {region}: {in_force} in force, {archived} archived")
    uploader.report("China")


# ---- India: PDFs that the page's own app generates, row by row ----

BLOB_HOOK = """
window.__blobs = [];
const original = URL.createObjectURL;
URL.createObjectURL = function (b) { window.__blobs.push(b); return original.call(URL, b); };
window.open = function () { return null; };
"""

READ_LAST_BLOB = """async () => {
    const blob = window.__blobs[window.__blobs.length - 1];
    if (!blob) return null;
    const bytes = new Uint8Array(await blob.arrayBuffer());
    let text = '';
    for (let i = 0; i < bytes.length; i++) text += String.fromCharCode(bytes[i]);
    window.__blobs = [];
    return btoa(text);
}"""


def import_india(uploader, year):
    from playwright.sync_api import sync_playwright

    page_url = "https://hydrobharat.gov.in/navarea-warnings"
    with sync_playwright() as p:
        browser = p.chromium.launch(channel="msedge", headless=True)
        context = browser.new_context(user_agent=USER_AGENT, viewport={"width": 1500, "height": 1000})
        context.add_init_script(BLOB_HOOK)
        page = context.new_page()
        page.goto(page_url, wait_until="networkidle", timeout=120000)
        page.wait_for_timeout(3000)
        root = page.locator("india-wins-custom-element")
        root.locator(f"button.nav-year-btn:has-text('20{year}')").click()
        page.wait_for_timeout(1500)
        listed = root.locator(".rdt_Pagination").inner_text().replace("\n", " ").strip()[-14:]
        print("India: the table lists", listed)
        root.locator(".rdt_Pagination select").select_option("30")
        page.wait_for_timeout(800)
        seen = set()
        while True:
            rows = root.locator(".rdt_TableRow")
            for i in range(rows.count()):
                row = rows.nth(i)
                identifier = row.locator(".rdt_TableCell").nth(1).inner_text().strip().replace("/", "-")
                if identifier in seen:
                    print(f"India: {identifier} appears more than once")
                    continue
                seen.add(identifier)
                row.locator("button").last.click()
                page.wait_for_timeout(700)
                encoded = page.evaluate(READ_LAST_BLOB)
                if not encoded:
                    uploader.problems.append(f"{identifier}: the page produced no PDF")
                    continue
                uploader.send(f"NAVAREA-VIII-{identifier}-{year}.pdf", base64.b64decode(encoded), f"india-navarea-20{year}", page_url)
            next_page = root.locator("#pagination-next-page")
            if next_page.count() == 0 or next_page.is_disabled():
                break
            next_page.click()
            page.wait_for_timeout(1500)
            print("India: next page,", root.locator(".rdt_Pagination").inner_text().replace("\n", " ").strip()[-14:])
        print(f"India: read {len(seen)} rows")
        browser.close()
    uploader.report("India")


def main():
    parser = argparse.ArgumentParser(description="Import warnings from public websites.")
    parser.add_argument("sources", nargs="+", choices=["india", "pakistan", "china"])
    parser.add_argument("--base", default=default_base())
    parser.add_argument("--year", default="26", help="two-digit year")
    parser.add_argument("--china-regions", default="", help="comma-separated, to import only some regions")
    parser.add_argument("--inbox", nargs="?", const=str(project_inbox()), default=None, metavar="FOLDER",
                        help="put the files into the application's inbox folder instead of uploading them (no sign-in needed)")
    args = parser.parse_args()
    uploader = InboxWriter(args.inbox) if args.inbox else Uploader(args.base)
    regions = [r for r in args.china_regions.split(",") if r]
    importers = {"india": import_india, "pakistan": import_pakistan,
                 "china": lambda u, y: import_china(u, y, regions)}
    failed = []
    for source in args.sources:
        try:
            importers[source](uploader, args.year)
        except (urllib.error.URLError, OSError, TimeoutError) as e:
            # One site being down (or under maintenance) should not stop the others.
            print(f"{source}: the site could not be read ({e}). Nothing was imported from it; try again later.")
            failed.append(source)
    if failed:
        sys.exit(1)


if __name__ == "__main__":
    main()
