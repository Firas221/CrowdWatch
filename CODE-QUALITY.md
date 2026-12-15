# CrowdWatch code quality

First rated on 15 December 2026 on `main` after PR #17 (6.5 out of 10), then cleaned up on the branch
`claude/ecstatic-planck-6r4y3j`. The figures come from the code itself (about 26,500 lines of Java in
`source/src` after formatting), not from impressions. Method lengths are measured from the compiled
line tables, on both versions formatted the same way, so they compare fairly.

## Rating: 7.5 out of 10 (was 6.5)

| Area | Before | Now | What changed |
|---|---|---|---|
| Correctness and tests | 8 | **9** | All 5 defects the testing found are fixed with regression tests. The suite has 190 cases, Selenium passes 10 of 10 with no browser-console errors, and there is a new behaviour checker for the HTTP API. |
| Naming and comments | 8 | **8** | Unchanged: clear names in the operator's language, and comments that explain *why*. Every new method has one. |
| Structure | 5 | **6.5** | `TestRunner.main` (4,466 lines) is now 48 named parts and scenarios; the longest is 459 lines. `ApiServer` is split into three classes: `ApiServer`, `ApiViews` and `AccountsApi`. Still weak: `CrowdMonitor` (2,967 lines) and `FxApp` (2,836 lines) are each still one class. |
| Density | 5 | **8.5** | The whole code base is formatted to one standard (palantir-java-format, 120 columns). Lines over 120 characters: 10% → 1% (what remains are long text strings, deliberately not split). Lines with 3 or more statements: 229 → 82. |
| Duplication | 6 | **7** | One helper each now replaces the copies in the venue parser (23 → 1), `Database.load` (11 query-and-loop blocks → 1 `eachRow`), the standby peer address, and the accounts change replies. JSON is still built by hand in many places. |

## Long methods (production code)

| | On main | Now |
|---|---|---|
| Methods over 100 lines | 14 | **9** |
| Methods over 80 lines | 20 | **15** |
| Methods over 50 lines | 48 | **45** |
| Longest test method | 4,467 (`TestRunner.main`) | **459** |

Split on this branch:

| Method | Lines before | Now |
|---|---|---|
| `ApiServer.handle` | 450 | a 14-line pipeline of named steps |
| `ApiServer.accountsEndpoint` | 156 | `AccountsApi`: one method per endpoint |
| `Database.load` | 150 | 20 lines, plus one method per table |
| `App.headless` | 177 | 112, plus six named steps |
| `ApiServer.standbyEndpoint` | 111 | 20 lines, plus one method per standby request |
| `CrowdMonitor.buildEvacuationPlan` | 108 | 20 lines, plus three steps |
| `VenueProfile.parse` | 170 | 148 (earlier refactor) |

Still over 100 lines: `VenueProfile.parse` (148), `FxApp.venueMap` (145), `AutoRules.handoverReport`
(128), `FxApp.emergency` (121), `FxApp.refreshEmergency` (116), `App.headless` (112),
`FxApp.refreshDrawer` (111), `Reports.build` (106) and `AutoRules.followThrough` (102).

## How each change was checked

| Change | Safety net | Result |
|---|---|---|
| Formatting every file | Every class compiled before and after, and the bytecode compared (`javap -c -p -constants`) | All 127 classes byte-for-byte identical |
| `TestRunner` split | The full output of the suite compared line by line | The same, apart from timings, throughput figures and hash codes |
| `ApiServer`, `ApiViews`, `AccountsApi`, standby | `testing/refactor/api_check.py`: the old jar twice, as a control, and the new jar, answering the same requests | 9,051 requests over 3 seeds, **0 differences** |
| `App.headless` | Server, drill and drill-with-script started from both jars, with the console output compared | The same |
| `Database.load`, evacuation plan | The 189-case suite: save and load round trips, evacuation planning with capacities and split crowds | All pass |
| Everything | 190-case suite, JUnit, Selenium, GitHub CI on Ubuntu and Windows | All pass |

The API checker was tested on itself: changing one character of one error message gave 126
differences. Two things kept it honest:

- **Automation is switched off at the start.** Background rules move units at moments that differ
  between servers.
- **A second old copy runs as a control.** Where the two old copies disagree, the request says
  nothing about the code and is not counted: 3 of 9,051 requests.

Endpoints whose body follows the clock (reports, alerts, handover, metrics, replay) are compared on
status and headers only.

`.git-blame-ignore-revs` lists the formatting commit. Run
`git config blame.ignoreRevsFile .git-blame-ignore-revs` and `git blame` shows who really wrote each
line.

## What would raise it further

1. **Split `CrowdMonitor`** (2,967 lines): evacuation, lost persons and shifts are natural classes of
   their own. The 190-case suite is a good safety net here.
2. **Split `FxApp`** (2,836 lines) into one class per screen. First add a JavaFX smoke test that opens
   every screen, because the desktop windows have no automated tests today.
3. **A small JSON writer** to replace the hand-built `StringBuilder` JSON in `net`.
4. **The remaining long methods** listed above, starting with `AutoRules.handoverReport` and
   `Reports.build`.
