# CrowdWatch code quality

First rated on 15 December 2026 on `main` after PR #17 (6.5 out of 10), then cleaned up on the branch
`claude/ecstatic-planck-6r4y3j` in nine rounds (7.5, 8, 8.5, 9, 9.5, 9.5, 9.5, 9.5, then 9.7). Round 7 measured it with the usual
quality tools against set targets; round 8 fixed the slow requests it found and tested the rarer paths; round 9 worked through
the list of what kept it from 10. Round 10 (still 9.7) is the Windows work, tested by the owner on a real Windows PC, and the
faults found while bringing it to `main` in PR #19. The figures come from the code itself
(about 28,000 lines of Java in `source/src`, 22,100 of them outside the test suite), not from impressions.
Method lengths are measured from the compiled line tables, on versions formatted the same way, so they
compare fairly.

## Rating: 9.7 out of 10 (was 6.5, then 7.5, 8, 8.5, 9 and 9.5)

### Round 10: Windows, and what bringing it to `main` found

The rating stays at **9.7**. Eight real faults in the program were fixed, but none of the four items under "What still keeps it from 10"
changed, and this round adds a fifth (below).

**Faults in the program, found on Windows.** The owner ran it on a real Windows PC; CI now runs the JUnit tests there too
(`testing/run-junit.bat`, headless on `windows-latest`).

| Fault | Effect | Fix |
|---|---|---|
| A user profile that refuses local socket files | On such a PC Java's network selectors failed ("Unable to establish loopback connection"): no server, web console, feed or standby, and not one main-suite case ran | `App.useSocketFolder` puts those files in `crowdwatch-data\sockets` (or `%ProgramData%\CrowdWatch\sockets`); 190 of 190 on that PC |
| Launchers called `find-java.bat` by bare name | With `NoDefaultCurrentDirectoryInExePath` set (security hardening) every launcher failed | They call `"%~dp0find-java.bat"` |
| Ending the task on Windows gives no chance to save | Up to a minute of changes lost on "end task", closing the window or uninstalling the service | `stop-server.bat` / `.sh` ask the server to save and exit through `crowdwatch-data/stop-<venue>` and wait for it; the service uninstaller does the same |
| `add-user` on Java 22+ | `System.console()` exists without a terminal there, so a script read two empty passwords and was told "The passwords differ" | It now says "No console: set CROWDWATCH_PASSWORD" |
| Derby kept its error log open wherever the first database put it | Windows could not delete that folder | `Database` sets `derby.stream.error.file` explicitly; the test scripts put it in `build/` |
| The main suite had no guard per scenario | One exception ended the run: every later part silently did not run and no total was printed (a break in SOS hid 136 cases) | Each part and scenario runs in a guard and counts as one failure; a full run checks it reached all 190 cases. Proved by a `SuiteTest` case that breaks SOS on purpose |

**Faults found in PR #19.**

| Fault | Effect | Fix |
|---|---|---|
| `Accounts.save()` judged old sessions by the real clock | Every other `Accounts` method uses the time its caller gives (the server's clock, which a drill can set). Under a test's fixed date or a drill clock, saving dropped live sessions. It broke TC-119 on 2 Dec and `AccountsTest` on 18 Dec | `save()` uses the latest time given to `login()` or `session()`, and keeps every session until one is given. `AccountsTest` is back on its fixed date (fails before, passes after); a new test pins that sessions expired over a day ago are still left out |
| `FolderFeed`, `PollFeed` and `DrillScript`: `stop()` did not wait | A scan, poll or drill step under way could still change the monitor, or hold the feed folder open, after `stop()` returned. Windows CI failed `FeedsTest` on 1 of 2 runs of the same commit, as the temp folder could not be deleted | `Feeds.shutDown()` waits up to 5 s for that run, outside the feed's lock, and not when the caller holds the monitor's lock (a venue switch, where the run waits for that lock); `CrowdMonitor.heldByThisThread()` tells which |

**Tests that were wrong, not the program.** `AutosaveTest` closed its database while a save could still run, and waited
only 5 s for a first save that takes longer on a CI runner. `LauncherTest` read the output just before the autosave line
it checks. All three now wait for what they check.

**Also added.** Desktop console tests for the warnings an operator must not miss (an unreachable unit, a lost person still
missing, doubtful sensor data, an evacuation in progress: each shows while true and goes when it ends) and for starting
and stopping the network server.

**Checked.** 190/190, JUnit **994/994** on Linux (was 988), lint clean, and CI on Ubuntu and Windows on PR #19's last
commit. Coverage was not measured again this round, so the round 9 figures stand.

### Round 9: the list of what kept it from 10

| Item | Before | After | How it was checked |
|---|---|---|---|
| Desktop console (`fx`) branches | 60.4% | **66.1%** (lines 90.5%) | JaCoCo; new operator tests for file pickers (report export, CSV import, a broken venue file), switching venue and back, reset to sample data, a fresh console's venue chooser and sign-in with two-step set-up, a cancelled sign-in, and quitting with Cancel and Yes |
| `CrowdMonitor` | 1,848 lines | **1,670** | Views, officer actions and unit actions moved to `Views`, `OfficerActions` and `UnitReports`; old vs new 0 differences (301,800 model answers, 3,062 web requests) |
| Planted faults caught in the automatic rules (PIT, core tests) | `AutoRules` 52.9%, `Staffing` 40.9% | **85.3%, 87.4%** | 6 new test classes that pin the exact words and counts: sensor health, scheduled events, reinforcement messages and edges, crowd flow, follow-through messages |
| Changes lost if a server with no standby is killed | up to 60 s | **about 2 s** | a save 2 s after each change; a test kills the real server 5 s after a change and finds it after the restart (lost with the new save switched off) |
| Speed limits | a proposal | **set, and checked on every build** | `SpeedLimitsTest` (real server, real HTTP) and `OperationLimitsTest` (the JMH operations) |
| Review | none | **`REVIEW-NOTES.md`** | an independent pass by the assistant, labelled as such; not a teammate's review |
| JUnit | 892 | **988**, all passing | `run-junit.sh` |

**Four real faults found and fixed.**
1. **A deadlock when switching venue in the desktop console.** The switch held the monitor's lock and then loaded from the database. A save takes those two locks in the other order. The new switching test hung about 1 run in 22, and the thread dump showed both threads waiting. The switch now stops the autosave and loads outside the monitor's lock. The test then passed 30 runs in a row.
2. **The witness answered every request about 40 ms late.** The JDK reads its HTTP settings when a process creates its first server. Only `ApiServer` set TCP_NODELAY, and the witness never loads it. On the real jar: 44 ms a reply before, 1 ms after. A launcher test starts the real witness; it failed at 43 ms without the fix.
3. **Staging for a scheduled event could pull a unit off another area of the same zone,** which then needed a unit of its own. Units already in the zone now stay where they are.
4. **Dead code in the event rule:** two automation checks that could never be false. They are gone, and a test pins what really happens with automation off.

Details, and what was noted but left alone with the reasons, are in `REVIEW-NOTES.md`.

**Checked.** Against the round 8 jar: MonitorCheck 0 differences (150,900 answers per seed, 2 seeds), the API checker 0 of 3,034, accounts 0 of 28. Those checkers have no scheduled events, so fault 3 is covered by `ScheduledEventsTest` instead. 190/190, JUnit 988/988, lint clean, and CI on Ubuntu and Windows.

### Round 8: slow requests, the desktop console and the rare error paths

| Item | Before | After | How it was checked |
|---|---|---|---|
| Slowest request under stress | 2,474-3,009 ms | **286 ms** | JMeter stress run again (100 consoles, 50 sensors, 10 operators, no waits, 60 s, a save every 20 s): 399,309 requests, 0 errors, p95 57 ms |
| Desktop console (`fx`) branches | 49.5% | **60.4%** (lines 83.7%) | JaCoCo; 11 new operator tests, the class run 6 times in a row without a failure |
| `db` / `net` branches | 79.9% / 77.7% | **86.8% / 79.4%** | JaCoCo |
| Whole program | 78.2% branches, 88.9% lines | **81.1%, 92.3%** | JaCoCo; core logic 91.4% |
| JUnit | 849 | **892**, all passing | `run-junit.sh` |

**The slow requests were the autosave.** In round 7 the slowest requests (up to 2.5 s) were all
changes and all in one second, which was the first autosave. A thread dump showed every change
waiting in `Database.auditSink`: each change writes an audit row, and that write took the same lock
that `save` holds for its whole database write. Reads never waited. Audit rows now have their own lock.
A save never touches the audit table, so the two do not need to wait for each other. The first audit
row may have to create the tables, so it still waits for a save. `copyMarked` (a standby's starting copy)
and `replay` take both locks, so a copy and its journal mark still agree. The lock order is always the
database first, then the audit lock, so they cannot deadlock. A new test holds the save's lock and checks an audit row is still written.

**Rare error paths tested.** `ApiErrorPathsTest` calls the less used endpoints over HTTP with bad
input: words where numbers go, an unknown source, unknown areas and incidents, missing text, the account
endpoints with no logins, the classic page's redirect, and the health check failing when saving
stops. `StorageFailureTest`: a save that cannot write hands its records to the next save; a backup
copy that cannot be written is reported and the save still works; a broken backup is not restored and
the current data is put back; a standby replay that fails halfway is rolled back; the journal drops its
oldest entries past its limit. `VenueFileTest`: missing, non-text and broken venue files, and a map
drawing that is deleted or is a folder.

**Two error messages changed, nothing else.** A word in a number field answered
`For input string: "bc"` for `abc` (the first letter was cut off as if it were the I of I1001). It
now says `not a number: abc`. An unknown source now lists the allowed ones instead of naming the Java
enum. Both are still HTTP 400.

**Checked as before.** Against the round 7 jar: MonitorCheck 0 differences (150,900 answers per seed,
2 seeds); accounts 28 of 28 the same; the API checker 7 differences in 3,034 requests, every one the
`not a number` message above (same status, same headers). 190/190, JUnit 892/892, lint clean, and CI
on Ubuntu and Windows.

### Round 7: measured against targets

| Check | Tool | Target | Result | Met |
|---|---|---|---|---|
| Branch coverage of the core logic | JaCoCo 0.8.12 | ≥ 80% | **90.5%** of branches in `core`, `ds`, `model`, `util` (whole program 78.2%, lines 88.9%) | yes |
| Mutation score | PIT 1.17.1, default mutators | ≥ 70% killed | **75.7%** (2,103 of 2,779; test strength 80%) on `core`, `model`, `ds`, `util`; was 41.9% | yes |
| Static analysis | SpotBugs 4.8.6 + FindSecBugs 1.13, PMD 7.7 | no serious issues | none in SpotBugs' "scariest" rank; one "scary" (lazy init on the FX thread only); every security finding triaged as a false positive with its reason. Fixed: locale bug, a field read without the lock, a dead parameter, default charset | yes |
| Integration tests | Testcontainers 2.0.5 (Docker) | main paths and failures | 7 tests on the real jar in containers: start, incident life, restart, wrong key, bad input, process killed, standby takeover. In CI (Ubuntu) | yes |
| Dependencies | OWASP Dependency-Check 11.1.1 | no open high/critical | none in what ships (Derby 10.17.1.0, JavaFX 21.0.5). Test tools: commons-lang3 upgraded to 3.18.0 (a medium CVE); the rest are false matches (monocle matched as the JDK, "LINE" app) | yes |
| Code scan | Semgrep (java, owasp-top-ten, security-audit, secrets) | no open high/critical | **0 findings** in 141 files; 7 reviewed and suppressed with the reason above each | yes |
| Speed | JMH 1.37, JMeter 5.6.3 | none set: proposal | `testing/perf/README.md`, `testing/load/README.md`: 6,540 requests/s at p95 59 ms, no errors | proposal |

**A real bug fixed: Turkish locale.** On a computer set to Turkish, `"critical".toUpperCase()` gives
"CRİTİCAL", so a venue file with lower-case priorities was refused and `--user name officer` failed.
Every case conversion now uses `Locale.ROOT`; two tests run under a Turkish locale.

**Faster evacuation planning.** The planner reads each area once per plan instead of once per link of
every search: a 400-area plan went from about 270 ms to 65 ms while holding the write lock. Same plans
(old and new jars identical on six venues at three seeds), 190/190, and the checkers show 0 differences.

**Tests.** 289 more focused JUnit tests (849 in all, all passing): occupancy and trend, evacuation,
an incident's life, SOS and the gate count, message delivery, crowd levels, routes, the handover
report, lost persons found, records and reports. Each was written against the rule, and PIT confirms
it: the classes it covers went from 0-55% to 72-100% of mutants killed.

**Found, not changed:** a server with no standby loses up to one autosave interval (60 s) of changes
if its process is killed (shown by an integration test). A standby follows each change as it happens,
so it is the protection against this.

**For the reviewer:** `REVIEW-GUIDE.md` gives a reading order and the five parts hardest to explain.


### Round 6

| Area | Round 5 | Now | What changed |
|---|---|---|---|
| Structure | 9 | **9.5** | The three large classes are split, with no change in behaviour. `ApiServer` 1,585 → **1,021** lines (`SignIn` takes sign-in, sessions and permissions). `AutoRules` 1,530 → **664** (`PublicSigns`, `LostPersons`, `HandoverReport`, `Shifts`, `Staffing`). `CrowdMonitor` 2,024 → **1,847** (`VenueLoader`, `TimedChecks`). |
| Tests | scenarios | **one behaviour each** | 14 new JUnit classes with **248 focused tests**, each checking one rule: timed checks, venue loading, public signs, shifts, lost persons, follow-through, evacuation proposals, the control room, venue profiles, accounts, the database, staffing, sign-in and the API extras. JUnit **560 tests** (was 312), all passing. |
| Coverage | 85.9% / 70.5% | **88.0% / 75.1%** | Lines / branches. `core` branches are at 82%, `net` 78%, `db` 80%. |

**Why `CrowdMonitor` keeps one lock.** It is still right. One action (an SOS, a unit report, a
resolve) changes several parts at once: the incident, the unit, the occupancy and the audit trail.
Under one lock each action is all-or-nothing: a screen or API answer never sees half of it, and there
can be no deadlock between parts. The class comment now says this.

**The tests find faults.** Every new test class was tried against planted faults (a changed limit, a
missing check, a reversed comparison): **47 of 50** were caught. The 3 that were not all behave like
the correct code in real use, for example a second guard behind one that already stops the case.

**Checked as before.** After each split: lint clean, the 190-case suite 190/190, and the checkers
against the jar from before it, **0 differences** (MonitorCheck 150,900 answers per seed, the API
1,517 requests per seed, accounts 28). A fault planted in the `AutoRules` move (drafts not withdrawn
when a person is found) was caught by MonitorCheck, the suite and JUnit. CI passes on Ubuntu and Windows.


### Round 5

| Area | Round 4 | Now | What changed |
|---|---|---|---|
| Correctness and tests | 9.5 | **10** | The one flaky test is understood and fixed (below). Every part of the evidence suite is proven independent: `SuiteTest` runs each of the 25 parts on its own in a fresh copy of the program folder and compares every case with the whole run. Coverage **85.9% of lines, 70.5% of branches** (was 82.5 and 66.8). JUnit **312 tests** (was 269). |
| Structure | 8.5 | **9** | Two more owners out of `CrowdMonitor`: `Occupancy` (counts, levels, trend, automatic incidents) and `UnitReports` (messages, position, duty, battery, status). 2,243 → **2,024** lines. |
| Test set-up | needs a display | **runs anywhere** | The desktop console tests run without a display on JavaFX's headless platform (Monocle). CI runs everything without one, and the console tests once more on a virtual display. |

**The flaky console test.** It failed three times (twice in CI, once in a local coverage run), never on
its own, with "no button Escalate" or "no button Resolve...". The cause: the console rebuilds the
incident panel every few seconds, and the buttons inside its scroll pane only join the scene at the
next layout pass. A probe confirmed it: straight after a rebuild the panel's heading is found and its
buttons are not; one pass later they are. The console was right; the test looked too early. It now
waits for a button before pressing it. The test has passed every run since, including 25 runs in a row
on one CPU (15 without a display, 10 with one).

**The launcher.** Round 4 called the `gui` package "the old Swing console". That was wrong: it is the
command line (`crowdwatch.gui.App`: server, drill, standby, witness, hand-back, restore, users, sites,
audit check). `LauncherTest` now runs it as a separate program in its own data folder, as an
administrator would, and checks its output, exit codes and files. The servers are real: one answers
HTTP, saves when stopped and loads what it saved; a standby with a witness takes over when the main
server stops. Coverage of `gui`: 7% → **67%**. `FeedsTest` covers the sensor feeds: `feed` 66% → **83%**.

**Independent parts.** Run alone, 24 of the 25 parts already gave the same results. Part O did not:
it used whatever time the part before it had left on the test clock. It now sets its own start time,
and the whole run's 190 results are unchanged.

**Checked as before.** Each move out of `CrowdMonitor` was compared with the jar from before it
(MonitorCheck, the API and accounts checkers): **0 differences**. A planted fault in the trend warning
gave MonitorCheck 110 differences. A planted fault in the battery warning (15% made 14%) was found by
neither checker, so `UnitReportsTest` pins those rules at their edges, and it finds it.


### Round 4

| Area | Round 3 | Round 4 | What changed |
|---|---|---|---|
| Correctness and tests | 9.5 | **9.5** | Coverage is measured now (`testing/run-coverage.sh`, JaCoCo): **82.5% of lines, 66.8% of branches** (core 92%, net 89%, desktop console 71%). JUnit grew from 59 to **269 tests**: each of the 190 suite cases is now its own JUnit test (`SuiteTest`), and CI runs the whole JUnit set, console tests included, under a virtual display and keeps the coverage report. |
| Structure | 8 | **8.5** | `CrowdMonitor`'s state now has six owners: `Routing`, `CrowdLevels`, `AlertLog`, `ArchiveQueue`, `Supervision` and `Dispatch` (queues, assignment, escalation). 2,522 → 2,243 lines. |
| Duplication | 8 | **9.5** | Hand-written JSON: 28 → **0**. One writer, `util.Json`, for the API, the gateway, the witness, the notifier and the reports. |
| Desktop console | smoke test only | **behaviour tests** | `DesktopConsoleTest` uses the console as an operator does (buttons, fields, dialogs): report an incident, escalate and resolve it, start and end an evacuation, cancel a confirmation, put out and close a lost-person lookout, plan a route, filter alerts. It found a deliberate fault (Escalate wired to the wrong action) that FxSmoke cannot. |

The data folder can be set (`-Dcrowdwatch.data=...`, `App.DATA_DIR`), so the tests never touch a real
`crowdwatch-data` folder. Reports' JSON now escapes control characters, as the API does, instead of
dropping them; this is the only change in output, and it was decided, not slipped in.

Checked as before: every change compared with the jar from before it (MonitorCheck, the API and
accounts checkers, start-up, FxSmoke): **0 differences**. A planted fault in `Dispatch` (a unit that
stays busy) gave MonitorCheck 2,596 differences. Another one (the language penalty 5 → 15) was **not**
found by MonitorCheck, so `DispatchTest` was written, and it finds it.

### Round 3

| Area | On main | Round 1 | Round 2 | Now | What changed in round 3 |
|---|---|---|---|---|---|
| Correctness and tests | 8 | 9 | 9.5 | **9.5** | The checkers grew: MonitorCheck now also moves people, runs gate counts, hands over between servers, sends to unit radios that fail every 7th message, and compares the report files; the console smoke test presses every report and data-structure button and opens the account dialogs (17 screens). |
| Naming and comments | 8 | 8 | 8 | **8.5** | The test groups are named for what they test (`webConsole`, `standbyChangeStream`, ...) instead of `partA` to `partAC`; the part letters stay in their comments and printed headings. |
| Structure | 5 | 6.5 | 7.5 | **8** | 9 new classes, each with one job (below). `FxApp` 2,818 → 1,672 lines, `CrowdMonitor` 2,837 → 2,522. No production method is over 60 lines. |
| Density | 5 | 8.5 | 8.5 | **9** | One format (palantir-java-format, 120 columns); lines over 120 characters: 10% → 1%. |
| Duplication | 6 | 7 | 8 | **8** | Hand-written JSON pieces: 282 on main → 50 → 28. |
| Compiler warnings | not checked | | | **10** | None with `-Xlint:all`, and CI now fails on any new one. The only category left out is `[try]`, for the lock idiom `try (var lockHeld = m.read())`, which never names the variable on purpose. |

### New classes in round 3

| Class | Was in | Holds |
|---|---|---|
| `core.Evacuation` | `CrowdMonitor` | the running evacuation: zone, plan, units told, clear time, restore after a restart |
| `core.GateCounts` | `CrowdMonitor` | the gate-count check: baseline, people in and out, the reconcile alert |
| `core.UnitDelivery` | `CrowdMonitor` | messages to unit radios and phones, failed deliveries, standby hand-over |
| `core.SosResponse` | `CrowdMonitor` | an SOS: nearest unit, backup alerts, taking a unit off a low-priority task |
| `fx.OverviewScreen` | `FxApp` | key numbers, floor plan, charts |
| `fx.EmergencyScreen` | `FxApp` | SOS, evacuation with its plan on the drawing, the proposal, lost persons, public messages |
| `fx.IncidentDrawer` | `FxApp` | the incident details panel |
| `fx.AccountDialogs` | `FxApp` | sign-in, two-step set-up, users, device codes, the audit log |
| `fx.ScreenTexts` | `FxApp` | the Reports and Data-structures texts |

`CrowdMonitor` keeps its public methods, each taking the lock and handing over to the class that does
the work, so nothing that calls it had to change.

## Long methods

| | On main | Round 1 | Round 2 | Now |
|---|---|---|---|---|
| Production methods over 100 lines | 14 | 9 | 0 | **0** |
| over 80 lines | 20 | 15 | 1 | **0** |
| over 60 lines | | | | **0** |
| over 50 lines | 48 | 45 | 33 | **6** (longest: `ApiExtras.handle`, 54) |
| Longest test method | 4,467 (`TestRunner.main`) | 459 | 459 | **311** (`serverExtras`: one server, many requests) |

Split in round 3 (round 2's list is in the git history of this file): `Reports.json/csv/html` (one
helper per row type), `ApiViews.overview/venue/unit`, `ApiExtras.metrics/handle`,
`AutoRules.reinforce/found/followShift`, `QrCheck.decode` (format, modules, codewords, blocks, syndrome),
`App.main` (server and desktop), `Database` upgrades (a table of steps), `Restore`, `Accounts`,
`EvacuationPlanner.bestExit`, and in the tests Part M (now Parts M and N) and Part O (five methods).

## How each change was checked

Every change was compared against the jar from before it, never just "the tests pass".

| Change | Safety net | Result in round 3 |
|---|---|---|
| `CrowdMonitor` and the classes taken out of it, `AutoRules`, `Reports` | `testing/refactor/MonitorCheck.java`: old and new jars in separate class loaders, on a clock the check moves, through simulated hours of events on 4 venues (crowds, incidents, people moving, gate counts, hand-over, failing radios, lost persons, reports) | 4 seeds, 452,700 answers each: **0 differences** |
| HTTP API | `testing/refactor/api_check.py`: the old jar twice (as a control) and the new jar answer the same requests | 3 seeds, 1,517 requests each: 0 differences |
| Account and data-protection endpoints | `testing/refactor/accounts_check.py` | 28 of 28 answers the same |
| Start-up (`App`) | server, drill and drill-with-script started from both jars, console output compared | The same lines in all 3 modes (two threads print at start-up, so their order varies, as it does between two runs of the old jar) |
| Desktop console | `testing/refactor/FxSmoke.java` under a virtual display, old and new jar run at the same time of day | 17 screens, the same scene graphs line for line (3,979 lines) |
| Test suite renames and splits | the suite's whole output compared line by line | The same 190 results; only timings differ, and one trace that printed array hash codes now prints its rows |
| Everything | 190-case suite, 59 JUnit tests, GitHub CI on Ubuntu and Windows, and now a warnings check | All pass |

Each checker was first run with the old jar on both sides (it must find nothing), and then against a
deliberate fault (it must find it): the API checker gave 126 differences for one changed character,
MonitorCheck 559 for one changed comparison in the follow-up rules.

`.git-blame-ignore-revs` lists the formatting commit. Run
`git config blame.ignoreRevsFile .git-blame-ignore-revs` and `git blame` shows who really wrote each
line.

## What still keeps it from 10

Honestly, after round 10 it is still **9.7**. Every item on the round 8 list was worked on in round 9, and round 10
fixed eight more real faults, but did not change any of the items below. What is left:

1. **No person has reviewed the code yet.** `REVIEW-NOTES.md` is an independent pass, not a teammate's review.
   `REVIEW-GUIDE.md` is ready for one, and the notes end with three questions only a person can answer.
2. **The desktop console is still the least tested part, at 66% of branches.** The flows that needed a person
   are now tested through small hooks. Most of what is left is rare dialog wording and error branches.
3. **`CrowdMonitor` is 1,670 lines.** What remains is mostly the one-line entry points that take the lock.
   That is the design, not leftover logic.
4. **The limits were set from one 4-CPU machine.** They leave a wide margin (about 6 times on capacity), but the
   venues it will really run at may need their own.
5. **Some tests depend on timing.** Round 10 fixed three that read too early or waited too little, and each failed
   only sometimes, on one system. Others may still. Windows CI on every push is what finds them.

None of these is a known bug. The checkers in `testing/refactor`, the per-part proof in `SuiteTest` and the
focused tests are what make further work on them safe.
