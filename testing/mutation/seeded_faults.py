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
    # the faults fixed in round 11 of CODE-QUALITY.md, put back one by one
    ("S13", "crowdwatch/net/StandbyLink.java", "return until != 0 && !anyway && System.nanoTime() - until >= 0;", "return false;",
     "the old main server takes changes after its lease has run out"),
    ("S14", "crowdwatch/net/ApiServer.java", "a = c.post() && refusedWhilePaused(c) ? null : callMonitor(c);", "a = callMonitor(c);",
     "a change that had to wait is taken although the time ran out meanwhile"),
    ("S15", "crowdwatch/net/Standby.java", "if (!handover && witness != null && System.nanoTime() - promisedUntil < 0)", "if (false)",
     "the standby takes over although it promised not to yet"),
    ("S16", "crowdwatch/core/Outbox.java", "else if (System.nanoTime() - i.posted > nanos(GIVE_UP_MINUTES * 60)) giveUp(i, problem);\n            else {",
     "else if (i.tries > 0) giveUp(i, problem);\n            else {", "an SOS text is tried only once"),
    ("S17", "crowdwatch/core/Outbox.java", "return running < (r == Rank.SOS ? all() : Math.max(1, r == Rank.ORDER ? all() - 1 : all() / 2));", "return running < all();",
     "ordinary messages may hold every line while an SOS waits"),
    ("S18", "crowdwatch/core/Proposals.java", "        Proposal p = find(zone);\n        if (p == null) {\n            p = new Proposal(", "        Proposal p = find(zone);\n        if (p == null) {\n            open.clear();\n            p = new Proposal(",
     "a second alarm replaces the proposal of the first"),
    ("S19", "crowdwatch/net/Accounts.java", "if (step > u.usedStep) {", "if (step > 0) {",
     "an authenticator code works twice"),
    ("S20", "crowdwatch/net/AccountsFile.java", "if (sealed && !text.substring(end + END.length()).trim().equals(checksum(text.substring(0, end))))", "if (false)",
     "a damaged accounts file is taken as it is"),
    ("S21", "crowdwatch/net/VisitorReports.java", "if (mine[1] < (known ? PER_PHONE : NO_COOKIE)", "if (from[1] < PER_PHONE",
     "all visitors on one Wi-Fi share the limit of one phone"),
    ("S22", "crowdwatch/net/ReplyCache.java", "        if (begun != generation) return;\n", "",
     "a console can get the state from before its own change"),
    ("S23", "crowdwatch/net/ApiServer.java", 'if (c.post() && from != null && !from.equals("same-origin") && !from.equals("none")) {', "if (false) {",
     "a page of another website can send changes"),
    ("S24", "crowdwatch/core/ScheduledEvents.java", "for (int k = -1; k <= 1; k++) {", "for (int k = 0; k <= 0; k++) {",
     "a peak past midnight never starts or ends at midnight"),
    ("S25", "crowdwatch/util/WallTime.java", "if (c.holds(from) && c.holds(to)) return Duration.between(from, to);", "if (true) return Duration.between(from, to);",
     "timers are an hour off when the clocks change"),
    ("S26", "crowdwatch/net/SignIn.java", "if (ApiServer.in(k, PERSONAL)) result = m.hidePersonal(result);", "",
     "names and phone numbers in the audit log"),
    ("S27", "crowdwatch/db/Database.java", "return s == null || s.length() <= max ? s : s.substring(0, max);", "return s;",
     "one text that is too long stops every save"),
    ("S28", "crowdwatch/core/CheckRunner.java", "            check.run();\n        } catch (RuntimeException e) {", "            check.run();\n        } catch (UnsupportedOperationException e) {",
     "a mistake in one automatic check stops all the others"),
    ("S29", "crowdwatch/net/ApiServer.java", "return apiKey == null && !openToAll && (a == null || !a.hasUsers());", "return false;",
     "a server without users and keys is open to the network"),
    ("S30", "crowdwatch/net/SignInGuard.java", "if (l != null || known.search(pair(name, device)) != null) return l;", "if (l != null) return l;",
     "strangers can lock the administrator out"),
    ("S31", "crowdwatch/net/AuditTrail.java", "                if (!k.failing) failed(k, x);\n                return;", "                if (!k.failing) failed(k, x);\n                k.waiting.removeFirst();\n                return;",
     "an audit entry is lost when the disk is full"),
    ("S32", "crowdwatch/gui/VenueChoice.java", "if (code == null) throw", "if (true) throw",
     "a slip of the pen in the venue file, and the server does not start any more"),
    ("S33", "crowdwatch/net/Repeats.java", "            if (e.reply != null) return e.reply;\n", "            if (e.reply != null) break;\n",
     "an SOS whose answer was lost is raised twice"),
    ("S34", "crowdwatch/db/Restore.java", "if (Database.inUse(e)) throw", "if (true) throw",
     "a damaged database cannot be restored"),
    ("S35", "crowdwatch/core/VenueCheck.java", "        known(f[2], i);\n", "",
     "a unit in a misspelled area is left out without a word"),
    ("S36", "crowdwatch/fx/FxApp.java", "        redraw.watch(scene);\n", "",
     "a press in the desktop console does nothing if a sensor reports before the release"),
    ("S37", "crowdwatch/fx/Redraw.java", 'if (looks.equals(part.getProperties().put("looks", looks))) return false;', "",
     "an open incident jumps back to the top while somebody reads it"),
    ("S38", "crowdwatch/net/StandbyLink.java", 'compareKeys(q.search("keys"));', "",
     "nobody is told that the standby was started with other keys"),
    ("S39", "crowdwatch/gui/App.java", "        forgetOldStopRequest(stopRequest(p.code, drill));\n", "",
     "a stop request left over from before stops the new server"),
    ("S40", "crowdwatch/fx/FxApp.java", "        DoubleClicks.leaveOut(scene);\n", "",
     "a double click escalates twice, or presses what was behind the dialog that the first click closed"),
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
