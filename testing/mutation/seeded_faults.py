"""Fault seeding: plant realistic bugs on purpose and measure how many the test suites catch.

Each seeded fault replaces one piece of code with a plausible mistake (off-by-one, wrong operator, wrong constant, a
check left out). The same judge as line_mutants.py runs, with the same options (--check, -j, S01 S02 ...).
   python3 testing/mutation/seeded_faults.py
"""
import os, sys
sys.path.insert(0, os.path.dirname(__file__))
from line_mutants import SRC, judge

SEEDS = [
    ("S01", "crowdwatch/core/CrowdLevels.java", "if (percent >= thresholds[1]) return CrowdLevel.HIGH;", "if (percent > thresholds[1]) return CrowdLevel.HIGH;",
     "off-by-one: exactly 80 % is not HIGH"),
    ("S02", "crowdwatch/model/Area.java", "(int) Math.round(occupancy * 100.0 / capacity)", "(int) (occupancy * 100.0 / capacity)",
     "percentage truncated instead of rounded"),
    ("S03", "crowdwatch/core/CrowdMonitor.java", "HYSTERESIS_PERCENT = 2;", "HYSTERESIS_PERCENT = 0;",
     "no hysteresis: levels flicker at a threshold"),
    ("S04", "crowdwatch/ds/Graph.java", "int d = p.dist[u] + c;", "int d = c;",
     "Dijkstra forgets the distance already walked"),
    ("S05", "crowdwatch/core/Dispatch.java", "if (score < bestScore) {\n                bestScore = score;\n                best = u;", "if (score <= bestScore) {\n                bestScore = score;\n                best = u;",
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
    ("S11", "crowdwatch/net/SignInGuard.java", "if (c == null || c.until == null || !WallTime.after(c.until, now)) return null;",
     "if (c == null || c.until == null || WallTime.after(c.until, now)) return null;",
     "a locked account can still sign in"),
    ("S12", "crowdwatch/core/VenueProfile.java", "p.thresholds[0] >= p.thresholds[1] || p.thresholds[1] >= p.thresholds[2]",
     "p.thresholds[0] >= p.thresholds[1]", "threshold order check only half done"),
]

def places():
    found, lost = [], []
    for sid, rel, old, new, meaning in SEEDS:
        text = open(os.path.join(SRC, rel), encoding="utf-8").read()
        if text.count(old) != 1: lost.append(f"{sid}: found {text.count(old)} times in {rel}: {old}")
        else: found.append((sid, rel, text[:text.index(old)].count("\n") + 1, meaning, text.replace(old, new)))
    if lost: sys.exit("\n".join(lost))
    return found


if __name__ == "__main__":
    todo = places()
    if "--check" in sys.argv: print(f"{len(todo)} faults to plant, all places found")
    else: judge(todo, {"KILLED": "FOUND", "SURVIVED": "MISSED"}, "seeded-faults.tsv")
