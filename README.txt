CrowdWatch 2.5 - general crowd monitoring and response (Java 21 or later)

Desktop:   program/run.bat (or ./run.sh) -> choose Airport, Stadium, Umrah, or open a .venue file (JavaFX console:
           venue map, lost persons, evacuation proposals, public messages and the count check; dark control-room theme,
           Light button for light; JavaFX 21 for Windows, Linux x64 and macOS is in program/lib/javafx)
Users:     program/add-user.bat <name> <OPERATOR|OFFICER|ADMIN> (or ./add-user.sh) -> personal logins with roles, also asked
           by the desktop console; officers and administrators must set up two-step sign-in with an authenticator app
           at their first sign-in (-Dcrowdwatch.twoStepRoles=ADMIN,OFFICER is the default; "none" switches it off);
           a code works once; add-user.sh NAME reset-two-step clears a lost app. The first user should be an ADMIN. Passwords are stored as PBKDF2 hashes in crowdwatch-data/accounts.txt (with a copy, accounts.txt.copy).
           Five wrong passwords lock the name for 5 minutes, only for the device they came from.
           Every change is written to the audit log (database table AUDIT and crowdwatch-data/audit/<venue>/).
           A sign-in ends after 30 minutes without activity (-Dcrowdwatch.sessionIdleMinutes=N, 0 = never); the consoles'
           own refresh does not count. The locked web console still shows and sounds an SOS, and nothing else; raise the
           minutes for a wall display that nobody touches.
Server:    program/run-server.bat        -> control room browsers open http://<this-pc>:8080/ (web console: sign in with
           your user name and password, or with an officer name and the control key)
           The plain dashboard (one simple page) is at http://<this-pc>:8080/classic
           java -jar CrowdWatch.jar --server <airport|stadium|umrah|file.venue> [port] [control-key] [scout-key]
           java -jar CrowdWatch.jar --server <venue> [port] --open   opens a server without users and keys to the network, for a
           demonstration only; otherwise it answers only to its own computer. Give keys in CROWDWATCH_CONTROL_KEY and
           CROWDWATCH_SCOUT_KEY rather than on the command line, where every user of the computer can read them.
           In real use add users (or give a control key): sensors and other systems use the control key; each scout phone
           uses its own device code (issued by an officer, works for its unit only) or the shared scout key.
           Requests without the control key: 50/s per address (-Dcrowdwatch.rateLimit=N). Behind a reverse proxy set
           CROWDWATCH_PROXY to its address, so that each caller counts and not the proxy.
This PC:   phones cannot open the page? The start prints the addresses they can use (localhost means "this device" on every
           phone). On Windows run program/allow-phones.bat as administrator: it lets them through the firewall, and removes
           a rule that blocks Java, if there is one (it says so). Set CROWDWATCH_PUBLIC_URL if the server is reached under
           another address (a name, a reverse proxy).
           The server must not fall asleep: CrowdWatch keeps the computer awake while it runs (-Dcrowdwatch.keepAwake=false:
           not), but set Sleep to Never and leave a laptop's lid open. If it slept, the control room is told when it wakes up.
HTTPS:     without it everybody in the same network can read passwords on their way; the start and the sign-in page say so.
           Add --https (or set CROWDWATCH_HTTPS=1 for run-server): uses crowdwatch-data/tls/server.p12 (-Dcrowdwatch.keystore=...,
           password in CROWDWATCH_KEYSTORE_PASSWORD) or makes a self-signed certificate (browsers warn once until trusted);
           the control room is warned from 14 days before the certificate runs out
Standby:   a second computer that takes over when the main server stops answering. Start the witness on a third computer
           (program/run-witness.bat or ./run-witness.sh), set the same CROWDWATCH_STANDBY_KEY and
           CROWDWATCH_WITNESS=http://<witness>:8090 on both servers, copy the main server's crowdwatch-data/data.key to
           the second one, then run there program/run-standby.bat http://<main>:8080 [venue] [port] [control-key]
           [scout-key] (or ./run-standby.sh). It follows each change as it happens and takes over after 3 checks
           5 s apart get no answer, only when the witness agrees; it never takes over without a copy, and refuses to start
           without a witness, so the two never both take changes. If only the witness fails, the venue goes on while the
           standby is connected. A server that is not in charge runs no feeds, automatic checks or outgoing messages.
           Both servers must run the same version and have the same keys: the control room is told if the standby's differ.
           Set CROWDWATCH_PEER on the main server to the standby's address so it
           rejoins as standby after a takeover; program/handover.bat http://<server-in-charge>:8080 moves the venue back (see the guide).
Arabic:    the web console, the scout page and the visitor page have a language button (العربية): right to left, kept per
           browser, with everything the server writes; what people type stays as they typed it
Tests:     program/run-tests.bat (or ./run-tests.sh) -> 190 cases, see test-evidence/test-output.txt
New venue: copy examples/template.venue, edit, open via Venue > Open venue file
           A changed venue file is used at the next start, with counts, units and open incidents kept; an alert says what changed
           or why the layout from before stays in use (also if the file has a mistake, which is named with its line, or is gone)
Scouts:    issued phones/tablets open http://<server>:8080/scout (task, route and route map, Acknowledge, On scene, Resolved, SOS,
           lost-person lookouts with a Found button, 'I found someone who is lost'). SOS and the answers to a task are always on
           the screen; what the control room sends is heard, and stands at the top until "Seen" is pressed. After Start, or if the
           page says SOUND IS OFF, one touch lets it sound. Without a connection the phone says so, keeps what is pressed and
           sends it as soon as there is one, an SOS first. Keep the page open and the screen on: over HTTPS, with a certificate the
           phones trust, it keeps the screen on by itself, and it also opens without a connection. A phone that has not asked for
           30 seconds counts as silent: whoever sends its unit is told at once to call by radio, and for somebody in danger
           another unit that hears its phone goes as backup. The newest messages of each phone are saved for 24 hours: what nobody
           has read yet is still there after a restart of the server, or on the standby
SOS:       whoever presses it is never sent to themselves and gets nothing else to do until it is closed. If a unit calls for help
           by radio, choose it under "Who needs help" when you type the SOS in; otherwise the program cannot know who called and may
           send that unit to itself. It can also be said afterwards, in the open incident, also if that is a medical case
Fire:      no evacuation plan, public route or way for a unit leads through the place of an alarm, or through an area, door or
           corridor that a person marked as blocked or dangerous (SOS and evacuation > Blocked and dangerous places); a running
           evacuation is planned again at once. Whoever starts one without an alarm is asked where the danger is. The program
           sends nobody into a danger by itself: what waits says NOBODY IS SENT, for somebody in danger with a sound and TELL
           THE EMERGENCY SERVICES, and a person can choose a unit. A unit that is on its way there is told to STOP before the
           area, and the consoles ask whether it goes in. Staff who are in a place that somebody has called dangerous are told to
           GET OUT and to take everybody with them; the phone sounds until "Seen" is pressed, and the lists of the consoles say who
           is still there. NO WAY OUT, THE WAY OUT IS TOO FULL and NO UNIT IN (people, and none of your units with them) are
           alerts. From an area that is too full people are held back during an evacuation too; only whoever leaves the zone is
           let through. Ending an evacuation and dismissing an alarm ask first, and the answer does not count if another danger
           was reported meanwhile.
Console:   the web console rings for an SOS and other urgent alerts (Sound in the top bar) and says OFFLINE within 12 seconds
           if the server stops answering, or PARTLY LIVE and what is missing if only a part of the answers does not come.
           A page that was not loaded completely says NOT READY YET and loads again by itself; so do the phones' and visitors' pages
Radio:     server mode prints every unit message as RADIO >> ...; add 'gateway: URL' to the venue file for a radio/SMS gateway.
           A message that fails is sent again for 10 minutes, an SOS first, and the control room is told; the gateway may get
           the same message twice if its answer is lost.
Automation: crowded areas get extra units (2 at HIGH from within 10 min walk, 4 at CRITICAL from anywhere,
           crowd-control and security first; reinforce: and reinforcemax: lines),
           sensor checks (stale / impossible counts), chasing units that have not arrived, backup and stand-ins,
           closing calmed crowd incidents, holding flow into busy areas, sending units ahead, sector cover,
           scheduled peaks (event: lines), evacuation PROPOSALS (an officer decides on each; zones can be
           added and ended one by one), shifts with handover reports,
           public screen / PA messages drafted for approval, daily database backup, GET /health for monitoring (the reasons only with a key).
           All optional venue lines are explained in examples/template.venue.
Layout:    a venue file may include a drawing (map:, pos:), exit flows, corridor capacities, lifts and fire zones (zone:);
           consoles and scout phones then show the live map, and evacuation plans spread people over exits with a time to clear.
           All sample venues have one; the Umrah layout is a schematic of the real mosques (estimates, not official figures).
Lost:      lost-person reports send a lookout to every unit, widen the search, escalate at 15 and 30 min;
           scouts press Found; found persons are brought to the meeting point (meeting: line).
Officer:   check in every 15 min (desktop console or web console); review automatic dispatches; SOS and evacuation there too.
Sensors:   feed: lines in the venue file: folder (count files), poll (a web address, text or JSON), tcp (devices on a socket);
           or implement crowdwatch.feed.CrowdFeed, or POST to /api/occupancy (a count or a +/- change);
           door counters between zones POST /api/move (from, to, count) so a person is never in two zones;
           outer gate counters use from=OUTSIDE / to=OUTSIDE, and the count check alerts when the zones' total and the gates disagree
Outputs:   implement crowdwatch.core.MonitorListener, or poll /api/alerts
Build:     build.bat (Windows) or ./build.sh -> makes program/CrowdWatch.jar from source/src and program/CrowdWatch-tests.jar
           from source/tests, and runs the tests
           (./build.sh --no-tests to skip them). Needs a JDK 21 or newer. GitHub runs the same build for every change.
Stress:    test-evidence/stress-test/REPORT.txt (load generator, venue and results); web console load: test-evidence/web-console-load.txt
Guide:     docs/CrowdWatch_Design-and-Integration-Guide.pdf (class diagram: docs/CrowdWatch_Class-Diagram.png)
Licence:   MIT (see LICENSE); Apache Derby and OpenJFX keep their own licences.
Data:      what people type about incidents, histories, alerts and messages are encrypted in the database with
           crowdwatch-data/data.key (or CROWDWATCH_DATA_KEY); log files and the audit log name the incident instead:
           keep a copy of the key apart from the backups. Archived personal data is erased after 30 days (retention: line).
           -Dcrowdwatch.backupCopy=PATH (or CROWDWATCH_BACKUP_COPY) copies the daily backups to a second disk or share;
           each daily backup holds the database and the users file. If saving or a backup fails, every console says so; a failed
           backup is tried again every hour (-Dcrowdwatch.backupRetryMinutes=N).
           A database opened by this version (2.5) cannot be opened by an older one: keep a backup before you update.
           A phone or a browser reads "OK" when its change is saved, and when a connected standby has it as well: nothing that
           was answered is lost if the computer is cut off. Counts of sensors are saved within 2 seconds, everything at least
           every 60 (-Dcrowdwatch.saveAfterChange=SECONDS, -Dcrowdwatch.autosave=SECONDS).
Restore:   stop the server, then program/restore.bat airport (or ./restore.sh airport) lists the backup days;
           add a day (restore.sh airport 2026-12-01) to restore it; the data from before is kept in crowdwatch-data/restore.
Audit:     java -jar CrowdWatch.jar --check-audit airport (in program) checks that no audit entry was changed,
           deleted or added; officers can also press Check audit log in the web console.
Drill:     program/run-drill.bat (or ./run-drill.sh) airport 8081 ../examples/airport-fire.drill -> training server, nothing saved
           The first drill with four phones, minute by minute: docs/CrowdWatch_Drill-Plan.pdf (with examples/first-drill.venue)
Safety:    docs/CrowdWatch_Questions-for-the-Safety-Officer.pdf - 25 rules of the program to say yes or no to. No safety officer
           and no fire brigade has checked them yet: do that before you rely on CrowdWatch at a real event
Service:   fill in program/service.conf (ROLE=server, standby or witness); install-service-windows.bat (as administrator),
           sudo ./install-service-linux.sh or sudo ./install-service-mac.sh -> starts with the computer; logs in
           crowdwatch-data/logs (30 days). On Linux and macOS the service runs as the user who ran sudo,
           who must own the program folder (the installer stops and says so if not)
Deploying: the step-by-step checklist is section 16 of docs/CrowdWatch_Design-and-Integration-Guide.pdf
Sites:     java -jar CrowdWatch.jar --site add NAME http://address:8080 CONTROL-KEY -> Sites view of a head office
Directory: java -jar CrowdWatch.jar --user NAME ROLE directory, with CROWDWATCH_LDAP_URL and CROWDWATCH_LDAP_USER set; to take roles from directory groups, also set CROWDWATCH_LDAP_ADMIN_GROUP, CROWDWATCH_LDAP_OFFICER_GROUP and CROWDWATCH_LDAP_OPERATOR_GROUP
Help page: http://<server>:8080/help for visitors (English/Arabic); Venue settings > Print help QR codes (with an address that
           phones can reach). Nothing is filled in by itself; in an evacuated area it tells people to leave and where to.
           Three reports from a phone in 10 minutes become incidents; more are shown to the control room as VISITOR alerts
Phones:    notify: URL in the venue file sends urgent alerts nobody dealt with to an SMS/WhatsApp/e-mail gateway, again until it works
Venue:     size: (m2, for density), camera:, outdoor:, density:, notify: lines - see examples/template.venue
