# CrowdWatch code quality

First rated on 15 December 2026 on `main` after PR #17 (6.5 out of 10), then cleaned up on the branch
`claude/ecstatic-planck-6r4y3j` in three rounds (7.5, 8, then 8.5). The figures come from the code itself
(about 27,400 lines of Java in `source/src`, 22,100 of them outside the test suite), not from impressions.
Method lengths are measured from the compiled line tables, on versions formatted the same way, so they
compare fairly.

## Rating: 8.5 out of 10 (was 6.5, then 7.5, then 8)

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

Honestly, these are the gaps. None is a bug; each is work with a real risk of changing behaviour, which
is why it was not rushed.

1. **`CrowdMonitor` is still the centre of everything (2,522 lines).** Its methods are short and the
   heavy parts live in their own classes now, but every kind of state (areas, units, incidents, queues,
   alerts) still sits behind its one lock. One lock is a deliberate choice (the screens and the API never
   see half an update), but a 10 would split the state itself into areas, units and incidents, each
   with its own small interface. `ApiServer` (1,578 lines) and `AutoRules` (1,530) are the next largest.
2. **The main test suite is a home-made runner.** `TestRunner` (4,900 lines) prints evidence for a
   reader, which is why it exists, but its scenario methods are long (up to 311 lines) and one check
   depends on the state the checks before it left. Only 59 tests are in JUnit. A 10 would move the
   scenarios to JUnit, keep the printed trace as a report, and measure coverage (it is not measured
   today).
3. **28 pieces of JSON are still written by hand**, and `Reports.json` quotes text its own way (it drops
   control characters where the API escapes them). Moving it to `Json` changes its output slightly, so it
   is a decision to make, not a refactor.
4. **The desktop console is checked by a smoke test, not by tests of its behaviour.** FxSmoke proves the
   screens are the same as before; it does not say they are right.

Items 1 and 2 are each several days of careful work. The checkers in `testing/refactor` are what would
make them safe.
