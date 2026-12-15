# CrowdWatch code quality

First rated on 15 December 2026 on `main` after PR #17 (6.5 out of 10), then cleaned up on the branch
`claude/ecstatic-planck-6r4y3j` in two rounds (7.5, then 8). The figures come from the code itself
(about 26,900 lines of Java in `source/src`), not from impressions. Method lengths are measured from the
compiled line tables, on versions formatted the same way, so they compare fairly.

## Rating: 8 out of 10 (was 6.5, then 7.5)

| Area | On main | Round 1 | Now | What changed |
|---|---|---|---|---|
| Correctness and tests | 8 | 9 | **9.5** | All 5 defects the testing found are fixed with regression tests; 190-case suite, JUnit, Selenium. New this round: a smoke test for the desktop console (it had none), a behaviour check for the monitor, and one for the account endpoints. |
| Naming and comments | 8 | 8 | **8** | Clear names in the operator's language; comments explain *why*. Every new method has one. |
| Structure | 5 | 6.5 | **7.5** | No production method is over 100 lines (was 14 on main). Evacuation planning is its own class (`EvacuationPlanner`), as is the console's venue drawing (`VenueMap`). Still weak: `CrowdMonitor` (2,837 lines) and `FxApp` (2,818 lines) remain big classes, though now made of short methods. |
| Density | 5 | 8.5 | **8.5** | One format (palantir-java-format, 120 columns) for the whole code base. Lines over 120 characters: 10% → 1%. |
| Duplication | 6 | 7 | **8** | A small JSON writer (`Json`) replaces hand-written `",\"key\":"` pieces: 282 → 50 outside the tests. One `answer(ok, message)` for command replies, `err()` for fixed error bodies, one area picker in the console. |

## Long methods (production code)

| | On main | Round 1 | Now |
|---|---|---|---|
| Methods over 100 lines | 14 | 9 | **0** |
| Methods over 80 lines | 20 | 15 | **1** (`QrCheck.decode`, 84: a QR decoder, one algorithm) |
| Methods over 50 lines | 48 | 45 | **33** |
| Longest test method | 4,467 (`TestRunner.main`) | 459 | **459** |

Split in round 2:

| Method | Lines before | Now |
|---|---|---|
| `VenueProfile.parse` | 148 | a 10-line loop over `keyword()`, one reader per multi-line keyword |
| `FxApp.venueMap` | 145 | class `VenueMap`: background, each area, outline, route arrows |
| `AutoRules.handoverReport` | 128 | one method per report section |
| `FxApp.emergency` | 121 | one method per card (SOS, evacuation, lost persons, public screens) |
| `FxApp.refreshEmergency` | 116 | evacuation, proposal, lost-person tiles, drafts |
| `App.headless` | 112 | API, failover, shutdown hook and step-down in their own methods |
| `FxApp.refreshDrawer` | 111 | head, tags, facts, timeline, actions |
| `Reports.build` | 106 | crowd figures, incident figures, alert counts |
| `AutoRules.followThrough` | 102 | not arrived (reminder, then backup), auto-close, long waits |
| `FxApp.areas`, `overview`, `refreshOverview` | 98, 94, 88 | table / chart / form; tiles / floor plan / charts |
| `CrowdMonitor.loadVenue`, `tick` | 94, 87 | reset, areas, links, categories, name checks; supervision, acknowledgements, archive |
| `CrowdMonitor.buildEvacuationPlan` | 108 | class `EvacuationPlanner` |

## How each change was checked

Every change was compared against the jar from before it, never just "the tests pass".

| Change | Safety net | Result |
|---|---|---|
| Formatting every file | Bytecode of every class compared before and after | All 127 classes identical |
| `TestRunner` split | The suite's whole output compared line by line | The same, apart from timings and hash codes |
| HTTP API (`ApiServer`, `ApiViews`, `AccountsApi`, `ApiExtras`, `Json`) | `testing/refactor/api_check.py`: the old jar twice (as a control) and the new jar answer the same requests | 0 differences on every run (about 1,500 requests a seed) |
| Account and data-protection endpoints | `testing/refactor/accounts_check.py`: an administrator signs in with two-step sign-in and uses every account command | 28 of 28 answers the same; the alerts list (clock-driven in api_check) compared separately, the same |
| `CrowdMonitor`, `EvacuationPlanner`, `AutoRules`, `Reports` | `testing/refactor/MonitorCheck.java`: old and new jars in separate class loaders, on a clock the check moves, through two simulated hours of events on 4 venues; plans, routes, handover and monthly reports, and 40 venue files per round with one fault each | 45,030 answers over 3 seeds, **0 differences**. It caught a real slip during the evacuation move (a lost clear time) |
| `VenueProfile.parse` | `testing/refactor/RefactorCheck.java`: 20,004 generated venue files, accepted or refused with the same message | 40,008 files, 0 differences |
| Desktop console (`FxApp`, `VenueMap`) | `testing/refactor/FxSmoke.java` under a virtual display: all 10 screens, the incident drawer, an evacuation, a lost child reported and found | Same scene graphs on 16 screens; pictures identical apart from the clock and the pulsing glow |
| `App.headless` | Server, drill and drill-with-script started from both jars, console output compared | The same |
| Everything | 190-case suite, 59 JUnit tests, GitHub CI on Ubuntu and Windows | All pass |

Each checker was first run with the old jar on both sides (it must find nothing), and then against a
deliberate fault (it must find it): the API checker gave 126 differences for one changed character,
MonitorCheck 559 for one changed comparison in the follow-up rules.

`.git-blame-ignore-revs` lists the formatting commit. Run
`git config blame.ignoreRevsFile .git-blame-ignore-revs` and `git blame` shows who really wrote each
line.

## What would raise it further

1. **`CrowdMonitor` as several classes.** Its methods are short now, but it still holds every kind of
   state behind one lock. Lost persons and gate counts could follow `EvacuationPlanner` out, with
   MonitorCheck as the safety net.
2. **`FxApp` as one class per screen.** The smoke test makes this safe to try; the screens share a lot of
   state (the selected incident, the officer field), which has to be passed in first.
3. **Reports in one JSON style.** `Reports.json` still quotes text its own way (it drops control
   characters where the API escapes them), so moving it to `Json` would change its output slightly; that
   is a decision, not a refactor.
