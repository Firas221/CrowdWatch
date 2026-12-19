"""Hand-made mutation testing: remove one line on purpose, rebuild, and see whether the tests notice.

For each mutant below, the line is deleted from a copy of the source file, only that file is recompiled,
and two test suites run with the mutated classes in front of the real ones:
  - the project's own suite (program/run-tests: 189 cases, TestRunner)
  - the JUnit 5 suite in testing/junit
A mutant is KILLED when at least one suite fails, and SURVIVED when both still pass.
Run testing/run-junit.sh and ./build.sh first.   python3 testing/mutation/line_mutants.py
"""
import os, shutil, subprocess, sys, tempfile, time

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
SRC = os.path.join(ROOT, "source", "src")
T = os.path.join(ROOT, "testing")

# (id, file, the exact line to delete, what deleting it means)
MUTANTS = [
    ("M01", "crowdwatch/core/CrowdMonitor.java", "            if (percent >= thresholds[2]) return CrowdLevel.CRITICAL;",
     "CRITICAL level never reported (a full area shows HIGH)"),
    ("M02", "crowdwatch/core/CrowdMonitor.java", '            if (count < 0) return Result.fail("Occupancy cannot be negative.");',
     "negative people counts accepted"),
    ("M03", "crowdwatch/core/CrowdMonitor.java", "            if (i.category.personalData) {\n                i.details = Incident.ERASED;\n                i.contact = Incident.ERASED;\n            }",
     "personal data kept after a lost-person case is resolved"),
    ("M04", "crowdwatch/core/CrowdMonitor.java", "        if (byDensity.compareTo(next) > 0) next = byDensity; // the more dangerous of the two",
     "density (people per m2) ignored when it is worse than the percentage"),
    ("M05", "crowdwatch/core/CrowdMonitor.java", '            if (c.personalData && (details == null || details.isBlank()))\n                return Result.fail(c.label + " needs a description.");',
     "lost-person report accepted with no description"),
    ("M06", "crowdwatch/core/VenueProfile.java", '        if (p.areas.isEmpty()) throw new IllegalArgumentException("A venue needs at least one area");',
     "a venue with no areas accepted"),
    ("M07", "crowdwatch/net/ApiServer.java", '            ex.getResponseHeaders().set("X-Frame-Options", "DENY");',
     "pages may be framed by other sites (clickjacking)"),
    ("M08", "crowdwatch/net/Accounts.java", "        if (u.failures >= MAX_FAILURES) {\n            u.lockedUntil = now.plusMinutes(LOCK_MINUTES);\n            u.failures = 0;\n        }",
     "no lock after repeated wrong passwords (password guessing)"),
    ("M09", "crowdwatch/ds/Graph.java", "        for (Edge e : adj[i]) if (e.to == j) return false;",
     "duplicate links between two areas allowed"),
    ("M10", "crowdwatch/ds/Queue.java", "                if (cur == rear) rear = prev;",
     "queue loses its rear after removing the last waiting incident"),
    ("M11", "crowdwatch/ds/AVLTree.java", "            if (factor(n.left) < 0) n.left = rotateLeft(n.left);",
     "AVL left-right case not handled (tree can become unbalanced)"),
    ("M12", "crowdwatch/ds/MinHeap.java", "        a[size] = null;",
     "polled item stays referenced in the array (memory only)"),
]

def run(cmd, cwd, timeout=300):
    try:
        p = subprocess.run(cmd, cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=timeout)
        return p.returncode, p.stdout
    except subprocess.TimeoutExpired:   # a mutant that makes the suite hang is caught: it would never pass
        return 124, "TIMEOUT after %d s" % timeout

def evaluate(rel, mutated_source):
    """Compiles one mutated source file and runs both suites with it. Returns (status, killed-by, seconds)."""
    junit = os.path.join(T, "lib", "junit-platform-console-standalone-1.11.3.jar")
    work = tempfile.mkdtemp(prefix="mutant-")
    try:
        src = os.path.join(work, "src", os.path.basename(rel)); os.makedirs(os.path.dirname(src))
        open(src, "w", encoding="utf-8").write(mutated_source)
        out = os.path.join(work, "classes"); os.makedirs(out)
        code, msg = run(["javac", "-nowarn", "--release", "21", "-encoding", "UTF-8", "-cp",
                         os.path.join(T, "build", "main") + ":" + os.path.join(ROOT, "source", "lib", "*"), "-d", out, src], work)
        if code != 0: return "STILLBORN", "does not compile", 0
        t0 = time.time()
        # 1) the project's own suite (189 cases), from program/ like run-tests.sh
        data = os.path.join(ROOT, "program", "crowdwatch-data")
        shutil.rmtree(data, ignore_errors=True)
        code1, out1 = run(["java", "-cp", out + ":CrowdWatch.jar:lib/*", "crowdwatch.test.TestRunner"], os.path.join(ROOT, "program"))
        shutil.rmtree(data, ignore_errors=True)
        fails1, cur = [], None
        for l in out1.split("\n"):
            if l.startswith("TC-"): cur = l.split()[0]
            if l.strip() == "Result:   FAIL" and cur: fails1.append(cur)
        finished = any(l.startswith("TOTAL:") for l in out1.split("\n"))
        # 2) the JUnit 5 suite
        code2, out2 = run(["java", "-jar", junit, "execute", "-cp",
                           out + ":" + os.path.join(T, "build", "main") + ":" + os.path.join(T, "build", "test") + ":" + os.path.join(ROOT, "source", "lib", "*"),
                           "--scan-classpath", os.path.join(T, "build", "test"), "--details=none", "--disable-banner"], T)
        jfail = [l for l in out2.split("\n") if "tests failed" in l]
        jn = int(jfail[0].split("[")[1].split()[0]) if jfail else -1
        by = []
        if fails1: by.append("189-suite: " + ", ".join(fails1[:4]) + (f" (+{len(fails1) - 4} more)" if len(fails1) > 4 else ""))
        elif not finished: by.append("189-suite: " + ("hung (timeout)" if code1 == 124 else "crashed"))
        if jn > 0: by.append(f"JUnit: {jn} failed")
        return ("KILLED" if by else "SURVIVED"), "; ".join(by), round(time.time() - t0)
    finally:
        shutil.rmtree(work, ignore_errors=True)


def main():
    results = []
    for mid, rel, line, meaning in MUTANTS:
        path = os.path.join(SRC, rel)
        # the line (or the block of lines of one statement) is removed whole
        text = open(path, encoding="utf-8").read()
        block = line + "\n"
        hits = [i for i in range(len(text)) if text.startswith(block, i) and (i == 0 or text[i - 1] == "\n")]
        if len(hits) != 1: print(mid, "line not found exactly once:", len(hits)); sys.exit(1)
        at = text[:hits[0]].count("\n")
        status, by, secs = evaluate(rel, text[:hits[0]] + text[hits[0] + len(block):])
        results.append((mid, rel, at + 1, meaning, status, by, secs))
        print(f"{mid} {status:9} {rel.split('/')[-1]}:{at + 1}  {by}", flush=True)
    k = sum(1 for r in results if r[4] == "KILLED"); n = sum(1 for r in results if r[4] != "STILLBORN")
    print(f"\nmutation score: {k}/{n} killed ({100 * k // max(n, 1)}%)")
    with open(os.path.join(T, "build", "line-mutants.tsv"), "w") as f:
        for r in results: f.write("\t".join(map(str, r)) + "\n")


if __name__ == "__main__":
    main()
