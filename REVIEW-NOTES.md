# Review notes

Two passes are described here: the strict review of rounds 11 to 15 first, then the one of round 9.

**Who wrote this:** the AI assistant that has worked on CrowdWatch. **It is not a human teammate's review** and does not
replace one: `REVIEW-GUIDE.md` is still for the teammate.

# Rounds 11 to 15: attacking the running program, and living through a bad day with it

The pass of round 9 read the code. This one ran the program and tried to break it, because reading had missed too much. The
faults, and what the program does now, are listed in `CODE-QUALITY.md`. Here is how they were provoked, so that somebody
else can do it again, and which test keeps each of them away.

| What was done to the program | What it showed | Tests |
|---|---|---|
| Pulled the network cable of the main server, of the witness, and of both (Linux network namespaces, a request every 0.2 s to both servers) | two servers in charge at once; a venue stopped by its witness | `FailoverTest`, `ServerContainersTest` in `testing/integration` |
| Set the computer's clock through both nights when the clocks change | reminders an hour late, 22 false alarms, sign-in codes refused | `ClockChangeTest`, `WallTimeTest`, `ScheduledEventsTest` |
| A radio gateway that is down, that hangs, that stops in the middle of an answer | an SOS never sent; all orders held up; all delivery ended without a word | `DeliveryTest`, `HttpGatewayTest` |
| Froze the server for 20 seconds, cut the phones off, pressed SOS meanwhile | a console that said LIVE over old figures; an SOS that was lost without a word | `RepeatsTest`, Selenium tests 18 to 21 |
| Two fire alarms, a fire that spreads, a fire that goes out in one zone | a proposal lost; units told to go home during a fire | `EvacuationProposalTest`, `EvacuationTest`, `EvacuationApiTest` |
| Typed Hindi, Chinese, emoji, `enc1:`, `<img onerror>` and 400 characters of each into every field | saves that never worked again; a server that refused to start | `StoredTextTest`, Selenium test 13 |
| Filled the disk, made the backup folder a file, killed the server, cut an audit file in the middle of a letter | nothing saved until a restart; audit entries gone; a server that did not start | `StorageFailureTest`, `AuditTrailTest`, `SafeFileTest` |
| Made slips of the pen in a venue file, removed it, changed its code | a server that did not start at its next restart; units and crowd alerts that were missing without a word | `VenueProfileRulesTest`, `VenueChoiceTest`, `VenueFileChangeTest`, `LauncherTest` |
| Started servers with their port taken, a damaged database, a full disk, a folder of another user, a wrong certificate password | riddles and stack traces; a `--restore` that refused a damaged database; a certificate nobody watches | `LauncherTest`, `CertificateTest` |
| Emptied, cut and removed the accounts file | a server open to everybody | `SignInLimitsTest` |
| Guessed passwords from one address and from many, used a code twice, let the company directory hang | the administrator locked out; codes that work for anybody; an SOS that waited 15 s | `SignInLimitsTest`, `AccountsTest` |
| Searched every file on the disk for passwords and names after an ordinary day, and again after "erase" | both were there | `AuditPrivacyTest`, `PersonalTextTest`, `LogFilesTest` |
| Sent requests as a page of another website | they were carried out | `ApiFaultsTest` |
| Reported help from ten phones on one Wi-Fi, and ten times the same collapse | visitors turned away; ten units sent | `VisitorReportsTest` |
| Read back every change at once while six screens refreshed | the state from before the change | `ApiFaultsTest` |
| Restarted the server and let the standby take over in the middle of everything | day shift, held flows, reinforcements and orders forgotten | `DatabaseTest`, `DeliveryTest`, `SosAndCountsTest` |
| Opened the desktop console from the unpacked zip, on a normal and on a small screen | half of the SOS button outside the window; a top bar out of reach | `DesktopConsoleTest.theSosButtonIsInTheWindowOnEveryScreen` |
| Pressed buttons as people do, a tenth of a second from down to up, while sensors report | in the desktop console every press on the open incident lost, in the browser one in fifty on SOS; the tests had only ever set off the button's action | `DesktopConsoleTest.aPressCountsAlsoWhenSomethingChangesBeforeTheRelease`, Selenium test 24 |
| Used the web console with the keyboard only, and scrolled while it refreshed | the keyboard lost its place every 3 s, and stayed behind an opened dialog; an open incident jumped back to the top; the replay's slider did not move the picture; SOS scrolled out of sight | Selenium tests 25, 26, 28 and 30, `DesktopConsoleTest.anOpenIncidentStaysWhereItIsBeingRead` |
| Clicked twice on everything, with a server that answers after a third of a second | two SOS and two units; "Escalate" went up two steps | Selenium test 27, `DesktopConsoleTest.theSecondClickOfADoubleClickIsNotAnotherWish` |
| Put the cursor in a field and raised a fire alarm; typed a password and ticked a box; began a note and opened another incident | the page stood still; the password was gone; the note stood in the wrong form | Selenium test 29 |
| Let several answers arrive in the same instant, as after a broken connection | only the last message could be read, a refusal before it could not; a phone named only the first of the things it had not sent | Selenium tests 22 and 23, `DesktopConsoleTest.aMessageDoesNotCoverTheOneBeforeIt` |
| Looked at the scouts' page on the screens of nine phones, at the top, in the middle and at the end | with a task SOS and Acknowledge were below the edge; nothing the control room sent was in sight | Selenium tests 32 and 34 |
| Used that page as somebody in trouble does: pressed long, twice, nine times, with a finger that slips or slides off, with the keyboard open, with "back" | a finger that slipped by 15 pixels did nothing; an iPhone's keyboard would cover the answer | Selenium tests 33, 38, 39 and 42 |
| Switched off the browser's question boxes, loaded the page again, loaded it while the server was gone | no SOS, without a word; a phone that stays silent; the browser's error page | Selenium tests 33, 35, 36 and 40 |
| Read in the control room what a scout had written, on a server without keys | nothing: it had gone back to the scout's own phone | `ApiExtrasTest`, Selenium test 41 |
| Ran the browser tests in WebKit as well, in reverse and in random orders | a long press that WebKit does not report if the button's text is renewed meanwhile (in the new page, before it was finished); tests that leaned on each other | CI runs them in both browsers |
| Set fire to every area of the three sample venues, one after the other, and read every route of the plan | in the airport 900 people led through the burning area although there was another way; no way to say that a door is blocked | `DangersTest`, `EvacuationTest`, Selenium tests 43, 44 and 53 |
| Asked for water in the burning area, reported a child lost there, sent an SOS from it | a scout sent into the fire; the child to be brought to a meeting point in it; visitors asked to stay where they were | `NobodyIntoDangerTest`, `VisitorReportsTest`, Selenium tests 45 and 47 |
| Read everything that every unit and the control room are told in one fire, from the alarm to the all-clear, line by line (twice, before and after the repair) | in the repaired program: STOP at the bottom of the scout's page and the way in above it; a reminder that repeated the way in; a unit sent through the fire that nobody stopped; one moved into the zone "for cover"; a critical task given to a unit 18 minutes away that counted as being there; an injured person who had been waiting for a unit when the fire broke out, to whom nobody was sent any more, and nobody was told | `StopBeforeTheFireTest`, `NobodyIntoDangerTest`, Selenium tests 50 to 52 |
| Filled an area to 130 % and evacuated a zone somewhere else; then played chance sequences of several emergencies at once | staff told to let everybody into the crush, or into the zone; units with the order for another place; somebody in danger who waited although a unit was free | `FlowHoldsTest`, `SeveralAtOnceTest`, `NobodyIntoDangerTest` |
| Pressed the button next to the right one | "End evacuation" and "Dismiss" did it at once, and a scout was told to go into the fire | `DesktopConsoleTest`, Selenium test 54 |
| Restarted the server in the middle of all that | every phone told of an "EVACUATION of null", also without one (since round 11); staff who did not hear any more that their order had changed | `SeveralAtOnceTest`, `DatabaseTest` |
| Reported a second fire while the question "is the danger over?" was on the screen, and compared what it says with what then happens | the second fire ended with the first; the question before a dismissal did not say that a unit goes in; one that waits for ever; a question that went away after 3 seconds | `StopBeforeTheFireTest`, `BlockedPlacesApiTest`, Selenium test 55 |
| Pressed Acknowledge on a phone without a network, and reported a fire before the network was back | the press counted for STOP, which nobody had read | `StopBeforeTheFireTest`, Selenium test 56 |
| Sent the witness half a request every second, without a key; then 300 and 1,500 a second | it answered nobody else, and a main server without a connected standby paused: no SOS any more. The first repair held only against the first of the three | `SmallServerTest`, `FailoverTest` |
| Tried keys from behind the same router as the scouts' phones | "too many requests" for every scout there, for an SOS as well | `SignInLimitsTest`, Selenium test P5 |
| Sent a photo over a slow connection | cut off after 5 seconds, and tried again in the same size for ever | Selenium test 57 |
| Let one phone fall asleep, or restarted the server and none came back, and sent an SOS | an SOS to a phone that nobody heard, noticed after 2 minutes; after a restart not at all | `PhonesTest`, `DatabaseTest`, Selenium test 49 |
| Pressed only "Send SOS", on every page that has the button | help sent to the first area of the list | `DesktopConsoleTest`, Selenium test 46 |
| Left the web console alone for 31 minutes, then sent an SOS | the sign-in page, and silence | `WatchTest`, personal logins test 4 |
| Printed the QR codes on the server's own computer; opened the desktop console at 1366 x 768 and 150 %; read the guide as somebody who sets up the server on a laptop | codes for `localhost`; a red button that said "..."; not a word about sleep or the Windows firewall | `ApiExtrasTest`, `OwnAddressTest`, `DesktopConsoleTest`, `KeepAwakeTest`, `WatchdogTest`, `ScriptsTest` |
| Put the Arabic console next to the English one and listed what was the same | two thirds of the alerts in English | Selenium tests 14 to 17 |
| Planted the faults again, one by one | that the scripts which do so had been broken | their own control run |
| Killed the server in the instant after it had answered "OK", alone and with a standby, and with 90 days of data in the database | the SOS or the evacuation was gone every time (6 of 6, and 30 of 30 at the standby) | `SavedBeforeOkTest`, `LauncherTest`, `FailoverTest` |
| Let a standby follow a main server with 90 days of data, with a full disk, with another key, with little memory; interrupted it in the middle of a takeover | 976 GB copied in a day; out of memory; nobody at the main server heard that it could not take over, or that it was gone | `FailoverTest`, `FoldersTest` |
| Sent 1,600 requests while the disk was full | 2 got no answer at all: Derby interrupts whoever is in it when it closes itself, and Java then closes the connection; the audit log could stay closed until the next start. Afterwards none of 3,600 | `ApiFaultsTest`, `AuditTrailTest` |
| Let the one request for the venue's drawing hang, and nothing else | the web console showed nothing at all, no SOS either, until the page was loaded again | Selenium test 61 |
| Played the first drill of `docs/CrowdWatch_Drill-Plan` in real time, with four phone pages and a console, and compared everything that each of them showed with the plan, in the end by a script (55 promises) | whoever had pressed SOS was sent to their own SOS, and got the next task; "HOLD FLOW NORMAL" for "let people through again"; a message for the public that named an exit which staff led people away from; a script that counted as the officer on watch; no word on the phone that whoever waited before the fire may go in, nor that a child had been found; "CANCELLED STOP: do not go there" | `OwnSosTest`, `FirstDrillTest`, `FlowHoldsTest`, `EvacuationTest`, `FeedsTest`, `UnitMessageTest`, Selenium tests 33, 34, 50, 59 and 60 |
| Gave every sentence of the sheet for the safety officer a test that proves it | one was not true: units were sent to an SOS or a medical case in a place that an officer had marked as dangerous; eight were not exact; a lost child was urgent in English only | `SafetySheetTest`, `EmergencyRulesOfTheSheetTest`, `StaffRulesOfTheSheetTest`, `ServerRulesOfTheSheetTest`, `SeveralAtOnceTest` |

| Took the five worst faults of round 14 once more, on the finished program, and provoked each in ways that had not been tried: an SOS that the control room types in, a scout who stands *inside* the marked place, a restart between the order and the phone, each request of the web pages hanging or failing by itself, and every kind of request with a full disk | **all five were still there in another way**: the caller sent to themselves; "nobody is sent there", and whoever was in the smoke read nothing; "GO ON" gone with the restart; no figures and no SOS behind one fault, under the word LIVE; a photo that took the words with it without an answer, and a cancelled phone code that worked again after the next start | `OwnSosTest`, `InTheDangerousPlaceTest`, `PhoneMessagesTest`, `ApiFaultsTest`, `AccountsTest`, `BlockedPlacesApiTest`, `DesktopConsoleTest`, Selenium tests 63 to 71 |
| Reported a steward who had fallen as "Medical emergency" instead of pressing SOS | the first-aider who had fallen was sent to themselves, and the program could not be told | `OwnSosTest`, Selenium test 68 |
| Let each of the files that a web page needs hang, or fail, once | the page looked as always and nothing in it worked, "Send for help" neither, until somebody loaded it again (15 of 15) | `WatchedPageTest`, Selenium test 72 |
| Lost the answer to a visitor's call for help, and let the server answer with a fault | 15 seconds without a word, then "No connection" although it had arrived; "NOT DONE: ... its disk is full" for somebody who needs a doctor | Selenium test 72 |
| Let the units of the chance sequences walk about, press SOS and turn out to be the caller | whoever had got out of the fire, as ordered, was led back into it by the task there; whoever was out did not hear that the place was open again, or only if they stood next to it; after a restart some were told their order twice | `SeveralAtOnceTest`, `InTheDangerousPlaceTest`, Selenium test 70 |

| Let another session install it and use it with real clicks | an SOS that is missed while another page is open; a phone that leads to where a child was lost after it was found; an "x" that does nothing in its middle; a false alarm about passwords; a message that stays; a label that is cut | `LostPersonFoundTest`, `OwnSosTest`, `AuditPrivacyTest`, `DesktopConsoleTest`, Selenium tests 73 and 74 |

## Noted, not changed

| What | Why it was left |
|---|---|
| A unit that calls for help by radio can still be sent to itself, if nobody at the console says who called | Only a person can know it. All three consoles ask, the program says who stands there already, and one press sends somebody else. |
| After a restart or a takeover the evacuation plan is worked out again with the crowds of now | So it is with every new alarm. Whoever has another way out than before is told, everybody else is not. |
| A phone shows the last 20 messages of its unit, and the server keeps them for 24 hours | An order that still holds is put there again if it is missing. |
| 700 connections that each send half a request keep out whoever connects anew, up to 6 seconds, until the server closes them; phones and consoles that are already connected go on | The JDK's small HTTP server reads requests this way. A server on the internet should stand behind a reverse proxy, as `README.txt` and the guide say. |
| Daily backups hold erased personal data until they are deleted, after 7 days | Changing old backups would make them worthless as backups. Whoever erases somebody is told so. |
| The database is part of the program and runs on one computer | That is what makes it easy to set up. The standby is the protection against losing it. |
| Photos from the phones are not copied to the standby | They are files beside the database. After a takeover the orders and the messages are there, the pictures are not. |
| `App` writes many class names in full | A matter of style in a change that was already large. |

## Decisions a person should confirm

1. An order is tried again for **10 minutes**, then given up, unless a newer one takes its place. Is that right for a steward
   who comes back into radio range after 12?
2. If neither the witness nor the standby can be reached, the main server **stops taking changes** after 14 seconds, until an
   officer presses "Go on anyway". Would the control room rather go on by itself, at the risk of two servers in charge?
3. A visitor's phone may send **3** reports in 10 minutes, and after **4** of one kind from one area the others are shown to the
   control room instead of sending units. Are these the right numbers for the venue?
4. A changed venue file is used **at the next start**, not at once.
5. Wrong passwords lock a name for that device for **5 minutes** after **5** tries.
6. On a scout's phone an order plays **three** tones and a message or broadcast **one**; an SOS asks one question first, and
   pressing twice in the same place answers it. Is that what a steward with gloves in a loud hall needs? Only trying it with
   real phones will tell, also with an iPhone that is switched to silent.
7. **Who goes into a fire.** Into an area that is evacuated because of a danger the program sends nobody, not even for an SOS: a
   person has to choose. In the rest of the zone it sends units to whoever is in danger there (medical, wheelchair, lost
   persons, SOS). A unit that is on its way stops before the area until somebody decides. Is that what your fire brigade and
   your safety officer want? An **operator** may decide it; should that be an officer?
8. A place stays dangerous until an officer dismisses the alarm or ends the evacuation. A false alarm that nobody dismisses
   therefore keeps routes away from it.
9. A phone counts as silent after **30 seconds**, and a unit that has not begun a NORMAL or LOW task is taken away for an SOS if
   it can be there **5 minutes** sooner than a free one.
10. **Who is held back during an evacuation.** From an area that is too full people are held back all the time, unless they leave a
    danger or a zone, or come along a way out that the plan uses. So staff can have both tasks at once. On a fire alarm every
    unit next to the place is told to let nobody in, before an officer has decided anything. If the way out itself is
    dangerously full, the control room hears it, but the plan stays as it is: a person has to choose another way.
11. Ending an evacuation and dismissing a proposal ask first. "Start evacuation" on a proposal does so too: it stands at the top
    of every page, and one press by mistake sent everybody out (the owner has decided this). It costs one press more in an
    emergency. For ending and dismissing, any new alarm, marked place, zone or waiting unit in the
    venue makes the answer invalid, also one far away: better one press more than an evacuation that ends too early.
12. **Only a task and STOP have to be acknowledged.** An order for an evacuation, "hold flow" and "another way" sound once. The
    control room sees which phones are silent, but not who has read those orders.
13. **Whoever called for help with their own phone**, or by radio if the control room said who it was, **gets nothing else to do**
    until that SOS is closed. If they pressed it by mistake, somebody has to close it before they are sent anywhere again.
14. An answer waits at most **1.5 seconds** for the disk and **1 second** for the standby. Then it goes out although the change
    is not safe yet, and every console says that nothing is saved. Would the control room rather wait longer?
15. **Staff inside a place that somebody has called dangerous are told to get out and to take everybody with them**, by the way to
    the next safe place, and their phone sounds until they press "Seen". Is that what they are to do in your venue, or do some of
    them stay, for example a fire warden? They are not signed off when their shift ends before they have said that they are out.

The questions for the safety officer are on a sheet of their own, in simple words and with boxes to tick:
`docs/CrowdWatch_Questions-for-the-Safety-Officer.pdf` (and `.docx`).

# Round 9: reading the code for faults

This pass read the code looking for faults rather than style, and every finding below was checked by running
something. Each finding says what was done about it.

Where it looked: the places where faults hide and tests rarely reach. These are locks taken in two orders,
rules that fire on time, what a person is told, how fast the server stays under load, and what happens when
the program stops.

## Findings that were fixed

| # | Where | What was wrong | How it showed | Fix and check |
|---|---|---|---|---|
| 1 | `fx/FxApp.switchVenue` | **Deadlock.** The switch held the monitor's lock and then called `Database.load`, which takes the database's lock and then the monitor's. An autosave holding the database's lock and waiting for the monitor's blocked them both. | The new desktop test of switching venue hung about 1 run in 22. A thread dump showed both threads waiting. | The switch stops the autosave, swaps the database under the lock, and loads outside the lock. Then it starts the autosave again. The test then passed 30 runs in a row. |
| 2 | `core/AutoRules.events` | Staging for a scheduled event could take a unit **already standing in another area of the same event zone**. That area then needed a unit of its own. | `ScheduledEventsTest.aUnitAlreadyInTheZoneStaysWhereItIsAndItsAreaGetsNoMore` | `Staffing.freeUnitFor(area, keep)` leaves units in the zone where they are. |
| 3 | `core/AutoRules.events` | Two automation checks inside `events()` could never be false, because `tick()` returns before reaching `events()` when automation is off. The dead branches hid what really happens. | PIT reported the mutants as surviving, and a test showed nothing starts with automation off. | Removed. `withAutomationOffNothingStartsUntilItIsOnAgain` pins the real behaviour. |
| 4 | `net/Witness` (and any process where another HTTP server starts first) | **Every witness reply waited about 40 ms.** The JDK reads its HTTP server settings once, when the first server of the process is created, and `ApiServer` set TCP_NODELAY in its own static block. The witness never loads `ApiServer`, so it ran without it. | Found because the new speed test failed in the full suite: a test fake had started an HTTP server first, and every request then took 44 ms. Measured on the real jar: the witness took 44 ms a reply (worst 48). | The settings live in `HttpDefaults`, which `ApiServer` and `Witness` load before creating a server. The witness now answers in 1 ms. `LauncherTest.theWitnessAnswersWithinMilliseconds` starts the real witness and failed at 43 ms without the fix. The JUnit scripts set the flag for the test JVM. |

## Findings noted, not changed

| # | Where | What | Why it was left |
|---|---|---|---|
| 5 | `Staffing.sendReinforcement`, `AutoRules.sendBackup`, `LostPersons` | A unit's order shows its route as `via [SIDE -> HALL] (3 min)`, with list brackets. | The same form is used in the evacuation plan and is documented there. Changing it would change every saved message and the old-vs-new comparisons. Worth a decision by the team. |
| 6 | `CrowdMonitor.tick` | The minute's automation looks at every incident still in memory, and resolved ones stay for a day. It took 0.3 ms with 5,000 and 3.6 ms with 20,000, faster than linear growth above 5,000. | Within the 10 ms limit even at 20,000, about four times a very busy day. `OperationLimitsTest` checks both numbers on every build, so a regression shows. |
| 7 | `fx/FxApp.switchVenue` | Stopping the autosave waits up to 30 s for a save already running, on the screen's thread. | A save normally takes well under a second. Starting a switch mid-save is rare, and waiting is safer than saving into the wrong folder. |
| 8 | `fx/FxApp.exit` | `autosave.stopNow()` interrupts a save that is running. Derby rolls that save back. | The console offers to save before it quits, and since round 14 what is done at the desktop is saved at once. |

## Checked and found sound

- **Key and code comparisons** run in constant time (`MessageDigest.isEqual`) in `ApiServer.sameKey`,
  `Accounts` and `Totp`. A key in the address is refused with 400, so it never lands in logs.
- **Every place that holds the monitor's lock and calls the database** was listed. The venue switch (finding 1)
  was the only one: `ApiExtras.eraseArchived` releases the monitor's lock first.
- **The audit trail:** `Accounts.record` calls its sinks outside its own lock, and a save never touches the
  audit table. So an audit row cannot be caught in a cycle with a save or with the monitor.
- **Saving into the wrong venue's folder** is refused by `Database.save` ("does not belong to database"). That
  protects against any switch-time slip the review missed.
- **Speed** was tested against limits rather than proposals: `SpeedLimitsTest` and `OperationLimitsTest` (see
  `testing/load/README.md` and `testing/perf/README.md`).

## What a human reviewer should still look at

The teammate review in `REVIEW-GUIDE.md` covers readability, which this pass did not judge. These questions
also need a person:

1. Are the rule texts (finding 5 and the messages pinned in `StaffingMessagesTest`, `FollowThroughMessagesTest`
   and `CrowdFlowTest`) the words a steward on a radio expects?
2. Are the limits right for the venues it will really run at? They were set from measurements on one 4-CPU
   machine.
3. Finding 2 changes who is sent ahead for an event. Is "keep the unit that is already in the zone" what
   the control room wants?
