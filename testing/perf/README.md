# Microbenchmarks (JMH)

`MonitorBench` measures the operations the server does most often or holds the lock longest for, on the
sample airport (16 areas) and on a generated 400-area grid (20 x 20, exits at the corners, 40 medics):

| Benchmark | What one operation is |
|---|---|
| sensorCount | one sensor count for an area (level, alerts, trend) |
| incidentReportedAndResolved | an incident reported, a unit sent, then resolved |
| crowdAwareRoute | a walking route that avoids crowds (a fresh Dijkstra) |
| minuteOfAutomation | the 15-second check (`tick`), four times |
| evacuationPlan | the evacuation plan for a zone, preview |

```
cd testing/perf && mvn -q package
java -cp "target/benchmarks.jar:../../program/CrowdWatch.jar:../../source/lib/*" org.openjdk.jmh.Main \
  -f 1 -wi 3 -w 2s -i 5 -r 2s -tu us -bm avgt
```

(`CrowdWatch.jar` is a system-scope dependency, so it is not inside `benchmarks.jar` and goes on the class path.)

## Results (2026-12-16, 4-CPU Linux machine, idle, Java 21; mean of 5 x 2 s, ± is the 99.9% interval)

| Benchmark | Airport | 400-area grid | Limit (set in round 9) |
|---|---|---|---|
| sensorCount | 0.24 ± 0.04 µs | 0.42 ± 0.12 µs | ≤ 50 µs |
| incidentReportedAndResolved | 10.0 ± 1.3 µs | 10.5 ± 2.2 µs | ≤ 1 ms |
| crowdAwareRoute | 4.3 ± 0.1 µs | 386 ± 139 µs | ≤ 5 ms |
| minuteOfAutomation | 9.5 ± 2.8 µs | 54 ± 8 µs | ≤ 10 ms |
| evacuationPlan | 98 ± 26 µs | 65 ± 31 ms | ≤ 250 ms on 400 areas |

These limits were a proposal until round 9; they are now set, and `testing/junit/crowdwatch/core/OperationLimitsTest.java`
checks them on every build (each operation warmed up, then timed many times; the mean must stay within its limit). On this
machine the test measures 0.2-0.3 µs, 9-11 µs, 3.5 / 291 µs, 6 / 52 µs and 83 µs / 55 ms: the same as JMH. It also checks
the minute's automation with a very busy day's resolved incidents still in memory (they are archived after a day):
0.3 ms with 5,000 and 3.6 ms with 20,000, against the 10 ms limit. The cost grows with the incidents kept, faster than
linearly above 5,000; that is a known limit, not a problem at any venue's real numbers.

The evacuation plan holds the monitor's write lock while it is made, so its limit matters most. On the
400-area grid it took about 270 ms before this round's change to `EvacuationPlanner`, which now reads
each area once per plan and remembers which links are lifts. The plans are unchanged: the old and new
jars gave identical rows for every sector of six venues at three crowd seeds.
