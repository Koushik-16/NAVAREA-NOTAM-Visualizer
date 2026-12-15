import math
import os
import time
from io import BytesIO
from concurrent.futures import ThreadPoolExecutor, as_completed
import requests
from PIL import Image

# --- Configuration ---
ZOOM = 8
OUTPUT_DIR = "tiles"
MAX_WORKERS = 8          # Keep modest to reduce rate-limiting
REQUEST_TIMEOUT = 15     # Seconds
MAX_RETRIES = 3

# Single bounding box covering Asia, Europe, and Africa
MIN_LON = -25.0   # 25°W
MAX_LON = 180.0   # 180°E
MIN_LAT = -35.0   # 35°S
MAX_LAT = 78.0    # 78°N

# ArcGIS World Imagery endpoint uses {z}/{y}/{x} (level/row/column)
TILE_URL = (
    "https://server.arcgisonline.com/ArcGIS/rest/services/"
    "World_Imagery/MapServer/tile/{z}/{y}/{x}"
)

HEADERS = {
    "User-Agent": "Python-Tile-Downloader/1.0"
}


def latlon_to_tile(lat_deg: float, lon_deg: float, zoom: int) -> tuple[int, int]:
    """Convert latitude/longitude (WGS84) to Web Mercator XYZ tile coordinates."""
    n = 2 ** zoom
    lat_rad = math.radians(lat_deg)

    x = int((lon_deg + 180.0) / 360.0 * n)
    y = int(
        (1.0 - math.log(math.tan(lat_rad) + (1.0 / math.cos(lat_rad))) / math.pi)
        / 2.0
        * n
    )

    # Clamp to valid tile bounds [0, 2^zoom - 1]
    x = max(0, min(n - 1, x))
    y = max(0, min(n - 1, y))
    return x, y


def download_tile(session: requests.Session, z: int, x: int, y: int) -> tuple[bool, str]:
    """Download a single tile, convert to PNG, and save as tiles/{z}/{x}/{y}.png."""
    folder = os.path.join(OUTPUT_DIR, str(z), str(x))
    filepath = os.path.join(folder, f"{y}.png")

    # Skip existing tiles so interrupted runs can resume
    if os.path.exists(filepath):
        return True, f"Skipped {z}/{x}/{y}"

    os.makedirs(folder, exist_ok=True)
    url = TILE_URL.format(z=z, y=y, x=x)
    last_error = ""

    for attempt in range(1, MAX_RETRIES + 1):
        try:
            resp = session.get(url, headers=HEADERS, timeout=REQUEST_TIMEOUT)
            if resp.status_code == 200:
                img = Image.open(BytesIO(resp.content))
                img.save(filepath, format="PNG")
                return True, f"Saved {filepath}"
            if resp.status_code == 404:
                return False, f"Missing (404): {z}/{x}/{y}"

            last_error = f"HTTP {resp.status_code}"
        except (requests.RequestException, OSError) as exc:
            last_error = str(exc)

        if attempt < MAX_RETRIES:
            time.sleep(attempt * 1.5)

    return False, f"Failed {z}/{x}/{y}: {last_error}"


def main():
    # Note: Higher latitude corresponds to a smaller Y tile index
    x_min, y_min = latlon_to_tile(MAX_LAT, MIN_LON, ZOOM)
    x_max, y_max = latlon_to_tile(MIN_LAT, MAX_LON, ZOOM)

    x_range = range(x_min, x_max + 1)
    y_range = range(y_min, y_max + 1)
    total_cols = len(x_range)
    total_tiles = len(x_range) * len(y_range)

    print(
        f"Zoom {ZOOM} | X: {x_min}..{x_max} ({total_cols} cols) | "
        f"Y: {y_min}..{y_max} ({len(y_range)} rows) | Total: {total_tiles:,} tiles"
    )

    session = requests.Session()
    adapter = requests.adapters.HTTPAdapter(
        pool_connections=MAX_WORKERS,
        pool_maxsize=MAX_WORKERS,
    )
    session.mount("https://", adapter)

    completed = 0
    failed = 0

    with ThreadPoolExecutor(max_workers=MAX_WORKERS) as executor:
        for col_idx, x in enumerate(x_range, start=1):
            futures = [
                executor.submit(download_tile, session, ZOOM, x, y)
                for y in y_range
            ]
            for future in as_completed(futures):
                ok, msg = future.result()
                completed += 1
                if not ok:
                    failed += 1
                    print(msg)

            print(
                f"Column {col_idx}/{total_cols} (x={x}) done | "
                f"Progress: {completed:,}/{total_tiles:,} | Failed: {failed:,}"
            )

    print(f"Finished. Processed: {completed:,}, Failed: {failed:,}")


if __name__ == "__main__":
    main()