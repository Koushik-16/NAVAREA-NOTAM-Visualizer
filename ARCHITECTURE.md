# NAVAREA / NOTAM Visualizer: Architecture and Implementation

This document explains how the application is built: its architecture, technology, design decisions, and how the database, backend and frontend were implemented, step by step. The last part answers common questions about the database and backend.

For installing, running and using the application, see [README.md](README.md).

## Contents

1. [What the system does](#1-what-the-system-does)
2. [Technology stack](#2-technology-stack)
3. [Architecture](#3-architecture)
4. [Design strategies](#4-design-strategies)
5. [Database implementation](#5-database-implementation)
6. [Backend implementation](#6-backend-implementation)
7. [Frontend implementation](#7-frontend-implementation)
8. [Security implementation](#8-security-implementation)
9. [Implementation steps, in order](#9-implementation-steps-in-order)
10. [Testing](#10-testing)
11. [Questions and answers: database and backend](#11-questions-and-answers-database-and-backend)

---

## 1. What the system does

The application reads navigational warnings (NAVAREA, coastal and NAVTEX messages) and aviation notices (NOTAMs) from PDF, DOCX and text files, and turns them into structured, map-ready records:

- **Extraction**: text is taken out of each file, whatever its format.
- **Parsing**: the text is split into individual warnings. Each gets an identifier, validity period, positions (in any coordinate notation), shapes, countries, a severity and a category.
- **Storage without duplicates**: each distinct warning is stored once in PostgreSQL with PostGIS. Repeats and newer versions of the same warning are recognised.
- **Search and display**: warnings can be filtered by type, country, date, severity, status, category, text and map area. They are drawn on an offline map from MBTiles files, through GeoServer or directly on the graphics card.
- **Accounts**: users browse and read files; administrators also store files, manage accounts and see the database.

---

## 2. Technology stack

### Backend

| Technology | Version | Purpose |
|---|---|---|
| Java | 17 (runs on 21) | Language: long-term support, records, text blocks, pattern matching |
| Spring Boot | 4.1.2 | Web server, configuration, dependency injection, packaging as one WAR |
| Spring MVC on embedded Tomcat | Tomcat 11 | REST controllers and static files. The same WAR also runs in an external Tomcat 11+ |
| Spring Security | 7.1.2 | Sessions, CSRF, authorisation rules, password hashing, security headers |
| Spring JDBC with HikariCP | Managed by Spring Boot | Hand-written SQL for PostGIS functions, arrays, ranges and keyset paging |
| Flyway | Managed by Spring Boot | Versioned migrations `V1` to `V5` (SQL, and one Java migration), applied at start-up |
| Spring Session JDBC | Managed by Spring Boot | Sessions stored in PostgreSQL (`auth.spring_session`), shared by every instance and kept over restarts |
| Apache PDFBox | 3.0.8 | Text from PDF files |
| Apache POI | 5.5.1 | Text from DOCX files, streamed XLSX export |

### Data and maps

| Technology | Version | Purpose |
|---|---|---|
| PostgreSQL | 17.6 | Arrays, range types, generated columns, GIN and GiST indexes, advisory locks |
| PostGIS | 3.6.2 | Geometry type, spatial indexes, distance, area, repair and GeoJSON functions |
| pg_trgm | Bundled with PostgreSQL | Trigram index that makes `ILIKE '%term%'` fast |
| GeoServer | 2.28.1 | WMS images of warning areas, styled with SLD and filtered with CQL |
| MBTiles via sqlite-jdbc | 3.54.1.0 | Base maps: one SQLite file per map, raster or vector tiles |

### Frontend

| Technology | Version | Purpose |
|---|---|---|
| HTML, CSS, plain JavaScript | No framework | No build step; every file is served as written, which suits a strict Content Security Policy |
| OpenLayers | 10.6.1 | WebGL and Canvas map drawing, WMS, vector tiles, interactions. Bundled, so it works offline |

### Build and test

| Technology | Version | Purpose |
|---|---|---|
| Maven | Portable copy in `.dev\` | Build, wrapped by `build.ps1` and `start.ps1` |
| JUnit | 5 | Backend unit tests |
| Python with Playwright | 3.11 | API security checks and browser checks in Chrome |

---

## 3. Architecture

### 3.1 Overview

```
                         Browser (one page app, three HTML pages)
   login.html ── sign in        index.html ── map, list, filters, files        admin.html ── tables, users, log
        │                              │                                               │
        └──────────── HTTPS or localhost, session cookie, CSRF header ─────────────────┘
                                       │
┌──────────────────────────────── Spring Boot application (WAR) ────────────────────────────────┐
│  Security filter chain: size limit → CSRF → sign-in throttle → login → session → account      │
│  state (forced password change, per-user rate limits) → authorisation rules                   │
│                                                                                               │
│  Controllers:  WarningController   DocumentController   MapController   AdminController       │
│                AuthController      UserAdminController                                        │
│                                                                                               │
│  Services:     extract.TextExtractor ─► parse.WarningParser ─► ingest.IngestService           │
│                search.WarningQueryService / WarningFilter / MapExclusions / WarningWorkbook   │
│                tiles.MbtilesService ─► MbtilesFile (one SQLite pool per map)                  │
│                geoserver.GeoServerService (REST set-up, WMS and WFS proxy)                    │
│                security.UserService / AuditLog / RateLimits                                   │
└───────────────┬────────────────────────────┬─────────────────────────────┬────────────────────┘
                │ JDBC (Hikari)              │ JDBC (SQLite, read-only)    │ HTTP, localhost only
                ▼                            ▼                             ▼
      PostgreSQL + PostGIS           *.mbtiles files               GeoServer (WMS)
      schema navnotam (data)                                             │
      schema auth (accounts, log)  ◄──────── v_warning_area view ────────┘
      warning-files\ (original files, one folder per source)
```

### 3.2 Layers

| Layer | Packages | Responsibility |
|---|---|---|
| Presentation | `static/*.html`, `static/js`, `static/css` | Pages, map, list, forms. All data comes from the REST API as JSON |
| API | `api`, `admin`, `security` (controllers) | HTTP endpoints, input validation, choosing the JSON shape |
| Domain logic | `extract`, `parse`, `ingest`, `search` | File reading, warning parsing, duplicate handling, filtering |
| Integration | `tiles`, `geoserver` | MBTiles files and GeoServer |
| Persistence | SQL in services, `db/migration` | Tables, indexes, views, constraints |
| Cross-cutting | `security`, `config` | Sign-in, authorisation, auditing, rate limits, settings |

### 3.3 Main request flows

**Opening a file (any account, nothing stored)**

```
Browser ──POST api/documents/preview (multipart)──► DocumentController.preview
   └► IngestService.preview: TextExtractor.extract → WarningParser.parse
        └► read-only transaction: duplicate checks, look up stored warnings by natural key,
           PostGIS turns each shape into GeoJSON with its area and extent
   ◄── JSON: for each warning its fields, shapes and storeAction (NEW / UPDATE / UNCHANGED / OLDER)
Browser draws the shapes with dashed outlines on its own map layer.
```

**Saving to the database (administrators)**

```
Browser ──POST api/documents (same files again)──► DocumentController.upload (@PreAuthorize ADMIN)
   └► IngestService.ingest: extract → parse → transaction with advisory lock:
        file and text duplicate checks → classify each warning → INSERT or UPDATE warning,
        warning_area, warning_source, warning_revision → cancellations → commit
        → keep the original file under warning-files\<source>\ → write to the security log
   ◄── per-file result: found, new, updated, already stored
```

**Showing warnings on the map**

```
Graphics-card path:  GET api/warnings/geojson?filters → SQL builds a GeoJSON FeatureCollection
                     → OpenLayers WebGLVector layer (sorted large-first)
GeoServer path:      GET gis/wms?BBOX&WIDTH&HEIGHT&filters → MapController builds fixed WMS
                     parameters + CQL from the same filters → GeoServer renders PNG from v_warning_area
Base map:            GET maps/{id}/{z}/{x}/{y} → MbtilesFile.tileOrCoarser → image or PBF bytes
```

**Clicking the map**: `GET api/warnings/at?lon&lat&tolerance&filters` runs `ST_DWithin` against `warning_area.geom` and returns the matching warnings. Shapes from files that are only being viewed are hit-tested in the browser instead.

---

## 4. Design strategies

1. **One filter definition, two query languages.** `WarningFilter` renders the same conditions to SQL (`toSql`) for the list, counts and exports, and to ECQL (`toCql`) for GeoServer. The list and the map therefore always agree.
2. **Duplicates removed at four levels.** A file is identified by the SHA-256 of its bytes and a re-saved file by the SHA-256 of its normalised text. Each warning is identified by its natural key, and its content by a hash of its normalised body and validity. See [Q8](#q8-how-does-the-system-avoid-duplicates).
3. **History instead of overwriting.** When a newer document changes a warning, the old version moves to `warning_revision`. An older document can never roll a warning back.
4. **Plain JDBC instead of JPA.** Most queries use PostGIS functions, PostgreSQL arrays and ranges, keyset pagination or `json_build_object`. Writing SQL directly keeps them readable and fast, and every value is still bound as a parameter.
5. **Parse once, keep the evidence.** Each warning keeps character offsets into its source document, and the original file is kept unchanged. A person can always see where a field came from.
6. **Never trust input files.** Format detection reads file contents, not names. Map metadata is checked against the tiles themselves. PDFs, Word files and text have size and page limits.
7. **The browser draws when it can.** Up to 20,000 shapes are drawn on the graphics card with WebGL. Above that, or when the browser has no usable GPU, GeoServer renders images. If both fail, the browser draws on a canvas. The bottom bar says which path is in use.
8. **Read before writing.** Every file is first read and shown, and nothing is stored until an administrator chooses to. The preview uses a read-only transaction, so PostgreSQL itself refuses any write.
9. **Secure by default.** Every request needs a session except the sign-in page and a minimal health check. The server listens on localhost unless HTTPS is configured. Passwords have no defaults.
10. **Works offline.** OpenLayers, the aerodrome list and the country names are bundled, and maps are local files. The browser never contacts another site.
11. **No framework on the frontend.** Plain JavaScript in one file per page means no build step and no third-party runtime to audit. All text is inserted with `textContent`, so stored data can never become markup.

---

## 5. Database implementation

### 5.1 Schemas

| Schema | Contents | Who can see it |
|---|---|---|
| `navnotam` | Warnings, shapes, sources, revisions, documents and the `v_warning_area` view | The application; GeoServer (the view only); administrators, through the read-only database view |
| `auth` | Accounts (`app_user`) and the security log (`audit_event`) | The application only, so password hashes are never shown |
| `public` | PostGIS and `pg_trgm` objects | The application, for spatial and text functions |

The connection string sets `currentSchema=navnotam,public`, so queries name `navnotam` tables without a prefix and still find PostGIS functions.

### 5.2 Entity-relationship diagram

```
source_document 1 ──────< warning_source >────── 1 warning 1 ──────< warning_area
 (one per distinct file)     (which file mentioned       │              (one per shape: polygon,
                              which warning, and where)   │               line, point or circle)
                                                          └──────< warning_revision
                                                                   (earlier versions)

warning.cancel_keys[] ··· holds natural_key values of other warnings it cancels (logical link)
warning.cancelled_by  ··· identifier of the warning that cancelled this one

v_warning_area = warning_area JOIN warning  (flattened for GeoServer)

auth.app_user          (accounts)          auth.audit_event       (security log, by user name)
```

- `warning` to `warning_area`: one-to-many, `ON DELETE CASCADE`.
- `warning` to `warning_source` to `source_document`: many-to-many. The join table has a composite primary key `(warning_id, document_id)` and carries the text offsets.
- `warning` to `warning_revision`: one-to-many history.
- Cancellations are a self-reference by natural key, held in an array, because the cancelling message may arrive before or after the one it cancels.

### 5.3 Tables

#### `source_document`: one row per distinct file

| Column | Type | Constraint | Notes |
|---|---|---|---|
| `id` | `BIGSERIAL` | Primary key | Row identifier, set by the database |
| `filename` | `TEXT` | Not null | As uploaded |
| `file_format` | `TEXT` | Not null | `PDF`, `DOCX` or `TEXT`, detected from content |
| `file_size` | `BIGINT` | Not null | Bytes |
| `file_sha256` | `CHAR(64)` | **Unique** | The same bytes cannot be stored twice |
| `text_sha256` | `CHAR(64)` | **Unique** | The same text in a different file cannot be stored twice |
| `document_date` | `TIMESTAMPTZ` | Nullable | The bulletin's own date, used to tell newer from older |
| `raw_text` | `TEXT` | Not null | Normalised text; `warning_source` offsets point into it |
| `found_count` | `INTEGER` | Not null | Warnings found in the file |
| `new_count` | `INTEGER` | Not null | Warnings added |
| `updated_count` | `INTEGER` | Not null | Warnings updated |
| `duplicate_count` | `INTEGER` | Not null | Warnings already stored |
| `ingested_at` | `TIMESTAMPTZ` | Default `now()` | When the file was stored |
| `stored_path` | `TEXT` | Nullable | (V2) Where the original file is kept |
| `source_name` | `TEXT` | Default `uploads` | (V2) Originals subfolder |
| `source_url` | `TEXT` | Nullable | (V2) Web page of the source, http or https only |
| `uploaded_by` | `TEXT` | Nullable | (V3) Account that stored the file |

#### `warning`: one row per distinct warning

| Column | Type | Constraint | Notes |
|---|---|---|---|
| `id` | `BIGSERIAL` | Primary key | Row identifier, set by the database |
| `natural_key` | `TEXT` | **Unique** | Identity across documents (see [Q4](#q4-what-is-natural_key-and-how-is-it-formed)) |
| `warning_type` | `TEXT` | Check | `NAVAREA`, `NOTAM` or `COASTAL` |
| `identifier` | `TEXT` | Not null | As printed, such as `NAVAREA VIII 1020/2026` |
| `series` | `TEXT` | Nullable | NOTAM series or NAVAREA coordinator series |
| `navarea` | `TEXT` | Nullable | NAVAREA number in Roman numerals |
| `fir` | `TEXT` | Nullable | Flight information region |
| `location_icao` | `TEXT` | Nullable | Aerodrome code |
| `location_name` | `TEXT` | Nullable | Aerodrome or office name |
| `issuing_country` | `CHAR(2)` | Nullable | ISO country code |
| `countries` | `TEXT[]` | Default empty | Issuer plus every country named |
| `severity` | `TEXT` | Check | `CRITICAL`, `HIGH`, `MEDIUM`, `LOW`, `INFO` |
| `severity_rank` | `SMALLINT` | Not null | 5 to 1, so critical sorts first |
| `category` | `TEXT` | Not null | Military, hazard, offshore, aerodrome and so on |
| `subject` | `TEXT` | Nullable | NOTAM subject from the Q-code |
| `q_code` | `TEXT` | Nullable | NOTAM Q-code |
| `place` | `TEXT` | Nullable | Sea area or place named |
| `general_area` | `TEXT` | Nullable | Wider area named in the header |
| `issued_at` | `TIMESTAMPTZ` | Nullable | UTC |
| `valid_from` | `TIMESTAMPTZ` | Nullable | UTC |
| `valid_to` | `TIMESTAMPTZ` | Nullable | UTC |
| `valid_to_estimated` | `BOOLEAN` | Default false | End not stated; one month after the start was assumed |
| `permanent` | `BOOLEAN` | Default false | `PERM` NOTAMs |
| `schedule` | `TEXT` | Nullable | Daily times, if any |
| `lower_limit` | `TEXT` | Nullable | Lower height limit |
| `upper_limit` | `TEXT` | Nullable | Upper height limit |
| `body` | `TEXT` | Not null | Full warning text |
| `content_hash` | `CHAR(64)` | Not null | Hash of the meaningful content (see [Q9](#q9-what-exactly-is-the-content-hash-and-why-normalise-it)) |
| `cancel_keys` | `TEXT[]` | Default empty | Natural keys of warnings this one cancels |
| `cancelled_by` | `TEXT` | Nullable | Identifier of the warning that cancelled this one |
| `cancelled_at` | `TIMESTAMPTZ` | Nullable | When it was cancelled |
| `area_count` | `INTEGER` | Default 0 | Number of shapes, so lists need no join |
| `source_date` | `TIMESTAMPTZ` | Nullable | Date of the document the current version came from |
| `revision` | `INTEGER` | Default 1 | Goes up with each update |
| `first_seen` | `TIMESTAMPTZ` | Default `now()` | When the warning was first stored |
| `last_seen` | `TIMESTAMPTZ` | Default `now()` | When a document last mentioned it |
| `sort_time` | `TIMESTAMPTZ` | Generated | `COALESCE(valid_from, issued_at, valid_to)` |
| `validity` | `TSTZRANGE` | Generated | `tstzrange(valid_from, valid_to, '[]')` |
| `search_text` | `TEXT` | Generated | Identifier, places, subject and body joined |

The table also has the check constraint `valid_range`: `valid_from <= valid_to` when both are set.

#### `warning_area`: one row per shape

| Column | Type | Constraint | Notes |
|---|---|---|---|
| `id` | `BIGSERIAL` | Primary key | Row identifier, set by the database |
| `warning_id` | `BIGINT` | Foreign key, cascade | The warning it belongs to |
| `seq` | `INTEGER` | Not null | Order within the warning |
| `label` | `TEXT` | Nullable | `A`, `B`, `(1)` and so on, as printed |
| `shape` | `TEXT` | Check | `POLYGON`, `LINE`, `POINT`, `CIRCLE` |
| `radius_nm` | `DOUBLE PRECISION` | Nullable | Circle radius in nautical miles |
| `location_source` | `TEXT` | Check | `COORDINATES`, `Q_LINE` or `AERODROME` |
| `vertices` | `JSONB` | Not null | Positions as published, `[lat, lon]` |
| `geom` | `geometry(Geometry, 4326)` | Not null | Repaired shape for spatial queries |

#### `warning_source`: which document mentioned which warning

| Column | Type | Constraint | Notes |
|---|---|---|---|
| `warning_id` | `BIGINT` | Primary key (part), foreign key, cascade | The warning |
| `document_id` | `BIGINT` | Primary key (part), foreign key, cascade | The document |
| `start_offset` | `INTEGER` | Not null | Start of the warning in `raw_text` |
| `end_offset` | `INTEGER` | Not null | End of the warning in `raw_text` |

#### `warning_revision`: earlier versions

| Column | Type | Constraint | Notes |
|---|---|---|---|
| `id` | `BIGSERIAL` | Primary key | Row identifier, set by the database |
| `warning_id` | `BIGINT` | Foreign key, cascade | The warning |
| `revision` | `INTEGER` | Not null | The revision number that was replaced |
| `body` | `TEXT` | Not null | Its text |
| `valid_from` | `TIMESTAMPTZ` | Nullable | Its start |
| `valid_to` | `TIMESTAMPTZ` | Nullable | Its end |
| `replaced_at` | `TIMESTAMPTZ` | Default `now()` | When it was replaced |

#### `auth.app_user`: accounts (V3)

| Column | Type | Constraint | Notes |
|---|---|---|---|
| `id` | `BIGSERIAL` | Primary key | Row identifier, set by the database |
| `username` | `TEXT` | **Unique**, check | 3 to 32 lower-case letters, digits, `.`, `_`, `-` |
| `password_hash` | `TEXT` | Not null | bcrypt, cost 12, with a `{bcrypt}` prefix |
| `role` | `TEXT` | Check | `ADMIN` or `USER` |
| `enabled` | `BOOLEAN` | Default true | Disabled accounts cannot sign in |
| `must_change_password` | `BOOLEAN` | Default true | Set when someone else chose the password |
| `failed_attempts` | `INTEGER` | Default 0 | Wrong passwords in a row |
| `locked_until` | `TIMESTAMPTZ` | Nullable | Lockout end |
| `created_at` | `TIMESTAMPTZ` | Default `now()` | When the account was created |
| `created_by` | `TEXT` | Nullable | Administrator who created it |
| `password_changed_at` | `TIMESTAMPTZ` | Default `now()` | When the password was last set |
| `last_login_at` | `TIMESTAMPTZ` | Nullable | Last successful sign-in |

#### `auth.audit_event`: security log (V3)

| Column | Type | Constraint | Notes |
|---|---|---|---|
| `id` | `BIGSERIAL` | Primary key | Row identifier, set by the database |
| `at` | `TIMESTAMPTZ` | Default `now()` | Indexed, newest first |
| `actor` | `TEXT` | Nullable | Account that acted |
| `address` | `TEXT` | Nullable | Network address |
| `event` | `TEXT` | Not null | Event name, listed below |
| `target` | `TEXT` | Nullable | Account or file affected |
| `detail` | `TEXT` | Nullable | Extra information |

Events recorded:

| Group | Events |
|---|---|
| Sign-in | `LOGIN`, `LOGIN_FAILED`, `ACCOUNT_LOCKED` |
| Accounts | `USER_CREATED`, `USER_ENABLED`, `USER_DISABLED`, `ROLE_CHANGED`, `USER_UNLOCKED`, `USER_DELETED` |
| Passwords | `PASSWORD_CHANGED`, `PASSWORD_CHANGE_FAILED`, `PASSWORD_RESET` |
| Server | `ADMIN_RESTORED`, `ADMIN_RESET_FROM_SERVER` |
| Data | `DATABASE_UPDATED` |

### 5.4 The `v_warning_area` view

GeoServer publishes this view as the layer `navnotam:warning_areas`. It joins each shape with its warning's fields and flattens types that CQL cannot use:

- `countries` becomes `countries_text` such as `|IN|BD|`, so `LIKE '%|IN|%'` matches exactly one country code.
- Validity is exposed as `valid_from` and `valid_to`.
- `draw_size = ST_Area(geom)` (V3) feeds the style's `sortBy`, so large areas are drawn first.

### 5.5 Indexes and what they serve

| Index | Table | Kind | Columns | Serves |
|---|---|---|---|---|
| `warning_recent_idx` | `warning` | B-tree | `sort_time DESC NULLS LAST, id DESC` | Newest-first list and its paging |
| `warning_severity_idx` | `warning` | B-tree | `severity_rank DESC, sort_time DESC NULLS LAST, id DESC` | Most-severe-first list |
| `warning_type_idx` | `warning` | B-tree | `warning_type, sort_time DESC NULLS LAST` | Type filter |
| `warning_category_idx` | `warning` | B-tree | `category` | Category filter |
| `warning_validity_idx` | `warning` | GiST | `validity` | Date and date-range filters |
| `warning_countries_idx` | `warning` | GIN | `countries` | Country filter |
| `warning_cancel_idx` | `warning` | GIN | `cancel_keys` | Matching cancellations |
| `warning_search_idx` | `warning` | GIN, trigram | `search_text` | Free-text search |
| `warning_area_geom_idx` | `warning_area` | GiST | `geom` | Map clicks, map-view filter, map bounds, extents |
| `warning_area_warning_idx` | `warning_area` | B-tree | `warning_id` | Shapes of a warning |
| `warning_source_document_idx` | `warning_source` | B-tree | `document_id` | Warnings of a document |
| `warning_revision_warning_idx` | `warning_revision` | B-tree | `warning_id, revision DESC` | Earlier versions of a warning |
| `app_user_username` | `auth.app_user` | B-tree, unique | `username` | Sign-in lookup |
| `audit_event_at` | `auth.audit_event` | B-tree | `at DESC` | Security log paging |

The unique constraints on `source_document.file_sha256`, `source_document.text_sha256` and `warning.natural_key` also create indexes, which the duplicate checks use.

### 5.6 Migrations

| File | Changes |
|---|---|
| `V1__schema.sql` | Extensions, the five data tables, indexes and the view |
| `V2__original_files_and_coastal.sql` | Original-file columns on `source_document`; `COASTAL` added as a warning type |
| `V3__accounts_and_overlap_order.sql` | `auth` schema with `app_user` and `audit_event`; `source_document.uploaded_by`; `draw_size` in the view |
| `V4__Great_circle_edges` (Java, `db.migration`) | Redraws every stored line, polygon and circle with great-circle edges from its published `vertices`; latitude bands, recognised by re-reading the warning text, keep edges along parallels |
| `V5__shared_sessions.sql` | `auth.spring_session` and `auth.spring_session_attributes` for Spring Session JDBC |
| `V6__navtex_and_routes.sql` | NAVTEX messages, routes and their waypoints |
| `V7__watches_and_alerts.sql` | Watches on areas and routes, and their alerts |
| `V8__voyages_and_flights.sql` | AIS positions, flights, navigation data |
| `V9__waypoint_waits.sql` | Waiting time at a waypoint |
| `V10__Rebuild_warning_shapes` (Java, `db.migration`) | Reads the positions of every stored warning again with the corrected grouping rules, and replaces the shapes that differ |

Flyway runs pending migrations at start-up, in one transaction each, and records them in `flyway_schema_history`. Applied migrations are never edited; each change is a new file.

---

## 6. Backend implementation

Source: `src/main/java/com/dpl/navnotam`, about 8,400 lines in 50 classes.

### 6.1 `extract`: reading files

**`TextExtractor.extract(filename, bytes)`** identifies the format from the first bytes:

| Signature | Format | How it is read |
|---|---|---|
| `%PDF` | PDF | `Loader.loadPDF` and `PDFTextStripper`. Refused above 1,000 pages or if password-protected |
| `PK\3\4` | DOCX | `XWPFDocument` and `XWPFWordExtractor`. POI's zip-bomb guard is set (`ZipSecureFile`) |
| `D0 CF 11 E0` | Legacy .doc | Refused, with a request to save as .docx |
| Mostly control bytes | Binary | Refused |
| Anything else | Text | UTF-16 when a byte-order mark says so, otherwise strict UTF-8, falling back to Windows-1252 when the bytes are not valid UTF-8 |

Text longer than 5,000,000 characters is refused. Errors become `UnsupportedFileException` with a message a person can act on.

### 6.2 `parse`: from text to warnings

**`WarningParser.parse(rawText)`** returns `ParsedDocument(normalizedText, documentDate, warnings)`.

1. `normalize` unifies line endings, turns non-breaking spaces and long or minus dashes into ordinary characters, removes a byte-order mark and repeated page headers and footers (`PAGE_FURNITURE`), and trims spaces at line ends.
2. `findDocumentDate` finds the bulletin date (a line like `12 NOV 2026`).
3. Four strategies are tried in order, and the first that finds warnings wins:
   - `parseSummary`: AIS-office NOTAM summaries, laid out as aerodrome headings followed by entries.
   - `parseByHeaders`: finds every header (`findNotamHeaders` for ICAO `A1234/26 NOTAMN`, `findNavareaHeaders`, `findHydroHeaders` for HYDROLANT/PAC/ARC, `findCoastalHeaders` including Chinese `粤航警795/26`), skips references (`isReference`) and cuts the text between headers into sections. Each section goes to `parseIcaoNotam` or `parseNavarea`.
   - `parseFaa`: FAA domestic NOTAMs (`!JFK 01/123 …`).
   - `parseUnidentified`: text with positions but no recognisable header.
4. For each warning:
   - `finishNotam` reads the Q-line, the A to G fields, `applyNotamEnd` (`PERM`, `EST`) and `applyLimits` (flight levels).
   - `parseNavarea` reads the number and year, the issue time (`issueTimeAbove`), validity (`NavareaValidity`), cancellations (`CANCELS`, `SELF_CANCEL_NOW`) and the cleaned body.
   - `applyClassification` sets severity and category (`Classifier`).
   - `GeometryBuilder.build(body)` produces the shapes.
   - `CountryResolver.countries(...)` lists the issuer plus every country named.
   - `sanitizeValidity` swaps or drops impossible ranges.
   - `contentHash` is computed (see [Q9](#q9-what-exactly-is-the-content-hash-and-why-normalise-it)).
5. `assumeEndWhenNoneStated`: a warning with a start but no end, and not permanent, gets `validTo = validFrom + 1 calendar month` and `validToEstimated = true`.

Supporting classes:

| Class | Key functions | What it does |
|---|---|---|
| `CoordinateParser` | `extract(text)` | Finds positions in any notation (details below) |
| `MilitaryGrid` | `mgrsToLatLon`, `utmToLatLon`, `georefToLatLon`, `garsToLatLon` | Grid references to latitude and longitude |
| `GeometryBuilder` | `build(body)` | Turns positions into polygons, lines, points and circles (details below) |
| `ParsedArea` | `wkt()` | Shape to WKT. Edges follow great circles (a point at least every 10 NM); circles are 64-point polygons on the sphere; latitude bands (`alongParallels`) keep straight edges |
| `GeoMath` | `distanceNm`, `bearing`, `destination`, `greatCirclePath`, `alongGreatCircles` | Great-circle distance, bearing, destination point, and the points along a great circle (spherical interpolation, longitudes kept continuous across 180°) |
| `DateTimeParser` | `parse`, `scan`, `parseNotamStamp`, `militaryZone` | Dates and times in every supported form |
| `NavareaValidity` | `extract(body)` | Validity phrases in NAVAREA bodies |
| `ChinaValidity` | `extract(body, issued)` | Chinese coastal dates, in Beijing time (UTC+8) |
| `Classifier` | `classify(subject, qCode, body)` | Severity and category |
| `CountryResolver` | `issuingCountry`, `countries`, `displayName` | Issuing country and every country named |
| `AerodromeDirectory` | `find(icao)`, `countryOf(icao)` | 21,998 aerodromes from `data/aerodromes.tsv.gz`, loaded once |

**`CoordinateParser`** recognises:
- dashed (`21-20.83N 090-34E`), compact (`130419N0794118E`), decimal, and degrees-minutes-seconds with symbols or words;
- hemisphere-first forms (`N12 34 56 E067 12 30`);
- MGRS, USNG and UPS (`findMgrs`), UTM (`findUtm`), GEOREF (`findGeoref`) and GARS (`findGars`);
- ranges such as `16-44N TO 16-54N AND 070-41E TO 070-56E`, which become boxes (`isBox`).

It records which text each match used, so one number is never read twice, and pairs latitudes with longitudes in order (`pair`).

**`GeometryBuilder`**:
- groups positions under their labels (`group`) and splits them into rings (`splitRings`);
- reads circle radii in NM, km, m or cables (`radiusNm`, `toNm`);
- adds arcs between points, clockwise or anticlockwise (`appendArc`);
- drops a repeated closing vertex, and unwraps longitudes across ±180° (`normalizeWrap`).

**`DateTimeParser`** reads date-time groups (`DDHHMMZ MON YY`), NOTAM stamps (`YYMMDDHHMM`), ISO dates, day-month-year, month-day-year and numeric dates, and the military time-zone letters A to Z.

**`Classifier`** uses the NOTAM Q-code when there is one (`severityFromQCode`, `categoryFromQCode`), and keyword patterns otherwise.

**`CountryResolver`** maps a NAVAREA coordinator or an ICAO prefix to a country, looks aerodromes up in the directory, and finds country names in the text.

### 6.3 `ingest`: storing without duplicates

**`IngestService.ingest(filename, bytes, source, sourceUrl, uploadedBy)`**

1. `process`: hashes the bytes and refuses a known `file_sha256` early (`duplicateFile`). It then extracts and parses. This CPU-heavy work runs outside any transaction.
2. `store`, inside one transaction:
   1. `pg_advisory_xact_lock(0x4E41564E4F54)` serialises ingests, even across several app instances.
   2. It checks `file_sha256` and `text_sha256` again, since another upload may have finished in the meantime.
   3. It removes repeats within the file, keyed by natural key.
   4. `loadExisting` reads `id, content_hash, revision, source_date` for all keys in one query (`natural_key = ANY(?)`).
   5. Each warning is classified: no stored row means **insert**; the same `content_hash` means **unchanged**; otherwise, if the document is not older than the stored version (`isNewer`), it means **update**, and if it is older it is left unchanged.
   6. It inserts the `source_document` row.
   7. `insertWarnings` gets ids with `nextval` in bulk, then runs one batch insert.
   8. `updateWarnings` copies the old version into `warning_revision`, deletes its areas, updates the row and adds 1 to `revision`.
   9. `touchUnchanged` sets `last_seen`.
   10. `insertAreas` batch-inserts shapes with `ST_MakeValid(ST_GeomFromText(?, 4326))`.
   11. `insertSources` links each warning to the document with its offsets (`ON CONFLICT DO NOTHING`).
   12. `applyCancellations` runs one `UPDATE … FROM warning canceller WHERE target.natural_key = ANY(canceller.cancel_keys)`, in both directions.
   13. `markEndedAtSource` marks warnings whose source says they have ended.
3. After commit, the original file is saved by `OriginalFileStore.save`, and `stored_path`, `source_name`, `source_url` are written.

**`IngestService.preview(filename, bytes)`** runs the same extraction and parsing, then `describe` inside a **read-only transaction**. It works out the same per-warning decision (`StoreAction` `NEW`, `UPDATE`, `UNCHANGED` or `OLDER`), and `shapes()` asks PostGIS for each shape's GeoJSON, area in km² and bounding box, in one query using `unnest(?::text[]) WITH ORDINALITY`. `previewItem` builds the same JSON fields as a stored warning, so the page can show both the same way.

**`OriginalFileStore`**: `save(source, filename, bytes)` writes to `ARCHIVE_DIR/<source>/<name>`, adding `-2`, `-3` … to avoid overwriting. `find(relativePath)` resolves the path and refuses anything outside the root, which prevents path traversal.

### 6.4 `search`: filtering, listing, exporting

| Class | Function | What it does |
|---|---|---|
| `WarningFilter` | `from(request)` | Reads and validates the filter parameters (details below) |
| `WarningFilter` | `toSql(params)` | SQL conditions with every value as a bind parameter |
| `WarningFilter` | `toCql()` | The same conditions as ECQL for GeoServer |
| `WarningFilter` | `without(facet)` | The same filter with one dimension removed, for counting it |
| `MapExclusions` | `from`, `sql`, `narrow` | Hidden warnings and areas, "only this", the loaded map's bounds |
| `WarningQueryService` | `list` | Result list with keyset paging (see [Q16](#q16-why-keyset-cursor-pagination-instead-of-offset)) |
| `WarningQueryService` | `facets` | Counts for every filter option (see [Q17](#q17-how-are-the-filter-counts-facets-calculated)) |
| `WarningQueryService` | `extent` | `ST_Extent` of the matching shapes |
| `WarningQueryService` | `detail(id)` | One warning with its shapes, sources and revisions |
| `WarningQueryService` | `at(lon, lat, tolerance)` | Warnings at a clicked point (see [Q15](#q15-how-does-clicking-the-map-find-warnings)) |
| `WarningQueryService` | `geoJson` | Map features, built as GeoJSON text by PostgreSQL |
| `WarningQueryService` | `export` | Rows streamed for CSV and GeoJSON downloads, at most 100,000 |
| `WarningQueryService` | `documents`, `documentText`, `originalFile`, `warningIdsIn` | Documents page and source viewer |
| `WarningWorkbook` | `write` | Streamed XLSX with a Warnings sheet and an Areas sheet |

**Parameters read by `WarningFilter.from`**: `type`, `country`, `severity`, `status`, `category`, `date`, `from`, `to`, `q`, `within` and `mapped`. Each value is checked against a closed list, an ISO-code pattern, a date parser or a finite numeric range. Search words are reduced to letters, digits and `/ . -`, with at most 12 words of 64 characters each.

**SQL conditions built by `toSql`**:

| Filter | SQL |
|---|---|
| Type, severity, category | `w.warning_type IN (:types)` and so on |
| Country | `w.countries && ARRAY[:countries]::text[]` |
| Status | `(STATUS_SQL) IN (:statuses)` |
| Dates | `w.validity && tstzrange(:from, :to, '[]')` |
| Search words | `w.search_text ILIKE :term0` and so on |
| Map view | `EXISTS (… wa.geom && ST_MakeEnvelope(:west, :south, :east, :north, 4326))` |
| With or without position | `w.area_count > 0` or `= 0` |

**Status** is computed, not stored, so it is always current. `STATUS_SQL` is a `CASE` that gives `CANCELLED`, then `UPCOMING`, `PERMANENT`, `EXPIRED`, `UNDATED`, and otherwise `ACTIVE`.

### 6.5 `tiles`: base maps from MBTiles

| Class | Function | What it does |
|---|---|---|
| `MbtilesService` | `refresh()` | Scans the default map and the maps folder; opens new files, closes removed ones, lists unusable files with a reason |
| `MbtilesService` | `store(name, stream, length)` | Streams an upload to a `.part` file, checks it, then renames it into place |
| `MbtilesService` | `tile(mapId, z, x, y)` | Finds the map and returns a tile |
| `MbtilesFile` | `inspect(path)` | Reads what the file really holds and refuses broken files |
| `MbtilesFile` | `tile(z, x, y)` | Reads one tile, flipping the row number for TMS files |
| `MbtilesFile` | `tileOrCoarser(z, x, y)` | Fills a missing raster tile from a coarser one, up to 6 levels up |
| `MbtilesFile` | `idFor(path)` | Map id from the file name plus a hash of its size and modification time |
| `TileImages` | `format`, `width`, `mediaType` | Detects PNG, JPEG, WebP, GIF or gzipped PBF from the bytes |

Because the id changes whenever the file changes, browsers never reuse tiles from an older copy. Upload names are cleaned, so an upload cannot write outside the maps folder.

### 6.6 `geoserver`

`GeoServerService.refresh()` runs every 60 seconds. Its `provision(connecting)` creates the workspace, data store, SLD style and feature type through the GeoServer REST API if they are missing. When (re)connecting, it also rewrites the data store's credentials and recalculates the layer's columns. `getMap` sends a `GetMap` POST with the server-built parameters and the CQL filter. `countFeatures` runs a WFS hit count. Browsers never talk to GeoServer, which listens on localhost only.

### 6.7 `api` and `admin`: controllers

Every endpoint, by controller. **Access**: *Anyone* needs no account, *Signed in* needs any account, *Admin* needs an administrator.

**`WarningController`**

| Method | Path | Access | Purpose |
|---|---|---|---|
| GET | `api/warnings` | Signed in | Filtered list, with paging |
| GET | `api/warnings/facets` | Signed in | Counts per filter option |
| GET | `api/warnings/extent` | Signed in | Bounding box of the matching shapes |
| GET | `api/warnings/{id}` | Signed in | One warning in full |
| GET | `api/warnings/at` | Signed in | Warnings at a clicked point |
| GET | `api/warnings/geojson` | Signed in | Map features |
| GET | `api/warnings/export.xlsx`, `.csv`, `.geojson` | Signed in | Downloads |

**`DocumentController`**

| Method | Path | Access | Purpose |
|---|---|---|---|
| POST | `api/documents/preview` | Signed in | Read files, store nothing |
| POST | `api/documents` | Admin | Store files |
| GET | `api/documents` | Signed in | Stored documents |
| GET | `api/documents/{id}` | Signed in | A document's text |
| GET | `api/documents/{id}/original` | Signed in | The original file, as a download |
| GET | `api/documents/warning-ids` | Signed in | Warnings in given documents |
| POST | `api/preview` | Signed in | Plot pasted coordinates |

**`MapController`**

| Method | Path | Access | Purpose |
|---|---|---|---|
| GET | `maps/{mapId}/{z}/{x}/{y}` | Signed in | Base map tiles |
| GET | `api/maps` | Signed in | Available maps |
| POST | `api/maps/refresh` | Admin | Re-scan the maps folder |
| POST | `api/maps` | Admin | Add a map |
| GET | `gis/wms` | Signed in | Warning layer image from GeoServer |
| GET | `gis/count` | Signed in | GeoServer feature count |
| GET | `api/config` | Signed in | Settings, maps and countries |
| GET | `api/health` | Anyone | Whether the application, its database and the map layer are up; 503 without the database |

**`AdminController`**

| Method | Path | Access | Purpose |
|---|---|---|---|
| GET | `api/admin/database` | Admin | Tables and views, with sizes |
| GET | `api/admin/database/tables/{table}` | Admin | Columns, indexes and constraints |
| GET | `api/admin/database/tables/{table}/rows` | Admin | Rows, with sorting, search and paging |

**`AuthController` and the security filters**

| Method | Path | Access | Purpose |
|---|---|---|---|
| POST | `api/auth/login` | Anyone | Sign in (form fields `username`, `password`) |
| POST | `api/auth/logout` | Signed in | Sign out |
| GET | `api/auth/me` | Anyone | Who is signed in, if anyone |
| POST | `api/auth/password` | Signed in | Change your own password |

**`UserAdminController`**

| Method | Path | Access | Purpose |
|---|---|---|---|
| GET | `api/admin/users` | Admin | List accounts |
| POST | `api/admin/users` | Admin | Create an account |
| POST | `api/admin/users/{id}/password` | Admin | Set a new password |
| POST | `api/admin/users/{id}/enabled` | Admin | Enable or disable |
| POST | `api/admin/users/{id}/role` | Admin | Make administrator or user |
| POST | `api/admin/users/{id}/unlock` | Admin | Lift a lockout |
| DELETE | `api/admin/users/{id}` | Admin | Delete an account |
| GET | `api/admin/audit` | Admin | Security log |

Limits in `DocumentController`:
- at most 20 files per request;
- file reading limited to half the CPU cores at once (minimum 2);
- source addresses must be http or https.

`AdminController` is served by `DatabaseViewService`. Every query runs in a read-only transaction, and table and column names are checked against `information_schema` and quoted.

`ApiExceptionHandler` turns exceptions into `{"error": "…"}` with the right status code, never with internal detail.

### 6.8 `security`

| Class | Role |
|---|---|
| `SecurityConfig` | The filter chain: rules, CSRF, sign-in, sign-out, sessions, error answers and headers |
| `SecurityBeans` | Password encoder, session registry, session-cookie rules, and the HTTPS start-up guard |
| `DatabaseAuthenticationProvider` | Checks a sign-in with constant work and one generic failure message |
| `UserService` | Account operations, lockout counting, ending sessions, last-administrator rules |
| `PasswordPolicy` | Password rules |
| `AuthController` | Who is signed in; changing your own password |
| `UserAdminController` | Account management and the security log, for administrators |
| `AdminBootstrap` | Creates the first administrator; handles `RESET_ADMIN` |
| `InitialAdminPassword` | Writes the one-time password file, readable only by the server's account |
| `RateLimits` | In-memory sliding-window counters |
| `LoginThrottleFilter` | Refuses sign-ins from an address with too many recent failures |
| `AccountStateFilter` | Forced password change, and per-user limits on costly requests |
| `RequestSizeFilter` | Caps JSON and form bodies at 1 MB |
| `AuditLog` | Writes `auth.audit_event` and a log line |
| `SecurityResponses` | Small JSON answers written by the filters |

Details of the main pieces:
- **`SecurityConfig`**: CSRF in `spa()` mode with an `XSRF-TOKEN` cookie (`SameSite=Strict`). Sign-in at `api/auth/login` answers in JSON. Sessions are tracked in a registry. Signed-out API requests get 401 JSON and pages are redirected. Headers: CSP, frame options, referrer, COOP, CORP, HSTS and Permissions-Policy.
- **`SecurityBeans`**: bcrypt with cost 12. The session-cookie rules also apply in an external Tomcat. The guard refuses to start on a network address without HTTPS.
- **`PasswordPolicy`**: 12 to 64 characters, at most 72 UTF-8 bytes, no control characters, at least one capital letter, one small letter, one number and one special character, at least 5 different characters, no user name, not a common password (also with digits or symbols added, or letters swapped for look-alikes). `meets()` is used at sign-in: a correct password that fails the current rules marks the account to choose a new one (`PASSWORD_BELOW_POLICY`).

---

## 7. Frontend implementation

### 7.1 Pages and files

| File | Lines | Purpose |
|---|---|---|
| `login.html` | 55 | Sign-in page |
| `js/login.js` | 123 | Sign-in and the forced password change |
| `css/login.css` | 84 | Sign-in page styles |
| `index.html` | 406 | Main page |
| `js/app.js` | 2,725 | The main application |
| `css/app.css` | 808 | Main page styles, dark and light themes |
| `admin.html` | 139 | Admin page |
| `js/admin.js` | 409 | Database view, users, security log |
| `css/admin.css` | 128 | Admin page styles, dark and light themes |
| `js/vector-basemap.js` | 298 | Styles for vector base maps (OpenMapTiles schema) |
| `js/theme.js` | 9 | Applies the saved theme before the page is drawn |
| `vendor/ol/` | Library | OpenLayers 10.6.1, bundled |

Every script is an immediately invoked function, so nothing leaks into the global scope. There are no inline scripts, no inline styles and no `eval`, as the Content Security Policy requires.

### 7.2 `app.js`, section by section

| Section | Main functions | What they do |
|---|---|---|
| Helpers | `el`, `icon`, `toast`, `copyText` | Build page elements with `textContent` only; messages; clipboard |
| Requests | `csrfToken`, `apiFetch`, `readJson`, `getJson`, `postJson`, `safeWebUrl` | Send the CSRF header on changes; go to sign-in on 401 |
| State and address | `readHash`, `writeHash`, `filterParams`, `addExclusions` | Filters in the address bar; hidden items in `localStorage` |
| Filters and list | `loadFacets`, `loadList`, `warningCard`, `applyFilters` | Filter counts, the result list with infinite scroll, quick views |
| Map set-up | `initMap`, `gpuContext`, `prepareGpuContexts`, `gpuName` | Choose WebGL or Canvas; ask for the stronger graphics chip |
| Base map | `loadMap`, `mapCenter`, `showMapStart`, `showWholeMap`, `updateCoverageNotice` | One map at a time, clipped to its area, opened at zoom 2 |
| Warning layer | `refreshWarningLayer`, `drawOnServer`, `showWarningsFrom`, `largestFirst` | Shapes on the GPU, or the GeoServer image above 20,000 |
| Fallbacks | `dropGpu`, `dropGeoServer`, `renderLayerMode` | Switch drawing method while running if the GPU or GeoServer fails |
| Styles | `gpuWarningStyle`, `severityStyle`, `uploadStyle`, `selectedStyle`, `measureStyle` | Dark edge under each outline, light fills, dashed outlines for unsaved files |
| Selection | `selectWarning`, `renderDetail`, `drawSelection`, `areaBlock` | Details panel, vertices, edge lengths, area |
| Map click | `onMapClick`, `showUploadHits` | Open files' shapes first, then stored warnings |
| Files | `uploadFiles`, `showUpload`, `drawUpload`, `storeUpload`, `clearUpload` | Preview for everyone; Save to database for administrators |
| Account | `applyUser`, `signOut`, `changePassword`, `wireAccount` | Account menu, admin-only controls, password dialog |
| Tools | `parsePositions`, measuring, go to, layers panel | Plot pasted coordinates, measure, go to a position, display options |
| Start-up | `start` | Signed-in check, settings, map, first map, filters |

### 7.3 Map layer stack, bottom to top

1. Base map: `WebGLTile` (raster) or `VectorTile` (vector), with a Canvas fallback.
2. GeoServer WMS image (`ImageWMS`), only when used.
3. Stored warnings: `WebGLVector`, or Canvas `Vector` with `renderOrder` largest first.
4. Hand-plotted shapes, shapes from open files (dashed), list-hover preview.
5. Selected warning shapes (GPU) and its labels, vertices and edge lengths (Canvas, since WebGL cannot draw text).
6. Go-to marker and the measuring tool.

### 7.4 Admin page and sign-in page

- `admin.js`: the database section (table list, rows with sort, search and paging, columns, keys), the users section (create with a generated password, reset, enable or disable, role, unlock, delete) and the security log (paged with `before`). A **Light / dark** switch shares the map page's saved theme.
- `login.js`: asks `api/auth/me`. If already signed in it goes straight to the map, or to the password change if that is required. Otherwise it shows the form. It signs in with a form-encoded POST and the CSRF header.

---

## 8. Security implementation

The full list of threats and protections is in README, *Accounts and security*. In brief:

- **Authentication**: server-side sessions; bcrypt(12); lockout after 5 failures; a block after 20 failures per address; identical timing and message for every failure; session id changed at sign-in; forced password change for passwords set by someone else.
- **Authorisation**: URL rules (`anyRequest().denyAll()` for anything not listed) plus `@PreAuthorize("hasRole('ADMIN')")` on administrator methods; server folders shown only to administrators.
- **Sessions**: stored in PostgreSQL by Spring Session JDBC (`auth.spring_session`, outside the database view); `HttpOnly`, `SameSite=Strict`, cookie-only tracking, 30-minute idle timeout, 12-hour maximum lifetime (`AccountStateFilter`), ended at once on every instance by account changes (`SpringSessionBackedSessionRegistry.expireNow`).
- **Passwords**: composition rules (capital, small letter, number, special character) on top of length; passwords set before the rules must be replaced at the next sign-in.
- **Requests**: CSRF tokens, size limits, per-user rate limits, a concurrency cap on file reading, strict input validation, bind parameters.
- **Responses**: CSP without inline code, frame denial, `nosniff`, referrer and permissions policies, no stack traces, originals always downloaded as attachments.
- **Infrastructure**: PostgreSQL and GeoServer on localhost with generated passwords; no default credentials; the application refuses to listen on a network address without HTTPS.
- **Accountability**: every security event and every database update goes to `auth.audit_event`.

---

## 9. Implementation steps, in order

### 9.1 Database

1. Install PostgreSQL 17 with PostGIS 3.6. Create the `navnotam` role and database. As a superuser, run `CREATE EXTENSION postgis; CREATE EXTENSION pg_trgm;` (`scripts/enable-postgis.ps1`).
2. Design the model around three facts: a file holds many warnings, a warning appears in many files, and a warning has many shapes. That gives `source_document`, `warning`, `warning_source` and `warning_area`, plus `warning_revision` for history.
3. Choose identity: `natural_key UNIQUE` for warnings, `file_sha256 UNIQUE` and `text_sha256 UNIQUE` for files.
4. Store time as `timestamptz` in UTC. Add generated columns `validity` (range) and `sort_time`, so filters and sorting become index lookups.
5. Store geometry in SRID 4326 and repair it with `ST_MakeValid`. Keep the published vertex order separately in `vertices` (JSONB), because repair may reorder points.
6. Add indexes for each access path (section 5.5): B-tree for sorting, GiST for ranges and geometry, GIN for arrays and trigram search.
7. Create `v_warning_area` for GeoServer, flattening arrays it cannot filter.
8. Put the DDL in Flyway migrations (`V1`), and add later changes as new versions (`V2` original files, `V3` accounts and draw order).
9. Put accounts in a separate `auth` schema, so the data view and GeoServer cannot reach them.
10. Harden the server: listen on `localhost`, SCRAM passwords in `pg_hba.conf`, generated passwords (`scripts/dev-start.ps1`).

### 9.2 Backend

1. Create the Spring Boot project: WAR packaging so it runs both with `java -jar` and in Tomcat, with dependencies for web, JDBC, Flyway, security, PostgreSQL, SQLite, PDFBox and POI.
2. Write typed settings (`AppProperties` records) bound from `application.yml`, with environment-variable overrides.
3. **Extraction**: `TextExtractor` with format detection from content and safety limits.
4. **Parsing**, built test-first with real bulletins as fixtures:
   1. `DateTimeParser`, `CoordinateParser` and `MilitaryGrid` as small pure functions with many unit tests.
   2. `GeometryBuilder` and `ParsedArea` for shapes, circles, arcs and antimeridian crossings.
   3. `WarningParser` with its four strategies, natural keys and content hashes.
   4. `Classifier`, `CountryResolver` and `AerodromeDirectory` for derived fields.
5. **Ingest**: `IngestService` with hashing, the advisory lock, the classify-then-batch write, revisions and cancellations; then `OriginalFileStore`.
6. **Query**: `WarningFilter` (SQL and CQL), `MapExclusions`, `WarningQueryService` (keyset paging, facets, at-point search, GeoJSON built in SQL), `WarningWorkbook`.
7. **Controllers** and `ApiExceptionHandler`, returning JSON with clear messages.
8. **Base maps**: `MbtilesService`, `MbtilesFile` and `TileImages`, with validation of what the files really hold.
9. **GeoServer**: `GeoServerService` that provisions itself through REST, the SLD style, and the WMS proxy in `MapController`.
10. **Preview**: `IngestService.preview` in a read-only transaction, and `POST api/documents/preview`.
11. **Security**: V3 migration, `UserService`, `PasswordPolicy`, `DatabaseAuthenticationProvider`, `SecurityConfig`, the filters, `AuthController`, `UserAdminController`, `AuditLog` and `AdminBootstrap`; then `@PreAuthorize` on administrator methods.
12. Scripts: `build.ps1`, `start.ps1`, `scripts/dev-*.ps1`, and Python importers that sign in through `scripts/navnotam_client.py`.

### 9.3 Frontend

1. Lay out `index.html`: top bar, side panel (Warnings, Documents, Plot), map area, details panel, dialogs. Make it responsive, with a bottom tab bar on phones.
2. Write `app.css` with colour variables for the dark and light themes, and no inline styles.
3. In `app.js`, build the request helpers and the state model; keep filters in the URL hash.
4. Build the filters and the result list with facet counts and infinite scroll.
5. Set up OpenLayers: base map loading for raster and vector MBTiles, clipping to the map's area, and the zoom-2 start view.
6. Add the warning layer: GeoJSON on WebGL, WMS from GeoServer, Canvas as a fallback, and the live switch when the GPU or GeoServer fails.
7. Add selection and details: shapes, vertex markers, edge lengths, area labels, source view.
8. Add the tools: plotting pasted coordinates, go to position, measuring, layer and display options, exports.
9. Add file handling: preview, dashed overlay, list, details, and Save to database for administrators.
10. Add accounts: the sign-in page, the account menu, the password dialog, and hiding admin-only controls for users.
11. Build the admin page: database view, users and security log, sharing the theme.
12. Check under the Content Security Policy that nothing inline or eval-based remains, then test in Chrome with Playwright.

---

## 10. Testing

| Kind | Count | Tool | What it covers |
|---|---|---|---|
| Unit tests | 195 | JUnit 5 | Coordinates, grids, dates, geometry, parsing of real bulletins, filters, map files, password rules, rate limits, URL checks |
| API security checks | 106 | Python, test copy on its own database | Access without an account, roles, CSRF, limits, preview, duplicates, lockout, sessions, headers, errors |
| Browser checks | 42 | Python with Playwright, Chrome | Sign-in, account menu, preview and saving, overlaps, admin page, theme, no policy violations |
| Shapes | 10 texts | `scripts/CheckShapes.java` | Compiled classes only |
| Load | 200 clients | `scripts/LoadTest.java` | A running application with real data |

---

## 11. Questions and answers: database and backend

### Q1. Why PostgreSQL with PostGIS rather than another database?

The data is both relational and spatial. PostGIS stores the warning shapes as real geometry with spatial indexes, and provides `ST_DWithin` for clicks, `ST_Extent` for zooming, `ST_Area(geography)` for km², `ST_MakeValid` for repair and `ST_AsGeoJSON` for output. GeoServer reads PostGIS directly. PostgreSQL also offers array columns (countries, cancellations), range types (validity), generated columns, trigram search and advisory locks, all of which the design relies on.

### Q2. What are the tables and how are they related?

`source_document` (files) and `warning` (distinct warnings) are linked many-to-many through `warning_source`, which also holds where in the file the warning was found. `warning` has many `warning_area` rows (shapes) and many `warning_revision` rows (earlier versions). Both child tables cascade on delete. Accounts and the security log are in `auth.app_user` and `auth.audit_event`. See the diagram in [5.2](#52-entity-relationship-diagram).

### Q3. Why is `warning_source` a separate table and not a column in `warning`?

The same warning is repeated in many bulletins; a monthly NOTAM summary repeats all NOTAMs still in force. Keeping one row per warning and linking each bulletin to it removes duplication, and keeps the provenance (offsets) for each copy.

### Q4. What is `natural_key` and how is it formed?

It is the identity of a warning independent of the document it came from:

- NAVAREA: `NAVAREA|<series or area>|<number>/<year>`, for example `NAVAREA|VIII|1020/2026`.
- ICAO NOTAM: `NOTAM|<first three letters of the FIR or location>|<identifier>`, for example `NOTAM|VOM|A2087/26`. The first three letters are used because an FIR (`VOMF`) and its office (`VOMM`) share one NOTAM series.

It has a `UNIQUE` constraint, so the database itself refuses a second row for the same warning.

### Q5. Why are `validity`, `sort_time` and `search_text` generated columns?

They are derived from other columns, and making PostgreSQL compute them (`GENERATED ALWAYS … STORED`) means they can never be out of date. It also lets them be indexed:

- `validity` is a `tstzrange` with a GiST index. A date-range filter becomes `validity && tstzrange(:from, :to, '[]')`, a range-overlap test the index answers directly.
- `sort_time` combines start, issue and end into one column that the list's order and its paging index use.
- `search_text` gathers every searchable field so one trigram index serves free-text search.

### Q6. How is free-text search fast with `ILIKE '%…%'`?

A normal B-tree index cannot help a pattern with a leading `%`. The `pg_trgm` extension indexes every three-character piece of `search_text` in a GIN index, and PostgreSQL uses that index for `ILIKE` patterns. Search words are first reduced to letters, digits and `/ . -`, so they cannot act as wildcards.

### Q7. How does the country filter work on an array column?

`countries` is `TEXT[]` with a GIN index. The filter is `w.countries && ARRAY[:countries]::text[]`, which means "shares at least one element", answered by the index. For GeoServer, whose CQL has no array type, the view adds `countries_text = '|IN|BD|'` and the filter becomes `countries_text LIKE '%|IN|%'`. The delimiters make sure `IN` cannot match inside another code.

### Q8. How does the system avoid duplicates?

There are four levels:

| Level | Mechanism | Effect |
|---|---|---|
| Same file | `file_sha256 UNIQUE`, checked before parsing | Refused at once |
| Same text in another file | `text_sha256 UNIQUE` on the normalised text | Refused |
| Same warning in another file | Same `natural_key`, same `content_hash` | No new row; only a `warning_source` link is added |
| Changed warning | Same `natural_key`, different `content_hash` | Row updated if the document is not older, the old version kept in `warning_revision`; left alone if the document is older |

Messages without any number are keyed by their content, so retyped copies still collapse into one row.

### Q9. What exactly is the content hash, and why normalise it?

`content_hash = SHA-256(natural_key | body | valid_from | valid_to | permanent)`, where the body is first upper-cased and stripped of everything but letters and digits. Two copies of a warning that differ only in spacing, line breaks or punctuation therefore count as the same content, and do not create a false revision.

### Q10. What stops two uploads of the same new file from both storing it?

`store()` first takes `pg_advisory_xact_lock(0x4E41564E4F54)`, a transaction-level lock that serialises the write phase, even across several application instances on one database. Under the lock, the file and text hashes are checked again before anything is written. The `UNIQUE` constraints remain as a last line of defence. The slow work, extraction and parsing, happens before the lock, so it is held only briefly.

### Q11. How are cancellations handled?

The parser puts the natural keys of warnings that a message cancels into `cancel_keys` (`CANCEL NAVAREA VIII 1001/26`, `CNL`, `SUPERSEDES`, `REPLACES`, and the NOTAM a `NOTAMR` replaces). After every ingest, one statement links them in both directions:

```sql
UPDATE warning target SET cancelled_by = canceller.identifier, cancelled_at = …
FROM warning canceller
WHERE target.natural_key = ANY(canceller.cancel_keys) AND target.id <> canceller.id
  AND target.cancelled_by IS NULL AND (canceller.id = ANY(:changed) OR target.id = ANY(:changed))
```

So it works whether the cancelling message arrives before or after the one it cancels. The GIN index on `cancel_keys` keeps this fast. A message that says "cancel this message at …" sets its own end time.

### Q12. How is a warning's status worked out?

Status is computed at query time, not stored, so it changes with the clock without any background job. `STATUS_SQL` is a `CASE` expression: cancelled, otherwise upcoming (starts later), otherwise permanent, otherwise expired (end passed), otherwise undated (no dates), otherwise active. The same rules exist in CQL for GeoServer (`statusCql`) and in Java for previews (`IngestService.status`).

### Q13. What happens when a warning gives no end date?

`WarningParser.assumeEndWhenNoneStated` sets the end to one calendar month after the start and marks `valid_to_estimated = true`; the page then shows "(estimated)". Permanent NOTAMs and warnings with no start are left open. A later file that states the real end replaces the estimate as a normal update.

### Q14. How are shapes stored, and why both `geom` and `vertices`?

`geom` is a PostGIS geometry in WGS 84 (SRID 4326), built as `ST_MakeValid(ST_GeomFromText(wkt, 4326))`, so a self-crossing or badly ordered polygon still works in spatial queries. Repair can reorder or split points, so the positions exactly as published are kept in `vertices` (JSONB `[[lat, lon], …]`). That is what the details panel lists, what edge lengths are measured on, and what "copy positions" copies. In `geom`, every edge between two published positions follows its great circle, with a point at least every 10 NM, so the stored shape, GeoServer's drawing, the browser's drawing and the spatial queries all use the shortest path over the Earth; a band of latitudes keeps its edges along the parallels. Circles are stored as 64-point polygons on the sphere, with `radius_nm` kept. After an upload, `MapLayerSync` refreshes the GeoServer layer and checks it serves as many shapes as the database holds.

### Q15. How does clicking the map find warnings?

`api/warnings/at` sends the clicked position and a tolerance of 8 pixels converted to degrees at the current zoom. The query is:

```sql
EXISTS (SELECT 1 FROM warning_area a WHERE a.warning_id = w.id
        AND a.geom && ST_Expand(point, :tol)          -- index pre-filter
        AND ST_DWithin(a.geom, point, :tol))          -- exact test
```

The current filters and map exclusions are applied too, most severe first, at most 25. Several results are offered as a list, which is how overlapping areas are reached.

### Q16. Why keyset (cursor) pagination instead of `OFFSET`?

`OFFSET 10000` makes PostgreSQL read and discard 10,000 rows, and rows inserted meanwhile shift pages. The list instead orders by `(sort_time DESC, id DESC)` (or severity first), fetches `limit + 1` rows to know whether more exist, and returns a cursor encoding the last row's `rank|time|id`. The next page asks for rows strictly after that point, which the matching index answers directly, at the same speed on page 1 and page 1,000.

### Q17. How are the filter counts (facets) calculated?

One query builds a materialised CTE of every warning matching the filter, then counts it by type, severity, category, status and country (`unnest(countries)`) with `UNION ALL`. For a dimension where the user has made a selection, that dimension is counted again with its own selection removed (`WarningFilter.without`). The numbers then show what each other option would give, and ticking a second option is not shown as zero.

### Q18. How are the map GeoJSON and exports produced efficiently?

PostgreSQL builds the whole `FeatureCollection` text itself (`json_build_object`, `json_agg`, `ST_AsGeoJSON(geom, 5)`), so Java never holds thousands of objects; it passes the text to the browser. The feed is limited to `MAX_MAP_FEATURES` (20,000), most severe first. Exports stream rows from the database to the response (`RowCallbackHandler`), and the Excel file is written with POI's streaming `SXSSFWorkbook`, keeping memory flat for 100,000 rows.

### Q19. How do the SQL and the GeoServer filters stay consistent?

Both come from one `WarningFilter` object: `toSql` for the list, counts, exports and GeoJSON, and `toCql` for the WMS layer. Every value is validated when the filter is built (closed lists, ISO codes, dates, finite numbers, cleaned words), which is also what makes building CQL text safe.

### Q20. How does the preview avoid writing to the database?

`IngestService.preview` never calls a write method. It also runs its database reads in a `TransactionTemplate` with `setReadOnly(true)`, so PostgreSQL rejects any `INSERT`, `UPDATE` or `DELETE` inside it. The shapes are converted by a `SELECT` over `unnest(?::text[])`. No file is saved; the original is only kept when an administrator stores the file. The security tests confirm that row counts and the originals folder are unchanged after a preview.

### Q21. Why does Save to database send the files again instead of storing the preview?

The preview lives in the browser, and anything from the browser could be altered. Sending the original files makes the server read and check everything afresh, with the lock and all duplicate rules, so stored data never depends on what the browser kept. The files are normally small, and the user is not asked to choose them again: the page keeps the `File` objects.

### Q22. How does `WarningParser` choose how to read a document?

It tries four strategies in order and keeps the first that finds warnings. NOTAM summaries come first, because their aerodrome headings would otherwise confuse header matching. Header-based parsing comes next; it covers ICAO NOTAMs, NAVAREA, HYDRO and coastal messages, ignoring references such as "REF NAVAREA VIII 1001/26". Then FAA domestic NOTAMs, and last, text that only contains positions. Each strategy fills the same `ParsedWarning` fields, so everything after parsing is shared.

### Q23. How are coordinates in so many formats recognised without reading the same number twice?

`CoordinateParser.extract` runs specialised scanners from most to least specific: prefixed pairs (`LAT … LON …`), MGRS/UPS, UTM, GEOREF, GARS, decimal pairs, then separate latitude and longitude parts (dashed, compact, decimal, symbols). Each claimed span of text is recorded, and later scanners skip claimed spans (`overlaps`). Separate parts are paired in order (`pair`), and two latitudes followed by two longitudes become a box (`isBox`). Every result is range-checked.

### Q24. How are military grid references converted?

`MilitaryGrid.mgrsToLatLon` splits the zone, latitude band, 100 km square letters and digits; rebuilds the UTM easting and northing, choosing the northing cycle from the band (`approximateNorthing`); and converts with the inverse transverse Mercator series (`inverseUtm`). Polar zones use UPS (`inverseUps`). GEOREF uses 15° tiles, 1° squares and minutes, and GARS uses 30-minute cells with 15- and 5-minute quadrants. Each returns the centre of the stated precision.

### Q25. How are severity and category decided?

`Classifier.classify` first uses the NOTAM Q-code when present, since its second and third letters name the subject, for example `QRDCA` for a danger area. Otherwise it matches word lists against the subject and body: critical for missiles, launches, mines and live firing; high for firing, exercises and closed runways; medium for surveys, cables, buoys and obstacles; low for works, lights and frequencies; info for anything else. These are derived values, and the page labels them "(derived)".

### Q26. How does the backend serve map tiles from MBTiles files?

Each `.mbtiles` file is an SQLite database. `MbtilesFile` opens it read-only (`mode=ro&immutable=1`) through a small Hikari pool, so tile reads run in parallel without locking. A request `maps/{id}/{z}/{x}/{y}` flips the row number for TMS files (`row = 2^z − 1 − y`) and reads `tile_data`. A missing raster tile is filled from the nearest coarser tile, cropped and enlarged. Responses carry the detected content type and `Cache-Control: private, max-age=30 days`; the map id changes whenever the file changes.

### Q27. What does the application check before accepting a map file?

`MbtilesFile.inspect`:
- requires a `tiles` table;
- reads the real zoom range;
- detects the tile format from bytes, so raster and vector maps are both accepted;
- measures the real coverage from tile numbers, because metadata bounds are often wrong;
- detects unlabelled XYZ row order;
- refuses files whose tile numbers fall outside the world grid;
- refuses files whose sampled tiles are all one plain colour, or one repeated image, as failed exports are.

Every pixel of the samples is checked, so a sea tile with one thin coastline still counts as imagery.

### Q28. How does GeoServer get its configuration?

There is no manual set-up. `GeoServerService` calls GeoServer's REST API every minute and creates whatever is missing: workspace, PostGIS data store, SLD style and feature type for `v_warning_area`. When it (re)connects, it rewrites the data store's credentials, so a changed database password reaches GeoServer, and recalculates the layer's columns. If GeoServer is down, `api/health` reports it and the page draws in the browser instead.

### Q29. How are passwords stored and checked?

They are stored as bcrypt hashes with cost 12, through Spring's `DelegatingPasswordEncoder` (`{bcrypt}` prefix), so the algorithm can be strengthened later without locking anyone out; `upgradeEncoding` rehashes at the next sign-in. `DatabaseAuthenticationProvider` always performs one hash comparison, using a dummy hash for unknown names, and gives the same message for every failure, so names cannot be discovered by timing or wording. Five consecutive failures set `locked_until` 15 minutes ahead.

### Q30. How does disabling an account or changing its role take effect immediately?

Sessions are stored in PostgreSQL by Spring Session JDBC and indexed by user name, and Spring Security's `SessionRegistry` is a `SpringSessionBackedSessionRegistry` over them, so it sees every session of an account on every instance. `UserService` calls `expireNow()` on all of that user's sessions after a disable, delete, role change or password reset. The `ConcurrentSessionFilter` then rejects the next request from those sessions with 401, and the page returns to sign-in. A person's own password change keeps the current session, with a new id, and ends the others.

### Q31. How is it guaranteed that an administrator always exists?

`UserService.setEnabled`, `setRole` and `delete` run under `LOCK TABLE auth.app_user IN SHARE ROW EXCLUSIVE MODE` and refuse to disable, demote or delete the last enabled administrator, or the acting administrator's own account. The lock stops two administrators from removing each other's rights at the same moment. If every administrator is still lost, `AdminBootstrap` creates or restores one at start-up, and `RESET_ADMIN` resets one from the server.

### Q32. How is CSRF handled with a JavaScript frontend?

Spring Security's SPA mode stores a random token in the `XSRF-TOKEN` cookie (readable by the page, `SameSite=Strict`) and requires it back in the `X-XSRF-TOKEN` header on every `POST` and `DELETE`. A page on another site can make the browser send cookies, but cannot read this one, so it cannot supply the header. The token is replaced at sign-in, and the pages read it fresh before each change.

### Q33. Why is the database view safe even though administrators can choose any table and column?

`DatabaseViewService` accepts only names that exist in `information_schema` for the application schema, and quotes them as identifiers. Search values are bound parameters, and every query runs in a read-only transaction. Account tables live in the `auth` schema, which the view never lists.

### Q34. How does the backend protect itself from very large or malicious files?

- 50 MB per file and 100 MB per request.
- 1 MB for JSON bodies, and requests of unknown length are refused.
- At most 20 files per request.
- PDFs over 1,000 pages and text over 5 million characters are refused.
- POI's zip-bomb checks are on.
- Only half the CPU cores (minimum 2) read files at once; others wait up to 30 seconds, then get 503.
- Each user may make 30 file requests and 20 exports a minute.
- Formats are detected from content, and originals are always downloaded as attachments with a safe content type.

### Q35. How would the system scale to many more warnings?

All list, count, map and click queries are served by indexes, and paging is keyset based, so response times stay roughly constant as the table grows. Earlier measurements with 300,000 synthetic warnings gave list pages in 3 to 154 ms, WMS images in 120 to 700 ms and tiles in about 2 ms. The ingest lock is an advisory lock in the database, and sessions are stored in PostgreSQL, so several identical application instances can share one PostgreSQL behind a load balancer: any instance can serve any request, and `api/health` answers 503 when an instance loses its database so the balancer skips it. The per-address and per-user rate limits are kept in memory per instance, so with several instances they apply to each one separately; account lockout is in the database and applies across instances.

Answers many people ask for (warning lists, 3D scenes, map pictures, planned movements) are made once and kept compressed in memory (`serve/ResponseCache`), keyed by the filters and the version of the stored warnings (`serve/WarningVersion`), so a change is seen by everybody within a second. `DEPLOY.md` describes the further steps: separate database, several instances, PgBouncer, replication, Redis and RabbitMQ.
