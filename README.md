# CrowdWatch

[![Build and test](https://github.com/Firas221/crowdwatch/actions/workflows/ci.yml/badge.svg)](https://github.com/Firas221/crowdwatch/actions/workflows/ci.yml)

General crowd monitoring and response for any venue: an airport, a stadium, the Holy Mosques or a mall, described in a plain-text venue file. Java 21 or later.

CrowdWatch generalises the Umra Tech crowd-management project. It keeps live people counts per area, works out crowd levels, sends the nearest suitable unit to incidents, and supports the control room with automation, an SOS and evacuation plan, lost-person handling and a live venue map.

## Run it

| What | How |
|---|---|
| Desktop console (JavaFX) | `program/run.bat` or `program/run.sh`, then choose Airport, Stadium, Umrah or a `.venue` file |
| Users | `program/add-user.bat <name> <ROLE>` or `./add-user.sh` (roles OPERATOR, OFFICER, ADMIN; the first should be ADMIN; `<name> reset-two-step` clears a lost authenticator app) |
| Server and web console | `program/run-server.bat` or `program/run-server.sh`, then open `http://<this-pc>:8080/` and sign in |
| HTTPS | add `--https`, or set `CROWDWATCH_HTTPS=1` before `run-server` |
| Standby server | start the witness on a third computer (`program/run-witness.bat` or `./run-witness.sh`), set the same `CROWDWATCH_STANDBY_KEY` and `CROWDWATCH_WITNESS=http://<witness>:8090` on both servers, copy the main server's `crowdwatch-data/data.key` to the second one, then `program/run-standby.bat http://<main>:8080` or `./run-standby.sh http://<main>:8080` there, or install the service with `ROLE=standby` and `MAIN_URL` (and `ROLE=witness` on the witness); a standby refuses to start without a witness |
| Switching back | set `CROWDWATCH_PEER` on the main server to the standby's address; `program/handover.bat http://<server-in-charge>:8080` moves the venue back |
| Scout phones | `http://<server>:8080/scout` with the unit's device code |
| Drill (training) | `program/run-drill.bat` or `./run-drill.sh airport 8081 ../examples/airport-fire.drill` |
| Run as a service | fill in `program/service.conf` (`ROLE` is `server`, `standby` or `witness`), then `install-service-windows.bat` (as administrator) or `sudo ./install-service-linux.sh` / `install-service-mac.sh`; on Linux and macOS the service runs as the user who ran `sudo`, who must own the `program` folder |
| Deploying at a venue | follow the step-by-step checklist in section 16 of the guide (`docs/CrowdWatch_Design-and-Integration-Guide.pdf`) |
| Restore a backup | stop the server, then `program/restore.bat airport` or `./restore.sh airport` lists the backup days; add a day (`./restore.sh airport 2026-12-01`) to restore it with its users |
| Check the audit log | `java -jar CrowdWatch.jar --check-audit airport` in `program`, or Check audit log in the web console (officers) |
| Tests (189 cases) | `program/run-tests.bat` or `program/run-tests.sh` |
| Testing project | JUnit 5, Selenium, differential fuzzing, mutation testing (PIT), debugging, seeded faults and refactoring in `testing/` (see `testing/README.md`); results in `CrowdWatch-Testing-Report.html` |
| Code quality | Rating (9.5/10, was 6.5), test coverage (88.0% of lines, 75.1% of branches), what still keeps it from 10, how each refactor was checked against the old jar, and what to clean up next in `CODE-QUALITY.md` |
| Build from source | `build.bat` or `./build.sh` (JDK 21+): makes `program/CrowdWatch.jar` and runs the tests |
| VS Code | open the top `CrowdWatch` folder with the Extension Pack for Java; Run and Debug has the desktop console, the server and the tests (settings in `.vscode`, JavaFX for Windows) |

## What is in it

- Hand-written data structures: AVL trees, queues, linked lists, circular buffers, a min-heap, a graph with Dijkstra, merge sort.
- Two consoles (JavaFX desktop and web), a scout phone page and a JSON API.
- Security: personal logins with three roles in the web console, the plain dashboard and the desktop console; two-step sign-in with an authenticator app, required for officers and administrators; PBKDF2 password hashes, lock after wrong passwords, sign-ins kept over a restart; a device code per scout phone that works only for its unit; officer approval for restricted areas; an audit log of every change (database and daily file); built-in HTTPS; control and scout keys for other systems, sent in a header (never in the address) and compared in constant time; pages that other sites cannot frame, with a strict content security policy (scripts only from the server's own files); sign-out after 30 minutes without activity.
- Personal data: incident details and contacts encrypted in the database (AES-256-GCM), erased from archived incidents after 30 days; daily backups (database and users) optionally copied to a second folder, and a restore command.
- Sensors: `feed:` lines connect counting systems by folder, web address (text or JSON) or TCP socket, besides the JSON API.
- Crowd density: with an area's floor area the level also follows people per square metre (dangerous from 4 per m²).
- Reports (Excel/CSV and PDF), replay of any period minute by minute, drills on a training server, a venue editor on the drawing, several venues in one head-office view.
- Messages and photos between scout phones and the control room; the phone reports its position, duty and battery.
- Urgent alerts nobody dealt with go to the duty officer's phone (SMS, WhatsApp or e-mail gateway); heat-stress alerts; camera views per area.
- A public help page with printable QR codes, in English and Arabic, for visitors to report a lost person or ask for help.
- Company directory (LDAP / Active Directory) sign-in with roles from directory groups, password reset codes, data-protection requests (find, export, erase), Prometheus metrics, daily log files, service installers.
- Arabic: the web console and the scout page switch to Arabic, right to left.
- Automation: automatic dispatch, officer supervision, task acknowledgement, SOS, evacuation proposals and plans, reinforcement of crowded areas, sensor checks, lost persons, shifts and handover reports, public messages that need officer approval, and a count check against the gates.
- Venue layouts: a drawing, area positions or outlines, exit flows, corridor capacities, lifts and fire zones. All sample venues include one; the Umrah layout is a schematic of the real mosques with estimated figures, not official data.
- Apache Derby persistence with archive tables and daily backups.
- A standby server on a second computer receives each change as it happens (and a full copy every 30 seconds) and takes over when the main server stops answering and the witness agrees. A server that is not in charge runs no feeds, automatic checks or outgoing messages.

## Folders

| Folder | Contents |
|---|---|
| `source/` | Java source (`source/src/crowdwatch/...`) and the Derby libraries |
| `program/` | Ready-to-run `CrowdWatch.jar`, run scripts and JavaFX for Windows, Linux and macOS |
| `docs/` | Design and Integration Guide (PDF and Word) and the class diagram |
| `examples/` | Template venue file explaining every line, its drawing, and a CSV of sample counts |
| `test-evidence/` | Test output, stress-test tools and results, web console load test |
| `screenshots/` | Screenshots of the consoles |

GitHub builds and tests every change on Windows and Linux. Pushing a tag such as `v2.0` publishes a release with the ready-to-run zip.

Full details are in `README.txt` and `docs/CrowdWatch_Design-and-Integration-Guide.pdf`.

## Licence

MIT (see `LICENSE`). Apache Derby (Apache License 2.0) and OpenJFX (GPL v2 with the Classpath Exception) keep their own licences.
