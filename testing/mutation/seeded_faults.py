"""Fault seeding: plant realistic bugs on purpose and measure how many the test suites catch.

Each seeded fault replaces one piece of code with a plausible mistake (off-by-one, wrong operator,
wrong constant). The same judge as line_mutants.py runs: the 189-case suite and the JUnit suite.
Mills' estimate then uses the share of seeded faults caught to estimate the real faults still hidden.
   python3 testing/mutation/seeded_faults.py
"""
import os, sys
sys.path.insert(0, os.path.dirname(__file__))
from line_mutants import SRC, T, evaluate

SEEDS = [
    ("S01", "crowdwatch/core/CrowdMonitor.java", "if (percent >= thresholds[1]) return CrowdLevel.HIGH;", "if (percent > thresholds[1]) return CrowdLevel.HIGH;",
     "off-by-one: exactly 80 % is not HIGH"),
    ("S02", "crowdwatch/model/Area.java", "(int) Math.round(occupancy * 100.0 / capacity)", "(int) (occupancy * 100.0 / capacity)",
     "percentage truncated instead of rounded"),
    ("S03", "crowdwatch/core/CrowdMonitor.java", "HYSTERESIS_PERCENT = 2;", "HYSTERESIS_PERCENT = 0;",
     "no hysteresis: levels flicker at a threshold"),
    ("S04", "crowdwatch/ds/Graph.java", "int d = p.dist[u] + c;", "int d = c;",
     "Dijkstra forgets the distance already walked"),
    ("S05", "crowdwatch/core/CrowdMonitor.java", "if (score < bestScore) {\n                bestScore = score;\n                best = u;", "if (score <= bestScore) {\n                bestScore = score;\n                best = u;",
     "dispatch tie goes to the last unit, not the first"),
    ("S06", "crowdwatch/ds/MergeSort.java", "cmp.compare(a[i], a[j]) <= 0", "cmp.compare(a[i], a[j]) < 0",
     "merge sort no longer stable"),
    ("S07", "crowdwatch/net/Accounts.java", "MAX_FAILURES = 5;", "MAX_FAILURES = 50;",
     "lock only after 50 wrong passwords"),
    ("S08", "crowdwatch/ds/MinHeap.java", "if (l < size && cmp.compare(at(l), at(m)) < 0) m = l;", "if (l < size - 1 && cmp.compare(at(l), at(m)) < 0) m = l;",
     "heap sift-down skips the last child"),
    ("S09", "crowdwatch/ds/CircularBuffer.java", "if (size < a.length) a[(start + size++) % a.length] = value;", "if (size <= a.length) a[(start + size++) % a.length] = value;",
     "ring buffer overfills instead of dropping the oldest reading"),
    ("S10", "crowdwatch/core/CrowdMonitor.java", 'Result tooLong = tooLong("Details", details, 400);', 'Result tooLong = tooLong("Details", details, 4000);',
     "incident details longer than the database column accepted"),
    ("S11", "crowdwatch/net/Accounts.java",
     '        if (u.lockedUntil != null && now.isBefore(u.lockedUntil)) {\n            record(now, u.name, u.role.name(), action, "locked after "',
     '        if (u.lockedUntil != null && now.isAfter(u.lockedUntil)) {\n            record(now, u.name, u.role.name(), action, "locked after "',
     "a locked account can still sign in"),
    ("S12", "crowdwatch/core/VenueProfile.java", "p.thresholds[0] >= p.thresholds[1] || p.thresholds[1] >= p.thresholds[2]",
     "p.thresholds[0] >= p.thresholds[1]", "threshold order check only half done"),
]

def main():
    rows = []
    for sid, rel, old, new, meaning in SEEDS:
        text = open(os.path.join(SRC, rel), encoding="utf-8").read()
        if text.count(old) != 1: print(sid, "seed text found", text.count(old), "times"); sys.exit(1)
        line = text[:text.index(old)].count("\n") + 1
        status, by, secs = evaluate(rel, text.replace(old, new))
        rows.append((sid, rel, line, meaning, "FOUND" if status == "KILLED" else ("MISSED" if status == "SURVIVED" else status), by, secs))
        print(f"{sid} {rows[-1][4]:7} {rel.split('/')[-1]}:{line}  {by}", flush=True)
    S = sum(1 for r in rows if r[4] in ("FOUND", "MISSED")); s = sum(1 for r in rows if r[4] == "FOUND")
    print(f"\nseeded faults found: {s}/{S} ({100 * s // max(S, 1)}%)")
    with open(os.path.join(T, "build", "seeded-faults.tsv"), "w") as f:
        for r in rows: f.write("\t".join(map(str, r)) + "\n")

if __name__ == "__main__":
    main()
