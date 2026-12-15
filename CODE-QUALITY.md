# CrowdWatch code quality

Rated on 15 December 2026, on `main` after PR #17. The figures come from the code itself (19,000 lines of
Java in `source/src`), not from impressions.

## Rating: 6.5 out of 10. Good code, too dense in places

| Area | Score | Why |
|---|---|---|
| Correctness and tests | 8 | The 189-case suite, 59 JUnit tests, differential fuzzing and mutation testing all pass. The real defects found were small (see `CrowdWatch-Testing-Report.html`). |
| Naming and comments | 8 | Clear names in the operator's language (area, unit, incident, handover). About 18% of lines are comments, and most explain *why*. |
| Structure | 5 | The packages are sensible (`ds`, `core`, `net`, `db`, `fx`, `feed`), but there are four very large classes: `CrowdMonitor` (2,180 lines), `FxApp` (2,036), `ApiServer` (1,384 before this change) and `TestRunner` (3,019, almost all of it one `main` method). |
| Density | 5 | **Yes, it is tightly packed.** 10% of lines are longer than 120 characters, and about 230 lines on main hold 3 or more statements, such as `if (...) { send(...); return; }` on one line. Packing is worst in `net` and `fx`. The core logic and the data structures read well. |
| Duplication | 6 | JSON is built by hand with `StringBuilder` in many places, and the same check-then-send-error pattern repeats. Fixed in the venue parser (23 copies down to 1) and in the request handler. |

## Longest methods

| Method | Lines on main | Now |
|---|---|---|
| `TestRunner.main` | 2,905 | 2,905 (test code: the next candidate to split into groups) |
| `ApiServer.handle` | **171** | **14** (this change) |
| `VenueProfile.parse` | 170 | 131 (earlier refactor) |
| `App.headless` | 110 | 110 |
| `FxApp.venueMap` | 108 | 108 |
| `Database.load` | 105 | 105 |
| `CrowdMonitor.buildEvacuationPlan` | 87 | 87 |

Methods over 100 lines: 7 → 6. Over 60 lines: 17 → 16.

## What was cleaned up: `ApiServer.handle`

Every HTTP request passes through this method. It was 171 dense lines: reading, sign-in, permissions,
pages, the extras, the map, the cache, a 40-case switch and the reply, all in one place. It is now a
14-line pipeline of named steps, each of which either answers or passes the request on:

```java
Call c = readRequest(ex);                                  // parameters, form body, key; 400 / 413
if (c == null || refusedBeforeSignIn(c)) return;           // rate limit, standby, paused server
c.who = c.control ? SYSTEM : identify(c.acc, ex, c.given);
extras.requests.incrementAndGet();
if (refusedAccess(c) || servedOutsideMonitor(c)) return;   // 401 / 403; pages, extras, map, cache
answerFromMonitor(c);                                      // under the lock: callMonitor, then reply
```

The single switch of over 40 cases that set three variables per case is now two switches with one job each:
`change()` returns the monitor's `Result` for the 22 changes, and `callMonitor()` returns the answer for
the reads. The content types are named constants. The order of every check is unchanged.

## How behaviour was checked

`testing/refactor/api_check.py` starts the jar from before the change and the new jar side by side,
sends both the same requests in step, and compares the status, the headers that matter (type,
redirect, download name, cache, framing, content security policy) and the body:

- A fixed opening covers the main operator flow: sign in, a sensor count, an incident, on scene,
  resolved, a dashboard redirect, evacuation. It also covers the refusals: a key in the address, no
  key, a wrong key, a key in the form body, and a body over the size limit.
- It then sends 3,000 random requests per seed, spread over every endpoint, with random parameters
  and callers.
- Result: **18,096 requests over 6 seeds, 0 differences.** Every status class came up: 200, 303,
  400, 401, 404, 413, 422 and 429.
- **The checker itself was tested.** Changing one character in one error message produced 126
  differences, so it would have caught a real change. A changed rate-limit message was *not* caught,
  because the check never triggers the rate limiter. That path has the same code as before but is
  not covered by this check.
- A few endpoints (`/api/report`, `/api/alerts`, `/api/handover`, `/metrics`, `/api/replay`) change
  with the background clock: running the old jar against itself differs there and nowhere else. For
  these, only the status and headers are compared.
- The 189-case suite passed. JUnit passed 59 of 59. Selenium passed 9 tests plus the 1 known defect.

## Next, in order of value

1. Split `TestRunner.main` into one method per group, so a failure names its group.
2. `App.headless` and `Database.load`: the same kind of step-by-step split, checked with the
   restore and handover tests.
3. A small JSON writer, to replace hand-built `StringBuilder` JSON in `net`.
4. Unpack the one-line `if (...) { ...; return; }` blocks in `net` and `fx` when those files are next
   touched, not in one big reformat. A big reformat would hide real changes in the history.
