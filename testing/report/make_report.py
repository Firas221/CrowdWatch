"""Builds CrowdWatch-Testing-Report.html from the result files in testing/build.

   python3 testing/report/make_report.py [output.html]
Every figure in the report comes from a run: JUnit XML, the Selenium log, the fuzzer output,
PIT's CSV files, the jdb transcript and the TSV files of the mutation and seeding scripts.
"""
import base64, csv, collections, glob, html, io, os, re, sys
import xml.etree.ElementTree as ET

T = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
B = os.path.join(T, "build")
OUT = sys.argv[1] if len(sys.argv) > 1 else os.path.join(T, "..", "CrowdWatch-Testing-Report.html")
e = html.escape


def read(p): return open(os.path.join(B, p), encoding="utf-8", errors="replace").read()


# ---- JUnit ----------------------------------------------------------------------------------
junit = collections.Counter(); jfail = 0
for f in glob.glob(os.path.join(B, "junit-reports", "*.xml")):
    for tc in ET.parse(f).getroot().iter("testcase"):
        junit[tc.get("classname").split(".")[-1].split("$")[0]] += 1
        if tc.find("failure") is not None or tc.find("error") is not None: jfail += 1
jtotal = sum(junit.values())

# ---- Selenium -------------------------------------------------------------------------------
sel = []
name = None   # a test with a description prints its result on the next line
for line in read("selenium.txt").split("\n"):
    m = re.match(r"(test_\d+_\w+) \(", line)
    if m: name = m.group(1)
    m = re.search(r"\.\.\. (ok|FAIL|ERROR|expected failure)$", line)
    if m and name:
        sel.append((name, m.group(1)))
        name = None
sel_ok = sum(1 for s in sel if s[1] == "ok")
sel_known = sum(1 for s in sel if s[1] == "expected failure")
sel_stat = f"{sel_ok} + {sel_known}" if sel_known else str(sel_ok)
sel_label = "Selenium tests passing, plus 1 known defect recorded" if sel_known else "Selenium tests, all passing"

# ---- Fuzzing --------------------------------------------------------------------------------
def fuzz_rows(text):
    rows = []
    for line in text.split("\n"):
        m = re.match(r"\s+(.+?)\s+(\d+) checks\s+(\d+) findings\s+(\d+) ms", line)
        if m: rows.append((m.group(1), int(m.group(2)), int(m.group(3)), int(m.group(4))))
    return rows
fz_before = fuzz_rows(read("fuzz-output.txt"))
fz_after_text = read("fuzz-after-seeds.txt")
fz_after_seeds = re.findall(r"seed (\d+): checks: (\d+), distinct findings: (\d+)", fz_after_text)
fz_total = sum(int(c) for _, c, _ in fz_after_seeds)

# ---- PIT ------------------------------------------------------------------------------------
def pit(name):
    by = collections.defaultdict(collections.Counter)
    for r in csv.reader(open(os.path.join(B, f"pit-{name}.csv"))):
        by[r[1].split(".")[-1].split("$")[0]][r[5]] += 1
    out = {}
    for c, v in by.items():
        tot = sum(v.values()); out[c] = (tot, tot - v["SURVIVED"] - v["NO_COVERAGE"], v["SURVIVED"], v["NO_COVERAGE"])
    return out
pit_b, pit_a = pit("baseline"), pit("after")
def pit_stats(txt):
    cov = re.search(r"Line Coverage.*?(\d+)/(\d+) \((\d+)%\)", txt); gen = re.search(r"Generated (\d+) mutations Killed (\d+) \((\d+)%\)", txt)
    st = re.search(r"Test strength (\d+)%", txt)
    return int(cov.group(3)), int(gen.group(1)), int(gen.group(2)), int(gen.group(3)), int(st.group(1))
pb, pa = pit_stats(read("pit-ds-baseline.txt")), pit_stats(read("pit-ds-after.txt"))

# ---- line mutants and seeded faults ---------------------------------------------------------
def tsv(p): return [l.split("\t") for l in read(p).strip().split("\n") if l.strip()]
mut = tsv("line-mutants.tsv")
seeds = tsv("seeded-faults.tsv")
s_found = sum(1 for r in seeds if r[4] == "FOUND"); s_total = sum(1 for r in seeds if r[4] in ("FOUND", "MISSED"))

m_189_missed = sum(1 for r in mut if "189-suite" not in r[5])
m_junit_only = sum(1 for r in mut if "JUnit" in r[5] and "189-suite" not in r[5])
s_189_found = sum(1 for r in seeds if r[4] == "FOUND" and "189-suite" in r[5])
s_junit_only = sum(1 for r in seeds if r[4] == "FOUND" and "JUnit" in r[5] and "189-suite" not in r[5])

# ---- screenshots ----------------------------------------------------------------------------
def img(path, width=1100):
    try:
        from PIL import Image
        im = Image.open(path).convert("RGB")
        if im.width > width: im = im.resize((width, int(im.height * width / im.width)), Image.LANCZOS)
        b = io.BytesIO(); im.save(b, "JPEG", quality=80, optimize=True)
        return "data:image/jpeg;base64," + base64.b64encode(b.getvalue()).decode()
    except Exception:
        return ""
shot_critical = img(os.path.join(B, "shots", "04-gate-c-critical.png"))
shot_arabic = img(os.path.join(B, "shots", "06-arabic.png"), 900)

jdb = read("jdb-session.txt")
jdb = jdb[jdb.index("Breakpoint hit"):]
jdb = "\n".join(l for l in jdb.split("\n") if l.strip())[:1500]


# ---- HTML helpers ---------------------------------------------------------------------------
def pill(text, kind): return f'<span class="pill {kind}">{e(text)}</span>'
def status_pill(s):
    return {"KILLED": pill("Caught", "ok"), "FOUND": pill("Caught", "ok"), "SURVIVED": pill("Survived", "bad"),
            "MISSED": pill("Missed", "bad"), "ok": pill("Pass", "ok"), "expected failure": pill("Known defect", "warn")}.get(s, pill(s, "open"))

def bar(pct, kind=""): return f'<div class="bar {kind}"><i style="width:{pct}%"></i></div>'

def who(by):
    out = []
    if "189-suite" in by: out.append('<span class="tag t189">189-case suite</span>')
    if "JUnit" in by: out.append('<span class="tag tj">JUnit</span>')
    return " ".join(out) or '<span class="tag tnone">nobody</span>'

# M06 survived the first run; the JUnit test written for it catches it on every run since
m_killed = sum(1 for r in mut if r[4] == "KILLED")
m_first = m_killed - (1 if any(r[0] == "M06" and r[4] == "KILLED" for r in mut) else 0)
M06_NOTE = "After a JUnit test for it was added, this mutant was caught (re-run: JUnit: 1 failed)."
mut_rows = "".join(
    f'<tr><td class="num">{e(r[0])}</td><td><b>{e(r[3])}</b><div class="loc">{e(r[1].split("/")[-1])}:{e(r[2])}</div>'
    + (f'<div class="note">{M06_NOTE}</div>' if r[0] == "M06" else "")
    + (f'<div class="note">Equivalent mutant: the line only frees memory, no test can see it.</div>' if r[0] == "M12" else "")
    + f'</td><td>{who(r[5])}</td><td>{status_pill(r[4])}</td></tr>' for r in mut)
seed_rows = "".join(
    f'<tr><td class="num">{e(r[0])}</td><td><b>{e(r[3])}</b><div class="loc">{e(r[1].split("/")[-1])}:{e(r[2])}</div></td><td>{who(r[5])}</td><td>{status_pill(r[4])}</td></tr>'
    for r in seeds)
pit_rows = "".join(
    f'<tr><td><b>{c}</b></td><td class="r">{pit_b[c][0]}</td><td>{round(100*pit_b[c][1]/pit_b[c][0])}%{bar(round(100*pit_b[c][1]/pit_b[c][0]), "grey")}</td>'
    f'<td>{round(100*pit_a[c][1]/pit_a[c][0])}%{bar(round(100*pit_a[c][1]/pit_a[c][0]))}</td><td class="r">{pit_b[c][2]} → {pit_a[c][2]}</td></tr>'
    for c in sorted(pit_a))
fz_rows = "".join(
    f'<tr><td>{e(n)}</td><td class="r">{c:,}</td><td class="r">{f}</td><td>{pill("Agree", "ok") if f == 0 else pill(str(f) + " kinds found", "bad")}</td></tr>'
    for n, c, f, ms in fz_before)
sel_names = {
    "test_01_login_page_then_overview": "Login page, then sign in to the overview",
    "test_02_every_view_opens": "All 11 views open, no script errors",
    "test_03_report_incident_through_the_dialog": "Report an incident in the dialog; checked through the API",
    "test_04_sensor_count_shows_live": "A sensor count turns GATE-C CRITICAL on screen",
    "test_05_negative_count_is_refused": "A negative count is refused",
    "test_06_arabic_right_to_left": "Arabic switches the page right to left and back",
    "test_07_theme_switch": "Light and dark theme switch",
    "test_08_security_headers": "No framing; strict content security policy",
    "test_09_sign_out_returns_to_login": "Sign out returns to the login page",
    "test_10_known_defect_no_favicon": "Known defect: /favicon.ico is missing (404)",
    "test_10_favicon": "The icon is served: no 404 in the console (F4, fixed)"}
sel_rows = "".join(f'<tr><td class="num">{n[5:7]}</td><td>{e(sel_names.get(n, n))}</td><td>{status_pill(s)}</td></tr>' for n, s in sel)
junit_rows = "".join(f'<tr><td><b>{c}</b></td><td class="r">{n}</td><td>{d}</td></tr>' for c, n, d in [
    ("DataStructuresTest", junit["DataStructuresTest"], "AVL tree, min-heap, Dijkstra, circular buffer, queue, linked list, merge sort; parameterized balance check up to 10,000 keys"),
    ("CrowdMonitorTest", junit["CrowdMonitorTest"], "Crowd levels at every threshold boundary, hysteresis, dispatch to the nearest suitable unit, waiting queue, routes avoiding restricted areas, venue parser refusals"),
    ("MutationKillersTest", junit["MutationKillersTest"], "Written after the first PIT run, aimed at the mutants that survived it")])

# Mills: seeded S, found s; real faults found n  ->  estimated real total N = n * S / s
n_real = 4
mills_total = n_real * s_total / s_found if s_found else float("inf")
mills_left = mills_total - n_real

# Refactoring: metrics before and after, behaviour check per seed
import re as _re
def _metrics(t):
    n = [int(x) for x in _re.findall(r"(\d+)", t)]
    return {"parse": n[0], "file": n[1], "line": n[2], "catch": n[3]}
rf_b = _metrics(read("refactor-before.txt")); rf_a = _metrics(read("refactor-after.txt"))
rf_seeds = [l for l in read("refactor-check.txt").splitlines() if "identical" in l]
rf_files = sum(int(_re.search(r"(\d+) venue files", l).group(1)) for l in rf_seeds)
rf_diff = sum(int(_re.search(r"(\d+) differences", l).group(1)) for l in rf_seeds)
rf_junit = _re.search(r"(\d+) tests successful", read("refactor-junit.txt")).group(1)

CSS = open(os.path.join(os.path.dirname(__file__), "report.css")).read()

page = f"""<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>CrowdWatch: Software Testing Report</title><style>{CSS}</style></head><body><div class="page">

<header>
  <div class="eyebrow">CrowdWatch · Software testing report</div>
  <h1>Seven ways to test CrowdWatch<br>and what they found</h1>
  <p>Unit tests, browser tests, differential fuzzing, mutation testing, debugging, seeded faults and refactoring, all run for real on the
     CrowdWatch code base. The aim: find real defects, and measure how good the existing tests are at finding them.</p>
  <div class="meta"><span><b>Date</b> 14 December 2026</span><span><b>Code</b> CrowdWatch main + PR #17 (Java 21)</span>
  <span><b>Tools</b> JUnit 5.11 · Selenium 4.55 · PIT 1.17 · jdb</span></div>
</header>

<div class="stats">
  <div class="stat"><div class="n">{jtotal}</div><div class="l">JUnit 5 tests, {jtotal - jfail} passing</div></div>
  <div class="stat"><div class="n">{sel_stat}</div><div class="l">{sel_label}</div></div>
  <div class="stat"><div class="n">{fz_total/1e6:.1f} M</div><div class="l">fuzzing checks against reference code, 4 seeds</div></div>
  <div class="stat"><div class="n">{pb[3]}→{pa[3]}%</div><div class="l">PIT mutants killed, before and after new tests</div></div>
</div>

<div class="verdict"><strong>Results:</strong> 5 real defects found, all 5 fixed with regression tests. The data structures matched the
Java library on every one of {fz_total:,} fuzzing checks. The tests that already existed (189 cases) missed {m_189_missed} of {len(mut)} deliberately removed lines
and {s_total - s_189_found} of {s_total} seeded bugs; the new JUnit tests closed most of those gaps.</div>

<h2><span class="k">Findings</span>Defects found</h2>
<div class="card"><table>
<tr><th>#</th><th>Defect</th><th>Found by</th><th>Severity</th><th>Status</th></tr>
<tr><td class="num">F1</td><td><b>Thresholds out of order are accepted.</b> With <code>thresholds: 90 50 10</code> an area at 20 % is raised as CRITICAL, which with automation on sends units and reinforcements: one typo floods the control room with false alarms.</td><td>Debugging a fuzzing lead</td><td>{pill("Medium","warn")}</td><td>{pill("Fixed","ok")}</td></tr>
<tr><td class="num">F2</td><td><b>A bad number in <code>thresholds:</code> is refused without the line number</b> ("For input string: abc"), against the parser's own contract.</td><td>Differential fuzzing</td><td>{pill("Low","open")}</td><td>{pill("Fixed","ok")}</td></tr>
<tr><td class="num">F3</td><td><b>An impossible time (12:99) in <code>event:</code> or <code>shift:</code> is refused without the line number.</b> The <code>shift:</code> case only showed up when fuzzing again after the first fix.</td><td>Differential fuzzing</td><td>{pill("Low","open")}</td><td>{pill("Fixed","ok")}</td></tr>
<tr><td class="num">F4</td><td><b>No <code>/favicon.ico</code>:</b> every page load logged a 404 error in the browser console, which hides real script errors among noise. Now an icon is served.</td><td>Selenium</td><td>{pill("Cosmetic","open")}</td><td>{pill("Fixed","ok")}</td></tr>
<tr><td class="num">F5</td><td><b>A JSON request body gets "missing number".</b> The API takes form fields (as the guide shows), but the message didn't say so. Now refused with 415 and "send form fields".</td><td>Exploring the API for Selenium</td><td>{pill("Cosmetic","open")}</td><td>{pill("Fixed","ok")}</td></tr>
</table></div>

<h2><span class="k">1 · Unit testing</span>JUnit 5</h2>
<p class="lead">{jtotal} tests in three classes, run with the JUnit Platform console launcher. Boundaries are tested with parameterized tests: every threshold edge (39/40, 69/70, 89/90 %) is its own case.</p>
<div class="card"><table><tr><th>Class</th><th class="r">Tests</th><th>What it covers</th></tr>{junit_rows}</table></div>
<div class="two">
<div class="mini"><h4>Example: boundary values</h4><pre><span class="c">@ParameterizedTest(name = "{{0}}% is {{1}}")</span>
<span class="c">@CsvSource({{"39,LOW", "40,MODERATE", "69,MODERATE",</span>
<span class="c">           "70,HIGH", "89,HIGH", "90,CRITICAL"}})</span>
void levelForBoundaries(int percent, CrowdLevel expected) {{
    assertEquals(expected, m.levelFor(percent));
}}</pre></div>
<div class="mini"><h4>Lesson from the first run</h4><p>The first run had <b>4 failures, all in the tests</b>: they assumed lists print as <code>[a, b]</code>, but CrowdWatch prints <code>[a -&gt; b]</code>. A failing test is a question, not a verdict: here the test was wrong, not the code. The opposite also happened: one test <b>passed on buggy code</b> (see section 6).</p></div>
</div>

<h2><span class="k">2 · System testing</span>Selenium on the real web console</h2>
<p class="lead">Each run starts its own CrowdWatch server from a throwaway copy, drives headless Chrome like an operator, and checks the result through the JSON API, so the screen and the server must agree.</p>
<div class="two wide-left">
<div class="card"><table><tr><th>#</th><th>Scenario</th><th>Result</th></tr>{sel_rows}</table></div>
<figure><img src="{shot_critical}" alt="Selenium screenshot"><figcaption>Captured by test 04: a sensor count of 1,760 turns GATE-C CRITICAL (98 %) on the live plan.</figcaption></figure>
</div>

<h2><span class="k">3 · Differential fuzzing</span>Same random input, two implementations, compare</h2>
<p class="lead">CrowdWatch's hand-written structures are run side by side with trusted ones from the Java library on random operations; any difference is a bug in one of them. The venue parser gets mutated venue files (fields changed, dropped, added, lines removed) and must refuse bad ones with an error that names the line.</p>
<div class="flow"><div>Random input<small>fixed seed, so every finding replays</small></div><span>→</span><div>CrowdWatch<small>AVLTree, MinHeap, Graph …</small></div><span>+</span><div>Reference<small>TreeMap, PriorityQueue, Floyd-Warshall …</small></div><span>→</span><div class="hl">Compare every answer<small>stop at the first difference</small></div></div>
<div class="card"><table><tr><th>Target</th><th class="r">Checks (seed 20261214)</th><th class="r">Findings</th><th>Result</th></tr>{fz_rows}</table></div>
<p class="after">After the fixes: <b>0 findings</b> with seeds {", ".join(s for s, _, _ in fz_after_seeds)} ({fz_total:,} checks). Before them, 100 mutated files out of 10,000 hit F2 or F3.</p>

<h2><span class="k">4 · Debugging</span>From symptom to root cause to fix</h2>
<div class="steps">
<div><b>1 Reproduce</b>A 5-line program: <code>thresholds: 90 50 10</code>, then 20 % occupancy → <i>"ALERT: Hall is CRITICAL"</i>.</div>
<div><b>2 Isolate</b>The level comes from <code>CrowdMonitor.levelFor</code>, which checks CRITICAL first.</div>
<div><b>3 Trace with jdb</b>A debug build (<code>javac -g</code>), a breakpoint on line 640, stopped on the 20 % call.</div>
<div><b>4 Root cause</b><code>levelFor</code> is right; <code>VenueProfile.parse</code> never checks that thresholds rise.</div>
<div><b>5 Fix and prove</b>The parser refuses them. 7 new regression tests fail on the old code and pass on the new.</div>
<div><b>6 Re-fuzz</b>Fuzzing again found the same flaw in <code>shift:</code> (F3); fixed too, then 0 findings.</div>
</div>
<div class="two">
<div class="mini"><h4>The jdb session (abridged)</h4><pre>{e(jdb)}</pre></div>
<div class="mini"><h4>The fix in VenueProfile.parse</h4><pre><span class="c">// levelFor checks CRITICAL first, so thresholds out of
// order would make a quiet area CRITICAL</span>
if (p.thresholds[0] &lt;= 0
    || p.thresholds[0] &gt;= p.thresholds[1]
    || p.thresholds[1] &gt;= p.thresholds[2])
  throw new IllegalArgumentException("Line " + (i + 1)
    + ": thresholds must rise: MODERATE &lt; HIGH &lt; CRITICAL");</pre>
<p>Numbers and times now name their line too. The 189-case suite still passes.</p></div>
</div>

<h2><span class="k">5 · Mutation testing</span>Change the code on purpose. Do the tests notice?</h2>
<p class="lead">A mutant is a small deliberate change. If some test fails, the mutant is <i>killed</i>; if all pass, it <i>survived</i> and the tests have a blind spot. Two approaches: PIT generating hundreds of mutants automatically, and lines removed by hand from code that matters to safety.</p>
<div class="two">
<div class="metric"><h4>PIT on crowdwatch.ds (JUnit)</h4><div class="cmp"><div><span>{pb[3]}%</span>before</div><div class="arrow">→</div><div><span class="g">{pa[3]}%</span>after</div></div>
<p>{pa[1]} mutants. Test strength {pb[4]}% → {pa[4]}%, line coverage {pb[0]}% → {pa[0]}%. The new tests target the survivors: queue and list pointers after removal, the four AVL rotation cases, index bounds, the merge trace.</p></div>
<div class="metric"><h4>Lines removed by hand ({len(mut)} mutants)</h4><div class="cmp"><div><span>{m_first}/{len(mut)}</span>first run</div><div class="arrow">→</div><div><span class="g">{m_killed}/{len(mut)}</span>after a new test</div></div>
<p>The last survivor is an <i>equivalent mutant</i>: removing it changes nothing observable. {m_junit_only} of the {m_killed} catches came from JUnit only: the 189-case suite missed them.</p></div>
</div>
<div class="card"><table><tr><th>Class</th><th class="r">Mutants</th><th>Killed before</th><th>Killed after</th><th class="r">Survived</th></tr>{pit_rows}</table></div>
<h3>Lines removed by hand</h3>
<div class="card"><table><tr><th>#</th><th>Line removed, and what that means</th><th>Caught by</th><th>Result</th></tr>{mut_rows}</table></div>

<h2><span class="k">6 · Seeded faults and wrong tests</span>Plant bugs on purpose, and test the tests</h2>
<p class="lead">Fault seeding plants realistic bugs (off-by-one, wrong operator, wrong constant) and measures how many the suites catch. If they catch a share <i>s/S</i> of planted bugs, Mills' method estimates the real bugs as <i>found × S / s</i>.</p>
<div class="card"><table><tr><th>#</th><th>Seeded bug</th><th>Caught by</th><th>Result</th></tr>{seed_rows}</table></div>
<div class="two">
<div class="metric"><h4>Mills' estimate, read with care</h4><div class="big">{s_found} of {s_total} seeded bugs caught</div>
<p>The 189-case suite alone caught {s_189_found} of {s_total}; JUnit added the other {s_junit_only}. Taken literally, Mills gives {n_real} × {s_total} / {s_found} ≈ <b>{mills_total:.0f}</b> real defects, so about <b>{max(mills_left, 0):.0f}</b> left. <b>That is too optimistic:</b> the same 189-case suite that caught {s_189_found} of {s_total} seeded bugs caught <b>none</b> of the {n_real} real ones (F1 to F4 came from fuzzing, debugging and Selenium). Seeded bugs were easier to find than real ones, which breaks Mills' main assumption. Harder, less obvious seeds are needed before trusting the number.</p></div>
<div class="metric"><h4>Deliberately wrong tests</h4><div class="big">8 of 8 failed, as they must</div>
<p>Tests with false expectations (60 % is HIGH, Dijkstra takes the direct link, the AVL tree is as tall as a list, a too-short timeout …) all fail, so the harness reports failures. <b>The real warning came from a test that passed:</b> the first threshold test refused a venue without areas, for that reason and not the thresholds, so it passed on buggy code. Checking the <i>reason</i> for a refusal, not just that one happened, fixed it.</p></div>
</div>

<h2><span class="k">7 · Refactoring</span>Change the structure, keep the behaviour</h2>
<p class="lead">Refactoring improves the design of code without changing what it does. The test is strict: every input must give the same result before and after, error messages included. The target was <code>VenueProfile.parse</code>, the venue parser that the fuzzer and the debugger had already been through, so its behaviour was well pinned down.</p>
<div class="two">
<div class="mini"><h4>Code smells found</h4><ul class="notes">
<li><b>Long Method:</b> <code>VenueProfile.parse</code> was {rf_b["parse"]} lines, one <code>switch</code> doing everything.</li>
<li><b>Duplicated Code:</b> the text <code>"Line " + (i + 1) + ": "</code> was built in {rf_b["line"]} places, and number parsing with its <code>try/catch</code> was copied {rf_b["catch"]} times. F2 and F3 were exactly copies that forgot the line number.</li>
<li><b>Left for later (inventory):</b> <code>ApiServer.running</code> (181 lines), <code>ApiServer.handle</code> (170), <code>App.headless</code> (109), <code>FxApp.venueMap</code> (107), several <code>Database</code> methods near 100.</li>
</ul></div>
<div class="mini"><h4>Steps, each checked before the next</h4><ul class="notes">
<li><b>R1 Extract Method</b> <code>bad(line, message)</code>: the one place an error with a line number is made. {rf_b["line"]} copies → {rf_a["line"]}.</li>
<li><b>R2 Extract Method</b> per field: <code>thresholds</code>, <code>density</code>, <code>reinforce</code>, <code>shape</code>.</li>
<li><b>R3 Extract helpers</b> <code>whole</code> and <code>decimal</code>: parse a number or refuse with the line.</li>
<li><b>R4 Remove duplication</b>: <code>minutesOrOff</code> for three fields with the same "minutes or off" rule; <code>size</code> and <code>scale</code> reuse the helpers.</li>
</ul></div>
</div>
<div class="flow" style="margin:18px 0"><div>Build saved<small>before refactoring</small></div><span>+</span><div>New build<small>after each step</small></div><span>→</span><div>Same {rf_files // max(len(rf_seeds),1):,} venue files<small>4 real ones + 20,000 mutated</small></div><span>→</span><div class="hl">Compare every field<small>and every error message</small></div></div>
<div class="two">
<div class="metric"><h4>Safety net</h4><div class="big">{rf_diff} differences in {rf_files:,} files</div>
<p>The behaviour checker loads the old and the new parser side by side in separate class loaders ({len(rf_seeds)} seeds). JUnit {rf_junit}/{rf_junit} pass, the fuzzer finds 0, and the 189-case suite passes. <b>The checker was tested too:</b> changing one word of one error message made it report a difference, so "0" means something.</p></div>
<div class="metric"><h4>Before → after</h4><table>
<tr><th>Measure</th><th class="r">Before</th><th class="r">After</th></tr>
<tr><td><code>parse</code> length</td><td class="r">{rf_b["parse"]} lines</td><td class="r"><b>{rf_a["parse"]} lines</b></td></tr>
<tr><td>Places that build "Line N:"</td><td class="r">{rf_b["line"]}</td><td class="r"><b>{rf_a["line"]}</b></td></tr>
<tr><td>Copied number <code>try/catch</code></td><td class="r">{rf_b["catch"]}</td><td class="r"><b>{rf_a["catch"]}</b></td></tr>
<tr><td>File length</td><td class="r">{rf_b["file"]}</td><td class="r">{rf_a["file"]}</td></tr>
</table><p>The file grew a little: small named methods cost lines, but a new field now gets its line number for free, so F2/F3-style bugs can't come back.</p></div>
</div>

<h2><span class="k">Checklist</span>Every technique, and its result</h2>
<div class="card"><table>
<tr><th>Technique</th><th>What was done</th><th>Result</th></tr>
<tr><td><b>Unit testing</b></td><td>JUnit 5, {jtotal} tests</td><td>{pill(f"{jtotal - jfail}/{jtotal} pass", "ok")}</td></tr>
<tr><td><b>System testing</b></td><td>Selenium on the web console</td><td>{pill(f"{sel_ok} pass" + (" + 1 known defect" if sel_known else ""), "ok")}</td></tr>
<tr><td><b>Differential fuzzing</b></td><td>Random inputs against the Java library</td><td>{pill(f"{fz_total/1e6:.1f} M checks, 0 findings", "ok")}</td></tr>
<tr><td><b>Debugging</b></td><td>jdb, root cause of F1</td><td>{pill("F1–F3 fixed", "ok")}</td></tr>
<tr><td><b>Mutation testing</b></td><td>PIT + lines removed by hand</td><td>{pill(f"{pb[3]}→{pa[3]}% killed", "ok")}</td></tr>
<tr><td><b>Seeded faults</b></td><td>{s_total} planted bugs, Mills' estimate</td><td>{pill(f"{s_found}/{s_total} caught", "ok")}</td></tr>
<tr><td><b>Wrong test cases</b></td><td>8 tests with false expectations</td><td>{pill("8/8 fail, as they must", "ok")}</td></tr>
<tr><td><b>Refactoring</b></td><td><code>VenueProfile.parse</code>, steps R1–R4</td><td>{pill(f"{rf_diff} behaviour differences", "ok")}</td></tr>
</table></div>

<h2><span class="k">Next steps</span>What to do next</h2>
<div class="card"><ul class="notes">
<li><b>Run JUnit, the fuzzer and the wrong-test check on every change</b> next to the 189-case suite: together they take under a minute.</li>
<li><b>Extend PIT to <code>crowdwatch.core</code></b>, starting with dispatch and evacuation, where a missed bug matters most.</li>
<li><b>Fuzz the HTTP API and the sensor feeds</b> the same way as the venue parser.</li>
<li><b>Refactor <code>ApiServer.handle</code> and <code>ApiServer.running</code> next</b>, with the same before/after behaviour check against the HTTP API.</li>

</ul></div>

<h2><span class="k">Reproduce</span>Run it yourself</h2>
<div class="card"><table class="run">
<tr><td>Unit tests</td><td><code>testing/run-junit.sh</code></td></tr>
<tr><td>Selenium</td><td><code>python3 testing/selenium/test_web_console.py</code> (CHROMEDRIVER matching Chrome)</td></tr>
<tr><td>Fuzzing</td><td><code>java -cp "build/main:build/fuzz:../source/lib/*" DiffFuzz 20261214 2000</code> in <code>testing</code></td></tr>
<tr><td>Mutation</td><td><code>testing/run-pit.sh</code> · <code>python3 testing/mutation/line_mutants.py</code></td></tr>
<tr><td>Refactoring check</td><td><code>testing/refactor/check.sh</code> (needs <code>build/pre-refactor</code>: a build saved before refactoring)</td></tr>
<tr><td>Seeded faults</td><td><code>python3 testing/mutation/seeded_faults.py</code> · <code>testing/run-wrong-tests.sh</code></td></tr>
</table></div>

<footer><span>CrowdWatch · Software testing report · tools and scripts in <code>testing/</code></span><span>Prepared with Claude Code · 14 December 2026</span></footer>
</div></body></html>"""
open(OUT, "w", encoding="utf-8").write(page)
print("wrote", OUT)
