# Running the NAVAREA / NOTAM Visualizer on your own server

This guide is for whoever sets up the server. It covers Windows and Ubuntu, for 400 accounts with 200 people working at
the same time, and what to add when that is no longer enough.

## The parts

| Part | What it does | Needed |
|---|---|---|
| Application (`navnotam.war`, Java 17 or newer) | Web pages, accounts, reading warnings, route and flight planning, preparing the 3D scenes | yes |
| PostgreSQL with PostGIS | All data, and the sign-in sessions | yes |
| GeoServer | Draws warnings and routes as pictures, for computers without a usable graphics card | no |
| nginx (Ubuntu) | HTTPS in front of the application | recommended |

### Who draws the 3D view

The server does the heavy preparation once and everybody shares the result: warning areas cut into triangles that lie on
the terrain, the movement of each voyage and flight moment by moment, terrain tiles, and the ship, aircraft, port and
airport models. The browser receives these small files and its graphics chip turns them into the picture.

The pictures themselves are not made on the server. 200 people each watching their own moving view would need the server
to make about 200 x 30 pictures a second, which takes a room of graphics cards (roughly one for every 5 to 10 people) and
a video connection of 5 to 10 Mbit/s for each of them. If some computers really cannot draw 3D at all, the practical
answer is a remote desktop server with a graphics card for those few people.

## Server size

| People at the same time | Processor cores | Memory | `SIZE` |
|---|---|---|---|
| up to 50 | 2 to 4 | 4 GB | `SMALL` |
| 200 | 4 to 8 | 8 to 16 GB | `NORMAL` |
| 400 and more | 8 to 16 | 24 to 32 GB | `LARGE` |

Put the database and the maps on an SSD. With `SIZE=AUTO` the size is chosen from the computer's memory. Without GeoServer
(`GEOSERVER_ENABLED=no`) about 1 GB less memory is needed.

For slow user computers there is the detail setting "Low" on the globe (Layers, 3D globe). It is chosen by itself on
computers with 4 GB of memory or 4 processor threads or fewer.

## One file for all addresses and ports

`services.ini` in the application's folder holds the address and port of every service. Each line is explained there.
Passwords are never in that file: they are in `secrets\passwords.json` (Windows) or `/etc/navnotam/navnotam.env` (Ubuntu).

## Windows

1. Build it once: `build.bat`. Start it once: `start.bat`. This makes the database and its passwords.
2. To let the network use it, make a certificate and edit `services.ini`:

   ```
   java scripts/MakeCertificate.java
   ```
   ```
   APP_HOST=0.0.0.0
   APP_HTTPS_CERT=secrets/https-cert.pem
   APP_HTTPS_KEY=secrets/https-key.pem
   ```
3. Close the `start.bat` window and run `stop.bat`. Then, in a PowerShell window opened with "Run as administrator":

   ```
   powershell -ExecutionPolicy Bypass -File deploy\install-windows-service.ps1
   ```
   It now starts with the computer, without anybody signed in, and the firewall lets the local network in.
   `-Remove` takes this away again.

People open `https://<server>:8095/navnotam/`. The browser warns about a certificate you made yourself until
`https-cert.pem` is installed on their computers as a trusted root certificate (by group policy, or by hand).

Daily backup: a scheduled task running `powershell -ExecutionPolicy Bypass -File scripts\backup.ps1 -Target D:\backups`.

## Ubuntu (22.04, 24.04 or newer)

Copy the project folder to the server (with `target/navnotam.war` from Windows, or run `sh build.sh` there), then:

```
sudo sh deploy/install-ubuntu.sh --name charts.example.org
sudo sh deploy/install-ubuntu.sh --name charts.example.org --geoserver geoserver-2.28.6-bin.zip    # with GeoServer
```

It installs Java, PostgreSQL with PostGIS, and nginx from Ubuntu's packages, makes the database and random passwords, and
starts everything as services. The first administrator's one-time password is shown at the end. Running it again after an
update replaces the application and keeps the settings, data and maps.

| Task | Command |
|---|---|
| Change an address or port | edit `/opt/navnotam/services.ini`, then `sudo sh /opt/navnotam/deploy/apply-services.sh` |
| State and messages | `systemctl status navnotam`, `journalctl -u navnotam -f` |
| Your own certificate | put it in `/etc/navnotam/tls/cert.pem` and `key.pem`, then `sudo systemctl reload nginx` |
| Firewall | `sudo ufw allow 80,443/tcp` (and nothing else) |
| Daily backup | root's cron: `15 2 * * *  sh /opt/navnotam/scripts/backup.sh /var/backups/navnotam` |
| Maps | `/opt/navnotam/maps`, elevation files in `/opt/navnotam/maps/terrain` (owner `navnotam`) |

An Ubuntu server without internet needs a local package mirror for the first step. When all packages are there already,
nothing is downloaded.

## Services on separate computers

The first step in growing, and only `services.ini` changes. Example: application on 192.168.1.10, database on 192.168.1.20.

- On the database computer: `POSTGRES_HOST=192.168.1.20`. It then also listens on the network, with a password, only for
  the application's database and only for its own network.
- On the application computer: the same line. The address is another computer's, so no database is started there.
- The passwords must be the same on both: copy `secrets\passwords.json` (Windows), or the `DB_PASSWORD` and
  `GEOSERVER_DB_PASSWORD` lines of `/etc/navnotam/navnotam.env` (Ubuntu).
- A Windows computer that only runs the database or GeoServer uses `scripts\dev-start.ps1` in place of `start.bat`.

Traffic between these computers is not encrypted, so keep them in a network of their own that users cannot reach.

## What keeps it fast

- Warning lists, 3D scenes, map pictures and planned movements are made once for each question and kept in memory,
  compressed. 200 people asking the same thing at the same moment cause one piece of work.
- Browsers keep what they have and only ask whether it changed. When nothing did, the answer is a few bytes.
- The number of requests worked on at once, database connections and GeoServer drawings is limited. A rush waits
  briefly in line and does not bring the server down.
- Planning and drawing requests are limited for each account, so one person cannot take all of the server.

To measure your own server, from another computer, with an account made for it:

```
NAVNOTAM_USER=... NAVNOTAM_PASSWORD=... java scripts/LoadTest.java http://server:8095/navnotam/ 200 30
```

## Growing further

In the order in which each step pays off. One server of the right size covers 200 people at once; none of this is needed
for that.

| Step | When | What it brings |
|---|---|---|
| **1. Database on its own computer** | processor or memory is full | Easiest step, see above |
| **2. Two or more application servers behind nginx** | 400 or more at the same time, or no interruption allowed | Works with this version: sessions are in the database, so any server can answer anybody. List the servers under `upstream` in the nginx site. One can be updated while the other works |
| **3. PgBouncer** | several application servers, more than about 150 database connections | Shares database connections. Use session mode |
| **4. PostgreSQL standby (streaming replication)** | the data must survive the loss of a server | A second copy, seconds behind, that can take over |
| **5. Redis** | three or more application servers | One shared cache and one shared count for request limits, and sessions without database traffic. Needs a change in the program: Spring Session and the response cache would be pointed at Redis |
| **6. RabbitMQ** | thousands of warning files a day, or many mails and alerts | A queue between receiving files and reading them, so a burst does not slow anybody down, and each file is read by exactly one server. Needs a change in the program: `ingest`, `inbox` and the alert mails would become queue workers |
| **7. Kubernetes or Docker Swarm** | five or more servers and people who know it | Automatic replacement and growth. More to look after than it saves below that |

With more than one application server, until steps 5 and 6:

- Set `AIS_UDP_PORT`, `AIS_TCP`, `NAVTEX_TCP` and the inbox folder on one server only, or everything arrives twice.
- `maps` and `warning-files` must be the same on all: a shared network folder (NFS or SMB), or copies.
- The limits on requests count for each server by itself.

Redis and RabbitMQ are not part of this version on purpose. On a single server, memory inside the application is faster
than Redis, and both would be two more programs to install, secure and update.

## Security checklist

- `APP_HOST` on the network only together with HTTPS. The application refuses to start otherwise.
- Only ports 443 and 80 (Ubuntu) or `APP_PORT` (Windows) reachable by users. Never PostgreSQL or GeoServer.
- The one-time administrator password replaced, and an account for each person.
- Backups kept where only administrators can read them: they hold password hashes.
- Java, PostgreSQL, GeoServer and the operating system kept up to date. `scripts\check-dependencies.ps1` lists outdated
  libraries of the application.
