# Guide for the reviewer

This is for the teammate who reviews CrowdWatch's code for readability. The review is yours. This page
says where to start, how to run things, and which parts are hardest to explain, so the time goes on the
parts that need it most. The measured results (coverage, mutation score, static analysis, speed) are
in `CODE-QUALITY.md`.

## What it is, in one paragraph

CrowdWatch watches how full each area of a venue is (an airport, a stadium, the Umrah sites), raises
alerts, and sends the nearest suitable unit (steward, medic) to each incident. Counts come from sensors,
staff and feeds. Operators use a JavaFX desktop console or a web console. A server mode serves the web
console and an HTTP API. A second computer can run as a standby that takes over if the main server is
lost. Everything specific to a venue (areas, links, exits, categories, units, rules) is in a plain
`.venue` text file. The code knows nothing about airports or mosques.

## Reading order (about 2 hours)

| # | Read | Why |
|---|---|---|
| 1 | `examples/template.venue` | Every venue option, with comments. The rest of the code reads these. |
| 2 | `model/` (`Area`, `Unit`, `Incident`, `Alert`) | Plain data with public fields; no logic to speak of. |
| 3 | `ds/` (`AVLTree`, `Graph`, `Queue`, `LinkedList`, `MinHeap`) | Own data structures (a course requirement), used everywhere instead of `java.util`. |
| 4 | `core/CrowdMonitor` class comment, then its public methods | The single entry point and the lock (see "hardest parts" 1 below). What it holds is in `core/VenueState`. |
| 5 | `core/Dispatch`, `core/Occupancy` | The main rules: an incident's life, and what a count sets off. |
| 6 | `core/AutoRules` class comment | A map of the automatic rules and which class holds each. |
| 7 | `net/ApiServer` (routes at the top), `net/Accounts`, `net/SignInGuard` class comments | The HTTP API, roles, sessions, audit log, and how guessing is slowed down without locking anybody out. |
| 8 | `db/Database`, `db/Autosave` class comments, `db/Snapshot`, `db/Loader`, `db/Journal` | Saving before an answer goes out, loading, and what the standby follows. |
| 9 | `net/Standby`, `net/StandbyCopy`, `net/Failover`, `net/Witness` class comments | Taking over safely. |
| 10 | `core/Outbox`, `core/Evacuation`, `core/Proposals`, `util/WallTime` class comments | Orders that must arrive, evacuations that grow, and time when the clocks change. |
| 11 | `core/Dangers`, `core/FlowHolds`, `core/OnTheWay`, `core/Phones` class comments, `core/Dispatch.heldBack` and `lookAgain` | Fire and blocked doors, people who are held back or let through, units that are stopped, and phones that do not hear. **Look at these first if you have only an hour:** they decide who is sent into a danger, and no person has checked them yet. |

Skip `source/tests` (`TestRunner`, about 5,000 lines, the original 190-case suite kept as a regression check, in a jar of its own) and `fx/`
(screens) unless you are reviewing the UI.

## How to run it

```
./build.sh                    # builds program/CrowdWatch.jar and runs the 190-case suite
./testing/run-junit.sh        # the JUnit tests (each one checks one rule)
./testing/run-coverage.sh     # the same tests watched by JaCoCo, report in testing/build/coverage/index.html
python3 testing/selenium/test_web_console.py   # the web console, scout and visitor pages in Chrome (BROWSER=webkit: in WebKit)
mvn -f testing/integration/pom.xml verify   # the server in Docker containers (needs Docker)
```

To try it: `java -jar program/CrowdWatch.jar` opens the desktop console with the airport sample.

## The parts hardest to explain, hardest first

These are the places where the code is correct and tested but the *why* takes the most words. If the
review finds them unclear, that is useful feedback. They are also the places most worth reading slowly.

### 1. One lock, one entry point (`core/CrowdMonitor`)

**What a reader sees:** a 1,470-line class where almost every public method is three lines: take the lock,
call a part (`dispatch`, `occupancy`, `evacuation`, `rules`...), return. It looks like needless indirection.

**Why it is so:** one action touches several parts. A count can raise a level, start an automatic
incident, send a unit, tell units upstream to hold people back, and draft a public sign. Under one
read/write lock that whole chain is atomic: a screen or API request never sees half of it, and the parts
can never deadlock by locking in different orders. The parts are package-private, so nothing outside
`core` can call them without the lock. The cost is the long list of pass-through methods.

**Look for:** `try (Hold lockHeld = write())` (the variable is unused on purpose: it is the
try-with-resources guard, and PMD flags it). Each listener runs on an `EventDispatcher` thread of its own
*outside* the lock, and orders to units go out through `Outbox`, so neither a slow SMS gateway nor a listener
that hangs holds up the sensors or an SOS.

`db/Database` has two more locks of its own: the object itself (held by a save for its whole write) and that
of its `AuditTable` (held while one audit row is written). They are separate so a change, which writes an
audit row, never waits for a save. Where both are needed the order is always the database first. A third one,
`COPYING`, lets one copy of a database be made at a time: Derby hangs if a database is closed while it is copied.

**Tests:** every test in `testing/junit/crowdwatch/core/` goes through this entry point.

### 2. Standby, terms and the witness (`net/Standby`, `Failover`, `Witness`, `StandbyLink`)

**What a reader sees:** three cooperating programs (main, standby, witness), leases, "terms", pausing,
stepping down, handing back.

**Why it is so:** the one rule that matters is *two servers must never both take changes*. If they did,
two officers could be told different things about the same incident. Terms are a counter that only goes
up: the server in charge with the higher term wins, and the lower one steps down. The witness is a third
vote for when main and standby cannot see each other. It grants the venue to the standby only after the
main server's lease has run out. The main server stops *before* that can happen: the lease counts from the
moment it was asked for, less a margin, on the timer of the running program (nobody can set it), and
`StandbyLink.over()` compares it with the time at every single change, also once the change holds the lock.
A timer that stops the server would be too late whenever a request hangs. The standby can vouch for the main
server when the witness is silent: with each question for changes it promises not to take over for a while
(`promise` in `StandbyLink`, `promisedUntil` in `Standby`). A standby refuses to start without a witness; an
error answer from the main server still counts as alive. It makes everything ready (`StandbyCopy.prepare`) *before* it asks the
witness: once the venue is granted the main server has to stop, so a disk that is too full must show earlier. What keeps a standby
from taking over, and that one is gone, is an alert at the main server (`Presence`, `StandbyLink.watchStandby`).

**Look for:** the class comments first; they hold the whole design. Then `Failover.renew` and `StandbyLink.over`.

**Tests:** `FailoverTest` (a door to the witness that can be shut like a pulled cable: at no moment two servers
that take changes), `testing/integration/.../ServerContainersTest.aStandbyTakesOver...` (real containers: the
main server is killed and the standby takes over with its incidents), `LauncherTest`, and the standby
parts of the 190-case suite.

### 3. The evacuation plan (`core/EvacuationPlanner`)

**What a reader sees:** Dijkstra with a weight function that returns infinity for some links, a
"capacity-aware" mode, crowds split into up to four groups, and queueing times.

**Why it is so:** the rules are safety rules. People are never routed *into* the zone from outside it,
never through restricted areas, never by lift, never through the place of an alarm or one that a person marked as blocked or
dangerous (`Dangers`; if only such a way is left, the row says NO WAY OUT), and crowded areas count as slower. When the venue gives
exit flows or link capacities, the nearest exit is not always the best: 8,000 people at a 100-a-minute
exit take 80 minutes, so the planner sends each group to the exit where it gets out soonest given who is
already going there. Areas are planned biggest crowd first.

**Hard bits:** the "last resort" second pass (exits inside the zone are used only if nothing else can be
reached), and that the clear time counts only the zone, not the whole venue.

**Note:** a venue whose only link option is a lift also turns the capacity-aware mode on.
`linkInfo` is not empty then, so clear times are shown, all from walking time alone. This is harmless and
left as it is; `EvacuationTest.aLiftIsNeverUsed` uses it.

**Tests:** `EvacuationTest` (one rule each, also adding and ending zones), `EvacuationProposalTest`, `EvacuationApiTest`,
`DangersTest` (a fire in every public area of the three sample venues: nobody is led through it, and everybody who has another
way gets one), and `SeveralAtOnceTest` (chance sequences of several emergencies at once; after every step it looks whether
the last word that anybody has is still right).

### 4. Saving only what changed (`db/Database`, `db/Journal`)

**What a reader sees:** a save that builds every table's rows in memory, then compares them with a map of
64-bit fingerprints of what the database holds, and writes only inserts, updates and deletes.

**Why it is so:** writing only what changed keeps a save quick on a large venue. It also keeps the
entries small that the standby follows through the `Journal`, one per committed transaction.

**What a reviewer will ask:**

* **Can two different rows share a fingerprint?** In theory yes: FNV-1a gives 64 bits, so the chance is
  about one in 10^19 per changed row. If it happened, that one change would wait for the next full
  save. A full save runs after every start and after any failed save (`forgetSaved`).
* **How much is lost in a crash?** Nothing that was answered. `ApiServer.keep` holds every answer back until a save that
  began after the change has ended (`Autosave.saved`), and until the standby has it (`StandbyLink.awaitStandby`), but no
  longer than 1.5 s and 1 s: if the disk hangs, people still get their answer, and every console says NOT SAVED. Counts of
  sensors do not wait; the last 2 seconds of them can be lost. `LauncherTest` kills the process with SIGKILL as soon as the
  answer is there, and finds the change after the restart.
* **Is that not slow?** One save serves everybody who is waiting: 300 SOS from 50 phones at once took half a second.
* **What if the answer itself is lost?** The phone sends it again. The mark of a change is saved with it (`core/MadeBefore`), so
  that it also counts once after a restart or a takeover.

**Tests:** `SavedBeforeOkTest`, `AutosaveTest`, `DatabaseTest`, `FailoverTest`, the integration tests.

### 5. The automatic rules (`core/AutoRules` and the classes it passes calls to)

**What a reader sees:** many small time-based rules (stale sensors, follow-through, holding the flow,
sending units ahead, sector cover, lost persons, shifts, public signs) run every 15 seconds.

**Why it is hard:** each rule is simple, but they interact. A unit sent ahead to an area may be taken for
an incident; a reinforcement goes home only when its area has calmed. Hysteresis (`CrowdLevels`, 2 %
below a threshold) and cooldowns stop alerts flickering. Rules that move units act only while automatic
dispatch is on. Sensor health, shifts and handover reports always run. Each rule runs through
`CheckRunner`, so one that fails is reported and does not take the others with it.

**Look for:** the numbered list in the `AutoRules` class comment. Each item names its class.

**Tests:** `StaffingTest`, `FollowThroughTest`, `LostPersonsTest`, `ShiftsTest`, `PublicSignsTest`,
`TimedChecksTest`, `OccupancyTest` (trend warning).

## Smaller things a reviewer may trip over

* **Own data structures instead of `java.util`:** a course requirement. `ds/` is tested on its own,
  including differential fuzzing against `java.util`.
* **`Result` instead of exceptions** for anything a user can get wrong: every refusal has a sentence
  that tells the user what to do. Tests check the exact sentences, because they are the user interface.
* **Identity comparisons (`==`) on model objects:** deliberate. There is exactly one `Area`/`Unit`
  object per ID.
* **`Locale.ROOT` on every `toUpperCase`/`toLowerCase`:** fixes a real bug on Turkish-language
  computers, where "critical" upper-cased to "CRİTİCAL" and was refused.
  See `VenueLoaderTest.aLowerCasePriorityLoadsOnAComputerSetToTurkish`.
* **The parameter `once`** on every change from the pages (`net/Repeats`, `web/net.js`, `web/scout.js`): a phone sends an
  SOS again until it has an answer. If only the answer was lost, the server gives it again and does not raise a second SOS.
* **The scouts' page asks its own questions** and renews a text only if it differs (`ask`, `write` in `web/scout.js`): boxes of the
  browser can be switched off, and WebKit reports no click on a button whose text was renewed while it was being pressed.
* **`VenueProfile.parse` accepts more than `checked()`:** a venue that was saved by an earlier version must still load; a
  file, or the venue editor, is held to the stricter rules (`VenueCheck`). `gui/VenueChoice` decides what happens at the
  start if a file cannot be used.
* **`// nosemgrep` comments:** each has the reason on the line above it (constant SQL table names,
  TLS limited to 1.2/1.3 in `ApiServer.start`, the plain sensor socket).

## Questions worth asking in the review

* Is the `CrowdMonitor` pass-through layer worth its length, or would a reader prefer the parts to be
  public with a documented "hold the lock" rule?
* Are the class comments in `net/Standby` and `core/AutoRules` enough to understand the design without
  the code?
* Do the result sentences read well to an operator? They are what users see.
