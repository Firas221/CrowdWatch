"""Selenium end-to-end tests for the CrowdWatch web console.

Starts its own CrowdWatch servers (airport venue) on free ports, each from a throwaway copy of program/, drives
headless Chrome through the console as an operator, an officer and a visitor would, and checks the result through the
JSON API. Build first (./build.sh --no-tests).  Run:  python3 testing/selenium/test_web_console.py
Settings: CHROME (browser binary) and CHROMEDRIVER (a driver that matches the browser's major version).
"""
import base64, hashlib, hmac, json, os, re, shutil, signal, socket, struct, subprocess, sys, tempfile, time, unittest
import urllib.error, urllib.parse, urllib.request
from selenium import webdriver
from selenium.common.exceptions import StaleElementReferenceException, WebDriverException
from selenium.webdriver.chrome.service import Service
from selenium.webdriver.common.action_chains import ActionChains
from selenium.webdriver.common.by import By
from selenium.webdriver.common.keys import Keys
from selenium.webdriver.support import expected_conditions as EC
from selenium.webdriver.support.ui import Select, WebDriverWait

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0)); return s.getsockname()[1]


def authenticator(secret, ahead=0):
    """The six digits an authenticator app shows for a key now, or `ahead` periods of 30 s later (RFC 6238)."""
    key = base64.b32decode(secret.replace(" ", ""))
    h = hmac.new(key, struct.pack(">Q", int(time.time()) // 30 + ahead), hashlib.sha1).digest()
    o = h[19] & 15
    return "%06d" % ((struct.unpack(">I", h[o:o + 4])[0] & 0x7fffffff) % 1000000)


class Server:
    """A CrowdWatch server from a throwaway copy of program/."""

    def __init__(self, *users):
        self.dir = tempfile.mkdtemp(prefix="cw-selenium-")
        shutil.copytree(os.path.join(ROOT, "program"), self.dir, dirs_exist_ok=True,
                        ignore=shutil.ignore_patterns("crowdwatch-data", "build"))
        for name, role, password in users:
            subprocess.run(["java", "-jar", "CrowdWatch.jar", "--user", name, role], cwd=self.dir, check=True,
                           env=dict(os.environ, CROWDWATCH_PASSWORD=password), stdout=subprocess.DEVNULL)
        port = free_port()
        self.base = f"http://127.0.0.1:{port}"
        self.log = open(os.path.join(self.dir, "server.log"), "w")
        self.process = subprocess.Popen(["java", "-jar", "CrowdWatch.jar", "--server", "airport", str(port)],
                                        cwd=self.dir, stdout=self.log, stderr=subprocess.STDOUT)
        for _ in range(120):
            try: urllib.request.urlopen(self.base + "/health", timeout=1); return
            except urllib.error.HTTPError: return    # it answers
            except OSError: time.sleep(0.5)
        raise RuntimeError("the server did not start: " + open(self.log.name).read())

    def stop(self):
        self.process.terminate(); self.process.wait(30); self.log.close()
        shutil.rmtree(self.dir, ignore_errors=True)


class ConsoleCase(unittest.TestCase):
    """One server and one browser for the tests of a class."""
    USERS = ()

    @classmethod
    def setUpClass(cls):
        cls.server = Server(*cls.USERS)
        cls.addClassCleanup(cls.server.stop)
        cls.base = cls.server.base
        o = webdriver.ChromeOptions()
        if os.environ.get("CHROME"): o.binary_location = os.environ["CHROME"]
        for a in ("--headless=new", "--no-sandbox", "--window-size=1440,900"): o.add_argument(a)
        o.set_capability("goog:loggingPrefs", {"browser": "ALL"})
        svc = Service(os.environ["CHROMEDRIVER"]) if os.environ.get("CHROMEDRIVER") else None
        cls.d = webdriver.Chrome(options=o, service=svc) if svc else webdriver.Chrome(options=o)
        cls.addClassCleanup(cls.d.quit)
        cls.d.set_page_load_timeout(30)    # by default five minutes
        # the pages draw themselves anew every 3 s: what was just found may be another element a moment later
        cls.wait = WebDriverWait(cls.d, 15, ignored_exceptions=[StaleElementReferenceException])

    # ---- helpers -------------------------------------------------------------------------
    def api(self, path, form=None):
        data = urllib.parse.urlencode(form).encode() if form is not None else None
        try:
            with urllib.request.urlopen(self.base + path, data=data, timeout=10) as r:
                return json.loads(r.read())
        except urllib.error.HTTPError as e:   # a refused change answers 422 with the reason in JSON
            return json.loads(e.read())

    def details(self, incident):
        return self.api(f"/api/incident?id={incident}")["details"] or ""

    def no_proposals(self):
        """Dismisses the evacuations that alarms have proposed, so that one test does not see those of another."""
        for p in self.api("/api/overview")["proposals"]:
            answer = self.api("/api/proposal", {"decision": "dismiss", "zone": p["zone"], "officer": "Khalid"})
            self.assertTrue(answer["ok"], answer)

    def css(self, selector):
        return self.d.find_elements(By.CSS_SELECTOR, selector)

    def steadily(self, action, what):
        """Does something on the page; again if the page, drawn anew every 3 s, was just replaced under it."""
        def attempt(d):
            try: action(); return True
            except (WebDriverException, IndexError): return False
        self.wait.until(attempt, what)

    def click(self, selector):
        self.steadily(lambda: self.css(selector)[0].click(), "to click " + selector)

    def choose(self, box, text):
        self.steadily(lambda: Select(self.d.find_element(By.ID, box)).select_by_visible_text(text), f"to choose {text} in {box}")

    def toast(self, text):
        self.wait.until(lambda d: text in d.find_element(By.ID, "toast").text, "a message with: " + text)

    def sign_in(self):
        self.d.get(self.base + "/")
        self.wait.until(EC.visibility_of_element_located((By.ID, "lgOfficer"))).send_keys("Khalid")
        self.d.find_element(By.ID, "lgSubmit").click()
        self.wait.until(EC.invisibility_of_element_located((By.ID, "login")))
        self.wait.until(lambda d: len(d.find_elements(By.CSS_SELECTOR, "#nav button, #nav a")) >= 11)

    def open_view(self, name):
        entry = lambda: [b for b in self.css("#nav button, #nav a") if b.text.split("\n")[0] == name][0]
        self.steadily(lambda: entry().click(), "to open " + name)

    def shot(self, name):
        """Saves a screenshot when SCREENSHOTS names a folder (used for the testing report)."""
        if os.environ.get("SCREENSHOTS"): self.d.save_screenshot(os.path.join(os.environ["SCREENSHOTS"], name + ".png"))

    def body(self):
        return self.d.find_element(By.TAG_NAME, "body").text

    def setUp(self):
        self.d.delete_all_cookies()
        self.d.get(self.base + "/")
        self.d.execute_script("localStorage.clear(); sessionStorage.clear();")
        self.d.get_log("browser")

    def tearDown(self):
        """Keeps what a failed test saw: a picture of the page and the server's output, in testing/build/selenium."""
        result = getattr(getattr(self, "_outcome", None), "result", None)
        if not any(t is self for t, _ in getattr(result, "failures", []) + getattr(result, "errors", [])): return
        kept = os.path.join(ROOT, "testing", "build", "selenium")
        os.makedirs(kept, exist_ok=True)
        self.d.save_screenshot(os.path.join(kept, self._testMethodName + ".png"))
        shutil.copy(self.server.log.name, os.path.join(kept, self._testMethodName + "-server.log"))

    def assertNoScriptErrors(self):
        errors = [e["message"] for e in self.d.get_log("browser") if e["level"] == "SEVERE"]
        self.assertEqual([], errors, "no errors in the browser console")


class OpenConsoleTest(ConsoleCase):
    """A server on this computer without users and keys."""

    def setUp(self):
        """Every test begins with free units and without proposals, whatever the one before it has left."""
        super().setUp()
        self.no_proposals()
        for i in self.api("/api/incidents"):
            if i["status"] != "RESOLVED": self.assertTrue(self.api("/api/resolve", {"id": i["id"], "note": "a test has ended"})["ok"], i)

    # ---- tests ---------------------------------------------------------------------------
    def test_01_login_page_then_overview(self):
        self.d.get(self.base + "/")
        self.assertEqual("CrowdWatch console", self.d.title)
        self.assertTrue(self.d.find_element(By.ID, "login").is_displayed())
        self.sign_in()
        self.wait.until(lambda d: "People on site" in self.body())
        self.assertIn("Officer Khalid", self.d.find_element(By.ID, "officerBtn").text)

    def test_02_every_view_opens(self):
        self.sign_in()
        views = ["Overview", "Areas and crowd", "Incidents", "Units and scouts", "Lost persons",
                 "SOS and evacuation", "Alerts", "Reports", "Replay", "Venue editor", "Venue settings"]
        for v in views:
            with self.subTest(view=v):
                self.open_view(v)
                self.wait.until(lambda d: ("/ " + v) in self.body())
        self.assertNoScriptErrors()

    def test_03_report_incident_through_the_dialog(self):
        self.sign_in()
        before = {i["id"] for i in self.api("/api/incidents")}
        self.click("[data-act=report]")
        Select(self.wait.until(EC.visibility_of_element_located((By.ID, "rCat")))).select_by_value("MEDICAL")
        Select(self.d.find_element(By.ID, "rArea")).select_by_visible_text("GATE-C")
        self.d.find_element(By.ID, "rDetails").send_keys("Passenger fainted at C4")
        self.d.find_element(By.CSS_SELECTOR, "form[data-form=report] .btn-primary").click()
        self.toast("recorded")   # the message of the sign-in may still be there
        self.shot("03-incident-reported")
        new = [i for i in self.api("/api/incidents") if i["id"] not in before]
        self.assertEqual(1, len(new))
        self.assertEqual(("MEDICAL", "GATE-C", "ASSIGNED"), (new[0]["category"], new[0]["area"], new[0]["status"]))

    def test_04_sensor_count_shows_live(self):
        self.sign_in()
        self.open_view("Areas and crowd")
        r = self.api("/api/occupancy", {"area": "GATE-C", "count": "1760", "source": "SENSOR"})  # 98 %
        self.assertTrue(r["ok"], r)
        self.wait.until(lambda d: "98%" in self.body())
        self.shot("04-gate-c-critical")
        area = [a for a in self.api("/api/areas") if a["id"] == "GATE-C"][0]
        self.assertEqual("CRITICAL", area["level"])

    def test_05_negative_count_is_refused(self):
        self.sign_in()
        r = self.api("/api/occupancy", {"area": "GATE-A", "count": "-5", "source": "STAFF"})
        self.assertFalse(r["ok"])
        self.assertIn("negative", r["message"])

    def test_06_arabic_right_to_left(self):
        self.sign_in()
        self.d.find_element(By.CSS_SELECTOR, ".top-right [data-lang-btn]").click()
        self.wait.until(lambda d: d.execute_script("return document.documentElement.dir") == "rtl")
        self.shot("06-arabic")
        self.d.find_element(By.CSS_SELECTOR, ".top-right [data-lang-btn]").click()
        self.wait.until(lambda d: d.execute_script("return document.documentElement.dir") == "ltr")

    def test_07_theme_switch(self):
        self.sign_in()
        dark = "dark" in self.d.find_element(By.TAG_NAME, "body").get_attribute("class")
        self.d.find_element(By.ID, "themeBtn").click()
        cls = self.d.find_element(By.TAG_NAME, "body").get_attribute("class")
        self.assertEqual(dark, "light" in cls)
        self.assertEqual(["#fff"], self.d.execute_script("return [...new Set([...document.querySelectorAll('.venue-map .ma rect + text')].map(t => t.getAttribute('fill')))]"),
                         "names on the map: light on the drawing, whatever the page is")

    def test_08_security_headers(self):
        with urllib.request.urlopen(self.base + "/", timeout=5) as r:
            self.assertEqual("DENY", r.headers["X-Frame-Options"])
            self.assertIn("script-src 'self'", r.headers["Content-Security-Policy"])

    def test_10_favicon(self):
        """Defect F4, found by test_02, now fixed: the icon is served, so no page load logs a 404."""
        with urllib.request.urlopen(self.base + "/favicon.ico", timeout=5) as r:
            self.assertEqual(200, r.status)
            self.assertIn(b"<svg", r.read())
        with urllib.request.urlopen(self.base + "/favicon.svg", timeout=5) as r:
            self.assertEqual("image/svg+xml", r.headers["Content-Type"])

    def test_09_sign_out_returns_to_login(self):
        self.sign_in()
        self.d.find_element(By.ID, "logoutBtn").click()
        self.wait.until(EC.visibility_of_element_located((By.ID, "login")))

    def test_11_evacuation_zone_by_zone(self):
        """Two alarms make two proposals; one is started, another zone is added after a preview, one zone ends."""
        self.sign_in()
        self.api("/api/alarm", {"area": "GATE-A", "text": "Smoke"})
        self.api("/api/alarm", {"area": "CHECKIN-1", "text": "Fire alarm"})
        self.open_view("SOS and evacuation")
        self.wait.until(lambda d: len([h for h in self.css("main h2") if "PROPOSED" in h.text]) == 2,
                        "a proposal for each alarm")
        zones = [p["zone"] for p in self.api("/api/overview")["proposals"]]
        self.click("main [data-act=propstart]")
        self.wait.until(lambda d: len(self.api("/api/overview")["evacuations"]) == 1)
        self.assertEqual([zones[1]], [p["zone"] for p in self.api("/api/overview")["proposals"]], "the other one stays")
        self.wait.until(lambda d: "is in progress" in self.body())
        other = "GATE-C" if "Landside" in zones[0] else "CURB-1"    # an area outside the zone that is evacuated
        self.choose("eZone", other)
        self.click("form[data-form=preview] [type=submit]")
        self.wait.until(lambda d: "Nothing has been sent yet" in self.body())
        self.assertEqual(1, len(self.api("/api/overview")["evacuations"]), "a preview starts nothing")
        self.shot("11-extend")
        self.click("[data-act=evacstart]")
        self.click("[data-act=evacgo]")
        self.wait.until(lambda d: len(self.api("/api/overview")["evacuations"]) == 2)
        self.wait.until(lambda d: len(self.css("[data-act=evacend][data-arg]")) == 2, "each zone can be ended alone")
        self.click(f"[data-act=evacend][data-arg='{other}']")
        self.wait.until(lambda d: [z["zone"] for z in self.api("/api/overview")["evacuations"]] == [zones[0]])
        self.click(".btn-green[data-act=evacend]")
        self.wait.until(lambda d: not self.api("/api/overview")["evacuations"])
        self.assertNoScriptErrors()

    def test_12_visitor_reports_are_all_seen(self):
        """A visitor's phone: a double tap is one report; what is more than a phone may send is shown, not dropped."""
        self.d.get(self.base + "/help?area=GATE-B")
        self.d.find_element(By.CSS_SELECTOR, "[data-kind=medical]").click()
        self.d.find_element(By.ID, "details").send_keys("my father has collapsed")
        self.d.execute_script("const s = document.getElementById('send'); s.click(); s.click(); s.click();")
        self.wait.until(lambda d: self.css("#out.ok"))
        for k in range(2, 6):
            self.wait.until(lambda d: d.find_element(By.ID, "send").is_enabled())
            self.d.execute_script("document.getElementById('out').className = ''")
            self.d.find_element(By.ID, "details").send_keys(f"report {k}")
            self.d.find_element(By.ID, "send").click()
            self.wait.until(lambda d: self.css("#out.ok"), f"report {k} is thanked for")
        texts = [self.details(i["id"]) for i in self.api("/api/incidents")]    # the list itself names nobody
        self.assertEqual(1, len([t for t in texts if "my father" in t]), "three taps, one incident")
        mine = [t for t in texts if "my father" in t or "report " in t]
        self.sign_in()
        self.open_view("Alerts")
        self.wait.until(lambda d: len(self.css("[data-act=visitorinc]")) == 5 - len(mine), "the others wait to be read")
        self.click("[data-act=visitorinc]")
        self.assertEqual("GATE-B", self.d.find_element(By.ID, "rArea").get_attribute("value"))
        self.assertIn("report ", self.d.find_element(By.ID, "rDetails").get_attribute("value"))
        Select(self.d.find_element(By.ID, "rCat")).select_by_value("MEDICAL")
        self.d.find_element(By.CSS_SELECTOR, "form[data-form=report] .btn-primary").click()
        self.toast("recorded")

    def test_13_what_people_type_stays_text(self):
        """Markup in a report, a contact, a message or a unit's note is shown as text and never runs."""
        evil = "<img src=x onerror=window.pwned=1><script>window.pwned=1</script>"
        r = self.api("/api/incidents", {"category": "MEDICAL", "area": "GATE-A", "details": "A " + evil, "contact": evil})
        self.assertTrue(r["ok"], r)
        self.api("/api/incidents", {"category": "LOST_PERSON", "area": "GATE-A", "details": "B " + evil, "contact": evil})
        self.api("/api/broadcast", {"text": "C " + evil})
        self.api("/api/announce", {"text": "D " + evil})
        self.api("/api/alarm", {"area": "GATE-A", "text": "E " + evil})
        self.sign_in()
        shown = 0
        for b in [x.get_attribute("data-arg") for x in self.css("#nav [data-arg]")]:
            self.click(f"#nav [data-arg='{b}']")
            time.sleep(0.4)
            shown += "onerror" in self.body()
            self.assertEqual(0, len(self.css("img[src=x]")), "drawn as a picture on " + b)
        self.assertGreaterEqual(shown, 3, "the texts were on the screens")
        self.click("#nav [data-arg=incidents]")
        mine = max(i["id"] for i in self.api("/api/incidents") if i["category"] == "MEDICAL")
        self.click(f"[data-act=inc][data-arg='{mine}']")
        self.wait.until(lambda d: "onerror" in d.find_element(By.ID, "blade").text)
        self.assertIsNone(self.d.execute_script("return window.pwned || null"))

    def in_arabic(self):
        self.d.execute_script("cwLang.set('ar')")
        self.addCleanup(self.d.execute_script, "cwLang.set('en')")

    def test_14_everything_the_server_says_has_arabic(self):
        """Alerts, answers, timelines and the orders on a scout's phone: one of each kind, and all of this server's."""
        with open(os.path.join(os.path.dirname(__file__), "server-texts.txt"), encoding="utf-8") as f:
            texts = [l.rstrip("\n") for l in f if not l.startswith("#")]
        self.assertGreater(len(texts), 400)
        # and the names of all kinds and states, as the console shows them (NO ACK) and as the phone page does (NO_ACK)
        with open(os.path.join(ROOT, "source", "src", "crowdwatch", "model", "Enums.java"), encoding="utf-8") as f:
            code = re.sub(r"/\*.*?\*/|//[^\n]*", "", f.read(), flags=re.S)
        for kind in ("CrowdLevel", "UnitStatus", "IncidentStatus", "Priority", "AlertKind", "MessageKind"):
            names = re.findall(r"^\s+([A-Z][A-Z_]+)\b", re.search(r"enum " + kind + r" \{(.*?)[;}]", code, re.S).group(1), re.M)
            self.assertGreater(len(names), 3, kind)
            texts += [n.replace("_", " ") for n in names]
            if kind != "AlertKind": texts += names
        texts += [a["text"] for a in self.api("/api/alerts")]
        for i in self.api("/api/incidents"):
            texts += [h["text"] for h in self.api(f"/api/incident?id={i['id']}")["history"]]
        for u in self.api("/api/units"):
            texts += [m["text"] for m in self.api(f"/api/unit?id={u['id']}")["messages"]]
        self.sign_in()
        self.in_arabic()
        left = self.d.execute_script("return arguments[0].filter(t => t.trim() && cwT(t, true) === t)", texts)
        self.assertEqual([], left, "without Arabic")
        left = self.d.execute_script("return arguments[0].map(t => cwT(t, true)).filter(t => t.includes('erased'))", texts)
        self.assertEqual([], left, "nor what stands where a name was erased")

    def test_15_what_people_typed_stays_as_typed_in_arabic(self):
        typed = "Boy, 6, last seen near the meeting point, no unit available there"
        self.api("/api/incidents", {"category": "LOST_PERSON", "area": "GATE-C", "details": typed, "contact": "the control room"})
        self.sign_in()
        self.in_arabic()
        self.click("#nav [data-arg=lost]")
        self.wait.until(lambda d: typed in self.body())
        self.click("#nav [data-arg=alerts]")
        self.wait.until(lambda d: "GATE-C" in self.body() and "PLEASE" not in self.body())

    def test_16_names_on_the_map_stay_on_their_areas_in_arabic(self):
        """From right to left they ended where they should begin: outside their area, and cut off at the edge."""
        self.sign_in()
        for language in ("en", "ar"):
            self.d.execute_script("cwLang.set(arguments[0])", language)
            time.sleep(0.5)
            off = self.d.execute_script("""
                return [...document.querySelectorAll('.venue-map .ma')].filter(g => {
                    const area = g.querySelector('rect, polygon').getBoundingClientRect(), name = g.querySelector('text').getBoundingClientRect();
                    return name.left < area.left - 2; }).map(g => g.textContent)""")
            self.assertEqual([], off, "outside their areas in " + language)
        self.assertGreater(len(self.css(".venue-map .ma")), 10)
        self.shot("16-arabic-map")
        self.d.execute_script("cwLang.set('en')")

    def test_17_a_scout_hears_a_task_also_when_a_note_follows(self):
        """The phone sounded only if the newest message was an order: a note right after the task silenced it."""
        given_to = lambda number: [i["unit"] for i in self.api("/api/incidents") if i["id"] == number][0]
        first = self.report("INFO", "GATE-C", "Where is gate C?")
        unit = [u for u in self.api("/api/units") if u["id"] == given_to(first)][0]    # the nearest one that can do this
        self.assertTrue(self.api("/api/resolve", {"id": first, "note": "it is here"})["ok"])
        self.scout(unit)
        self.d.execute_script("window.heard = 0; window.alarm = () => window.heard++")
        self.assertEqual(unit["id"], given_to(self.report("INFO", "GATE-C", "Where are the toilets?")))
        self.api("/api/message", {"unit": unit["id"], "text": "Thank you"})
        self.wait.until(lambda d: "Thank you" in d.find_element(By.ID, "msgs").text)
        self.assertGreater(self.d.execute_script("return window.heard"), 0)

    def offline(self, on):
        self.d.set_network_conditions(offline=on, latency=0, throughput=-1)

    def scout(self, unit):
        self.d.get(self.base + "/scout")
        self.d.find_element(By.ID, "uid").send_keys(unit["id"])
        self.click("[data-act=start]")
        self.wait.until(lambda d: unit["name"] in d.find_element(By.ID, "who").text)

    def test_18_an_sos_without_a_connection_waits_and_arrives_once(self):
        """Nothing happened: no message, no SOS later, and the page said "retrying"."""
        calls = lambda: [i["id"] for i in self.api("/api/incidents") if i["category"] == "SOS"]
        before, unit = len(calls()), self.api("/api/units")[0]
        self.scout(unit)
        shown = lambda box: self.d.find_element(By.ID, box).text
        self.addCleanup(self.offline, False)
        self.offline(True)
        self.d.execute_script("window.confirm = () => true; window.prompt = () => 'fight at the gate'")
        self.click("#sos")
        self.wait.until(lambda d: "NOT SENT YET: SOS" in shown("wait") and "USE THE RADIO" in shown("wait"))
        self.wait.until(lambda d: "NO CONNECTION since" in shown("net"))
        self.shot("18-no-connection")
        self.assertEqual(before, len(calls()))
        self.d.get("about:blank")   # the browser is closed; it is sent when the page is opened again
        self.offline(False)
        self.d.get(self.base + "/scout")
        self.wait.until(lambda d: len(calls()) == before + 1)
        self.wait.until(lambda d: "assigned to" in shown("out") or "NO UNIT" in shown("out"))
        self.assertEqual("", shown("wait") + shown("net"))
        time.sleep(4)
        self.assertEqual(before + 1, len(calls()), "once")
        self.assertIn("fight at the gate", self.details(max(calls())))
        self.assertEqual("[]", self.d.execute_script("return localStorage.getItem('cwWaiting')"))

        # the server is gone and the standby in charge: the phone goes on there as the same unit, with the SOS not sent yet
        self.offline(True)
        self.d.execute_script("window.confirm = () => true; window.prompt = () => ''")
        self.click("#sos")
        self.wait.until(lambda d: "NOT SENT YET: SOS" in shown("wait"))
        self.d.execute_script("lastOk = Date.now() - 30000; standby = arguments[0]; connection()",
                              self.base.replace("127.0.0.1", "localhost"))   # another address: this browser knows nothing there
        self.wait.until(EC.element_to_be_clickable((By.ID, "other")))
        self.offline(False)
        # let go first: the next page asks a question while it still loads, and a command that waits for the page never ends
        self.d.execute_script("setTimeout(other, 100)")
        self.wait.until(EC.alert_is_present())   # no key on this server: anybody could have written such a link
        self.assertIn("Send it now? SOS", self.d.switch_to.alert.text)
        self.d.switch_to.alert.accept()
        self.wait.until(lambda d: d.current_url.startswith("http://localhost") and unit["name"] in d.find_element(By.ID, "who").text)
        self.wait.until(lambda d: len(calls()) == before + 2)
        self.assertNotIn("#", self.d.current_url)

    def test_21_a_link_cannot_make_a_phone_send_what_a_scout_cannot_press(self):
        self.api("/api/evacuate", {"zone": "GATE-A", "officer": "Khalid"})
        self.addCleanup(self.api, "/api/evacuate/end", {"officer": "Khalid"})
        trap = {"unit": "A03", "key": "wrong", "waiting": [
            {"once": "0123456789", "path": "/api/evacuate/end", "data": {"officer": "nobody"}, "what": "Message", "at": 0},
            {"once": "0123456788", "path": "/api/ack", "data": {"unit": "A03"}, "what": "<img src=x onerror=alert(1)>", "at": 0}]}
        self.d.get(self.base + "/scout#" + urllib.parse.quote(json.dumps(trap)))
        self.wait.until(lambda d: d.find_element(By.ID, "main").is_displayed())
        time.sleep(4)
        self.assertEqual("GATE-A", self.api("/api/overview")["evacuation"])
        self.assertEqual([], self.css("#wait img"))

    def press(self, selector, seconds, times=1):
        """Presses with the mouse, holds, and releases: what a person does. A click by Selenium takes no time."""
        self.steadily(lambda: self.d.execute_script("document.querySelector(arguments[0]).scrollIntoView({block: 'center'})", selector), "to find " + selector)
        x, y = self.d.execute_script("const r = document.querySelector(arguments[0]).getBoundingClientRect(); return [r.x + r.width / 2, r.y + r.height / 2]", selector)
        mouse = ActionChains(self.d, duration=0)
        pointer = mouse.w3c_actions.pointer_action
        pointer.move_to_location(int(x), int(y))
        for _ in range(times): pointer.pointer_down(); pointer.pause(seconds); pointer.pointer_up(); pointer.pause(0.1)
        mouse.w3c_actions.perform()

    def open_incident(self, number):
        self.click("#nav [data-arg=incidents]")
        self.click("main [data-act=incf]")
        self.click(f"main tr[data-arg='{number}']")
        self.wait.until(lambda d: f"I{number} - " in d.find_element(By.ID, "blade").text)

    def report(self, category, area, details):
        self.assertTrue(self.api("/api/incidents", {"category": category, "area": area, "details": details})["ok"])
        return max(i["id"] for i in self.api("/api/incidents"))

    def drawn_anew(self):
        """Waits until the console has replaced its page."""
        self.d.execute_script("window.anew = false; const o = new MutationObserver(() => { window.anew = true; o.disconnect(); }); o.observe(document.getElementById('main'), {childList: true})")
        self.wait.until(lambda d: d.execute_script("return window.anew"))

    def test_24_a_press_counts_also_when_the_page_is_drawn_anew_meanwhile(self):
        """One press in fifty on SOS did nothing: the button was replaced between pressing and releasing it."""
        self.sign_in()
        self.drawn_anew()
        self.press("main .btn-sos", 3.5)   # the page draws itself every 3 s
        self.wait.until(EC.visibility_of_element_located((By.CSS_SELECTOR, "form[data-form=sosd]")))
        self.click("#modal [data-act=close]")
        self.drawn_anew()   # and goes on doing so
        self.press("#nav [data-arg=units]", 3.5)
        self.wait.until(lambda d: "/ Units and scouts" in self.body())
        # the simple console and the phone page
        self.api("/api/alarm", {"area": "GATE-C", "text": "smoke behind the counter"})
        self.d.get(self.base + "/classic")
        self.d.find_element(By.ID, "officer").send_keys("Khalid")
        self.wait.until(lambda d: self.css("#banner [data-act=propose-dismiss]"))
        self.press("#banner [data-act=propose-dismiss]", 3.5)
        self.wait.until(lambda d: not self.api("/api/overview")["proposals"], "the proposal is dismissed")
        self.api("/api/incidents", {"category": "LOST_PERSON", "area": "GATE-C", "details": "girl, 7, yellow coat", "contact": "her aunt"})
        lost = max(i["id"] for i in self.api("/api/incidents"))
        self.scout(self.api("/api/units")[0])
        self.d.execute_script("window.confirm = () => true")
        self.wait.until(lambda d: self.css(f"#look [data-id='{lost}']"))
        self.press(f"#look [data-id='{lost}']", 3.5)
        self.wait.until(lambda d: [c for c in self.api("/api/lost") if c["id"] == lost and c["foundWhere"]], "the person is found")

    def test_25_the_console_can_be_used_with_the_keyboard(self):
        """The place of the keyboard was lost every 3 s, and what somebody was reading jumped back to the top."""
        self.sign_in()
        on = lambda: self.d.execute_script("const f = document.activeElement; return [f.dataset.act, f.dataset.arg]")
        self.steadily(lambda: self.d.execute_script("document.querySelector('main [data-act=report]').focus()"), "to reach a button")
        self.drawn_anew()
        self.assertEqual(["report", None], on())
        self.report("MEDICAL", "GATE-B", "to be opened with the keyboard")
        self.click("#nav [data-arg=incidents]")
        self.wait.until(lambda d: self.css("main tr[data-act=inc]"))
        row = self.css("main tr[data-act=inc]")[0].get_attribute("data-arg")
        self.d.execute_script("document.querySelector(`main tr[data-arg='${arguments[0]}']`).focus()", row)
        self.drawn_anew()
        self.assertEqual(["inc", row], on(), "a row of the table")
        self.d.switch_to.active_element.send_keys(Keys.ENTER)
        self.wait.until(lambda d: on() == ["unsel", None], "the keyboard is in the opened incident")
        self.d.set_window_size(1440, 600)
        self.addCleanup(self.d.set_window_size, 1440, 900)
        self.d.execute_script("document.querySelector('#blade .blade-body').scrollTop = 90")
        self.drawn_anew()
        self.assertEqual(90, self.d.execute_script("return document.querySelector('#blade .blade-body').scrollTop"))
        self.d.switch_to.active_element.send_keys(Keys.ESCAPE)
        self.wait.until(lambda d: on() == ["inc", row], "and back on its row")

    def test_31_a_text_can_be_copied(self):
        """The marked text was gone at the next redraw, within 3 s."""
        self.sign_in()
        self.drawn_anew()
        self.d.execute_script("document.getSelection().selectAllChildren(document.querySelector('main h1'))")
        time.sleep(3.5)
        self.assertEqual("Overview", self.d.execute_script("return document.getSelection().toString()"))
        self.open_view("Alerts")    # but what somebody presses comes at once
        self.wait.until(lambda d: "/ Alerts" in self.body())
        self.d.execute_script("document.getSelection().selectAllChildren(document.querySelector('main h1'))")
        self.drawn_anew()           # and the figures do not stand still for long

    def test_27_a_double_click_is_one_wish(self):
        """Two SOS and two units, if the answer took a third of a second; "Escalate" went up two steps."""
        self.sign_in()
        self.d.execute_script("""const real = window.fetch; window.fetch = (path, o) => o && o.method === 'POST'
                                 ? new Promise(go => setTimeout(go, 300)).then(() => real(path, o)) : real(path, o);""")
        calls = lambda: len([i for i in self.api("/api/incidents") if i["category"] == "SOS"])
        before = calls()
        self.click("main .btn-sos")
        self.wait.until(EC.visibility_of_element_located((By.ID, "dArea")))
        self.choose("dArea", "GATE-A")
        self.press("#modal .btn-sos", 0.06, 2)
        self.wait.until(lambda d: calls() > before)
        number = self.report("INFO", "GATE-B", "where is the toilet")
        priority = lambda: [i["priority"] for i in self.api("/api/incidents") if i["id"] == number][0]
        self.assertEqual("LOW", priority())
        self.open_incident(number)
        self.press("#blade [data-act=escalate]", 0.06, 2)
        self.wait.until(lambda d: priority() != "LOW")
        time.sleep(1.5)
        self.assertEqual((before + 1, "NORMAL"), (calls(), priority()))
        self.open_view("Areas and crowd")      # but buttons that count take every click
        self.click("main [data-act=area]")
        count = lambda: int(self.d.find_element(By.ID, "fCount").get_attribute("value"))
        self.wait.until(EC.visibility_of_element_located((By.ID, "fCount")))
        was = count()
        self.press("#modal [data-act=adj][data-arg='10']", 0.06, 2)
        self.assertEqual(was + 20, count())

    def test_28_a_dialog_opened_with_the_keyboard_has_the_keyboard(self):
        """It stayed on the page behind, where Enter pressed the button there."""
        self.sign_in()
        self.steadily(lambda: self.d.execute_script("document.querySelector('main [data-act=sos]').focus()"), "to reach SOS")
        self.d.switch_to.active_element.send_keys(Keys.ENTER)
        self.wait.until(EC.visibility_of_element_located((By.ID, "dArea")))
        on = lambda: self.d.execute_script("const f = document.activeElement; return f === document.body ? 'the browser' : document.getElementById('modal').contains(f) ? 'dialog' : f.outerHTML")
        self.assertEqual("dArea", self.d.switch_to.active_element.get_attribute("id"))
        for _ in range(9):
            self.d.switch_to.active_element.send_keys(Keys.TAB)
            self.assertIn(on(), ("dialog", "the browser"))
        self.d.switch_to.active_element.send_keys(Keys.ESCAPE)
        self.assertTrue(self.d.execute_script("return document.getElementById('modal').hidden"))
        self.assertEqual("sos", self.d.switch_to.active_element.get_attribute("data-act"), "back where it was opened")

    def test_29_the_page_goes_on_around_somebody_who_writes(self):
        """With the cursor in a field the page stood still, for hours if need be: no new alarm, no new incident."""
        self.sign_in()
        self.open_view("SOS and evacuation")
        self.steadily(lambda: self.d.find_element(By.ID, "bcText").click(), "to write")
        field = self.d.find_element(By.ID, "bcText")
        field.send_keys("Please go to B", *[Keys.ARROW_LEFT] * 4)
        self.assertNotIn("PROPOSED", self.d.find_element(By.ID, "main").text)
        self.api("/api/alarm", {"area": "GATE-C", "text": "smoke"})
        self.wait.until(lambda d: "PROPOSED" in d.find_element(By.ID, "main").text)
        field.send_keys("now ")    # the same field, with the cursor where it was
        self.assertEqual("Please go now to B", field.get_attribute("value"))
        # what is entered stays, also when the next thing pressed is a box to tick
        self.open_view("Venue settings")
        self.steadily(lambda: self.d.find_element(By.ID, "uPass").send_keys("Nine-blue-doors-3"), "to type a password")
        self.click("#uActive")
        self.drawn_anew()
        self.assertEqual(("Nine-blue-doors-3", False), tuple(self.d.execute_script("return [document.getElementById('uPass').value, document.getElementById('uActive').checked]")))
        # but a note on one incident is not one on the next
        one, two = self.report("INFO", "GATE-A", "first"), self.report("INFO", "GATE-B", "second")
        self.open_incident(one)
        self.steadily(lambda: self.d.find_element(By.ID, "bNote").send_keys("he was thirsty"), "to write a note")
        self.drawn_anew()
        self.assertEqual("he was thirsty", self.d.find_element(By.ID, "bNote").get_attribute("value"))
        self.open_incident(two)
        self.assertEqual("", self.d.find_element(By.ID, "bNote").get_attribute("value"))
        self.assertNoScriptErrors()

    def test_30_sos_and_the_menu_stay_in_sight(self):
        """On a page scrolled to its end neither was to be seen."""
        self.sign_in()
        for view in ("overview", "settings", "emergency"):
            self.click(f"#nav [data-arg={view}]")
            self.drawn_anew()
            self.d.execute_script("window.scrollTo(0, document.body.scrollHeight)")
            time.sleep(0.3)
            seen = self.d.execute_script("""return ['main .btn-sos', '#nav [data-arg=overview]', '#nav [data-arg=settings]'].filter(s => {
                const x = document.querySelector(s), r = x.getBoundingClientRect(); return !x.contains(document.elementFromPoint(r.x + r.width / 2, r.y + r.height / 2)); })""")
            self.assertEqual([], seen, "out of sight on " + view)
        self.shot("30-scrolled")

    def test_26_the_replay_follows_its_slider(self):
        """Only the first click moved the picture: not the keyboard, and not dragging."""
        self.sign_in()
        self.open_view("Replay")
        self.d.execute_script("""
            const real = window.fetch, frames = [0, 1, 2, 3, 4].map(m => ({t: '2026-01-01T10:0' + m, areas: {'GATE-A': [100 * m, 'LOW']}}));
            window.fetch = (path, o) => String(path).startsWith('/api/replay') ? Promise.resolve(new Response(JSON.stringify({frames, alerts: []}))) : real(path, o);""")
        self.click("form[data-form=replay-load] .btn-primary")
        shown = lambda minute: lambda d: f"10:0{minute}" in d.find_element(By.ID, "rpHead").text and f"{minute * 100 or 0} people" in d.find_element(By.ID, "rpHead").text
        self.wait.until(shown(0))
        self.d.execute_script("document.getElementById('rpSlider').focus()")
        for key, minute in ((Keys.END, 4), (Keys.ARROW_LEFT, 3), (Keys.ARROW_LEFT, 2), (Keys.HOME, 0)):
            self.d.switch_to.active_element.send_keys(key)
            self.wait.until(shown(minute))
            self.drawn_anew()    # the keyboard stays on the slider
        x, y, w = self.d.execute_script("const r = document.getElementById('rpSlider').getBoundingClientRect(); return [r.x, r.y + r.height / 2, r.width]")
        mouse = ActionChains(self.d, duration=0)
        mouse.w3c_actions.pointer_action.move_to_location(int(x + 6), int(y)); mouse.w3c_actions.pointer_action.pointer_down()
        for part in (0.25, 0.5, 0.75): mouse.w3c_actions.pointer_action.move_to_location(int(x + w * part), int(y)); mouse.w3c_actions.pointer_action.pause(0.1)
        mouse.w3c_actions.perform()
        self.wait.until(shown(3), "while the button is held")
        mouse = ActionChains(self.d, duration=0); mouse.w3c_actions.pointer_action.pointer_up(); mouse.w3c_actions.perform()
        self.drawn_anew()
        self.wait.until(shown(3))

    def test_22_answers_that_come_together_can_all_be_read(self):
        """The last one covered the others within milliseconds, a refusal too."""
        self.sign_in()
        self.toast("checked in")
        self.d.execute_script("""
            const real = window.fetch, gate = new Promise(open => window.connected = open);
            window.fetch = (path, o) => o && o.method === 'POST' ? gate.then(() => real(path, o)) : real(path, o);
            for (const id of [999901, 999902]) {
                const b = document.createElement('button');
                b.dataset.act = 'signok'; b.dataset.arg = id; document.body.append(b); b.click();
            }
            document.getElementById('officerBtn').click();""")
        time.sleep(1)
        self.d.execute_script("window.connected()")
        shown = lambda: self.d.find_element(By.ID, "toast").text
        self.wait.until(lambda d: all(t in shown() for t in ("#999901", "#999902", "checked in")), "all three answers at once")
        self.shot("22-three-answers")
        self.wait.until(lambda d: "checked in" not in shown())
        self.assertIn("#999901", shown(), "a refusal stays longer")
        self.wait.until(lambda d: shown() == "")

    def test_23_a_phone_shows_every_answer_when_the_connection_is_back(self):
        unit = self.api("/api/units")[0]
        self.scout(unit)
        shown = lambda box: self.d.find_element(By.ID, box).text
        self.addCleanup(self.offline, False)
        self.offline(True)
        self.d.execute_script("""post('/api/onscene', {id: 999903}, 'On scene'); post('/api/message', {unit, text: 'gate B is wet'}, 'Message');
                                 post('/api/position', {unit: 'NOBODY', area: 'GATE-A'}, 'I am here');""")
        self.wait.until(lambda d: all(t in shown("wait") for t in ("On scene ", "Message ", "I am here ")))
        self.offline(False)
        self.wait.until(lambda d: shown("wait") == "")
        lines = shown("out").split("\n")
        self.assertEqual(3, len(lines), lines)
        for line, what in zip(lines, ("On scene", "Message", "I am here")):
            self.assertRegex(line, "^" + what + r" \d\d:\d\d: \S", lines)
        self.assertEqual(2, len(self.css("#out .no")), "the two refusals: " + str(lines))
        self.shot("23-every-answer")

    @unittest.skipIf(os.name == "nt", "a program cannot be stopped for a moment there")
    def test_19_a_server_that_hangs_is_not_shown_as_live(self):
        """It neither answered nor refused: the console showed LIVE and the old figures for as long as that lasted."""
        self.sign_in()
        live = lambda: self.d.find_element(By.ID, "liveText").text
        self.wait.until(lambda d: live().startswith("LIVE"))
        os.kill(self.server.process.pid, signal.SIGSTOP)
        try:
            self.wait.until(lambda d: live() == "OFFLINE" and "The figures below are from" in d.find_element(By.ID, "banners").text)
            self.shot("19-server-hangs")
        finally:
            os.kill(self.server.process.pid, signal.SIGCONT)
        self.wait.until(lambda d: live().startswith("LIVE") and "not answering" not in d.find_element(By.ID, "banners").text)

    def test_20_an_sos_is_heard_in_the_control_room(self):
        """Only the desktop console made a sound."""
        self.sign_in()
        label = lambda: self.d.find_element(By.ID, "soundLabel").get_attribute("textContent")   # hidden while it is on
        self.wait.until(lambda d: label() == "Sound on")
        self.d.execute_script("""window.rang = 0; const make = AudioContext.prototype.createOscillator;
                                 AudioContext.prototype.createOscillator = function () { window.rang++; return make.call(this); };""")
        self.api("/api/occupancy", {"area": "GATE-B", "count": 5})   # nothing urgent
        time.sleep(4)
        self.assertEqual(0, self.d.execute_script("return window.rang"))
        self.api("/api/sos", {"area": "GATE-A", "text": "fight"})
        self.wait.until(lambda d: d.execute_script("return window.rang") > 0)
        self.click("#soundBtn")
        self.assertEqual("Sound off", self.d.find_element(By.ID, "soundLabel").text)   # to be seen
        self.d.execute_script("window.rang = 0")
        self.api("/api/sos", {"area": "GATE-A", "text": "another"})
        time.sleep(4)
        self.assertEqual(0, self.d.execute_script("return window.rang"))



class PersonalLoginsTest(ConsoleCase):
    """A server with users: an officer (needs an authenticator app) and an operator."""
    USERS = (("omar", "OFFICER", "Seven-green-lamps-9"), ("olga", "OPERATOR", "Quiet-river-stones-4"))
    secret = None

    def log_in(self, name, password):
        self.d.get(self.base + "/")
        self.wait.until(EC.visibility_of_element_located((By.ID, "lgUser"))).clear()
        self.d.find_element(By.ID, "lgUser").send_keys(name)
        self.d.find_element(By.ID, "lgPass").clear()
        self.d.find_element(By.ID, "lgPass").send_keys(password)
        self.d.find_element(By.ID, "lgSubmit").click()

    def test_1_an_officer_sets_up_the_authenticator_app_first(self):
        self.log_in("omar", "Not-the-password-1")
        self.wait.until(lambda d: d.find_element(By.ID, "lgErr").text != "")
        self.log_in("omar", "Seven-green-lamps-9")
        secret = self.wait.until(EC.visibility_of_element_located((By.CSS_SELECTOR, ".code-big"))).text
        self.d.find_element(By.ID, "tsSetCode").send_keys(authenticator(secret))
        self.click("form[data-form=tssetup] .btn-primary")
        self.wait.until(lambda d: "omar" in d.find_element(By.ID, "officerBtn").text)
        self.wait.until(lambda d: "People on site" in self.body())
        type(self).secret = secret
        self.assertNoScriptErrorsExceptRefusals()

    def test_2_the_next_sign_in_asks_for_the_code_and_takes_it_once(self):
        self.assertIsNotNone(self.secret, "set up by the test before")
        code = authenticator(self.secret, 1)    # the code after the one used to set it up
        for used in (False, True):
            self.setUp()
            self.log_in("omar", "Seven-green-lamps-9")
            self.wait.until(EC.visibility_of_element_located((By.ID, "lgCode"))).send_keys(code)
            self.d.find_element(By.ID, "lgSubmit").click()
            if used:
                self.wait.until(lambda d: "code" in d.find_element(By.ID, "lgErr").text.lower())
                self.assertTrue(self.d.find_element(By.ID, "login").is_displayed(), "the same code again is refused")
            else:
                self.wait.until(lambda d: "omar" in d.find_element(By.ID, "officerBtn").text)

    def test_3_an_operator_cannot_start_an_evacuation(self):
        self.log_in("olga", "Quiet-river-stones-4")
        self.toast("Signed in as olga (OPERATOR)")
        self.wait.until(lambda d: len(self.css("#nav button")) >= 6)
        r = self.d.execute_async_script(
            "const done = arguments[0]; fetch('/api/evacuate', {method: 'POST', headers: {Authorization: 'Bearer ' + "
            "localStorage.getItem('cw.token'), 'Content-Type': 'application/x-www-form-urlencoded'}, body: 'zone=GATE-A'})"
            ".then(r => done(r.status));")
        self.assertEqual(403, r)

    def assertNoScriptErrorsExceptRefusals(self):
        errors = [e["message"] for e in self.d.get_log("browser") if e["level"] == "SEVERE" and "/api/login" not in e["message"]]
        self.assertEqual([], errors)


if __name__ == "__main__":
    unittest.main(verbosity=2)
