# Load test (JMeter)

`crowdwatch-load.jmx` puts one CrowdWatch server under the traffic of a control room:

| Thread group | Each thread does | Default |
|---|---|---|
| Consoles | GET /api/overview, /api/incidents, /api/alerts, /health, then waits `poll` ms | 40 threads, 2,000 ms |
| Sensors | POST /api/occupancy (random area from `airport-areas.csv`, random count), waits `sensorEvery` ms | 20 threads, 1,000 ms |
| Operators | POST /api/incidents, then POST /api/resolve for it, waits `opThink` ms | 5 threads, 3,000 ms |

Every request sends the control key, so the per-address rate limit (`crowdwatch.rateLimit`, for requests
without a key) does not apply. A request passes when it answers 2xx.

```
java -jar program/CrowdWatch.jar --server airport 8099 loadkey      # in an empty folder
jmeter -n -t testing/load/crowdwatch-load.jmx -Jport=8099 -Jkey=loadkey -Jduration=120 -l run.jtl -e -o report
```

Other properties: `host`, `consoles`, `sensors`, `operators`, `ramp` (s), `duration` (s), `areas` (CSV file).

## Results (2026-12-16, JMeter 5.6.3, server and JMeter on the same 4-CPU Linux machine, Java 21)

| Run | Load | Requests | Throughput | Errors | p50 | p95 | p99 | max |
|---|---|---|---|---|---|---|---|---|
| Control room | defaults, 120 s | 4,742 | 40/s | 0 | 3 ms | 9 ms | 13 ms | 438 ms |
| Stress (round 7) | 100 consoles, 50 sensors, 10 operators, no waits, 60 s | 393,105 | 6,540/s | 0 | 19 ms | 59 ms | 91 ms | 2,474 ms |
| Stress (round 8, after the fix below; autosave every 20 s instead of 60 s) | the same | 399,309 | 6,622/s | 0 | - | 57 ms | 94 ms | 286 ms |

Under stress, reads (p95 41-46 ms) are faster than changes (p95 91 ms). Changes take the monitor's write
lock and run one at a time. JMeter itself used much of the CPU, so the server alone would do better.

**The slow requests of round 7 (up to 2.5-3 s) were the autosave.** All of them were changes, all in
the same second, and that second was the first autosave. A thread dump showed why: every change writes
an audit row, and that write waited for the database lock that a save holds while it writes everything.
Reads never waited. Audit rows now have their own lock (a save never touches the audit table), so a
change no longer waits for a save. Run again with a save every 20 s: the slowest request was 286 ms.
`DatabaseTest.anAuditRowDoesNotWaitForASaveInProgress` holds the save's lock and checks an audit row
still gets written.

## Proposed limits (a proposal: no limits were set for this project)

| What | Proposed limit | Measured |
|---|---|---|
| Control-room load (defaults): every request | p95 ≤ 50 ms, p99 ≤ 200 ms, no errors | 9 ms, 13 ms, 0 |
| Spare capacity | ≥ 1,000 requests/s with p95 ≤ 100 ms and no errors | 6,540/s at 59 ms |
| Slowest single request under stress | ≤ 3 s (an operator still sees the change) | 286 ms (was 2.5 s before the round 8 fix) |

The JMH limits for single operations are in `testing/perf/README.md`.
