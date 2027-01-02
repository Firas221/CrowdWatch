"""Faults planted in the web pages: does the browser test that was written for each of them notice?

One fault at a time goes into a copy of the project, which is built and started; the test named beside it must fail. The same
tests run first without a fault and must pass. CHROME and CHROMEDRIVER as for testing/selenium/test_web_console.py.
   python3 testing/mutation/web_faults.py [W01 W02 ...] [-j 3]
   python3 testing/mutation/web_faults.py --check      only looks whether every place is still there
"""
import os, re, shutil, subprocess, sys, tempfile
from concurrent.futures import ThreadPoolExecutor

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
SUITE = "testing/selenium/test_web_console.py"
SRC = "source/src/crowdwatch/net/"
SCOUT, PAGE, NET, CONSOLE = SRC + "web/scout.js", SRC + "ScoutPage.java", SRC + "web/net.js", SRC + "web/console.js"

FAULTS = [
    ("W01", 32, PAGE, "#bar{position:sticky;bottom:var(--under,0px);", "#bar{", "SOS and Acknowledge scroll away"),
    ("W02", 33, SCOUT, "  if (performance.now() - sosPressed < 3000) return;   // hammered on: it is on its way\n", "  if (!confirm('Send SOS?')) return;\n",
     "SOS asks with a box that the browser may suppress"),
    ("W03", 33, SCOUT, "  if (performance.now() - sosPressed < 3000) return;   // hammered on: it is on its way\n", "", "hammering on SOS sends several"),
    ("W04", 33, SCOUT, "if (window.CloseWatcher && !closing)", "if (false)", "Back on an Android phone leaves the page"),
    ("W05", 34, SCOUT, "  else if (fresh.length) alarm(true);\n", "", "a message or a broadcast makes no sound"),
    ("W06", 34, SCOUT, "const mark = m => m.time + ' ' + m.kind;", "const mark = m => m.time + m.kind + m.text;", "rings again when personal data is erased"),
    ("W07", 34, SCOUT, "(order ? '<div class=\"srv\" dir=\"auto\">' + esc(order) + '</div>' : '')", "''", "an evacuation without what the unit has to do"),
    ("W08", 35, SCOUT, "show('sound', audio && audio.state !== 'running')", "show('sound', false)", "silent after a reload, without a word"),
    ("W09", 36, SCOUT, "navigator.serviceWorker.register('/scout-offline.js', { scope: '/scout' })", "Promise.resolve()", "gone when it is loaded again without a connection"),
    ("W10", 36, SCOUT, "cwDraw(draw); loadMap(); }", "cwDraw(draw); if (performance.now() < 8000) loadMap(); }", "opened without a connection: no places, no map"),
    ("W11", 37, SRC + "web/help.js", "out.scrollIntoView({block:'nearest'});", "", "a visitor does not see the answer"),
    ("W12", 38, SCOUT, "if (e.written !== text) e.textContent", "e.textContent", "a long press does nothing in Safari"),
    ("W13", 38, PAGE, "#bar button,#ask button{touch-action:none}\n", "", "a finger that slips on SOS scrolls the page"),
    ("W14", 38, NET, "button(document.elementFromPoint(e.clientX, e.clientY)) !== it.on", "pressable(e) !== it.on", "sliding off a button presses it"),
    ("W15", 39, NET, "      if (it.clicked || !it.on.isConnected) return;\n", "      return;\n", "a press counts only if the browser sends a click"),
    ("W16", 40, SRC + "web/classic.js", "cwSure(b,'Press again: evacuate '+v('zone'))", "confirm('Evacuate?')", "the simple console cannot start an evacuation"),
    ("W17", 40, SRC + "web/console.js", "    S.sure = then;\n", "    if (!confirm(title)) return;\n    S.sure = then;\n", "nothing can be erased from the console"),
    ("W18", 41, SRC + "ApiExtras.java", 'who != null && who.role == null || "unit".equals(q.search("from"))', "who != null && who.role == null",
     "a scout's message comes back to the scout"),
    ("W19", 41, SCOUT, "if (e.key === 'Enter' && e.target.tagName === 'INPUT') start();", "", "Go on the phone's keyboard does nothing"),
    ("W20", 42, SCOUT, "(covered > 80 ? Math.round(covered) : 0)", "0", "an iPhone's keyboard covers SEND SOS"),
    ("W21", 43, CONSOLE, "Nobody is led through: ", "", "the console does not say where nobody is led through"),
    ("W22", 44, CONSOLE, "pill('CRITICAL', 'NO WAY OUT')", "pill('CRITICAL', 'NONE')", "in Arabic, people without a way out are in \"no danger\""),
    ("W23", 45, CONSOLE, "'<option value=\"\">Choose a unit</option>' + units", "units", "whoever presses Reassign too early sends the first unit into the fire"),
    ("W24", 46, CONSOLE, "return (id ? '' : '<option value=\"\">Choose the place</option>') + S.venue", "return S.venue", "SOS goes to the first area of the list"),
    ("W25", 46, SRC + "web/help.js", " if(!area.value){ask(area,'Choose where you are.');return;}\n", "", "a visitor's report without a place is not sent, and nothing says why"),
    ("W26", 47, SRC + "HelpPage.java", "leave == null ? \"\" :", "true ? \"\" :", "a visitor in an area that is being evacuated reads nothing of it"),
    ("W27", 48, SCOUT, "show('blocked', u.dangers.length && !u.order);", "show('blocked', false);", "a scout leads visitors through the fire"),
    ("W28", 50, SCOUT, "const stop = t.stop ?", "const stop = false ?", "a scout walks into the fire, and STOP stands at the bottom of the page"),
    ("W29", 50, SCOUT, "else if (performance.now() - lastStop > 10000)", "else if (false)", "STOP is heard once, in a pocket"),
    ("W30", 51, CONSOLE, "if (i.undecided) c.unshift(", "if (false) c.unshift(", "nobody asks whether the scout before the fire goes in"),
    ("W31", "P4", CONSOLE, "    S.timer = setInterval(watch, POLL_MS); watch();\n", "", "a console nobody has touched for half an hour does not show an SOS"),
    ("W32", "P4", CONSOLE, "else if (S.calls && now - S.calls > 15000 &&", "else if (false &&", "an SOS sounds once in an empty control room"),
    ("W33", 52, CONSOLE, "if (i.nobody) c.unshift(", "if (false) c.unshift(", "nobody sees that no unit is sent to somebody in the fire"),
    ("W34", 53, CONSOLE, "zone: S.zone, danger: burns }", "zone: S.zone }", "the officer says where it burns, and the plan leads through it all the same"),
    ("W35", 54, CONSOLE, "one ? one.ifEnded : S.ov.ifEnded, 'End evacuation', function () { act('/api/evacuate/end', { zone: arg, seen: S.seen }, showLivePlan); });",
     "'', '', function () { }); act('/api/evacuate/end', { zone: arg }, showLivePlan);", "one press on the wrong button ends an evacuation"),
    ("W36", 54, SRC + "web/classic.js", "sure(b,'Press again if the danger is over',got.s&&got.s.ifEnded,'/api/evacuate/end',{});",
     "ctl('/api/evacuate/end',{});", "so it does in the simple console"),
    ("W37", 55, NET, "      if (x) ask(x, q[1].question, q[1].seen, q[1].until);\n", "", "the next refresh takes the question away before anybody has read it"),
    ("W38", 55, CONSOLE, "    S.seen = S.ov.dangerState || '';\n", "    S.seen = '';\n", "a second fire ends with the first, unseen"),
    ("W39", 55, SRC + "web/classic.js", "cwSure(b,question,got.s&&got.s.dangerState||'not known')", "cwSure(b,question,'')", "so it does in the simple console"),
    ("W40", 56, SCOUT, ", read: task ? task.sign : ''", "", "a press that arrives late says that STOP was read"),
    ("W41", 57, SCOUT, "if (o.data.photo && took > 3000 && performance.now() - okAt < 9000)", "if (false)", "a photo over a slow connection is tried for ever"),
    ("W42", 33, SCOUT, "const call = u.call ?", "const call = false ?", "whoever called for help does not see whether somebody comes"),
    ("W43", 34, SCOUT, "const saysItself = m => m.kind === 'EVACUATE' || !/^(MESSAGE|BROADCAST)$/.test(m.kind) && /^[A-Z]{2}/.test(m.text);",
     "const saysItself = m => m.text.startsWith(m.kind.replace('_', ' '));", "\"HOLD\" stands in front of the order to let people through again"),
    ("W44", 58, CONSOLE, "    if (head && !$('blade').hidden) $('blade').style.top = Math.max(0, Math.round(head.getBoundingClientRect().bottom)) + 'px';\n", "",
     "an open incident covers SOS and Evacuate"),
    ("W45", 59, SCOUT, "call + stop + goes + warning", "call + stop + warning", "whoever waited before a fire is not told that they may go in now"),
    ("W46", 60, SCOUT, "m.kind === 'LOOKOUT' && /^LOOKOUT/.test(m.text) && !u", "m.kind === 'LOOKOUT' && !u", "a new meeting point is heard, but not shown"),
    ("W49", 59, SCOUT, "sure = go === 'GO IN:' || go && !t.warning;", "sure = go;", "whoever is in the burning place reads that they may go in now"),
    ("W50", 62, CONSOLE, "' + x.id, { headers: auth() }, 5)", "' + x.id, { headers: auth() }, 60)", "what a scout has written is kept back by a photo"),
    ("W48", 63, NET, "return Promise.race([Promise.all(names.map(askFor)), late])", "return Promise.all(names.map(askFor))", "one answer that never arrives keeps the figures and every SOS back"),
    ("W51", 63, CONSOLE, "    if (LOOK.good('ov') && S.missing.indexOf('ov') < 0) { S.ov = S.said; return; }\n", "    S.ov = S.said; if (S.said !== 0) return;\n", "without the overview the console shows nothing"),
    ("W52", 64, NET, "if (r.status >= (p.refusals ? 500 : 400) || !p.fits(x))", "if (!x)", "a fault of the server is taken for an answer, and the page says LIVE"),
    ("W53", 64, CONSOLE, "(LOOK.good(part) ? text : 'Not known: the server has not said it yet.')", "text", "\"No alerts yet\", although nobody knows"),
    ("W54", 65, CONSOLE, "      if (S.token || S.key) { start(); return; }\n", "", "whoever is signed in sees nothing until the server says who they are"),
    ("W55", 66, SRC + "web/classic.js", "function draw(){if(LOOK.gone()){lost();return;}", "function draw(){if(LOOK.missing().length){lost();return;}", "the simple console hides everything behind one fault"),
    ("W56", 67, SCOUT, "    if (reply.status >= 500) throw Object.assign(new Error(), { lost: true });", "", "a phone takes a fault of the server for silence"),
    ("W57", 68, CONSOLE, "unit: unit || null, radio: unit ? '1' : null", "unit: null, radio: null", "whoever called by radio is sent to themselves"),
    ("W58", 69, SCOUT, "  return order && mark(order) !== stored('cwLeave') ? mark(order) : '';\n", "  return '';\n", "the order to get out sounds once and is over"),
    ("W59", 69, SCOUT, "  const order = u.evacuation ? u.order : u.leave;\n", "  const order = u.order;\n", "whoever stands in the smoke reads that it is dangerous, but not what to do"),
    ("W60", 70, SCOUT, "  if (!task || !task.stop) { forTask(", "  if (task) { forTask(", "\"On scene\" in front of the fire asks nothing"),
    ("W61", 64, CONSOLE, "      if (name === 'incidents') listenTo(", "      if (name === 'none') listenTo(", "without the alerts an SOS makes no sound"),
    ("W68", 64, CONSOLE, "      listenTo(name, x.proposals", "      if (!name) listenTo(name, x.proposals", "nor does an evacuation"),
    ("W62", 63, CONSOLE, "      dangerState: 'not known' }", "      dangerState: '' }", "an evacuation can be ended by somebody who cannot see it"),
    ("W63", 72, SRC + "web/boot.js", "      location.reload();\n", "", "a page whose own file never came stays dead until somebody loads it again"),
    ("W64", 72, SCOUT, "window.cwReady = !!(window.cwFetch && ", "window.cwReady = !!(true && ", "a phone's page without its connection to the server counts as complete"),
    ("W65", 72, SRC + "web/help.js", "  if(n===3){", "  if(n===1){", "one lost answer, and a visitor reads that nothing was sent"),
    ("W66", 72, SRC + "web/boot.js", "      putBack();\n", "", "what a visitor had written is gone when the page loads again"),
    ("W67", 68, SRC + "web/classic.js", "  case 'itself':ctl(", "  case 'other':ctl(", "the button for a colleague who is hurt does nothing in the simple console"),
    ("W69", 73, CONSOLE, "      ringAgain();\n", "", "an SOS sounds once, and nobody was in the room"),
    ("W70", 73, SRC + "web/console.css", ".blade-head .x { position: relative; z-index: 1; ", ".blade-head .x { ", "the x that closes an incident lies under its title"),
    ("W71", 11, CONSOLE, "      case 'propstart':\n", "      case 'propstart': act('/api/proposal', { decision: 'start', zone: arg }, showLivePlan); break;\n      case 'asks':\n",
     "one press by mistake on a proposal sends everybody out"),
    ("W72", 40, SRC + "web/classic.js", "if(cwSure(b,'Press again: evacuate '+b.dataset.zone))", "", "so it does in the simple console"),
    ("W47", 60, SCOUT, "(!u.order || !/ GOES ON\\.$/.test(m.text))", "(!u.order || m.text === u.order)", "the order for the place a unit has left comes up as news"),
]


def place(fault):
    text = open(os.path.join(ROOT, fault[2]), encoding="utf-8").read()
    if text.count(fault[3]) != 1: sys.exit(f"{fault[0]}: found {text.count(fault[3])} times in {fault[2]}: {fault[3]}")
    return text.replace(fault[3], fault[4])


def run(numbers, fault=None):
    """@return whether these tests pass, and what the first failure says; a number of PersonalLoginsTest begins with P"""
    code, names = open(os.path.join(ROOT, SUITE), encoding="utf-8").read(), []
    for n in map(str, numbers):
        names.append(("PersonalLoginsTest." if n[0] == "P" else "OpenConsoleTest.") + re.search(rf"def (test_{n.lstrip('P')}_\w+)", code).group(1))
    with tempfile.TemporaryDirectory(prefix="cw-web-") as d:
        for part in ("source", "program", "examples", "testing/selenium"):
            shutil.copytree(os.path.join(ROOT, part), os.path.join(d, part), ignore=shutil.ignore_patterns("crowdwatch-data", "build", "__pycache__"))
        shutil.copy(os.path.join(ROOT, "build.sh"), d)
        if fault:
            with open(os.path.join(d, fault[2]), "w", encoding="utf-8") as f: f.write(place(fault))
        built = subprocess.run(["./build.sh", "--no-tests"], cwd=d, capture_output=True, text=True)
        if built.returncode: sys.exit(f"{fault and fault[0]} does not build: {built.stdout[-400:]}{built.stderr[-400:]}")
        r = subprocess.run([sys.executable, SUITE] + names, cwd=d, capture_output=True, text=True, timeout=900)
        said = re.findall(r"^(?:\w+\.)*\w+(?:Error|Exception): ?(.*)", r.stderr, re.M)
        return r.returncode == 0, (said or [""])[0][:110]


if __name__ == "__main__":
    for x in FAULTS: place(x)
    if "--check" in sys.argv:
        print(f"{len(FAULTS)} faults to plant in the web pages, all places found")
        sys.exit()
    todo = [x for x in FAULTS if x[0] in sys.argv] or FAULTS
    at_a_time = int(sys.argv[sys.argv.index("-j") + 1]) if "-j" in sys.argv else 2
    tests = sorted({x[1] for x in todo}, key=str)
    with ThreadPoolExecutor(at_a_time) as pool:
        for good, why in pool.map(run, [tests[k::at_a_time] for k in range(at_a_time) if tests[k::at_a_time]]):
            if not good: sys.exit("BROKEN: a test fails without a fault, so the results would mean nothing: " + why)
        print("control   OK, nothing fails without a fault", flush=True)
        missed = 0
        for x, (good, why) in zip(todo, pool.map(lambda x: run([x[1]], x), todo)):
            missed += good
            print(f"{x[0]} {'MISSED' if good else 'FOUND ':8} test_{x[1]}  {x[5]}" + (f"  ({why})" if why else ""), flush=True)
    print(f"\n{len(todo) - missed} of {len(todo)} found")
    sys.exit(missed)
