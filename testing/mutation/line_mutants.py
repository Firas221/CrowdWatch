"""Hand-made mutation testing: remove one line on purpose, rebuild, and see whether the tests notice.

For each mutant below, the line is deleted from a copy of the source file, that file is recompiled, and the tests run
with the mutated class in front of the real one. (Java copies a constant into every class that uses it, so a change to
one means compiling everything again, the tests too: a test that only repeats the constant must not count.)
  1. the JUnit tests of the packages that use the class;
  2. if those notice nothing, all the other JUnit tests and the evidence suite (program/run-tests, 190 cases).
A mutant is KILLED when a test fails, and SURVIVED when all of them still pass. The first run of all is a control: the
program without a change must survive, otherwise every "killed" would mean nothing.
Everything runs in throwaway folders; the program folder and its data are not touched.

Run testing/run-junit.sh first (it compiles).   python3 testing/mutation/line_mutants.py [M01 M02 ...]
  --check   only looks whether every line to delete is still where it was (CI does this on every push)
  -j 3      how many mutants at a time
"""
import glob, os, re, shutil, subprocess, sys, tempfile, time
from concurrent.futures import ThreadPoolExecutor

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
SRC = os.path.join(ROOT, "source", "src")
T = os.path.join(ROOT, "testing")

# (id, file, the exact line to delete, what deleting it means)
MUTANTS = [
    ("M01", "crowdwatch/core/CrowdLevels.java", "        if (percent >= thresholds[2]) return CrowdLevel.CRITICAL;",
     "CRITICAL level never reported (a full area shows HIGH)"),
    ("M02", "crowdwatch/core/Occupancy.java", '        if (count < 0) return Result.fail("Occupancy cannot be negative.");',
     "negative people counts accepted"),
    ("M03", "crowdwatch/core/Dispatch.java", "        if (i.category.personalData) m.personal.forgetClosed(i);",
     "personal data kept after a lost-person case is resolved"),
    ("M04", "crowdwatch/core/CrowdLevels.java", "        if (byDensity.compareTo(next) > 0) next = byDensity; // the more dangerous of the two",
     "density (people per m2) ignored when it is worse than the percentage"),
    ("M05", "crowdwatch/core/CrowdMonitor.java", '            if (c.personalData && (details == null || details.isBlank()))\n                return Result.fail(c.label + " needs a description.");',
     "lost-person report accepted with no description"),
    ("M06", "crowdwatch/core/VenueProfile.java", '        if (p.areas.isEmpty()) throw new IllegalArgumentException("A venue needs at least one area");',
     "a venue with no areas accepted"),
    ("M07", "crowdwatch/net/ApiServer.java", '            ex.getResponseHeaders().set("X-Frame-Options", "DENY");',
     "pages may be framed by other sites (clickjacking)"),
    ("M08", "crowdwatch/net/SignInGuard.java", "        c.until = WallTime.plus(now, Duration.ofMinutes(minutes));",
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


def jars():
    # the JUnit launcher does not expand "*" in its class path; JavaFX, and its headless screen, for the desktop console
    places = [(ROOT, "source", "lib", "*.jar"), (ROOT, "program", "lib", "javafx", "linux", "*.jar"), (T, "lib", "openjfx-monocle-*.jar")]
    return ":".join(j for p in places for j in sorted(glob.glob(os.path.join(*p))))


def run(cmd, cwd, timeout=600):
    try:
        env = {k: v for k, v in os.environ.items() if k not in ("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS")}
        p = subprocess.run(cmd, cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=timeout, env=env)
        return p.returncode, p.stdout
    except subprocess.TimeoutExpired:   # a mutant that makes the tests hang is caught: they would never pass
        return 124, "TIMEOUT after %d s" % timeout


# the speed limits judge the computer, and the suite runs on its own below; the program's start and the desktop console take
# long, so their tests run only for faults planted there
LEFT_OUT = ["crowdwatch\\.test\\..*", ".*\\.(Speed|Operation)LimitsTest", "crowdwatch\\.gui\\.Launcher.*", "crowdwatch\\.fx\\..*", "crowdwatch\\.code\\..*"]


def junit(work, out, include, exclude, left_out=LEFT_OUT):
    """Runs JUnit tests with the mutated class first; returns how many ran and the names of those that failed."""
    data = tempfile.mkdtemp(prefix="data-", dir=work)
    cmd = ["java", "-Dcrowdwatch.data=" + data, "-Dderby.stream.error.file=" + os.path.join(data, "derby.log"), "-jar",
           os.path.join(T, "lib", "junit-platform-console-standalone-1.11.3.jar"), "execute", "-cp",
           ":".join([out, os.path.join(T, "build", "main"), os.path.join(T, "build", "suite"), os.path.join(T, "build", "test"), jars()]),
           "--scan-classpath", os.path.join(T, "build", "test"), "--details=summary", "--disable-banner", "--disable-ansi-colors"]
    for x in include: cmd += ["--include-classname", x]
    for x in left_out + exclude: cmd += ["--exclude-classname", x]
    code, text = run(cmd, T)
    if code == 124: return 0, ["hung (timeout)"]
    found = re.search(r"\[\s*(\d+) tests found", text)
    failed = re.findall(r"className = '[\w.]*?(\w+)', methodName = '(\w+)'", text)
    if not found: return 0, ["crashed"]
    return int(found.group(1)), [c + "." + m for c, m in failed]


def suite(work, out):
    """Runs the evidence suite in a fresh copy of the program folder; returns the failed cases."""
    program = os.path.join(work, "program"); os.makedirs(program)
    for f in glob.glob(os.path.join(ROOT, "program", "*")):
        if os.path.isfile(f) and not f.endswith(".jar"): shutil.copy2(f, program)
    shutil.copytree(os.path.join(ROOT, "examples"), os.path.join(work, "examples"))
    code, text = run(["java", "-cp", ":".join([out, os.path.join(T, "build", "main"), os.path.join(T, "build", "suite"), jars()]),
                      "crowdwatch.test.TestRunner"], program)
    if code == 124: return ["hung (timeout)"]
    if "TOTAL:" not in text: return ["crashed"]
    return re.findall(r"^(TC-\d+)(?:(?!^TC-).)*?Result:   FAIL", text, re.M | re.S)


def java_files(*folder):
    return sorted(glob.glob(os.path.join(ROOT, *folder, "**", "*.java"), recursive=True))


def changes_a_constant(rel, mutated_source):
    before = open(os.path.join(SRC, rel), encoding="utf-8").read().splitlines()
    return any("static final" in line for line in set(before) - set(mutated_source.splitlines()))


def evaluate(rel, mutated_source):
    """Compiles one mutated source file and runs the tests with it. Returns (status, killed by, seconds)."""
    work = tempfile.mkdtemp(prefix="mutant-")
    try:
        src = os.path.join(work, "src", os.path.basename(rel)); os.makedirs(os.path.dirname(src))
        open(src, "w", encoding="utf-8").write(mutated_source)
        out = os.path.join(work, "classes")
        shutil.copytree(os.path.join(T, "build", "main"), out)   # all classes: the launcher's tests start programs from this folder
        built = [os.path.join(T, "build", d) for d in ("main", "suite", "test")]
        libs = jars().split(":") + glob.glob(os.path.join(T, "lib", "*.jar"))
        steps = [[src]]
        if changes_a_constant(rel, mutated_source):
            steps = [[src] + [f for f in java_files("source", "src") if f != os.path.join(SRC, rel)],
                     java_files("source", "tests"), java_files("testing", "junit")]
        for files in steps:
            code, msg = run(["javac", "-nowarn", "--release", "21", "-encoding", "UTF-8", "-cp", ":".join([out] + built + libs),
                             "-d", out] + files, work)
            if code != 0: return "STILLBORN", "does not compile: " + msg.strip().split("\n")[0], 0
        t0 = time.time()
        package = rel.split("/")[1]
        near = {"ds": "crowdwatch\\.(ds|core)\\..*", "model": "crowdwatch\\.(model|core)\\..*",
                "util": "crowdwatch\\.(util|core|db)\\..*"}.get(package, "crowdwatch\\." + package + "\\..*")
        n, failed = junit(work, out, [near], [], [x for x in LEFT_OUT if not x.startswith("crowdwatch\\." + package)])
        if failed: return "KILLED", short("JUnit", failed), round(time.time() - t0)
        if n == 0: return "NOT JUDGED", "no test ran", round(time.time() - t0)
        _, failed = junit(work, out, ["crowdwatch\\..*"], [near])
        by = [short("JUnit", failed)] if failed else []
        cases = suite(work, out)
        if cases: by.append(short("suite", cases))
        return ("KILLED" if by else "SURVIVED"), "; ".join(by), round(time.time() - t0)
    finally:
        shutil.rmtree(work, ignore_errors=True)


def short(where, names):
    return f"{where}: " + ", ".join(names[:3]) + (f" (+{len(names) - 3} more)" if len(names) > 3 else "")


def places():
    """The place of each line in its file; ends the program if one is not there exactly once."""
    found, lost = [], []
    for mid, rel, line, meaning in MUTANTS:
        text = open(os.path.join(SRC, rel), encoding="utf-8").read()
        block = line + "\n"   # the line (or the block of lines of one statement) is removed whole
        hits = [i for i in range(len(text)) if text.startswith(block, i) and (i == 0 or text[i - 1] == "\n")]
        if len(hits) != 1: lost.append(f"{mid}: found {len(hits)} times in {rel}: {line.strip()}")
        else: found.append((mid, rel, text[:hits[0]].count("\n") + 1, meaning, text[:hits[0]] + text[hits[0] + len(block):]))
    if lost: sys.exit("\n".join(lost))
    return found


def judge(todo, words, file):
    """Runs the control and the mutants (id, file, line, meaning, mutated text) and prints and keeps the results."""
    ids = [a for a in sys.argv[1:] if re.fullmatch(r"[A-Z]\d+", a)]
    if ids: todo = [t for t in todo if t[0] in ids]
    at_a_time = int(sys.argv[sys.argv.index("-j") + 1]) if "-j" in sys.argv else 2
    if not ids:
        rel = "crowdwatch/core/CrowdLevels.java"
        status, by, secs = evaluate(rel, open(os.path.join(SRC, rel), encoding="utf-8").read())
        print(f"control   {'OK, nothing fails without a change' if status == 'SURVIVED' else 'BROKEN: ' + by}  ({secs} s)", flush=True)
        if status != "SURVIVED": sys.exit("the results would mean nothing")
    results = []
    with ThreadPoolExecutor(at_a_time) as pool:
        jobs = [(t, pool.submit(evaluate, t[1], t[4])) for t in todo]
        for (mid, rel, at, meaning, _), job in jobs:
            status, by, secs = job.result()
            word = words.get(status, status)
            results.append((mid, rel, at, meaning, word, by, secs))
            print(f"{mid} {word:9} {rel.split('/')[-1]}:{at}  {by or meaning}  ({secs} s)", flush=True)
    k = sum(1 for r in results if r[4] == words["KILLED"]); n = len(results)
    print(f"\n{k} of {n} {words['KILLED'].lower()}")
    os.makedirs(os.path.join(T, "build"), exist_ok=True)
    with open(os.path.join(T, "build", file), "w") as f:
        for r in results: f.write("\t".join(map(str, r)) + "\n")


if __name__ == "__main__":
    todo = places()
    if "--check" in sys.argv: print(f"{len(todo)} lines to delete, all where they should be")
    else: judge(todo, {"KILLED": "KILLED", "SURVIVED": "SURVIVED"}, "line-mutants.tsv")
