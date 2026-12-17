# NAVAREA / NOTAM Visualizer

> For the architecture, design decisions, database schema, implementation of each part and questions and answers on the database and backend, see [ARCHITECTURE.md](ARCHITECTURE.md).

A web application that reads NAVAREA and NOTAM documents, stores each distinct warning once in PostgreSQL, and shows them on an offline OpenLayers map, with the warning layer published through GeoServer.

**Stack:** Java 17 or newer (the installed JDK), Spring Boot 4.2, Maven, PostgreSQL + PostGIS, GeoServer, OpenLayers, plain HTML, CSS and JavaScript.

## What it does

- **Ingests PDF, DOCX, text and IHO S-124 GML** by upload or drag and drop, and **scanned PDFs and pictures** (PNG, JPEG, TIFF) through text recognition (OCR, Tesseract). Extraction and storage are automatic. The file type comes from its contents, not its name.
- **Imports on its own, without a network:** files copied into the `inbox` folder, and messages from a NAVTEX receiver on a serial port or TCP.
- **Stores nothing twice.** See [How duplicates are handled](#how-duplicates-are-handled).
- **Gives every warning an end.** A warning whose file states no end is taken to last one month from its start. That end is marked "(estimated)" in its details and in exports. Permanent (PERM) NOTAMs stay open, and a later file that states the real end replaces the estimate.
- **Filters** by country, date, date range, severity, NAVAREA/NOTAM, status, category, free text and map view. Filtered views live in the URL, so they can be bookmarked.
- **Reads warnings from any country:**
  - All 21 NAVAREAs, HYDROLANT/HYDROPAC/HYDROARC, coastal and NAVTEX messages
  - ICAO-format NOTAMs, FAA domestic NOTAMs and AIS office NOTAM summaries
  - 21,998 ICAO aerodromes, which give aerodrome-only NOTAMs a map position and a country
- **Plans around warnings:** the route planner finds a way round the warning areas in force when the ship would pass.
- **Alerts:** watch an area or a saved route, and new or changed warnings there appear under the bell.
- **Time slider:** the warnings in force at one moment, played forward hour by hour.
- **3D globe** of the whole world with land heights and sea depths (ETOPO1), NOTAM airspace as 3D volumes. South Asia in 90 m detail (Copernicus DEM), and any elevation file of your own (GeoTIFF, SRTM .hgt, USGS .dem, ASCII grid, BIL) can be added from the admin page.
- **AIS ships** from a local receiver, flagged when inside a warning area, and **weather** (wind, waves, pressure, temperature) from GRIB2 forecast files.
- **Briefing PDF** of the filtered warnings with the chart, and **S-124 export** for ECDIS.
- **Works fully offline.** OpenLayers, CesiumJS, the terrain and all reference data are local, and the browser makes no external requests.

### Supported coordinate formats

| Kind | Examples |
|---|---|
| Dashed | `21-20.83N 090-34E`, `24-24-30N 066-42.00 E` |
| Compact | `130419N 0794118E`, `152231N0734947E`, `125936.1N0801014.5E`, `1304N07925E` |
| Decimal | `12.345N 67.890E`, `12.34567, -67.89012`, `LAT: 12.5 LON: 67.25` |
| Symbols and words | `12Â°34'56"N 067Â°12'30"E`, `12 DEG 34 MIN 56 SEC N ...`, `12D34M56SN ...` |
| Hemisphere first | `N12 34 56 E067 12 30`, `N1234.5 E06712.5`, `S33Â°52'08" E151Â°12'33"` |
| Military grid | MGRS/USNG `44PMV2093846395`, polar MGRS/UPS `ZAH1234567890`, UTM `44P 420938E 1446395N`, `GEOREF MKQG 5250`, `GARS 361HN15` |

Shapes keep their published vertex order. Circles, arcs, bounding ranges (`16-44N TO 16-54N AND 070-41E TO 070-56E`), multiple rings and antimeridian crossings are all handled.

### Supported date and time formats

| Kind | Examples |
|---|---|
| NOTAM | `2607031250`, `202607031250`, `PERM`, `...EST` |
| Date-time groups | `291030Z SEP 26`, `241500 UTC AUG 2026`, military zone letters such as `291030K SEP 26` |
| ISO and machine | `2026-09-28T12:30:00+05:30`, `Mon Sep 28 00:00:00 GMT 2026`, `Mon, 28 Sep 2026 10:30:00 GMT`, `20260928T103000Z` |
| Written | `28 SEP 2026 1030 UTC`, `28TH SEPTEMBER 2026`, `SEP 28, 2026`, `1st OCT 2026` |
| Numeric | `28/09/2026`, `28.09.2026`, `28-09-26 10:30` (day first unless only month first is possible) |
| Ordinal | `2026271`, `2026-271` |
| Prose ranges | `290930 TO 300330 UTC SEP 26`, `01 TO 31 AUG 26 FROM 0001 TO 1600 UTC`, `ON 01-03, 06-10 JUL 26` |

All times are stored in UTC. Named zones such as IST, EST and JST are converted.

## Run it on this machine

```powershell
cd "C:\Users\koush\Downloads\DPL Project"
powershell -ExecutionPolicy Bypass -File build.ps1
powershell -ExecutionPolicy Bypass -File start.ps1
```

`build.ps1` compiles the application and runs its tests. Add `-SkipTests` for a faster build. On first use it downloads Maven and the other tools into `.dev\`, with nothing installed system-wide.

`start.ps1` starts PostgreSQL and GeoServer, starts the application and opens <http://localhost:8095/navnotam/>. Press Ctrl+C to stop the application. `scripts\dev-stop.ps1` also stops PostgreSQL and GeoServer, and your data is kept in `.dev\pgdata`.

**Addresses and ports** of every service (application, PostgreSQL, GeoServer, receivers) are in one file, `services.ini`, for Windows and Linux alike. To run it for a network of people, see [DEPLOY.md](DEPLOY.md).

**First sign-in.** On its first start the application creates the administrator account `admin` with a one-time password. `start.ps1` shows it in its window, and it is also in `%USERPROFILE%\.navnotam\initial-admin-password.txt`, readable only by your Windows account. Sign in with it and choose your own password; the file is then deleted.

## Offline feeds, 3D globe and weather

These need no network. Their settings are in `devices.ini`, and network addresses and ports in `services.ini`; change a value and restart.

| Feature | How to use it |
|---|---|
| Inbox folder | Copy warning files (any accepted type) into `inbox\`. Every 15 seconds, files that have stopped changing are read and stored, then moved to `inbox\done\<date>\`, or to `inbox\failed\<date>\` with a `.reason.txt`. |
| NAVTEX receiver | `NAVTEX_SERIAL_PORT=COM3` and `NAVTEX_BAUD`, or `NAVTEX_TCP=host:port` in `services.ini`. Each `ZCZC … NNNN` message is stored as it arrives. `NAVTEX_SUBJECTS` (default `ABCDL`) chooses which subject letters are kept, so forecasts and "no message" broadcasts are not stored. |
| AIS receiver | `AIS_TCP=host:port` or `AIS_UDP_PORT` in `services.ini` (the second listens on the network). Ships appear under Layers, AIS ships; one inside a warning area in force is drawn in red. Positions are kept for `AIS_KEEP_DAYS` (30; 0 keeps none, at most one a minute per ship) for past voyages on the Routes page. |
| OCR | Scanned PDFs and pictures are read with Tesseract. The English language data is `.dev\tessdata\eng.traineddata` (`scripts\dev-setup.ps1` downloads it). |
| Weather | Copy GRIB2 files into `weather\`: GFS, ECMWF open data or WAVEWATCH III, with 10 m wind, gusts, sea-level pressure, 2 m temperature, wave height, period and direction. They appear under Layers, Weather. Download them on a computer with a network, for example from NOAA NOMADS (`filter_gfs_0p25.pl`, `filter_gfswave.pl`) for your area. |
| 3D globe | The globe button on the map. Terrain is `maps\terrain\*.dem` with its `.json`, finest first: see *Terrain for the 3D globe* below. The picture draped over it is a raster `.mbtiles` map, or the built-in Natural Earth picture. |

### Terrain for the 3D globe

Each place on the globe takes its height from the finest grid that covers it. As installed:

| Grids | Detail | Covers | Disk |
|---|---|---|---|
| `world` | ETOPO1, 2 arc-minutes (about 3.7 km), land and sea floor | whole world | 117 MB |
| `south-asia` | ETOPO1, 1 arc-minute (about 1.8 km), land and sea floor | 55–105° E, 5° S–40° N | 16 MB |
| `etopo15-*` | ETOPO 2022, 15 arc-seconds (about 450 m), land and sea floor | 45–105° E, 15° S–45° N | 16 tiles, 415 MB |
| `cop90-*` | Copernicus DEM GLO-90, 3 arc-seconds (about 90 m), land | 60–98° E, 5–37° N (South Asia) | 768 tiles, about 2.2 GB |
| `cop30-*` | Copernicus DEM GLO-30, 1 arc-second (about 30 m), land | Mumbai to Goa coast; Everest | 7 tiles, 180 MB |

Copernicus is land only (its sea is at 0 m): at sea the globe shows the depths of the next finer grid that has them.

**Adding elevation files of your own.** **Admin → Terrain → Choose files → Send**, or copy the files into `maps\terrain\import\` (sets too large to send, or many files). They are converted in the background within a minute, appear in the list with their area, point spacing and heights, and are on the globe the next time it is opened. A file that cannot be read goes to `maps\terrain\import\failed\` with a `.reason.txt`; the list shows the reason too. A grid can be deleted from the same page. Files read:

| Format | Files | Notes |
|---|---|---|
| GeoTIFF | `.tif`, `.tiff` | Longitude/latitude (EPSG:4326 and the like), or UTM in WGS 84, NAD83, ETRS89, NAD27 or WGS 72 (converted to longitude/latitude). Integer or floating-point heights; uncompressed, LZW, Deflate or PackBits; strips or tiles; BigTIFF. Position inside the file, or a `.tfw` world file beside it. The `GDAL_NODATA` value is honoured. |
| SRTM | `.hgt` | 1 or 3 arc-seconds; the position comes from the name (`N27E086.hgt`). |
| USGS DEM | `.dem` | The old 1024-character-record format, geographic or UTM. |
| ESRI ASCII grid | `.asc` | With a `.prj` beside it for UTM. |
| BIL, GTOPO30 | `.bil` or `.dem` with its `.hdr` | Send the `.hdr` with it, or both in a `.zip`. |
| Zip | `.zip` | Any of the above, with their companions. |

Other map projections (Lambert, a national grid): convert to longitude/latitude first, for example `gdalwarp -t_srs EPSG:4326 in.tif out.tif` (GDAL, free). NAD27 heights are placed as if WGS 84, which places them some tens to a few hundred metres off in North America; datums elsewhere are taken as given. Heights beyond ±20 000 m are treated as missing. Upload size is limited by `TERRAIN_MAX_UPLOAD_MB` in `devices.ini` (4096 MB). A `.json` beside a file, with the same name, can give its `name`, `source`, `license`, `credit` (shown on the globe) and `landOnly` (true for a land model whose sea is at 0).

**Downloading more.** `python.bat scripts\get-dem.py` downloads free elevation tiles for an area into the import folder, skips what is there already and continues interrupted downloads when run again:

```
python.bat scripts\get-dem.py cop90                  Copernicus GLO-90, South Asia (about 3.3 GB)
python.bat scripts\get-dem.py cop30 72 15 74 19      Copernicus GLO-30 for an area: west south east north (about 8 MB a tile)
python.bat scripts\get-dem.py etopo15 45 -15 105 45  ETOPO 2022, 15 arc-seconds, land and sea floor
python.bat scripts\get-dem.py cop30 60 5 98 37 --list    count tiles and size only (GLO-30 for all South Asia: about 31 GB)
```

On a computer without the internet, run it elsewhere with `--to D:\dem` and copy that folder's files into `maps\terrain\import\`. `scripts\get-terrain.py` remakes the ETOPO1 grids.

**Licences.** ETOPO1 and ETOPO 2022: NOAA National Centers for Environmental Information, public domain. Copernicus DEM: © DLR e.V. 2010-2014 and © Airbus Defence and Space GmbH 2014-2018 provided under COPERNICUS by the European Union and ESA; all rights reserved. It is free to use, also commercially, with that notice; the globe shows it in its credits, taken from the `credit` of each grid in use.

**Who does the work.** The server prepares the 3D scene once and everybody shares it: warning areas cut into triangles lying on the terrain, the movement of each voyage and flight (position, course, climb and bank), terrain tiles, and the models of ship, aircraft, port and airport (`scripts\make-models.py` makes them). The browser's graphics chip only draws the result. *Ports and airports as 3D objects* appear when the view is closer than about 350 km. On slow computers *Detail* is set to Low by itself.

**What the 3D globe needs.** A browser with WebGL 2: Chrome or Edge 100 or newer. Any graphics card from the last ten years works, including those built into the processor (Intel UHD/Iris, AMD Radeon graphics). A separate card (NVIDIA GeForce or AMD Radeon with 2 GB or more) makes it smooth with many warnings and height exaggeration. Without a graphics card the browser draws in software: it works, slowly. 8 GB of memory or more is advised. On the server, the terrain as installed takes about 3 GB of disk and is read through the operating system's file cache, so it adds little memory; a grid is opened once and its tiles are made on request.

**Libraries.** CesiumJS 1.148 (Apache 2.0, in `src\main\resources\static\vendor\cesium`, downloaded by `dev-setup.ps1`), Tess4J 5.22 with Tesseract (Apache 2.0), jSerialComm 2.11 (Apache 2.0 / LGPL 3), and a GRIB2 reader written for this application. Terrain: ETOPO1 and ETOPO 2022 (NOAA, public domain) and Copernicus DEM (see *Terrain for the 3D globe*).

## Shipping lanes and flight planning

### Sea routes along the shipping lanes

On the Routes page, **Plan along the shipping lanes** finds the shortest sea route between two ports (UN/LOCODE such as `INBOM`, or a name) or positions, with stops on the way. It runs over a world network of shipping lanes and through the canals and straits you allow (Suez, Panama, Malacca, Bab-el-Mandeb, Gibraltar, Dover, Kiel, Corinth, Bering, Magellan, the Northwest and Northeast passages). Where the route meets an IMO **traffic separation scheme** it joins the traffic lane for its direction and keeps out of the separation zones. The result becomes ordinary editable waypoints, so it can be saved, shared, checked for warnings and exported to ECDIS (RTZ) or GPS (GPX) like any route.

Every route, however it was made, is checked against **COLREG Rule 10**: going against the traffic flow of a lane, crossing a lane more than 20° off a right angle, crossing a separation zone or line, entering inshore traffic zones, precautionary areas and deep-water routes. Findings are listed under *Traffic separation* and marked on the chart. *Shipping lanes* under Layers draws the schemes (lanes with arrows in the direction of traffic) and, closer in, the lane network.

With a fuel use per day at a design speed, the route gives the fuel for the voyage at the planned speeds (cube law), with a rough allowance for head wind and seas from the loaded weather forecast (`weather\`). *Past voyages* shows ships' tracks stored from the AIS receiver; any of them can be taken as a new route.

**Port calls and waiting.** Every waypoint has a wait in hours (0 to 720): a port call, an anchorage, waiting for a pilot or a berth. Later ETAs move on by it, the waypoint shows its arrival and departure, RTZ exports carry both (`eta` and `etd`), and CSV has `wait_h` and `etd_utc` columns. In *Plan along the shipping lanes*, port calls are listed in order with the hours in each port; *Ports* under Layers shows the world's ports (UN/LOCODE) when zoomed in, and a click on one makes it the departure, a port call or the destination. A warning near a waypoint where the ship waits is checked against the whole stay.

**Starting soon.** The Routes and Flights pages list, apart, the warnings and NOTAMs that are not in force when the ship or aircraft passes but start within 1 to 5 hours (you choose) after it has gone by: a delay would put it in them.

These are planning aids. The lanes come from OpenStreetMap seamarks, which are not an official chart: check the route against the official ENC and notices to mariners. The OpenStreetMap data has gaps: about 2,800 routeing measures are mapped worldwide (967 traffic lanes), and some schemes lack parts, for example the inshore traffic zone on the French side of the Dover Strait, so a route there may follow the coast without the check objecting. Crossings into or out of a scheme within 20 NM of the departure or arrival are reported as information, since leaving or reaching a port beside a scheme means crossing it.

### Flight planning

The **Flights** page plans a flight between aerodromes (ICAO or IATA code), navaids or positions, along an ICAO item 15 route: `DCT`, waypoints, navaids, positions (`2830N07712E`, `28N077E`) and airways (`GUDUM W15 AKTIV`) once a navigation database has been imported. Choose a generic aircraft type (C172 to B77W) or add your own profile with figures from its flight manual. A plan gives:

* climb, cruise and descent with top of climb and top of descent;
* a navigation log with true course, magnetic variation (World Magnetic Model 2025), magnetic course, wind and temperature aloft (from GRIB2 forecasts with pressure levels in `weather\`; still air without them), TAS, wind correction, true and magnetic heading, ground speed, distances, times, ETAs and fuel;
* fuel: taxi, trip, contingency (percentage, at least 5 minutes of holding), alternate, final reserve (30 or 45 minutes of holding), extra, block, endurance and fuel at landing;
* the NOTAMs and warnings within the corridor of the route and at the aerodromes, with when the flight passes each, whether it is in force then, and whether its vertical limits include the flight's level there;
* the ICAO flight plan message (FPL), to copy, and the whole as an operational flight plan PDF.

**Flying it, in 2D and 3D.** *Fly it* on the Flights page plays the plan (or an imported track with times): the aircraft moves along the chart with its time, position, altitude, track and ground speed. With the 3D globe open, the flight and a ship's voyage (the Routes page's playback) are played on the globe as well, at their altitudes; *Keep … in view* turns the globe to follow the vehicle while it moves.

**Stops and holding.** A flight may have up to 8 stops, each with the route to it and the minutes on the ground (45 if not given). Each sector is planned on its own, with its own fuel, flight plan message and NOTAMs, and leaves after the ground time; the alternate is for the last sector, and the flight plan PDF has a page for the journey and then each sector. Holding is given as fixes and minutes (`PAXIM 15, AKTIV 10`): the time, and fuel at 80 % of the cruise flow, are added there. *Aerodromes* under Layers shows airports (and airfields when zoomed in); a click on one makes it the departure, a stop, the destination or the alternate. *Airways* shows the imported airways.

Planned flights are saved, can be shared and opened again; flown tracks are imported from GPX, KML, IGC or CSV (latitude, longitude, altitude in feet, time). Trips are drawn as great-circle curves on the chart (planned dashed blue, flown orange) and at their altitudes on the 3D globe. The plane button on the map (key `L`) gives the shortest leg between two airports, navaids or positions: great-circle distance, initial and final true and magnetic courses, rhumb line and time at a given speed.

**Airways and waypoints:** administrators import them under Admin, *Navigation data*: X-Plane `earth_fix.dat` and `earth_awy.dat` (1100 or 640 layout, for example from X-Plane's `Resources/default data` or a Navigraph/Aerosoft cycle you are licensed for) or an ARINC 424 file. A file over 50 MB must be sent gzipped or in a zip. An import replaces the earlier one of the same kind. AIRAC data changes every 28 days; the application does not know whether yours is current.

The plans are estimates for planning and training. They do not replace the aircraft's flight manual, an approved flight planning system or an official pre-flight briefing.

### Maps, shapes and 3D detail

* **Tile folders** may be laid out `{z}/{x}/{y}` (QGIS, gdal2tiles, most downloaders) or `{z}/{y}/{x}` (the level/row/column order of ArcGIS REST and WMTS addresses), with rows from the top (XYZ) or bottom (TMS). The server finds which by comparing the edges of neighbouring tiles, and says so under Layers. A folder with only one or a few zoom levels (such as a downloader's single zoom) is also shown further out: up to four coarser levels are made from it. The map's area is measured over several zoom levels, so one partly downloaded level no longer clips the map; a level with many missing tiles is reported.
* **GeoTIFF maps** (`.tif`): colour, grey or palette pictures in EPSG:4326, EPSG:3857 or UTM (WGS 84), placed by their GeoTIFF tags or a `.tfw`, are cut into tiles on the server at full detail; internal overviews are used for coarser zooms. Up to 8 GB; BigTIFF is not read. GeoTIFFs of heights belong under Admin, Terrain.
* **Shapes over the map**: shapefiles (`.shp` with `.dbf`, `.prj` and `.cpg`, or all in one `.zip`) and `.geojson` files in the maps folder, or uploaded with *Load a new map*. Points, lines and polygons (with holes) and their attributes; coordinates in WGS 84, Web Mercator or UTM. Several can be shown at once; click an outline for the attributes. At most 300,000 shapes and 8 million points per file.
* **3D detail**: *Detail* in the globe settings draws at the screen's real pixel density (High, the default) and with finer terrain and picture tiles (Highest needs a strong graphics card). For sharper heights along the coast, `python.bat scripts\get-dem.py cop30 60 5 98 27 --coast` downloads Copernicus 30 m tiles only where land meets the sea (117 tiles for India, Pakistan and their neighbours, about 1.8 GB, about 3 GB once converted).

### Reference data

`scripts\get-route-data.py` downloads the data these features use into `src\main\resources\data` (run it on a computer with a network, then build): `marnet` (lane network), `tss` (traffic separation schemes), `ports`, `navaids`, `aerodromes` and `wmm`. Run it with one or more step names to refresh only those.

| File | Source and licence |
|---|---|
| `marnet.tsv.gz` | Eurostat SeaRoute maritime network (from Oak Ridge National Laboratory), EUPL-1.2 |
| `tss.tsv.gz` | OpenStreetMap seamarks (`seamark:type=separation_*`, inshore traffic zones, precautionary areas), © OpenStreetMap contributors, ODbL 1.0 |
| `ports.tsv.gz` | UN/LOCODE (UNECE), the ports that have positions, from the `datasets/un-locode` copy on GitHub |
| `aerodromes.tsv.gz`, `navaids.tsv.gz` | OurAirports, public domain |
| `WMM.COF` | NOAA/NCEI World Magnetic Model 2025, public domain (valid to the end of 2029) |

## Accounts and security

Everything needs an account, except the sign-in page. Administrators create the accounts and hand out the user names and starting passwords.

| | User | Administrator |
|---|---|---|
| Browse, search, filter and export the stored warnings | Yes | Yes |
| Open PDF, DOCX or text files and see their warnings on the map | Yes, nothing is stored | Yes, then **Save to database** if wanted |
| Plot pasted coordinates, measure, choose a base map | Yes | Yes |
| Add or refresh base maps | No | Yes |
| Database tables, accounts and the security log (**Admin** button) | No | Yes |

**Files and the database.** Opening a file only reads it. Each warning is marked as not in the database, newer than the stored version, already stored, or older than the stored version. Shapes from files are drawn with dashed outlines so they are never mistaken for stored ones. An administrator's **Save to database** sends the same files to be stored; the server reads them again and applies every duplicate rule, so a file or warning already stored is never added twice.

**Managing accounts** (Admin > Users): create users or administrators, set a new password, disable or enable, change the role, unlock, and delete. A new account, and any account whose password an administrator set, must choose its own password at the next sign-in. Disabling, deleting, a role change or a password reset signs that person out everywhere at once. An administrator cannot disable, demote or delete their own account, and the last active administrator cannot be removed.

**Passwords.** 12 to 64 characters, with **at least one capital letter, one small letter, one number and one special character** (anything that is not a letter, digit or space, such as `! @ # - _`). Also at least 5 different characters, not containing the user name, and not a well-known password, including decorated forms such as `P@ssw0rd123!`. The sign-in page ticks off each rule as it is typed, and a refused password names what it lacks. Passwords are stored as bcrypt hashes (cost 12) in a separate `auth` schema that the database view and GeoServer cannot reach.

**Passwords from before these rules** still sign in, but only to choose a new one: the account is marked "must choose a password", nothing else works until it has, and the security log records `PASSWORD_CHANGE_REQUIRED`. The check runs at sign-in, the only moment the password itself is known.

**Lost access.** If every administrator is locked out, start the application once with `RESET_ADMIN=admin` (or another administrator's name). That account gets a new one-time password in the same file. It needs access to the server, so it cannot be triggered from a browser.

**Command-line scripts** (`import-sources.py`, `reingest-originals.py`) sign in as an administrator. Set `NAVNOTAM_USER` and `NAVNOTAM_PASSWORD`, or answer the prompts.

### What protects the application

| Threat | Protection |
|---|---|
| Password guessing | 5 wrong passwords lock the account for 15 minutes; 20 failures from one network address block it for 15 minutes. Unknown names, wrong passwords, locked and disabled accounts all get the same answer and take the same time, so names cannot be discovered. |
| Stolen or fixed sessions | The session id changes at sign-in and at a password change. The cookie is `HttpOnly` and `SameSite=Strict`, carried by cookie only (never in addresses), and marked `Secure` over HTTPS. Sessions end after 30 idle minutes, after 12 hours however active (so a stolen cookie cannot be kept alive), and at sign-out. Sessions are stored in the database (`auth.spring_session`), out of the database view's reach. |
| Weak passwords | The composition and length rules above, checked on the server for every new password; the page only helps. Generated starting passwords always meet them. |
| Cross-site request forgery | Every change needs a token from a cookie that pages on other sites cannot read, as well as `SameSite=Strict`. |
| Cross-site scripting | Pages put all text in as text, never as markup. A strict Content Security Policy allows only this application's own scripts and styles, nothing inline and no `eval`. The one addition is `'wasm-unsafe-eval'`, which lets the 3D globe compile its WebAssembly decoders; it does not allow JavaScript `eval`. Stored web addresses become links only if they are `http` or `https`, and originals always download as files. |
| Clickjacking and data leaks | `frame-ancestors 'none'` and `X-Frame-Options: DENY`, `nosniff`, `Referrer-Policy: same-origin`, `Cross-Origin-Opener-Policy`, `Cross-Origin-Resource-Policy`, a `Permissions-Policy` that turns off camera, microphone and location, and HSTS over HTTPS. |
| Doing more than allowed | Every request is checked against the table above, and administrator actions are checked a second time on the server method itself. Any other method or path is refused. |
| SQL and CQL injection | Every value is bound as a parameter or checked against a closed list; table and column names are matched against the schema. |
| Someone else's data (BOLA / IDOR) | Routes belong to the account that made them: another account's private route answers exactly like a route that does not exist, and only its owner can change it (an administrator can delete it). Warnings and documents are shared by design; storing and the administrator functions are administrators only. |
| Mass assignment | Request bodies are read field by field into fixed records; the owner, id and version of anything stored come from the session and the database, never from the request. |
| Unsafe deserialization | The application never reads Java objects from requests. The signed-in sessions Spring Session keeps in PostgreSQL are read back through an allow-list (`NavNotamApplication.SERIAL_FILTER`): Spring Security's own types in standard collections, with depth and size limits. JSON is read without type information. |
| Management endpoints | Spring Boot Actuator is not included, and the build (`maven-enforcer-plugin`) fails if it, DevTools, the H2 console or known gadget libraries ever come in, directly or through another library. |
| Outdated components | `scripts\check-dependencies.ps1` checks every library, including those other libraries bring in and the embedded Tomcat, against the OSV vulnerability database. `scripts\dev-setup.ps1` upgrades PostgreSQL, PostGIS and GeoServer in place to the versions at its top, keeping the data. |
| Overloading the server | Request bodies are capped (1 MB for JSON, 50 MB per file, 100 MB per upload), at most 20 files at once, PDFs up to 1,000 pages, Word files are checked for "zip bombs", and only a few files are read at a time. File reading, uploads and exports are limited per person per minute. |
| Leaking internals | Errors carry plain messages, never stack traces or exception text. Server folders are shown to administrators only. |
| Exposed services | GeoServer and PostgreSQL listen on this computer only. PostgreSQL needs passwords (SCRAM). The superuser, application, GeoServer and GeoServer-database passwords are random, generated on first run, and kept outside the project folder in `%USERPROFILE%\.navnotam\secrets\` (Linux: `~/.config/navnotam/navnotam.env` or `/etc/navnotam/navnotam.env`), readable only by your account. A copy of the folder carries no passwords; on another computer the first start sets new ones. GeoServer reads the database through its own account, which can only read the one view it publishes. GeoServer's default admin and master passwords are replaced. |
| Unencrypted passwords on a network | The application listens on this computer only (`127.0.0.1`) unless configured otherwise, and **refuses to start on a network address without HTTPS** or an HTTPS proxy in front. See *Before going live*. |
| Tracing what happened | The security log (Admin > Security log) records sign-ins, failures, lockouts, every account change and every database update, with the account and network address. |

## Using the interface

| Area | What it does |
|---|---|
| **Top bar** | Warnings, Documents and Plot sections, search from anywhere, Upload, Admin (administrators), Help, theme, and your account menu (change password, sign out) |
| **Filters** | Type, in-force dates, severity, status, country and category, all visible with live counts. Tick several options in a group to combine them. |
| **Results** | Quick views (In force now, Critical and high, Upcoming), removable filter chips, sorting, time left, and scrolling that loads more. Point at a result to preview it on the map, and click to zoom there. Export CSV or GeoJSON, or copy a link to the current view. |
| **Map tools** | Default view, zoom to results, go to a position in any format, measure distance, layers and display (warnings, imagery, opacity, edge lengths, coordinate format) |
| **Warning details** | Everything extracted, plus previous and next, zoom, copy text, copy positions, each source document with the warning highlighted, and earlier versions |
| **Documents** | Drag and drop anywhere on the page. Files are read and shown first, with what each warning would do to the database; administrators can then save them. Stored documents can be searched by file name. |
| **Plot** | Paste coordinates in any format to draw them without storing anything, with one-click examples |
| **Bottom bar** | Pointer position (click to copy), severity colours, and how the layer is being served |

### Graphics card drawing

The base map, warnings and plotted shapes are drawn on the viewer's graphics card with WebGL, so panning and zooming do not wait for the server. The bottom bar names the card in use. Text labels (edge lengths, kmÂ², measurements) are still drawn on an ordinary canvas, because WebGL layers cannot draw text.

- **Which graphics chip:** a web page cannot choose the chip on Windows. `start.ps1` opens Chrome in its own window on the chip Windows rates as high performance. If Chrome is missing it uses Edge, then the default browser. Anyone opening the address in an ordinary browser gets the chip Windows gives that browser, which can be changed for it in Windows Settings > System > Display > Graphics.
- **More than `MAX_MAP_FEATURES` shapes:** GeoServer draws the warning layer for that query, so nothing is left out.

When something fails, the map moves to the next way of drawing and the bottom bar says which one is in use:

| What failed | What happens |
|---|---|
| No WebGL, or only software emulation, when the page opens | Ordinary drawing, with warnings as images from GeoServer |
| The graphics card stops responding during a session | The same, at once, keeping the view and the warnings. Reloading tries the card again |
| The warning shapes cannot be fetched | GeoServer draws the warnings |
| GeoServer is offline at the start or stops answering | The browser draws the warnings. Above `MAX_MAP_FEATURES` it draws the most severe ones and says so |

Planned routes and flights follow the same choice: on the graphics card, as a picture from GeoServer (the bottom bar says "Layer served by GeoServer"), or by the browser itself when GeoServer fails. While a waypoint is dragged the browser draws it, and GeoServer's new picture follows.

- **Turning it off:** clear **Draw on the graphics card** in the map's Layers panel. The choice is saved per browser.

### Using another map

Open **Layers** on the map and pick a map from the list. **One map shows at a time.** To use a new file, choose **Load a new mapâ€¦** or drop a `.mbtiles` file anywhere on the page: it is copied to the server's maps folder, added to the list and loaded in place of the current map. Each browser remembers its choice, and the file named by `MBTILES_PATH` is what new visitors see.

**Every map opens at zoom 2, centred on its own area**, both when the page starts and when a map is picked. The Home button returns there, and **Zoom to this map** under Layers fits the whole map instead. A map covering a small area shows at zoom 2 even when its own lowest zoom is higher. A large one appears once you zoom in, and the map says so.

Only warnings inside the loaded map's area are drawn. Others stay in the result list, marked "Outside this map". Choose **No base map** to see every warning.

**Map formats.** Put any of these in the maps folder (then **Refresh the list**, or restart), or point `MBTILES_PATH` at one:

| Format | Raster or vector | Notes |
|---|---|---|
| **MBTiles** (`.mbtiles`) | Both: PNG, JPEG, WebP, GIF or PBF tiles | Can also be uploaded from the page |
| **PMTiles** (`.pmtiles`, version 3) | Both: PNG, JPEG, WebP, AVIF or PBF tiles | Can also be uploaded from the page. Index compressed with gzip or not at all (the `pmtiles` tool's default) |
| **Tile folder** `z/x/y.png`, `.jpg`, `.webp`, `.pbf` | Both | As written by QGIS "Generate XYZ tiles (Directory)", gdal2tiles, mb-util or tippecanoe. XYZ rows by default; TMS when `metadata.json` says `"scheme": "tms"` or a gdal2tiles `tilemapresource.xml` is present. High-DPI tiles named `y@2x.png` are read too |
| **A single picture** `.png`/`.jpg` with its world file (`.pgw`, `.jgw` or `.wld`) | Raster | North-up, in degrees (EPSG:4326) or Web Mercator metres (EPSG:3857). Shown whole, so up to 120 megapixels; cut larger ones into tiles with QGIS |

Any zoom range (0â€“30) and any tile size or DPI (256, 512, 1024 px) is read from the map itself. Vector tiles in the OpenMapTiles schema get the full style; vector maps with other layer names are drawn plainly by geometry (areas, lines, points with names). **Not map files:** an OpenStreetMap data extract (`.osm.pbf`) is raw data, not tiles; turn it into vector tiles first, for example `java -jar planetiler.jar --osm-path=region.osm.pbf --output=region.pmtiles`, or load it in QGIS and export tiles. GeoTIFF and GeoPackage are likewise exported from QGIS as tiles or as a PNG/JPEG with a world file.

- **Any raster map works.** Zoom range, tile size (256, 512, 1024 px and so on), format (JPEG, PNG, WebP, GIF), coverage and row order (TMS or XYZ) are read from the file, so no settings are needed. Bounds that claim the whole world or miss the tiles are replaced by measured coverage, and XYZ rows written without saying so are detected.
- **A map shows only what it holds.** It is clipped to its real area, and small holes inside are filled from coarser tiles. Layers lists each file's real coverage, so an export that stopped early is easy to spot.
- **Failed exports are refused, with the reason.** A file is checked before it is listed or accepted as an upload. These are refused: tiles that are all blank (one plain colour, or one image repeated), which is what an exporter writes when it could not download the map; and tile numbers past the edge of the world grid, which cannot be placed anywhere. A few plain tiles are fine, such as open sea, as long as the rest of the map has imagery.
- **Vector maps** (`pbf` tiles, such as MapTiler's or OpenMapTiles' OpenStreetMap downloads) are drawn in the browser by `static/js/vector-basemap.js`, which styles the OpenMapTiles layers (water, land cover, roads, borders, place and airport names) and follows the dark or light theme. Tiles are sent compressed exactly as stored, so the server does no work per tile. A file built to zoom 14 stays sharp to view zoom 21, since shapes are enlarged rather than pictures. Whole-planet files of 70 GB and more open in well under a second: the file is measured with indexed lookups and at zoom 8 at most, never by reading every tile.
- **Very large files:** uploads are streamed to disk, up to `MAX_MAP_UPLOAD`. For files of tens of gigabytes, copying into the maps folder is much faster than uploading. You can also copy a file straight into the maps folder (`MAPS_DIR`, shown in the panel) and press **Refresh the list**. Files that cannot be used are listed there with the reason.
- **Adding and removing maps** is for administrators. To remove one, delete its file from the maps folder and refresh.

### Exporting to Excel

**Excel** below the results downloads `navnotam-warnings.xlsx` for the current filters. The **Warnings** sheet has one row per warning: identifier, warning type, status, severity, category, subject, countries, issuer, NAVAREA, location, place, validity, schedule, limits, total area, cancellation, source files and the full text. The **Areas** sheet has one row per shape, with its label, type, radius, area, centre and vertices. Times are UTC, and columns can be filtered. The switches that hide things on the map do not affect exports.

### Administration

**Admin** in the top bar, for administrators only, has five parts:

- **Database:** a read-only view of every table and view of the warning data: rows with sorting, search and paging, then columns with types, keys and defaults, then indexes and constraints. PostgreSQL itself refuses writes from it, as every query runs in a read-only transaction, and no SQL can be typed in. Accounts and the security log are kept in a separate schema and never appear here.
- **Users:** see *Accounts and security*.
- **Security log:** newest first, with older pages on request.
- **Feeds:** the status of the NAVTEX and AIS receivers, the inbox, OCR, weather and terrain.
- **Terrain:** the elevation grids of the 3D globe; add elevation files, see what was imported or why not, delete a grid.

### What the map shows

The map opens with imagery only. Warnings appear when you filter or search, when you open a file (its warnings, with dashed outlines, until it is saved), or when you press **Show all**. Coordinates plotted by hand and a warning you click in the list always show. **Clear all** returns to the empty map, and loading a different map also clears Show all and any upload from view.

### Switching warnings on and off

The eye on each result switches that warning on or off on the map. In its details, each area (A, B, Câ€¦) has its own tick box, and **Only this** shows that warning alone. **Switch all back on** brings everything back. These choices stay in the browser, do not affect the list or exports, and do not change anyone else's view.

### Area of a polygon

Each polygon and circle shows its area in kmÂ² in the warning's details and on the map, with a total for warnings that have several. It is calculated on the WGS84 ellipsoid by PostGIS, and is included in the CSV export. The Plot section shows the same for pasted coordinates.

### Original files

Every ingested file is kept unchanged in the originals folder (`ARCHIVE_DIR`, default `warning-files`), one folder per source: `uploads`, `india-navarea-2026`, `pakistan-navarea-2026`. Exact repeats are not saved twice. Files with no recognised warning are not kept. Download an original from the Documents section or a warning's details.

`scripts/reingest-originals.py` rebuilds the database from that folder with no downloads, for example after a parser improvement.

### Importing from websites

```powershell
python scripts\import-sources.py pakistan india    # india also needs: pip install playwright
python scripts\import-sources.py pakistan india --inbox    # on the application's computer: no sign-in needed
```

With `--inbox` the files go into the application's inbox folder (`INBOX_DIR` in `devices.ini`), one subfolder per source, and the running application reads them itself; the script waits and reports what was not stored. If one site is down, the others are still imported. Re-running is safe and picks up anything new. It names itself in its User-Agent, pauses between requests, and retries dropped connections.

| Source | What the site offers | Stored as |
|---|---|---|
| [India, NAVAREA VIII](https://hydrobharat.gov.in/navarea-warnings) | Warnings currently in force only | The PDF the page generates for each row |
| [Pakistan, NAVAREA IX](https://hydrography.paknavy.gov.pk/navarea-ix-warnings/) | Warnings in its table, including older years (the import takes 2026) | Its `.txt` files, unchanged |
| [China, coastal](https://www.sealagom.com/coastal/China%20Coastal/) | In-force and archived messages from 13 regions | A `.txt` per message, as the site publishes no files |

China's coastal warnings and their files were removed from the database on 12 November 2026, and are not imported unless `china` is named. They are **coastal warnings, not NAVAREA**, so they have their own type. They come from SeaLagom, a third-party aggregator, not from China's maritime authority. Archived text may be machine translated. **Times with no zone are Beijing time.** SeaLagom's terms ask companies to obtain a licence to collect its data to keep: see <https://www.sealagom.com/terms/agents/>.

Shortcuts: `/` search, `H` switch the selected warning off or on, `J` and `K` next and previous warning, `F` filters, `M` side panel, `G` go to a position, `U` upload, `Esc` close, `?` help.

Layouts adapt from wide desktop screens down to phones, where the list and map are switched from a bottom bar. Theme and display choices are remembered in each browser.

## Deploy on the hosted server

The build produces one file, `target/navnotam.war`, the same for Windows and Linux:

```powershell
build.ps1                 # Windows
```

```sh
sh build.sh               # Linux (Maven is fetched by ./mvnw); add --skip-tests to build only
```

It is a separate application with its own port, context path and database schema, so it shares nothing with applications already running. Use either method:

- **Its own process (recommended).** Run `java -jar navnotam.war`, and put your existing reverse proxy in front of `/navnotam/`. This works whichever Java server is already hosted, as long as Java 17 or newer is available.
- **Inside an external Tomcat.** Copy the WAR to `webapps/`. **This needs Tomcat 11 or later**, because Spring Boot 4 requires Servlet 6.1. Tomcat 10 will not work.

### Supported systems

| Part | Supported | Notes |
|---|---|---|
| Server operating system | Windows 10, 11 and Server 2016+; Linux (any current distribution with glibc, e.g. Ubuntu 20.04+, RHEL/Rocky 8+, Debian 11+) | Pure Java; no Windows-only code. The one-time password file is owner-only on both (ACL on Windows, mode 600 on Linux). |
| Java | 17 or newer (17, 21 and 25 LTS) | Developed on 21 |
| PostgreSQL | 13 or newer (developed on 17.6) | Uses generated columns (12+), ranges, arrays, JSONB, `pg_trgm` |
| PostGIS | 3.1 or newer (developed on 3.6.2) | Only long-standing functions: `ST_MakeValid`, `ST_DWithin`, `ST_AsGeoJSON`, `ST_Area`â€¦ |
| GeoServer | 2.22 or newer (developed on 2.28.1); optional | Without it the browser draws the warnings |
| Browsers | **Chrome 100 or newer, Edge 100 or newer** (April 2022 onwards) | Tested in a real Chromium 100. The page's own scripts are plain ES5; OpenLayers 10.6 needs Chrome 93; newer CSS (`color-mix`, `dvh`) has fallbacks |

### Linux

On Ubuntu, `sudo sh deploy/install-ubuntu.sh` installs everything as services, with PostgreSQL, PostGIS and nginx with HTTPS. [DEPLOY.md](DEPLOY.md) has the steps, sizes for 50 to 400 people, and what to add beyond that.

On another distribution:

```sh
sudo -u postgres psql -c "CREATE ROLE navnotam LOGIN PASSWORD 'choose-a-password'" -c "CREATE DATABASE navnotam OWNER navnotam"
sudo -u postgres psql -d navnotam -c "CREATE EXTENSION postgis" -c "CREATE EXTENSION pg_trgm"
mkdir -p ~/.config/navnotam && cp deploy/navnotam.env.example ~/.config/navnotam/navnotam.env && chmod 600 ~/.config/navnotam/navnotam.env   # fill in the passwords; never inside the project folder
sh start.sh                                    # addresses and ports: services.ini
```

### Running several servers

The application can run as several identical instances behind a load balancer, all using one PostgreSQL:

- **Sessions** are kept in PostgreSQL, so any instance can serve any request, and restarting or replacing an instance signs nobody out. Disabling an account or changing its password ends its sessions on every instance.
- **Storing files** is serialised by a PostgreSQL lock, so two instances can never store the same warning twice.
- **Health:** `GET /navnotam/api/health` answers `200` with `{"status":"UP","database":"UP","layerReady":â€¦}`, or `503` when the database cannot be reached, so the load balancer stops sending requests to that instance.
- Put the maps and the originals folder (`MAPS_DIR`, `ARCHIVE_DIR`) on storage every instance can read, such as a network share.
- The per-address sign-in limit and the per-person request limits are counted per instance. Account lockout after 5 wrong passwords is in the database and applies across instances.

### Fault tolerance

| What fails | What happens |
|---|---|
| The application crashes | `start.ps1` and `start.sh` start it again (up to 5 times); the systemd service restarts it without limit. Nobody is signed out, since sessions are in the database. |
| The database is not up yet at start | The application waits up to 5 minutes for it instead of failing. |
| The database restarts or the network drops | Pooled connections are tested every 2 minutes and replaced; a request waits at most 10 seconds for a connection and then gets a plain error. Health answers 503 meanwhile. |
| A deadlock or lost connection while storing a file | The store is retried up to 3 times. It rolls back fully and re-checks for duplicates, so a retry can never store twice. |
| GeoServer is down | The browser draws the warnings itself. A GeoServer layer update missed while it was down is done when it returns. |
| The server is briefly unreachable from the browser | Reading requests are retried three times over about 5 seconds, with a notice; changes are never repeated automatically. |
| The application is stopped or redeployed | Requests in progress are allowed to finish (up to 30 seconds) before it stops. |

### Backups

`scripts\backup.ps1` (Windows) and `scripts/backup.sh` (Linux) write a PostgreSQL dump and an archive of the original files, keeping the 14 newest of each. Schedule one daily (Task Scheduler, cron or a systemd timer). Restore with `pg_restore --clean --if-exists` and by unpacking the originals. A backup contains password hashes and the security log, so keep it where only administrators can read it.

### Database setup, once, by a DBA

The PostGIS package must be installed on the PostgreSQL server first. Then, as a superuser:

```sql
CREATE ROLE navnotam LOGIN PASSWORD 'choose-a-password';
CREATE DATABASE navnotam OWNER navnotam;
```

Enable PostGIS in that database. This script is safe to re-run, runs a spatial check, and says plainly if the package is missing:

```powershell
powershell -ExecutionPolicy Bypass -File scripts\enable-postgis.ps1 -DbHost your-db-host -Port 5432 -SuperUser postgres
```

Without PowerShell, run `CREATE EXTENSION postgis; CREATE EXTENSION pg_trgm;` in the `navnotam` database. The application creates its own `navnotam` schema and tables at startup (Flyway), and will not start if these extensions are missing and its database role cannot create them.

### Configuration

Addresses, ports and the size of the server are set in `services.ini`. The variables below are for everything else, and for containers or an external Tomcat: **a variable wins over the file**. With `start.ps1` the addresses always come from the file.

| Variable | Default | Purpose |
|---|---|---|
| `DB_URL` | `jdbc:postgresql://localhost:5433/navnotam?currentSchema=navnotam,public` | Database |
| `DB_USER`, `DB_PASSWORD` | `navnotam`, **none** | Database login. The password must be given; `start.ps1` takes it from the secrets folder outside the project (`scripts\secrets.ps1`). |
| `APP_HOME` | the folder the application is started from | Base for the three folders below when they are not given. `start.ps1` and `start.sh` set it to the project folder. |
| `MBTILES_PATH` | `<APP_HOME>/maps/maptiler-osm-planet.mbtiles` | **Base map file. Must be set on the server.** |
| `ARCHIVE_DIR` | `<APP_HOME>/warning-files` | Folder that keeps every ingested file unchanged. **Must be set on the server, and backed up.** |
| `MAPS_DIR` | `<APP_HOME>/maps` | Folder scanned for other maps, and where map uploads are saved. **Must be set on the server.** |
| `ADMIN_USER`, `ADMIN_PASSWORD` | `admin`, none | The first administrator, created only when no active administrator exists. With no valid `ADMIN_PASSWORD`, a one-time password is generated. Remove `ADMIN_PASSWORD` once used. |
| `INITIAL_PASSWORD_FILE` | `%USERPROFILE%\.navnotam\initial-admin-password.txt` | Where a generated one-time password is written, readable only by the server's account |
| `RESET_ADMIN` | none | An administrator's name: gives that account a new one-time password at start-up. Remove it afterwards. |
| `SESSION_TIMEOUT` | `30m` | How long an idle session lasts |
| `SESSION_MAX_LIFETIME` | `12h` | The longest a session lasts however active it is; then the person signs in again |
| `DB_POOL_SIZE` | by `SIZE`: 8, 16, 30 | Database connections per instance. With several instances, keep the total under PostgreSQL's `max_connections`. |
| `SERVER_THREADS`, `SERVER_QUEUE` | by `SIZE`: 60/64, 200/200, 400/400 | Requests worked on at once, and how many more may wait |
| `CACHE_MB` | by `SIZE`: 24, 64, 192 | Memory for answers many people ask for (warning lists, 3D scenes, map pictures) |
| `SERVER_ADDRESS` | `127.0.0.1` | Network address to listen on, with `java -jar`. Anything but this computer needs HTTPS or an HTTPS proxy. |
| `SERVER_SSL_KEY_STORE`, `SERVER_SSL_KEY_STORE_PASSWORD`, `SERVER_SSL_KEY_STORE_TYPE` | none | HTTPS certificate for `java -jar` (Spring Boot's standard settings) |
| `SERVER_FORWARD_HEADERS_STRATEGY` | none | Set `native` when an HTTPS reverse proxy is in front, so the application knows requests arrived encrypted |
| `ALLOW_INSECURE_HTTP` | `false` | Allows plain HTTP on a network address. Passwords then cross the network readable: only for a closed test network. |
| `MAX_MAP_UPLOAD` | `100GB` | Largest map accepted through the page |
| `MAX_MAP_FEATURES` | `20000` | Most shapes drawn in the browser. Beyond this, GeoServer draws them |
| `SERVER_PORT`, `CONTEXT_PATH` | `8095`, `/navnotam` | Used with `java -jar`. Tomcat uses its own port, and the WAR name as the path. |
| `GEOSERVER_ENABLED` | `true` | Set `false` to always draw from GeoJSON |
| `GEOSERVER_URL` | `http://localhost:8600/geoserver` | GeoServer address, reached only from the server |
| `GEOSERVER_USER`, `GEOSERVER_PASSWORD` | `admin`, **none** | GeoServer admin login. The password must be given; `start.ps1` takes it from the secrets folder outside the project (`scripts\secrets.ps1`). |
| `GEOSERVER_DB_HOST`, `_PORT`, `_NAME` | `localhost`, `5433`, `navnotam` | How GeoServer reaches PostgreSQL, which may differ from the application |
| `MAX_UPLOAD_FILE`, `MAX_UPLOAD_REQUEST` | `50MB`, `100MB` | Upload limits |

GeoServer needs no manual setup. The application creates the workspace, data store, style and layer through the REST API, and repeats the check every minute. If GeoServer is down, the map switches to direct GeoJSON on the next page load, and returns to WMS once GeoServer is back.

**After every upload that adds or changes warnings,** the application updates the GeoServer layer at once: the new polygons, lines, circles and points are already in the database view GeoServer reads, so it clears any tiles GeoWebCache kept for the layer and then asks GeoServer how many shapes it serves, which must equal the database. The upload's answer says `mapLayer: UPDATED`, and the page shows "GeoServer map layer updated". If GeoServer cannot be reached, the answer says `PENDING` and the update is retried every minute until it succeeds.

### Before going live

- **Use HTTPS.** Either give the application a certificate (`APP_HTTPS_CERT` and `APP_HTTPS_KEY` in `services.ini`; `java scripts/MakeCertificate.java` makes one for your own network) and `APP_HOST=0.0.0.0`, or keep it on `127.0.0.1` behind your HTTPS reverse proxy with `APP_BEHIND_PROXY=yes`. Without one of these it will not listen on the network, because sign-in passwords would cross it unencrypted. In an external Tomcat, configure HTTPS on Tomcat's connector.
- **Set every password from the environment**, never in files that are copied around: `DB_PASSWORD`, `GEOSERVER_PASSWORD`, and `ADMIN_PASSWORD` only for the first start.
- **Create named accounts** for each person, rather than sharing one, so the security log says who did what.
- **Behind a proxy**, the per-address sign-in limit sees the proxy's address unless the proxy passes the client address on and `SERVER_FORWARD_HEADERS_STRATEGY` is set.
- Keep GeoServer's port private. Browsers only talk to this application, which proxies WMS requests, so GeoServer never needs to be public.
- Schedule backups with `scripts/backup.sh` or `scripts\backup.ps1` (see *Backups*), and test a restore once.

## How it works

```
Browser (OpenLayers)
   |  list, filters, upload          |  base map tiles       |  warning layer image
   v                                 v                       v
Spring Boot  --> extract --> parse --> store     MBTiles file (SQLite)     WMS proxy --> GeoServer
                                  |                                                        |
                                  v                                                        v
                         PostgreSQL + PostGIS  <----------------- v_warning_area view -----+
```

- **`extract`** turns PDF, DOCX or text into plain text.
- **`parse`** splits text into warnings and works out identifiers, validity, geometry, countries, severity and category.
- **`ingest`** removes duplicates and writes to the database.
- **`search`** holds one filter definition that produces both SQL and GeoServer CQL, so the list and the map always agree.

The base map is served by the application rather than GeoServer, because reading MBTiles in GeoServer requires an unsupported community module. Warning layers go through GeoServer as specified.

### Shapes follow great circles

Every edge between two published positions, of a polygon or a line, is drawn and stored along the **great circle** between them, the shortest path over the Earth, with a point at least every 10 NM. On the Mercator map a long eastâ€“west edge therefore bows towards the pole, as it should; for an edge of 100 NM the difference from a straight line is about 250 m, for 1,000 NM about 13 NM. Circles are drawn with the great-circle destination formula. The exception is an area given as a band of latitudes and longitudes ("16-44N TO 16-54N AND 070-41E TO 070-56E"): its north and south edges are parallels by definition and stay so.

The published positions themselves are kept unchanged (`warning_area.vertices`) and are what the details panel lists and copies; edge lengths there are great-circle distances. Areas stored before this change were redrawn once by migration `V4`.

**The ruler** draws each leg along its great circle and labels it with its length and initial true course, for example `75.26 NM  163.4Â°T`; the bar at the top shows the total.

### Overlapping areas

Larger areas are drawn first and smaller ones on top, in the browser and in GeoServer alike, so an area inside or across a bigger one stays visible and clickable. Every outline has a dark edge under its colour, and fills are light, so several stacked areas remain readable. Clicking where areas overlap lists them all to choose from.

### How duplicates are handled

| Situation | Result |
|---|---|
| Exactly the same file again | Refused. Nothing changes. |
| A re-saved file with the same text | Refused. Nothing changes. |
| A warning already stored, with the same content | No new row. The new document is linked as another source. |
| Same content retyped, differing only in spacing or punctuation | Treated as the same content. |
| Same warning number with changed content, from a document that is not older | Row updated. The old text is kept under "Earlier versions". |
| The same, from an **older** document | Row left alone, so an old file cannot undo a newer update. |
| No number at all | Identified by its content. |

Uploads run safely in parallel, including across several application instances.

### Severity is derived

NAVAREA and NOTAM texts do not publish a severity. The app assigns one from the wording and the Q code, so treat it as a sorting aid, **not an official classification**. The rules are in `parse/Classifier.java`. In short:

| Level | Typical wording |
|---|---|
| Critical | Missile, rocket launch, space debris, mines, live firing, prohibited area, tsunami, piracy |
| High | Firing, danger area, exercise, derelict or adrift, SAR, runway or aerodrome closed, GNSS jamming |
| Medium | Survey, cable, rig, buoy, obstacle, drone, balloon, navigation aid outage |
| Low | Works, maintenance, parking, lights, frequencies, service hours |
| Info | Anything else |

### Country is derived too

Each warning has its issuer (the NAVAREA coordinator or the country of the ICAO code) plus any country named in the text. A firing notice from India about waters off Bangladesh therefore appears under both.

### Known limits

- **Scanned PDFs** have no text layer, so they are reported as needing OCR and are not read.
- **Legacy `.doc` files** are refused with a request to save as `.docx`.
- **The default map** is the MapTiler OpenStreetMap planet (OpenMapTiles v3.11, February 2020, 70 GB), a vector map of the whole world to zoom 14, drawn sharp to view zoom 21. `maps/maptiler-osm-planet.mbtiles` is a hard link to the downloaded file, so it takes no extra disk space. Delete only the link to remove it from the application; the original download stays. `worldmapzoom9.mbtiles` (raster, zoom 9) is still in the Layers list.
- **Aerodrome-only NOTAMs** are placed at the aerodrome reference point, and the detail panel says so. NOTAMs with no position at all appear in the list but not on the map.
- **Unfamiliar layouts:** only the sample files listed under Testing are real documents. Other countries' formats are built from the published standards and hand-written test cases, so check the first real files from a new source.
- **NAVAREA number inference:** if a message omits the area (`NAVAREA 1020/26`), it comes from text clues, currently only for Indian waters. Others are stored under the number alone with no issuing country unless one is named in the text.

## API

All paths are relative to the context path. Filters shared by the warning endpoints: `type`, `country`, `severity`, `status`, `category` (comma-separated), `date`, `from`, `to` (any supported date format), `at` (in force at that moment, the time slider), `q`, `within=west,south,east,north`, `mapped`. Map endpoints (`gis/wms`, `geojson`, `at`, `extent`, `facets`) also take `mapBounds`, and all but `facets` take `hideWarnings`, `hideAreas` and `onlyWarning`.

| Method and path | Purpose |
|---|---|
| `GET api/warnings?sort=recent\|severity&cursor=&size=` | Filtered list, using cursor pagination |
| `GET api/warnings/facets` | Counts per filter value. A group with a selection is counted as if that selection were off. |
| `GET api/warnings/extent` | Bounding box of the matching shapes |
| `GET api/warnings/{id}` | Full detail, geometry, sources and earlier versions |
| `GET api/warnings/at?lon=&lat=&tolerance=` | Warnings at a point |
| `GET api/warnings/geojson` | Map features, capped at `MAX_MAP_FEATURES` |
| `GET api/warnings/export.xlsx`, `export.csv`, `export.geojson` | Downloads, capped at 100,000 |
| `GET api/warnings/export.s124.gml` | IHO S-124 navigational warnings (NAVAREA, coastal and NAVTEX), capped at 20,000 |
| `POST api/briefing` | Briefing PDF of the filtered warnings; multipart fields `chart` (PNG, optional), `title`, `filterText` |
| `POST api/routes/avoid` | A way round the warnings: `{route, marginNm, minSeverity}`; returns the new waypoints, stores nothing |
| `GET`, `POST api/watches`; `POST api/watches/{id}/enabled`; `DELETE api/watches/{id}` | Your watches (an area as GeoJSON, or a saved route) |
| `GET api/alerts?unseen=&limit=`, `POST api/alerts/seen` (`{ids}`, empty for all) | Alerts from your watches |
| `GET api/ais` | Ships heard by the AIS receiver |
| `GET api/ais/history?q=`, `GET api/ais/history/{mmsi}?from=&to=` | Ships with stored positions, and their voyages (split at gaps over 6 hours) |
| `GET api/sealanes/info`, `GET api/sealanes?west=&south=&east=&north=&network=` | Lane data loaded, passages; schemes (and the lane network) in a box as GeoJSON |
| `GET api/ports/map`, `GET api/aerodromes/map?small=`, `GET api/airways/map` (each with `west=&south=&east=&north=`) | Ports, aerodromes and imported airway segments in the view, for the chart layers |
| `GET api/overlays`, `GET api/overlays/{id}` | Shapes over the map (shapefiles, GeoJSON) and one overlay's GeoJSON |
| `GET api/ports?q=` | Ports by UN/LOCODE or name |
| `GET api/scene/warnings?<filters>&volumes=` | The filtered warnings as a 3D scene: triangles and outlines on the terrain (binary, described in `scene/WarningScene.java`) |
| `POST api/scene/journey` | The movement of a ship or aircraft along `{kind, points: [[lat, lon, altFt, hours], ...]}`, moment by moment |
| `GET api/scene/structures?west=&south=&east=&north=` | Ports and airports in a box, with height and direction, for the 3D objects |
| `POST gis/route?<WMS window>` | A route or flight plan drawn by GeoServer as a PNG: `{shapes: [{kind, label, points}]}` |
| `POST api/routes/auto` | Shortest route along the lanes: `{from, to, via, avoid}`, each place `{port}` or `{lat, lon}`; returns waypoints, stores nothing |
| `GET api/nav/search?q=`, `GET api/nav/leg?from=&to=&speedKn=` | Aerodromes, navaids and waypoints; the shortest leg between two of them or positions |
| `GET`, `POST api/aircraft`; `DELETE api/aircraft/{id}` | Generic and your own aircraft profiles |
| `POST api/flights/plan`, `POST api/flights/ofp` | A flight plan (nav log, fuel, weather, NOTAMs, FPL), and the same as a PDF; store nothing |
| `GET`, `POST api/flights`; `GET`, `PUT`, `DELETE api/flights/{id}`; `POST api/flights/import` (multipart `file`, `name`, `shared`) | Your and shared flights; flown tracks |
| `GET`, `POST api/admin/navdata` (multipart `file`); `DELETE api/admin/navdata/{XPLANE\|ARINC424}` | **Administrators.** Waypoints and airways |
| `GET api/weather`, `GET api/weather/grid?layer=&time=&bbox=&max=` | Weather layers and times; values on a grid |
| `GET api/terrain`, `GET api/terrain/{level}/{x}/{y}?v=` | Terrain grids, their `version` and `credits`; 65 x 65 heights (int16) per tile, geographic tiling. With the current `v`, a tile may be kept for a day. |
| `GET api/admin/feeds` | **Administrators.** Status of the NAVTEX and AIS receivers, inbox, OCR, weather and terrain |
| `POST api/documents/preview` | Read files (multipart field `files`) and say what storing them would do. Stores nothing. |
| `POST api/documents?source=&sourceUrl=` | **Administrators.** Store files, multipart field `files`. `source` names the originals subfolder; `sourceUrl` must be http or https. |
| `GET api/documents?q=`, `api/documents/{id}`, `api/documents/{id}/original` | Ingested documents, searchable by file name, their text, and the original file |
| `POST api/preview` | Parse pasted coordinates without storing them |
| `GET maps/{mapId}/{z}/{x}/{y}` | Base map tiles |
| `GET api/maps`, `POST api/maps/refresh` | Available maps, and re-scanning the maps folder (**administrators**) |
| `POST api/maps?name=` | **Administrators.** Add a map, sending the file as an `application/octet-stream` body |
| `GET gis/wms`, `gis/count` | WMS map image and layer feature count |
| `GET api/admin/database`, `.../tables/{table}`, `.../tables/{table}/rows` | **Administrators.** Read-only database view |
| `GET`, `POST api/admin/users`; `POST .../users/{id}/password`, `/enabled`, `/role`, `/unlock`; `DELETE .../users/{id}` | **Administrators.** Accounts |
| `GET api/admin/audit?limit=&before=` | **Administrators.** Security log |
| `GET api/admin/terrain`; `PUT api/admin/terrain/files?name=` (the file as the request body); `POST .../terrain/scan`; `DELETE .../terrain/grids/{id}` | **Administrators.** Terrain grids and elevation file import |
| `POST api/auth/login` (form fields `username`, `password`), `POST api/auth/logout` | Sign in and out |
| `GET api/auth/me`, `POST api/auth/password` | Who is signed in; change your own password (`currentPassword`, `newPassword`) |
| `GET api/config` | Service status and country list |
| `GET api/health` | Public: whether the application and its map layer are up, nothing else |

Everything except `api/health`, `api/auth/me` and the sign-in page needs a signed-in session. Every `POST` and `DELETE` must carry the `X-XSRF-TOKEN` header with the value of the `XSRF-TOKEN` cookie.

## Testing

```powershell
java -cp target\classes scripts\CheckShapes.java   # warning texts become the right shapes; no database needed
java scripts\LoadTest.java <address> 200 30        # 200 people at once, each with the 3D globe open
```

`CheckShapes.java` holds texts that were once drawn wrongly, with what they must become: add one whenever a warning looks wrong on the map. `LoadTest.java` signs in with `NAVNOTAM_USER` and `NAVNOTAM_PASSWORD`. Run it outside working hours, since it keeps the server fully busy.

### Measured performance

With 300,000 synthetic warnings and 300,000 shapes on a desktop PC, using the local stack:

| Operation | Time |
|---|---|
| List with any filter combination | 3 to 154 ms |
| Deep pagination (page 27) | 26 ms |
| Map click lookup | 3 to 23 ms |
| Filter counts | 25 to 550 ms (slowest with no filter) |
| WMS map image | 120 to 700 ms |
| Base map tile | 2 ms |
| Ingest a 30-page NOTAM summary | 0.2 to 0.6 s |

**200 people at the same time**, each signed in with the 3D globe open and moving the view (`scripts\LoadTest.java`, 20 seconds, `SIZE=SMALL`: the application has 512 MB of memory; test and server on one desktop PC with 24 processor threads). About 2,200 requests and 200 MB a second, none failed:

| Request | Middle (ms) | 95 of 100 within (ms) |
|---|---|---|
| Sign in | 253 | 341 |
| Warnings on the chart, warning list | 1 to 2 | 371 |
| 3D scene of all warnings | 4 | 723 |
| Map and terrain tiles | 1 | 63 |
| Route along the shipping lanes | 1 | 7 |
| CesiumJS, the 3D library (once a day for each browser) | 350 | 620 |

A server with fewer processor cores answers more slowly, and the network to it must carry what is sent: on a gigabit network about 110 MB a second.

The slowest figures are from the first seconds, when all 200 open the page and the globe in the same moment.

## Updating reference data

`scripts/update-aerodromes.py` rebuilds the aerodrome list from the public-domain [OurAirports](https://ourairports.com/data/) `airports.csv`. `scripts/get-route-data.py` refreshes the sea lane, port, navaid and magnetic model data (see *Shipping lanes and flight planning*). OpenLayers 10.6.1 (BSD-2-Clause) is bundled in `static/vendor/ol`.
