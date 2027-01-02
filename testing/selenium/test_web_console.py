"""Selenium end-to-end tests for the CrowdWatch web console.

Starts its own CrowdWatch servers (airport venue) on free ports, each from a throwaway copy of program/, drives
headless Chrome through the console as an operator, an officer and a visitor would, and checks the result through the
JSON API. Build first (./build.sh --no-tests).  Run:  python3 testing/selenium/test_web_console.py
Settings: CHROME (browser binary) and CHROMEDRIVER (a driver that matches the browser's major version).
BROWSER=webkit runs them in WebKitGTK instead, the engine of Safari and of every iPhone (packages webkit2gtk-driver and
xvfb; run under xvfb-run). It cannot be cut off from the network, so the tests that need that are left out.
"""
import base64, glob, hashlib, hmac, http.client, http.server, json, os, re, shutil, signal, socket, struct, subprocess, sys, tempfile, threading, time, unittest, zlib
import urllib.error, urllib.parse, urllib.request
from selenium import webdriver
from selenium.common.exceptions import ElementClickInterceptedException, StaleElementReferenceException, WebDriverException
from selenium.webdriver.chrome.service import Service
from selenium.webdriver.common.action_chains import ActionChains
from selenium.webdriver.common.actions.action_builder import ActionBuilder
from selenium.webdriver.common.actions.pointer_input import PointerInput
from selenium.webdriver.common.by import By
from selenium.webdriver.common.keys import Keys
from selenium.webdriver.support import expected_conditions as EC
from selenium.webdriver.support.ui import Select, WebDriverWait

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
WEBKIT = os.environ.get("BROWSER") == "webkit"
only_chrome = unittest.skipIf(WEBKIT, "WebKit cannot be told to do that")


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0)); return s.getsockname()[1]


def picture(width, height, block):
    """A PNG file of coloured squares by chance: when it is packed, it is as large as a real photo."""
    rows = []
    for y in range(height // block):
        line = b"".join(os.urandom(3) * block for x in range(width // block))
        rows += [b"\0" + line] * block
    chunk = lambda kind, data: struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
    head = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", head) + chunk(b"IDAT", zlib.compress(b"".join(rows))) + chunk(b"IEND", b"")


def authenticator(secret, ahead=0):
    """The six digits an authenticator app shows for a key now, or `ahead` periods of 30 s later (RFC 6238)."""
    key = base64.b32decode(secret.replace(" ", ""))
    h = hmac.new(key, struct.pack(">Q", int(time.time()) // 30 + ahead), hashlib.sha1).digest()
    o = h[19] & 15
    return "%06d" % ((struct.unpack(">I", h[o:o + 4])[0] & 0x7fffffff) % 1000000)


class Server:
    """A CrowdWatch server from a throwaway copy of program/."""

    def __init__(self, *users, scout_key=None):
        self.dir = tempfile.mkdtemp(prefix="cw-selenium-")
        shutil.copytree(os.path.join(ROOT, "program"), self.dir, dirs_exist_ok=True,
                        ignore=shutil.ignore_patterns("crowdwatch-data", "build"))
        for name, role, password in users:
            subprocess.run(["java", "-jar", "CrowdWatch.jar", "--user", name, role], cwd=self.dir, check=True,
                           env=dict(os.environ, CROWDWATCH_PASSWORD=password), stdout=subprocess.DEVNULL)
        self.port, self.scout_key = free_port(), scout_key
        self.base = f"http://127.0.0.1:{self.port}"
        self.log = open(os.path.join(self.dir, "server.log"), "w")
        self.start()

    def start(self):
        self.process = subprocess.Popen(["java", "-jar", "CrowdWatch.jar", "--server", "airport", str(self.port)], cwd=self.dir,
                                        env=dict(os.environ, CROWDWATCH_SCOUT_KEY=self.scout_key or ""), stdout=self.log, stderr=subprocess.STDOUT)
        for _ in range(120):
            try: urllib.request.urlopen(self.base + "/health", timeout=1); return
            except urllib.error.HTTPError: return    # it answers
            except OSError: time.sleep(0.5)
        raise RuntimeError("the server did not start: " + open(self.log.name).read())

    def stop(self):
        self.process.terminate(); self.process.wait(30); self.log.close()
        shutil.rmtree(self.dir, ignore_errors=True)


class Front(http.server.ThreadingHTTPServer):
    """Stands before the server and passes everything on, but for these paths the first answer never comes, as when a connection is
    lost. What was sent (POST) has arrived. With refused=True the first answer is a fault of the server."""
    daemon_threads = True

    def __init__(self, base, *lost, refused=False):
        self.server, self.lost, self.refused, self.closed = base, list(lost), refused, threading.Event()
        super().__init__(("127.0.0.1", 0), Front.Handler)
        self.base = f"http://127.0.0.1:{self.server_address[1]}"
        threading.Thread(target=self.serve_forever, daemon=True).start()

    def stop(self):
        self.closed.set(); self.shutdown(); self.server_close()

    def handle_error(self, request, address): pass    # the browser has gone: that is what is tried here

    class Handler(http.server.BaseHTTPRequestHandler):
        def pass_on(self):
            path, front = self.path.split("?")[0], self.server
            lost = path in front.lost
            if lost: front.lost.remove(path)
            sent = self.rfile.read(int(self.headers.get("Content-Length") or 0)) or None
            wanted = {k: v for k, v in self.headers.items() if k.lower() not in ("connection", "accept-encoding")}
            if not lost or sent:
                try: r = urllib.request.urlopen(urllib.request.Request(front.server + self.path, sent, wanted, method=self.command), timeout=20)
                except urllib.error.HTTPError as e: r = e
                data = r.read()
            if lost and front.refused: self.send_error(500); return
            if lost: front.closed.wait(60); return
            self.send_response(r.status)
            for k, v in r.headers.items():
                if k.lower() not in ("date", "connection", "transfer-encoding", "content-length"): self.send_header(k, v)
            self.send_header("Content-Length", str(len(data))); self.end_headers(); self.wfile.write(data)

        do_GET = do_POST = pass_on

        def log_message(self, *a): pass


class ConsoleCase(unittest.TestCase):
    """One server and one browser for the tests of a class."""
    USERS, SCOUT_KEY = (), None

    @classmethod
    def setUpClass(cls):
        cls.server = Server(*cls.USERS, scout_key=cls.SCOUT_KEY)
        cls.addClassCleanup(cls.server.stop)
        cls.base = cls.server.base
        cls.d = cls.webkit() if WEBKIT else cls.chrome()
        cls.addClassCleanup(cls.d.quit)
        cls.d.set_page_load_timeout(30)    # by default five minutes
        # the pages draw themselves anew every 3 s: what was just found may be another element a moment later
        cls.wait = WebDriverWait(cls.d, 15, ignored_exceptions=[StaleElementReferenceException])

    @staticmethod
    def webkit(strategy="normal"):
        from selenium.webdriver.webkitgtk.options import Options
        from selenium.webdriver.webkitgtk.service import Service as Driver
        o = Options()
        # not with "**": it follows links, and LLVM's folders have links back to themselves
        o.binary_location = (glob.glob("/usr/lib/*/webkit*gtk*/MiniBrowser") + glob.glob("/usr/lib*/webkit*gtk*/MiniBrowser"))[0]
        o.add_argument("--automation")
        o.page_load_strategy = strategy
        d = webdriver.WebKitGTK(options=o, service=Driver(shutil.which("WebKitWebDriver")))
        d.set_window_size(1440, 900)
        d.get_log = lambda kind: []    # it keeps none
        return d

    @staticmethod
    def chrome(strategy="normal"):
        o = webdriver.ChromeOptions()
        o.page_load_strategy = strategy
        if os.environ.get("CHROME"): o.binary_location = os.environ["CHROME"]
        for a in ("--headless=new", "--no-sandbox", "--window-size=1440,900"): o.add_argument(a)
        o.set_capability("goog:loggingPrefs", {"browser": "ALL"})
        svc = Service(os.environ["CHROMEDRIVER"]) if os.environ.get("CHROMEDRIVER") else None
        return webdriver.Chrome(options=o, service=svc) if svc else webdriver.Chrome(options=o)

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

    def text(self, selector):
        """What stands there now: read again if the page was drawn anew between finding the place and reading it."""
        read = []
        self.steadily(lambda: read.append(self.css(selector)[0].text), "to read " + selector)
        return read[-1]

    def click(self, selector):
        def once():
            if WEBKIT: return self.press(selector, 0.05)    # its driver clicks no rows of tables: with the mouse, as a person does
            button = self.css(selector)[0]
            try: button.click()
            except ElementClickInterceptedException:        # it lies under the phone page's bar: a person scrolls
                self.d.execute_script("arguments[0].scrollIntoView({block: 'center'})", button)
                raise
        self.steadily(once, "to click " + selector)

    def press(self, selector, seconds, times=1):
        """Presses with the mouse, holds, and releases: what a person does. A click by Selenium takes no time."""
        self.steadily(lambda: self.d.execute_script("document.querySelector(arguments[0]).scrollIntoView({block: 'center'})", selector), "to find " + selector)
        x, y = self.d.execute_script("const r = document.querySelector(arguments[0]).getBoundingClientRect(); return [r.x + r.width / 2, r.y + r.height / 2]", selector)
        mouse = ActionChains(self.d, duration=0)
        pointer = mouse.w3c_actions.pointer_action
        pointer.move_to_location(int(x), int(y))
        for _ in range(times): pointer.pointer_down(); pointer.pause(seconds); pointer.pointer_up(); pointer.pause(0.1)
        mouse.w3c_actions.perform()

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
        entry = lambda: [b.get_attribute("data-arg") for b in self.css("#nav button") if b.find_element(By.CSS_SELECTOR, ".l").get_attribute("textContent") == name][0]
        self.steadily(lambda: self.click(f"#nav [data-arg='{entry()}']"), "to open " + name)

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

    def assertNoScriptErrors(self, *refused):
        """refused: addresses where the server was meant to refuse something, which the browser counts as an error"""
        errors = [e["message"] for e in self.d.get_log("browser") if e["level"] == "SEVERE" and not any(r + " " in e["message"] for r in refused)]
        self.assertEqual([], errors, "no errors in the browser console")


class OpenConsoleTest(ConsoleCase):
    """A server on this computer without users and keys."""
    posts = {}

    def setUp(self):
        """Every test begins with free units at their posts and without an evacuation, whatever the one before it has left."""
        super().setUp()
        self.no_proposals()
        if self.api("/api/overview")["evacuation"]: self.api("/api/evacuate/end", {"officer": "Khalid"})
        for d in self.api("/api/overview")["dangers"]: self.api("/api/blocked/end", {"area": d["area"], "to": d["to"], "officer": "Khalid"})
        for i in self.api("/api/incidents"):
            if i["status"] != "RESOLVED": self.assertTrue(self.api("/api/resolve", {"id": i["id"], "note": "a test has ended"})["ok"], i)
        self.earlier = {i["id"] for i in self.api("/api/incidents")}
        for u in self.api("/api/units"):
            if self.posts.setdefault(u["id"], u["area"]) != u["area"]: self.api("/api/position", {"unit": u["id"], "area": self.posts[u["id"]]})

    def calls(self):
        """The SOS of this test."""
        return [i for i in self.api("/api/incidents") if i["category"] == "SOS" and i["id"] not in self.earlier]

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
        # the line at the top of every page has the button as well: one press there by mistake sends nobody out
        self.click("#banners [data-act=propstart]")
        asked = lambda: self.d.find_element(By.ID, "modal").text
        self.wait.until(lambda d: f"Start evacuation of {zones[0]}?" in asked())
        self.assertIn("Every unit is told at once", asked())
        self.click("#modal [data-act=close]")
        time.sleep(0.6)
        self.assertEqual([], self.api("/api/overview")["evacuations"], "nobody has said yes")
        self.assertEqual(2, len(self.api("/api/overview")["proposals"]), "and nothing is decided")
        self.click("main [data-act=propstart]")
        self.wait.until(lambda d: f"Start evacuation of {zones[0]}?" in asked())
        self.click("#modal [data-act=sure]")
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
        self.assertEqual([], self.css("#evDanger"), "the alarm has said where the danger is")
        self.click("[data-act=evacgo]")
        self.wait.until(lambda d: len(self.api("/api/overview")["evacuations"]) == 2)
        self.wait.until(lambda d: len(self.css("[data-act=evacend][data-arg]")) == 2, "each zone can be ended alone")
        self.click(f"[data-act=evacend][data-arg='{other}']")
        self.wait.until(lambda d: f"End the evacuation of {other} only?" in d.find_element(By.ID, "modal").text)
        self.click("#modal [data-act=sure]")
        self.wait.until(lambda d: [z["zone"] for z in self.api("/api/overview")["evacuations"]] == [zones[0]])
        self.click(".btn-green[data-act=evacend]")
        self.click("#modal [data-act=sure]")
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
        for b in self.d.execute_script("return [...document.querySelectorAll('#nav [data-arg]')].map(x => x.dataset.arg)"):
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
        # a scout's words, also if the server itself could have written them
        self.api("/api/message", {"unit": "A01", "text": "GATE-C back to LOW", "from": "unit"})
        self.wait.until(lambda d: "A01: GATE-C back to LOW" in self.body())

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
        self.api("/api/message", {"unit": unit["id"], "text": "They are behind you"})
        self.wait.until(lambda d: "They are behind you" in d.find_element(By.ID, "msgs").text)
        self.assertGreater(self.d.execute_script("return window.heard"), 0)

    def offline(self, on):
        self.d.set_network_conditions(offline=on, latency=0, throughput=-1)

    def phone(self, width=375, height=557):
        """A phone's screen, what is left of it under the browser's bars, and fingers; until the test ends."""
        if WEBKIT:    # its window has a least width, and a bar of its own
            self.d.set_window_size(width, height + 60)
            self.addCleanup(self.d.set_window_size, 1440, 900)
            return
        self.d.execute_cdp_cmd("Emulation.setDeviceMetricsOverride", {"width": width, "height": height, "deviceScaleFactor": 2, "mobile": True})
        self.d.execute_cdp_cmd("Emulation.setTouchEmulationEnabled", {"enabled": True})
        self.addCleanup(self.d.execute_cdp_cmd, "Emulation.setTouchEmulationEnabled", {"enabled": False})
        self.addCleanup(self.d.execute_cdp_cmd, "Emulation.clearDeviceMetricsOverride", {})

    tapped = 0

    def in_sight(self, selector):
        """Whether all of it is on the screen as it is now, and nothing lies over it."""
        return self.d.execute_script("""const e = document.querySelector(arguments[0]), r = e.getBoundingClientRect();
            return r.height > 0 && r.top >= 0 && r.bottom <= innerHeight + 1 && r.left >= 0 && r.right <= innerWidth + 1
                && e.contains(document.elementFromPoint(r.x + r.width / 2, r.y + r.height / 2))""", selector)

    def place(self, selector):
        self.wait.until(lambda d: self.in_sight(selector), selector + " is on the screen")
        return self.d.execute_script("const r = document.querySelector(arguments[0]).getBoundingClientRect(); return [r.x + r.width / 2, r.y + r.height / 2]", selector)

    def tap(self, selector=None, at=None, held=0.06, slip=None):
        """With a finger, where the thing is on the screen now. Nobody can tap what has to be scrolled to first.
        slip: how far the finger moves before it is lifted, in pixels to the right and down."""
        # nobody taps two different things within half a second; for the browser, and the page, it would be one double tap
        if selector: time.sleep(max(0, OpenConsoleTest.tapped + 0.6 - time.monotonic()))
        OpenConsoleTest.tapped = time.monotonic()
        x, y = at or self.place(selector)
        way = [(int(x + slip[0] * k / 4), int(y + slip[1] * k / 4)) for k in range(1, 5)] if slip else []
        if WEBKIT:
            a = ActionBuilder(self.d, mouse=PointerInput("touch", "finger"), duration=50)
            finger = a.pointer_action
            finger.move_to_location(int(x), int(y)); finger.pointer_down(); finger.pause(held)
            for to in way: finger.move_to_location(*to)
            finger.pointer_up(); a.perform()
            return
        self.d.execute_cdp_cmd("Input.dispatchTouchEvent", {"type": "touchStart", "touchPoints": [{"x": x, "y": y}]})
        time.sleep(held)
        for to in way: self.d.execute_cdp_cmd("Input.dispatchTouchEvent", {"type": "touchMove", "touchPoints": [{"x": to[0], "y": to[1]}]})
        self.d.execute_cdp_cmd("Input.dispatchTouchEvent", {"type": "touchEnd", "touchPoints": []})

    def scout(self, unit):
        self.d.get(self.base + "/scout")
        self.d.find_element(By.ID, "uid").send_keys(unit["id"])
        self.click("[data-act=start]")
        self.wait.until(lambda d: unit["name"] in d.find_element(By.ID, "who").text)

    @only_chrome
    def test_18_an_sos_without_a_connection_waits_and_arrives_once(self):
        """Nothing happened: no message, no SOS later, and the page said "retrying"."""
        calls = lambda: [i["id"] for i in self.api("/api/incidents") if i["category"] == "SOS"]
        before, unit = len(calls()), self.api("/api/units")[0]
        self.scout(unit)
        shown = lambda box: self.d.find_element(By.ID, box).text
        self.addCleanup(self.offline, False)
        self.offline(True)
        self.click("#sos")
        self.d.find_element(By.ID, "sosText").send_keys("fight at the gate")
        self.click("#askYes")
        self.wait.until(lambda d: "NOT SENT YET: SOS" in shown("wait") and "USE THE RADIO" in shown("wait"))
        self.wait.until(lambda d: shown("sos") == "SOS NOT SENT YET")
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
        self.click("#sos")
        self.click("#askYes")
        self.wait.until(lambda d: "NOT SENT YET: SOS" in shown("wait"))
        self.d.execute_script("lastOk = Date.now() - 30000; standby = arguments[0]; connection()",
                              self.base.replace("127.0.0.1", "localhost"))   # another address: this browser knows nothing there
        self.wait.until(EC.element_to_be_clickable((By.ID, "other")))
        self.offline(False)
        self.click("#other")
        # no key on this server: anybody could have written such a link
        self.wait.until(lambda d: d.current_url.startswith("http://localhost") and "Send it now? SOS" in shown("askText"))
        self.click("#askYes")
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

    def open_incident(self, number):
        self.click("#nav [data-arg=incidents]")
        self.click("main [data-act=incf]")
        self.click(f"main tr[data-arg='{number}']")
        self.wait.until(lambda d: f"I{number} - " in d.find_element(By.ID, "blade").text)

    def simple_console(self):
        self.d.get(self.base + "/classic")
        self.wait.until(lambda d: len(self.css("#areas tr")) > 10, "its data: until then the page moves")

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
        self.simple_console()
        self.d.find_element(By.ID, "officer").send_keys("Khalid")
        self.wait.until(lambda d: self.css("#banner [data-act=propose-dismiss]"))
        self.press("#banner [data-act=propose-dismiss]", 3.5)
        self.wait.until(lambda d: self.css("#banner [data-act=propose-dismiss]")[0].text == "Press again if there is no danger")
        self.press("#banner [data-act=propose-dismiss]", 1)
        self.wait.until(lambda d: not self.api("/api/overview")["proposals"], "the proposal is dismissed")
        self.api("/api/incidents", {"category": "LOST_PERSON", "area": "GATE-C", "details": "girl, 7, yellow coat", "contact": "her aunt"})
        lost = max(i["id"] for i in self.api("/api/incidents"))
        self.scout(self.api("/api/units")[0])
        self.wait.until(lambda d: self.css(f"#look [data-id='{lost}']"))
        self.press(f"#look [data-id='{lost}']", 3.5)
        self.click("#askYes")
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
        row = self.d.execute_script("return document.querySelector('main tr[data-act=inc]').dataset.arg")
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

    # ---- the page on a scout's phone, in the hand

    def test_32_sos_and_acknowledge_are_always_on_a_phones_screen(self):
        """With a task they were below the edge of every usual phone, with lost persons two screens down."""
        task = self.report("MEDICAL", "GATE-B", "an old man has fallen near the lift and does not answer")
        unit = [i["unit"] for i in self.api("/api/incidents") if i["id"] == task][0]
        for who in ("girl, 7, yellow coat", "man, 81, grey suit, walking stick"): self.report("LOST_PERSON", "GATE-C", who)
        self.api("/api/message", {"unit": unit, "text": "Gate B is closed, use gate C"})
        name = [u for u in self.api("/api/units") if u["id"] == unit][0]
        for size in ((393, 742),) if WEBKIT else ((375, 557), (393, 742), (320, 480), (742, 340)):
            self.phone(*size)
            self.scout(name)
            self.wait.until(lambda d: "does not answer" in d.find_element(By.ID, "task").text)
            self.assertTrue(self.in_sight("#ack.due"), "marked: the task waits for it")
            for far in (0, 0.3, 0.6, 1):
                self.d.execute_script("scrollTo(0, document.body.scrollHeight * arguments[0])", far)
                time.sleep(0.2)
                for button in ("#sos", "#ack", "[data-act=onscene]", "[data-act=resolve]"): self.assertTrue(self.in_sight(button), f"{button} on {size}, scrolled by {far}")
            self.tap("#unread")   # leads back to the task
            self.wait.until(lambda d: self.d.execute_script("const r = document.getElementById('task').getBoundingClientRect(); return r.top >= 0 && r.top < innerHeight / 2"))
            self.d.execute_script("localStorage.clear()")
        self.shot("32-phone")

    def test_33_an_sos_is_sent_without_the_browsers_question_boxes(self):
        """They can be switched off; then they say "no" by themselves, and an SOS was not sent, without a word."""
        self.phone()
        unit = [u for u in self.api("/api/units") if u["status"] == "AVAILABLE"][0]
        self.scout(unit)
        self.wait.until(lambda d: self.d.execute_script("return now !== null && layout !== null"))
        self.d.execute_script("window.confirm = () => false; window.prompt = () => null")
        there = self.place("#sos")
        self.tap(at=there)
        self.wait.until(lambda d: self.in_sight("#askYes"))
        self.assertEqual(0, len(self.calls()), "one touch is not enough")
        here = self.d.execute_script("return document.getElementById('sosArea').value")
        self.assertTrue(self.d.execute_script("return !window.CloseWatcher || closing !== null"), "an Android phone's Back closes the question, not the page")
        self.tap(at=there)     # a second one in the same place is
        self.wait.until(lambda d: len(self.calls()) == 1)
        self.wait.until(lambda d: d.find_element(By.ID, "sos").text == "SOS SENT")
        self.assertEqual(here, self.calls()[0]["area"])
        time.sleep(3)
        for _ in range(9): self.tap(at=there)
        time.sleep(1.5)
        self.assertEqual(2, len(self.calls()), "somebody who hammers on it sends one")
        time.sleep(2)
        self.tap("#sos")
        self.tap("#askNo")
        self.tap("#sos")
        self.d.execute_script("document.getElementById('sosArea').value = 'TRAIN'")   # the control room has an old position
        self.tap("#askYes")
        self.wait.until(lambda d: len(self.calls()) == 3)
        self.assertEqual("TRAIN", max(self.calls(), key=lambda i: i["id"])["area"])
        # both sides know that somebody waits for help: they get nothing else to do until every SOS of theirs is closed
        self.wait.until(lambda d: "You called for help (I" in d.find_element(By.ID, "task").text)
        self.assertIn("You get no other task until this SOS is closed", self.d.find_element(By.ID, "task").text)
        self.api("/api/message", {"unit": unit["id"], "text": "stay where you are"})
        self.wait.until(lambda d: "stay where you are" in d.find_element(By.ID, "news").text)
        self.assertTrue(self.d.execute_script("const top = id => document.getElementById(id).getBoundingClientRect().top; return top('task') < top('news')"), "who comes stands above everything else")
        self.assertGreater([u for u in self.api("/api/units") if u["id"] == unit["id"]][0]["call"], 0)
        self.sign_in()
        self.open_view("Units and scouts")
        # not there at once; by its number, because WebKit leaves out a name that is cut off
        card = lambda: next((c.text for c in self.css(".card.unit") if c.text.startswith(unit["id"])), "")
        self.wait.until(lambda d: "CALLED FOR HELP" in card())
        self.wait.until(lambda d: card() and "ready to be sent" not in card())
        for call in self.calls(): self.assertTrue(self.api("/api/resolve", {"id": call["id"], "note": "over"})["ok"])
        self.wait.until(lambda d: card() and "CALLED FOR HELP" not in card())
        self.d.get(self.base + "/scout")   # the phone knows its unit, and says it: it may have been closed by mistake
        self.wait.until(lambda d: "is closed. If you still need help, press SOS again." in d.find_element(By.ID, "msgs").text)

    def test_34_whatever_the_control_room_sends_is_heard_and_on_the_screen(self):
        """Nothing was on the screen without scrolling; messages and the end of an evacuation made no sound; and when a lost
        person's case was closed, the phone rang for nothing."""
        self.phone()
        unit = [u for u in self.api("/api/units") if u["status"] == "AVAILABLE"][0]
        self.scout(unit)
        time.sleep(3.2)
        self.d.execute_script("window.heard = []; window.alarm = news => heard.push(news ? 'news' : 'order')")
        def sent(how, what, form, box, text):
            before = self.d.execute_script("heard.length = 0; return now.messages.length ? mark(now.messages[0]) : ''")
            self.assertTrue(self.api(what, form)["ok"], what)
            box = box or ("task" if self.api("/api/unit?id=" + unit["id"])["task"] else "news")
            self.wait.until(lambda d: d.execute_script("return now.messages.length > 0 && mark(now.messages[0]) !== arguments[0]", before)
                                      and text in d.find_element(By.ID, box).text, text)
            fresh, heard = self.d.execute_script("return [since(now.messages, arguments[0]).map(m => m.kind), heard]", before)
            # an area that is full from an earlier test may have brought an order at the same moment
            self.assertEqual("order" if {"MOVE", "HOLD", "CHECK", "BACKUP"} & set(fresh) else how, (heard or ["nothing"])[-1], text)
            self.assertTrue(self.d.execute_script("const r = document.getElementById(arguments[0]).getBoundingClientRect(); return r.top >= 0 && r.top + 60 < document.getElementById('bar').getBoundingClientRect().top", box), text)
        sent("news", "/api/message", {"unit": unit["id"], "text": "call me on channel 4"}, "news", "call me on channel 4")
        sent("news", "/api/broadcast", {"text": "Gate B is closed", "officer": "Khalid"}, "news", "Gate B is closed")
        # it may have been sent elsewhere meanwhile, and be on its way: then it is not inside, and is told to stay away
        here = [u["area"] for u in self.api("/api/units") if u["id"] == unit["id"]][0]
        self.assertTrue(self.api("/api/position", {"unit": unit["id"], "area": here})["ok"])
        sent("order", "/api/evacuate", {"zone": here, "officer": "Khalid"}, "evac", "guide everyone from " + here)
        sent("news", "/api/evacuate/end", {"officer": "Khalid"}, "news", "Resume normal duties")
        self.assertFalse(self.d.find_element(By.ID, "evac").is_displayed())
        self.d.execute_script("document.querySelector('[data-act=read]').click()")
        self.wait.until(lambda d: not d.find_element(By.ID, "news").is_displayed(), "read is read")
        # "HOLD" stood in front of the order to let people through again
        shown = lambda kind, text: self.d.execute_script("const e = document.createElement('div'); e.innerHTML = line({ time: '2026-12-27T14:07:30', kind: arguments[0], text: arguments[1] }); return e.innerText", kind, text)
        self.assertEqual("14:07 OPEN AGAIN: GATE-B is back to LOW. Let people through as usual.", shown("HOLD", "OPEN AGAIN: GATE-B is back to LOW. Let people through as usual."))
        self.assertEqual("14:07 BROADCAST Gate B is closed", shown("BROADCAST", "Gate B is closed"))
        # a lookout for all units, a task for the nearest
        sent("order", "/api/incidents", {"category": "LOST_PERSON", "area": "GATE-C", "details": "boy, 6, red shirt", "contact": "his mother"}, None, "boy, 6, red shirt")
        case = max(i["id"] for i in self.api("/api/incidents"))
        self.d.execute_script("heard.length = 0")
        self.api("/api/resolve", {"id": case, "note": "found"})
        self.wait.until(lambda d: "erased on resolve" in d.find_element(By.ID, "msgs").text)
        time.sleep(0.5)
        self.assertEqual([], [h for h in self.d.execute_script("return heard") if h == "order"], "an old message whose names were erased is not a new one")

    def test_35_a_page_that_was_loaded_again_says_that_it_cannot_be_heard(self):
        """Browsers let a page sound only after a touch. The phone stayed silent, and the scout did not know."""
        self.phone()
        self.scout(self.api("/api/units")[0])
        self.wait.until(lambda d: self.d.execute_script("return audio.state") == "running")
        self.assertFalse(self.d.find_element(By.ID, "sound").is_displayed())
        self.d.get("about:blank")
        self.d.get(self.base + "/scout")
        self.wait.until(lambda d: self.in_sight("#sound"))
        self.shot("35-silent")
        self.tap("#sound")
        self.wait.until(lambda d: self.d.execute_script("return audio.state") == "running" and not d.find_element(By.ID, "sound").is_displayed())

    @unittest.skipIf(os.name == "nt", "a program cannot be stopped for a moment there")
    def test_36_the_phone_page_opens_while_the_server_is_gone(self):
        """A reload left the scout with the browser's error page, and without SOS; and without the map and the places later on."""
        self.phone()
        self.scout(self.api("/api/units")[0])
        self.d.execute_async_script("navigator.serviceWorker.ready.then(arguments[0])")
        os.kill(self.server.process.pid, signal.SIGSTOP)
        try:
            self.d.refresh()
            self.tap("#sos")
            self.tap("#askYes")
            self.wait.until(lambda d: d.find_element(By.ID, "sos").text == "SOS NOT SENT YET")
            self.wait.until(lambda d: "NO CONNECTION since" in d.find_element(By.ID, "net").text)
        finally:
            os.kill(self.server.process.pid, signal.SIGCONT)
        self.wait.until(lambda d: len(self.calls()) == 1)
        self.wait.until(lambda d: self.css("#here option"), "the places are there as soon as there is a connection")
        self.tap("#sos")
        self.wait.until(lambda d: self.css("#sosArea option"))

    def test_37_a_visitor_sees_the_answer(self):
        """It stood below the edge of a phone's screen, and nobody knew whether help was coming."""
        self.phone()
        for language in ("en", "ar"):
            self.d.get(self.base + "/help?area=GATE-B")
            self.d.execute_script("cwLang.set(arguments[0])", language)
            self.tap("[data-kind=help]")
            self.d.find_element(By.ID, "details").send_keys("I need help with " + language)
            self.d.execute_script("const b = document.getElementById('send'); scrollBy(0, b.getBoundingClientRect().bottom - innerHeight + 4)")   # just in sight
            self.tap("#send")
            self.wait.until(lambda d: self.css("#out.ok"))
            self.wait.until(lambda d: self.in_sight("#out"), "the answer in " + language)
        self.d.execute_script("cwLang.set('en')")

    def test_38_a_long_press_counts_whatever_the_browser_makes_of_it(self):
        """People in trouble press long, and their finger slips. Safari sent no click if the text of the button was renewed
        meanwhile, once a second; and a finger that slipped by 15 pixels scrolled the page instead."""
        self.phone()
        self.scout(self.api("/api/units")[0])
        for held in (0.06, 0.7, 1.4):
            self.tap("#sos", held=held)
            self.wait.until(lambda d: self.in_sight("#askYes"), f"pressed for {held} s")
            self.tap("#askNo")
            time.sleep(0.6)
        for slip in ((24, 2), (2, -14)):
            self.tap("#sos", slip=slip)
            self.wait.until(lambda d: self.in_sight("#askYes"), f"the finger slipped by {slip}")
            self.tap("#askNo")
            time.sleep(0.6)
        self.tap("#sos", slip=(0, -90))
        time.sleep(0.6)
        self.assertFalse(self.d.find_element(By.ID, "ask").is_displayed(), "whoever slides off the button has changed their mind")
        same = self.d.execute_async_script("const text = document.getElementById('sos').firstChild; setTimeout(() => arguments[0](document.getElementById('sos').firstChild === text), 2500)")
        self.assertTrue(same, "the text of the button is left alone while it is the same")

    @only_chrome
    def test_39_a_press_counts_if_the_browser_sends_no_click(self):
        script = self.d.execute_cdp_cmd("Page.addScriptToEvaluateOnNewDocument", {"source": """
            let down = 0; addEventListener('pointerdown', () => down = performance.now(), true);
            addEventListener('click', e => { if (e.isTrusted && performance.now() - down > 400) e.stopImmediatePropagation(); }, true);"""})
        self.addCleanup(self.d.execute_cdp_cmd, "Page.removeScriptToEvaluateOnNewDocument", script)
        self.phone()
        self.scout(self.api("/api/units")[0])
        self.tap("#sos", held=1.2)
        self.wait.until(lambda d: self.in_sight("#askYes"))
        self.tap("#askYes", held=1.2)
        self.wait.until(lambda d: self.calls())
        time.sleep(1.5)
        self.assertEqual(1, len(self.calls()), "once")

    def test_40_the_consoles_ask_without_the_browsers_question_boxes(self):
        """With these boxes switched off the simple console could not start an evacuation, and did not say so."""
        off = "window.confirm = () => false; window.prompt = () => null"
        running = lambda: self.api("/api/overview")["evacuation"]
        self.addCleanup(self.api, "/api/evacuate/end", {"officer": "Khalid"})
        self.simple_console()
        self.d.execute_script(off)
        self.d.find_element(By.ID, "officer").send_keys("Khalid")
        self.click("[data-act=evacuate]")
        self.assertEqual("Choose what is to be evacuated.", self.d.find_element(By.ID, "msg").text, "no zone is filled in by itself")
        self.assertEqual("Evacuate", self.text("[data-act=evacuate]"))
        zone = "GATE-A"
        self.steadily(lambda: Select(self.d.find_element(By.ID, "zone")).select_by_value(zone), "to choose")
        time.sleep(0.6)
        self.click("[data-act=evacuate]")
        self.assertEqual("Press again: evacuate " + zone, self.text("[data-act=evacuate]"))
        self.assertIsNone(running())
        time.sleep(0.6)    # at once it would be a double click
        self.click("[data-act=evacuate]")
        self.wait.until(lambda d: running() == zone)
        # an evacuation that the program proposes is not begun by one press either
        self.api("/api/evacuate/end", {"officer": "Khalid"})
        self.api("/api/alarm", {"area": "GATE-C", "text": "Smoke"})
        proposed = self.api("/api/overview")["proposals"][0]["zone"]
        start = f"#banner [data-act=propose-start][data-zone='{proposed}']"
        self.wait.until(lambda d: [b.text for b in self.css(start)] == ["Start evacuation"])
        self.click(start)
        self.wait.until(lambda d: self.text(start) == "Press again: evacuate " + proposed)
        self.assertIsNone(running())
        time.sleep(0.6)
        self.click(start)
        self.wait.until(lambda d: running() == proposed)
        # the web console
        number = self.report("INFO", "GATE-C", "Layla Haddad asks for her bag")
        self.sign_in()
        self.d.execute_script(off)
        self.open_view("Venue settings")
        self.steadily(lambda: self.d.find_element(By.ID, "pvFind").send_keys("Layla Haddad"), "to write")
        self.click("form[data-form=privacy] button")
        self.wait.until(lambda d: self.css("[data-act=pv-erase-text]"))
        self.click("[data-act=pv-erase-text]")
        self.wait.until(lambda d: "Layla Haddad" in d.find_element(By.ID, "modal").text)
        self.assertIn("Layla Haddad", self.details(number))
        self.click("#modal [data-act=sure]")
        self.wait.until(lambda d: "Layla Haddad" not in self.details(number))

    def test_41_what_a_scout_writes_reaches_the_control_room(self):
        """On a server without keys it came back to the scout's own phone, as a message from the control room; the photo was lost."""
        self.phone()
        unit = self.api("/api/units")[0]
        self.d.get(self.base + "/scout")
        self.d.find_element(By.ID, "uid").send_keys(unit["id"], Keys.ENTER)    # "Go" on the phone's keyboard
        self.wait.until(lambda d: unit["name"] in d.find_element(By.ID, "who").text)
        self.d.find_element(By.ID, "mtext").send_keys("smoke near the lift")
        self.d.find_element(By.ID, "mphoto").send_keys(os.path.join(ROOT, "examples", "template-map.png"))
        self.click("[data-act=send]")
        self.wait.until(lambda d: "Message sent to the control room." in d.find_element(By.ID, "out").text)
        self.assertEqual([(True, True)], [(m["fromUnit"], m["photo"]) for m in self.api("/api/messages?unit=" + unit["id"]) if m["text"] == "smoke near the lift"])
        time.sleep(3.2)
        self.assertNotIn("smoke near the lift", self.d.find_element(By.ID, "main").text)

    @only_chrome
    def test_42_an_iphones_keyboard_does_not_cover_the_answer(self):
        """It lies over the page, and only the size of the visible part tells it. Here the browser says so without a keyboard."""
        script = self.d.execute_cdp_cmd("Page.addScriptToEvaluateOnNewDocument", {"source": """
          { const part = new EventTarget(); let covered = 0;
            const now = { width: () => innerWidth, height: () => innerHeight - covered, scale: () => 1, offsetTop: () => 0, offsetLeft: () => 0,
                pageTop: () => scrollY, pageLeft: () => scrollX };
            for (const name in now) Object.defineProperty(part, name, { get: now[name] });
            Object.defineProperty(window, 'visualViewport', { value: part });
            window.keyboard = height => { covered = height; part.dispatchEvent(new Event('resize')); }; }"""})
        self.addCleanup(self.d.execute_cdp_cmd, "Page.removeScriptToEvaluateOnNewDocument", script)
        self.phone(393, 659)
        self.scout(self.api("/api/units")[0])
        self.tap("#sos")
        self.tap("#sosText")
        self.d.execute_script("keyboard(336)")
        ends = lambda what: self.d.execute_script("return document.querySelector(arguments[0]).getBoundingClientRect().bottom", what)
        self.assertLess(ends("#sosText"), ends("#askYes"))
        self.assertLessEqual(ends("#askYes"), 659 - 336)
        self.d.execute_script("document.activeElement.blur(); keyboard(0)")
        self.assertGreater(ends("#askYes"), 600)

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
        self.assertEqual("dUnit", self.d.switch_to.active_element.get_attribute("id"))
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

    @only_chrome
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

    def test_61_a_drawing_that_never_arrives_keeps_nothing_back(self):
        """The console waited for the venue's drawing without a limit. If just that connection hung, it showed no figures and no SOS."""
        self.d.get(self.base + "/")
        self.wait.until(EC.visibility_of_element_located((By.ID, "lgOfficer"))).send_keys("Khalid")
        self.d.execute_script("""window.maps = 0; const f = window.fetch;
                                 window.fetch = (path, how) => path === '/api/map' && ++window.maps ? new Promise(() => {}) : f(path, how);""")
        self.d.find_element(By.ID, "lgSubmit").click()
        self.wait.until(lambda d: self.d.execute_script("return window.maps") == 1)
        self.wait.until(lambda d: "People on site" in self.body())
        self.assertTrue(self.api("/api/sos", {"area": "GATE-C", "text": "a fight between two men"})["ok"])
        self.wait.until(lambda d: "a fight between two men" in self.body())
        self.assertTrue(self.d.find_element(By.ID, "liveText").text.startswith("LIVE"))
        self.assertGreater(len(self.css(".venue-map rect")), 10, "the areas are there without the drawing")
        self.assertEqual([], self.css(".venue-map image"))

    # ---- one request that hangs or fails, and all the others answer

    BREAK = """if (!window.broken) { window.broken = {}; window.hung = 0; const f = window.fetch;
        window.fetch = (path, how) => { const b = window.broken[String(path).split('?')[0]];
            return !b ? f(path, how) : b === 'fault' ? Promise.resolve(new Response('{"ok":false,"message":"something went wrong in the server"}', { status: 500 }))
                : new Promise((come, not) => { window.hung++; how.signal.addEventListener('abort', () => not(new Error('cut off'))); }); }; }"""

    def broken(self, **parts):
        self.d.execute_script("window.broken = arguments[0]", {"/api/" + p: how for p, how in parts.items()})

    def state(self):
        return self.d.find_element(By.ID, "liveText").text

    def banners(self):
        return self.d.find_element(By.ID, "banners").text

    def sign_in_with(self, **parts):
        self.d.get(self.base + "/")
        self.wait.until(EC.visibility_of_element_located((By.ID, "lgOfficer"))).send_keys("Khalid")
        self.d.execute_script(self.BREAK)
        self.broken(**parts)
        self.d.find_element(By.ID, "lgSubmit").click()

    def test_63_without_the_overview_the_console_shows_the_rest_and_says_what_is_missing(self):
        """The console waited for eight answers at once. If one of them did not come, it showed nothing at all: no figures, and no SOS."""
        self.assertTrue(self.api("/api/evacuate", {"zone": "GATE-B", "officer": "Khalid", "danger": "GATE-B"})["ok"])
        self.sign_in_with(overview="hang")
        self.wait.until(lambda d: "People on site" in self.body())
        people = f"{sum(a['occupancy'] for a in self.api('/api/areas')):,}"
        self.assertIn(people, self.text(".kpi"), "worked out from the areas")
        hung = self.d.execute_script("return window.hung")
        self.wait.until(lambda d: d.execute_script("return window.hung") > hung, "the next one begins to hang, for 8 seconds")
        begin = time.monotonic()
        self.assertTrue(self.api("/api/sos", {"area": "GATE-C", "text": "a fight between two men"})["ok"])
        self.wait.until(lambda d: "a fight between two men" in self.body())
        self.assertLess(time.monotonic() - begin, 6.5, "and the others do not wait for it")
        self.wait.until(lambda d: self.state() == "PARTLY LIVE")
        self.assertIn("NOT EVERYTHING IS SHOWN. The server does not say: evacuations, dangers and the officer. Everything else is live.", self.banners())
        self.assertIn("EVACUATION of GATE-B in progress.", self.banners(), "the areas say so")
        self.assertIn("Nobody is led through: GATE-B (danger)", self.banners())
        # with what is known nobody can say that the danger is over
        self.open_view("SOS and evacuation")
        self.click("[data-act=evacend]")
        self.wait.until(lambda d: self.css("#modal [data-act=sure]"))
        self.click("#modal [data-act=sure]")
        self.toast("NOT DONE: something has changed since you were asked.")
        self.assertEqual("GATE-B", self.api("/api/overview")["evacuation"])
        self.in_arabic()
        self.wait.until(lambda d: "لا يظهر كل شيء. لا يجيب الخادم عن: الإخلاءات والأخطار والضابط." in self.banners())
        self.shot("63-partly-live")
        self.d.execute_script("cwLang.set('en')")
        self.broken()
        self.wait.until(lambda d: self.state().startswith("LIVE") and "NOT EVERYTHING" not in self.banners())
        self.api("/api/evacuate/end", {"officer": "Khalid"})
        self.assertNoScriptErrors("/api/evacuate/end")

    def test_64_a_fault_in_one_part_is_never_shown_as_live(self):
        """With a fault in the server behind one of them it said LIVE, with nothing on the page."""
        names = {"overview": "evacuations, dangers and the officer", "areas": "areas", "incidents": "incidents", "alerts": "alerts", "units": "units", "lost": "lost persons",
                 "announcements": "public messages"}
        self.sign_in_with(alerts="fault")
        self.wait.until(lambda d: self.state() == "PARTLY LIVE" and "Not known: the server has not said it yet." in self.body())
        self.assertNotIn("No alerts yet", self.body())
        for k, (part, name) in enumerate(names.items()):
            self.broken(**{part: "fault"})
            # never both: what is over must not be named any longer
            self.wait.until(lambda d: re.search("The server does not say: " + name + r"( \(the last time at \d\d:\d\d\))?\. Everything else is live\.", self.banners()), name)
            self.assertEqual("PARTLY LIVE", self.state(), name)
        self.d.execute_script("""window.rang = 0; const make = AudioContext.prototype.createOscillator;
                                 AudioContext.prototype.createOscillator = function () { window.rang++; return make.call(this); };""")
        self.open_view("Incidents")
        self.broken(incidents="fault", alerts="fault")
        self.wait.until(lambda d: "incidents (the last time at " in self.banners() and "An SOS would not be shown here: listen to the radio." in self.banners())
        self.assertGreater(self.d.execute_script("return window.rang"), 0, "that is heard as well")
        # an SOS sounds also if only the alerts are missing
        self.broken(alerts="fault")
        self.wait.until(lambda d: "Everything else is live." in self.banners())
        time.sleep(1)
        rang = self.d.execute_script("return window.rang")
        self.assertTrue(self.api("/api/sos", {"area": "GATE-C", "text": "help"})["ok"])
        self.wait.until(lambda d: d.execute_script("return window.rang") > rang)
        time.sleep(1)
        rang = self.d.execute_script("return window.rang")
        self.assertTrue(self.api("/api/evacuate", {"zone": "GATE-A", "officer": "Khalid"})["ok"])
        self.wait.until(lambda d: d.execute_script("return window.rang") > rang, "and so does an evacuation")
        self.api("/api/evacuate/end", {"officer": "Khalid"})
        self.broken(**{p: "fault" for p in names})
        self.wait.until(lambda d: self.state() == "OFFLINE" and "The figures below are from" in self.banners())
        self.broken()
        self.wait.until(lambda d: self.state().startswith("LIVE") and "not answering" not in self.banners())

    @only_chrome
    def test_65_whoever_is_signed_in_sees_everything_also_if_the_server_does_not_say_who_they_are(self):
        """The page asked that first, and showed nothing before it had the answer."""
        self.sign_in()
        self.api("/api/sos", {"area": "GATE-C", "text": "a fight between two men"})
        script = self.d.execute_cdp_cmd("Page.addScriptToEvaluateOnNewDocument", {"source": self.BREAK + "window.broken = { '/api/me': 'fault' };"})["identifier"]
        self.addCleanup(self.d.execute_cdp_cmd, "Page.removeScriptToEvaluateOnNewDocument", {"identifier": script})
        self.d.execute_script("localStorage.setItem('cw.key', 'x')")    # as on a server with a control key
        self.d.refresh()
        self.wait.until(lambda d: "a fight between two men" in self.body() and self.state().startswith("LIVE"))
        # and whoever is not can choose how to sign in
        self.d.execute_script("localStorage.clear()")
        self.d.refresh()
        self.wait.until(lambda d: d.find_element(By.ID, "lgSwitch").is_displayed() and d.find_element(By.ID, "lgUser").is_displayed())
        self.click("#lgSwitch")
        self.wait.until(EC.visibility_of_element_located((By.ID, "lgOfficer"))).send_keys("Khalid")
        self.d.find_element(By.ID, "lgSubmit").click()
        self.wait.until(lambda d: "People on site" in self.body())
        time.sleep(4)    # the page went on asking who they are; a late answer signs nobody out
        self.broken()
        time.sleep(4)
        self.assertFalse(self.d.find_element(By.ID, "login").is_displayed())

    def test_66_the_simple_console_shows_the_rest_as_well(self):
        self.simple_console()
        self.wait.until(lambda d: self.css("#areas tr"))
        self.d.execute_script(self.BREAK)
        self.broken(summary="hang", status="fault")
        self.assertTrue(self.api("/api/sos", {"area": "GATE-C", "text": "a fight between two men"})["ok"])
        self.wait.until(lambda d: "a fight between two men" in d.find_element(By.ID, "alerts").text)
        self.wait.until(lambda d: "The server does not say: evacuations, dangers and the officer (the last time at " in d.find_element(By.ID, "banner").text)
        self.wait.until(lambda d: "summary (the last time at" in d.find_element(By.ID, "banner").text)
        self.assertIn("Everything else is live.", self.text("#banner"))
        self.broken(incidents="fault", alerts="fault")
        self.wait.until(lambda d: "An SOS would not be shown here: listen to the radio." in d.find_element(By.ID, "banner").text)
        self.broken(status="fault", areas="fault", incidents="fault", alerts="fault", summary="fault")
        self.wait.until(lambda d: "THE SERVER IS NOT ANSWERING. The figures below are from" in d.find_element(By.ID, "banner").text)
        self.broken()
        self.wait.until(lambda d: "NOT ANSWERING" not in d.find_element(By.ID, "banner").text and "NOT EVERYTHING" not in d.find_element(By.ID, "banner").text)

    def test_67_a_phone_does_not_take_a_fault_for_silence(self):
        """No order reached the phone any more, and nothing on it said so."""
        self.phone()
        self.scout(self.api("/api/units")[0])
        self.d.execute_script(self.BREAK)
        self.broken(unit="fault")
        self.wait.until(lambda d: self.css("#net") and "NO CONNECTION since" in d.find_element(By.ID, "net").text)
        self.broken()
        self.wait.until(lambda d: not d.find_element(By.ID, "net").is_displayed())

    # ---- whoever calls for help by radio

    def test_68_who_calls_by_radio_is_not_sent_to_themselves(self):
        """The officer typed in what a scout had said on the radio, and the nearest unit was that scout: "SENT TO: A03"."""
        at = {u["id"]: u for u in self.api("/api/units")}
        caller = next(u for u in at.values() if u["status"] == "AVAILABLE" and u["area"] in self.api("/api/venue")["areas"])
        self.sign_in()
        self.click(".actions [data-act=sos]")
        self.wait.until(lambda d: self.css("#dUnit"))
        self.steadily(lambda: Select(self.d.find_element(By.ID, "dUnit")).select_by_value(caller["id"]), "to say who calls")
        self.d.find_element(By.ID, "dText").send_keys("a man with a knife")
        self.click("form[data-form=sosd] .btn-sos")    # where the unit is the server knows
        self.wait.until(lambda d: len(self.calls()) == 1)
        first = self.calls()[0]
        self.assertEqual((caller["area"], f"SOS from unit {caller['id']}: a man with a knife"), (first["area"], self.details(first["id"])))
        self.assertNotEqual(caller["id"], first["unit"])
        self.assertTrue(first["unit"])
        # nobody had asked who it was
        other = next(u for u in self.api("/api/units") if u["status"] == "AVAILABLE" and not u["call"])
        self.api("/api/unit?id=" + other["id"])    # its phone is heard: an SOS goes rather to such a unit than to a silent one
        self.assertTrue(self.api("/api/sos", {"area": other["area"], "text": "help"})["ok"])
        second = next(i for i in self.calls() if i["id"] != first["id"])
        self.assertEqual(other["id"], second["unit"], "the nearest one")
        self.open_view("Incidents")
        self.click(f"[data-act=inc][data-arg='{second['id']}']")
        self.wait.until(lambda d: self.css("#bCaller"))
        self.steadily(lambda: Select(self.d.find_element(By.ID, "bCaller")).select_by_value(other["id"]), "to say who called")
        self.click("form[data-form=caller] button")
        self.toast(f"{other['id']} itself called for I{second['id']}: ")
        # WebKit's driver leaves out the new line between two boxes
        self.wait.until(lambda d: "Needs help" + other["id"] in self.text("#blade").replace("\n", "") and not self.css("#bCaller"))
        self.assertNotEqual(other["id"], self.api(f"/api/incident?id={second['id']}")["unit"])
        self.assertIn("called for this help itself", self.api("/api/reassign", {"id": second["id"], "unit": other["id"]})["message"])
        # on the page of the view, and on the simple console; with free units again
        for i in self.calls(): self.api("/api/resolve", {"id": i["id"], "note": "over"})
        third = next(u for u in self.api("/api/units") if u["status"] == "AVAILABLE" and not u["call"])
        self.open_view("SOS and evacuation")
        self.steadily(lambda: Select(self.d.find_element(By.ID, "sUnit")).select_by_value(third["id"]), "to say who calls")
        self.click("form[data-form=sos] button")
        self.wait.until(lambda d: len(self.calls()) == 1)
        self.assertEqual(f"SOS from unit {third['id']}", self.details(self.calls()[0]["id"]))
        self.wait.until(lambda d: d.find_element(By.ID, "sUnit").get_attribute("value") == "" and self.d.execute_script("return document.getElementById('sArea').required"))
        fourth = next(u for u in self.api("/api/units") if u["status"] == "AVAILABLE" and not u["call"])
        self.simple_console()
        self.steadily(lambda: Select(self.d.find_element(By.ID, "sosUnit")).select_by_value(fourth["id"]), "to say who calls")
        self.click("[data-act=sos]")
        self.wait.until(lambda d: len(self.calls()) == 2)
        self.assertIn(f"SOS from unit {fourth['id']}", [self.details(i["id"]) for i in self.calls()])
        # a colleague who is hurt, typed in as a medical case: the simple console asks on its page, the other in the case
        for i in self.api("/api/incidents"): self.api("/api/resolve", {"id": i["id"], "note": "over"})
        medic = next(u for u in self.api("/api/units") if u["status"] == "AVAILABLE" and not u["call"] and "Medical" in u["name"])
        hurt = lambda: next(i for i in self.api("/api/incidents") if i["category"] == "MEDICAL")
        self.api("/api/unit?id=" + medic["id"])
        self.assertIn(f"{medic['id']} is there already: if it called for help itself, say so in I",
                      self.api("/api/incidents", {"category": "MEDICAL", "area": medic["area"], "details": "fell down the stairs"})["message"])
        self.wait.until(lambda d: f"{medic['id']} is there already: I{hurt()['id']} at {medic['area']}" in self.text("#review"))
        self.click(f"#review [data-act=itself][data-unit='{medic['id']}']")
        self.wait.until(lambda d: self.details(hurt()["id"]) == f"SOS from unit {medic['id']}: fell down the stairs")
        self.assertNotEqual(medic["id"], hurt()["unit"])
        self.wait.until(lambda d: not self.css("#review [data-act=itself]"))
        self.api("/api/resolve", {"id": hurt()["id"], "note": "over"})
        self.api("/api/incidents", {"category": "MEDICAL", "area": medic["area"], "details": "fell down the stairs"})
        self.d.get(self.base + "/")    # still signed in
        self.wait.until(lambda d: self.css("#nav button"))
        self.open_view("Incidents")
        self.click(f"[data-act=inc][data-arg='{hurt()['id']}']")
        self.wait.until(lambda d: self.css("#bCaller"))
        self.steadily(lambda: Select(self.d.find_element(By.ID, "bCaller")).select_by_value(medic["id"]), "to say who is hurt")
        self.click("form[data-form=caller] button")
        self.toast(f"{medic['id']} itself called for I{hurt()['id']}: ")
        self.assertNotEqual(medic["id"], hurt()["unit"])

    # ---- in the dangerous place itself

    def test_69_whoever_stands_in_a_dangerous_place_is_told_to_get_out(self):
        """The control room marked it, everybody around it was told to let nobody in, and whoever stood in it read nothing."""
        self.phone()
        unit = next(u for u in self.api("/api/units") if u["status"] == "AVAILABLE" and u["area"].startswith("GATE"))
        self.scout(unit)
        self.d.execute_script("""window.rang = 0; const make = AudioContext.prototype.createOscillator;
                                 AudioContext.prototype.createOscillator = function () { window.rang++; return make.call(this); };""")
        answer = self.api("/api/blocked", {"area": unit["area"], "why": "smoke", "danger": 1, "officer": "Khalid"})
        self.assertIn(unit["id"] + " told to get out and to take everybody along.", answer["message"])
        self.wait.until(lambda d: self.css("#evac.leave") and self.in_sight("#evac"), "without scrolling")
        # or "if you are still there", when one of the tests before has sent it somewhere
        self.assertRegex(self.text("#evac"), f"^DANGER WHERE YOU ARE\n?GET OUT of {unit['area']} .*and take everybody with you: {unit['area']} is not safe \\(smoke\\)\\. ")
        self.assertNotIn("GET OUT", self.d.find_element(By.ID, "news").text, "it is not said twice")
        self.shot("69-get-out")
        self.wait.until(lambda d: d.execute_script("return window.rang") > 3, "again and again")
        self.assertTrue(self.api("/api/message", {"unit": unit["id"], "text": "Meet the doctor at the door", "officer": "Khalid"})["ok"])
        self.wait.until(lambda d: "Meet the doctor at the door" in d.find_element(By.ID, "news").text)
        self.tap("#evac [data-act=read-leave]")
        self.wait.until(lambda d: not self.css("#evac [data-act=read-leave]"))
        self.assertIn("Meet the doctor at the door", self.text("#news"), "nobody has said that they have read this")
        time.sleep(1)
        rang = self.d.execute_script("return window.rang")
        time.sleep(11)
        self.assertEqual(rang, self.d.execute_script("return window.rang"), "they have read it")
        # one that a test before has sent there may be inside as well
        inside = lambda: self.api("/api/overview")["dangers"][0]["inside"].split(", ")
        self.assertIn(unit["id"], inside())
        self.tap("#evac [data-act=out]")
        self.wait.until(lambda d: self.css("#outAt option"))
        self.tap("#askYes")
        time.sleep(0.6)
        self.assertTrue(self.d.find_element(By.ID, "ask").is_displayed(), "it asks where")
        self.steadily(lambda: Select(self.d.find_element(By.ID, "outAt")).select_by_visible_text("SEC-1"), "to say where")
        self.tap("#askYes")
        self.wait.until(lambda d: [u["area"] for u in self.api("/api/units") if u["id"] == unit["id"]] == ["SEC-1"])
        self.wait.until(lambda d: not d.find_element(By.ID, "evac").is_displayed())
        self.assertNotIn(unit["id"], inside())
        self.assertNoScriptErrors()

    def test_70_on_scene_in_front_of_the_fire_is_a_question(self):
        """The control room read "on scene", and nobody was with the person inside."""
        self.phone()
        number, unit = self.fire_on_the_way("GATE-B")
        self.scout(next(u for u in self.api("/api/units") if u["id"] == unit))
        self.wait.until(lambda d: "STOP before GATE-B" in self.text("#task"))
        self.tap("[data-act=onscene]")
        self.wait.until(lambda d: "You were told to stop. Are you INSIDE? GATE-B" in d.find_element(By.ID, "askText").text)
        self.tap("#askNo")
        time.sleep(1)
        self.assertEqual("ASSIGNED", self.api(f"/api/incident?id={number}")["status"])
        self.assertIn("was told to stop before GATE-B", self.api("/api/onscene", {"id": number})["message"])
        self.tap("[data-act=onscene]")
        self.tap("#askYes")
        self.wait.until(lambda d: self.api(f"/api/incident?id={number}")["status"] == "ON_SCENE")
        self.assertTrue(any(f"{unit} IS INSIDE GATE-B for I{number}" in a["text"] for a in self.api("/api/alerts")))

    @only_chrome
    def test_71_what_nobody_has_read_yet_survives_a_restart(self):
        """The server was started again before the scout had read that they may go on: the words were gone, and nothing rang."""
        self.phone()
        number, unit = self.fire_on_the_way("GATE-B")
        self.scout(next(u for u in self.api("/api/units") if u["id"] == unit))
        self.wait.until(lambda d: "STOP before GATE-B" in self.text("#task"))
        self.tap("#ack")
        self.wait.until(lambda d: "(acknowledged)" in self.text("#task"))
        self.offline(True)    # the phone hears nothing of what comes now
        self.addCleanup(self.offline, False)
        self.api("/api/evacuate/end", {"officer": "Khalid"})
        self.api("/api/message", {"unit": unit, "text": "Meet the doctor at the door", "officer": "Khalid"})
        self.server.process.kill()
        self.server.process.wait(30)
        self.server.start()
        for _ in range(120):
            try: self.api("/api/overview"); break
            except OSError: time.sleep(0.5)
        self.d.execute_script("window.heard = 0; window.alarm = () => window.heard++")
        self.offline(False)
        self.wait.until(lambda d: self.css("#task .go"))
        self.assertEqual("GO ON: GATE-B\nThe STOP is over: you may go in now.", self.text("#task .go"))
        self.assertIn("Meet the doctor at the door", self.text("#news"))
        self.assertGreater(self.d.execute_script("return window.heard"), 0)

    def test_72_a_page_that_is_not_complete_says_so_and_loads_again(self):
        """One of the page's own files never came. The page looked as always, and nothing that was pressed did anything: a console
        without an SOS, "Send for help" without a word. So it stayed until somebody loaded it again."""
        pages = {"/": ["/console.js"], "/scout": ["/scout.js"], "/scout?refused": ["/net.js"], "/classic": ["/classic.js"],
                 "/console": ["/console.css"], "/help?area=GATE-B": ["/help.js", "/api/public/report"]}
        d = self.webkit("none") if WEBKIT else self.chrome("none")    # it would wait until the page is complete
        self.addCleanup(d.quit)
        wait = lambda seconds, done, what: WebDriverWait(d, seconds, 0.2, [WebDriverException]).until(done, what)
        tabs = {}
        for page, lost in pages.items():
            front = Front(self.base, *lost, refused="refused" in page)
            self.addCleanup(front.stop)
            if tabs: d.switch_to.new_window("tab")
            tabs[page] = d.current_window_handle
            d.get(front.base + page)
        # typed before the page is complete
        wait(10, lambda d: d.find_element(By.ID, "details").send_keys("my father has collapsed") or True, "to write something")
        for page in pages:
            d.switch_to.window(tabs[page])
            wait(10, lambda d: "NOT READY YET" in d.find_element(By.ID, "boot").text, "it says so: " + page)
        for page in pages:
            d.switch_to.window(tabs[page])
            wait(20, lambda d: d.execute_script("return window.cwReady && !document.getElementById('boot')"), "it is complete: " + page)
        d.switch_to.window(tabs["/console"])
        wait(5, lambda d: d.find_element(By.ID, "lgOfficer").is_displayed(), "the sign-in")
        d.execute_script("document.getElementById('lgOfficer').value = 'Khalid'")
        d.find_element(By.ID, "lgSubmit").click()
        wait(10, lambda d: "People on site" in d.find_element(By.TAG_NAME, "body").text, "the console works")
        # and the answer to a visitor's report is lost: it is sent again by itself, and the server counts it once
        d.switch_to.window(tabs["/help?area=GATE-B"])
        wait(3, lambda d: d.find_element(By.ID, "details").get_attribute("value") == "my father has collapsed", "it is there again")
        d.find_element(By.CSS_SELECTOR, "[data-kind=medical]").click()
        d.execute_script("arguments[0].scrollIntoView()", d.find_element(By.ID, "send"))
        d.find_element(By.ID, "send").click()
        said = lambda: d.find_element(By.ID, "out").text
        wait(3, lambda d: said() == "Sending...", "at once")
        wait(15, lambda d: said().startswith("No answer yet: trying again. If it is urgent, ask a member of staff."), "after 8 seconds")
        wait(10, lambda d: said().startswith("Thank you."), "then it is there")
        self.assertEqual(1, sum("my father has collapsed" in self.details(i["id"]) for i in self.api("/api/incidents")))

    def test_73_an_sos_stays_in_sight_on_every_page_and_sounds_again(self):
        """With "Reports" open it was three beeps, once, and a number that changed."""
        self.sign_in()
        self.open_view("Reports")
        self.d.execute_script("""window.rang = []; const make = AudioContext.prototype.createOscillator;
                                 AudioContext.prototype.createOscillator = function () { window.rang.push(performance.now()); return make.call(this); };""")
        self.click("h1")    # the browser allows sound after a click
        unit = next(u for u in self.api("/api/units") if u["status"] == "AVAILABLE" and not u["call"])
        self.assertTrue(self.api("/api/sos", {"unit": unit["id"], "text": "a man with a knife"})["ok"])
        call = self.calls()[0]
        self.wait.until(lambda d: f"SOS I{call['id']} at {call['area']} - {call['unit']} was sent and has not answered yet" in self.banners().replace("\n", " "))
        times = lambda: self.d.execute_script("const r = window.rang; return r.filter((t, k) => k === 0 || t - r[k - 1] > 5000).length")
        WebDriverWait(self.d, 25).until(lambda d: times() >= 2, "it sounds a second time by itself")
        # in Arabic the button says what it does: "Open" alone is there "it is open"
        self.click(".top-right [data-lang-btn]")
        self.wait.until(lambda d: self.text("#banners [data-act=call]") == "فتح الحالة")
        self.click(".top-right [data-lang-btn]")
        self.wait.until(lambda d: self.text("#banners [data-act=call]") == "Open case")
        # the button that opens it, and the "x" that closes it, in its middle
        self.click("#banners [data-act=call]")
        self.wait.until(lambda d: "a man with a knife" in self.text("#blade"))
        self.wait.until(lambda d: self.d.execute_script("""const x = document.querySelector('#blade .x'), r = x.getBoundingClientRect();
            return [0.15, 0.5, 0.85].every(y => document.elementFromPoint(r.x + r.width / 2, r.y + r.height * y) === x)"""), "nothing lies over the x")
        self.press("#blade .x", 0.05)
        self.wait.until(lambda d: not d.find_element(By.ID, "blade").is_displayed())
        # an alert from just before is still sounded now: the page looks every 3 seconds
        opened = self.api("/api/alerts")[0]["time"]
        time.sleep(7)
        self.d.execute_script("window.rang = []")
        time.sleep(17)
        # other alerts that sound may come meanwhile, for example that orders are not heard by the phones of earlier tests
        others = [a for a in self.api("/api/alerts") if a["time"] > opened and a["kind"] in ("SOS", "ALARM", "PROPOSAL", "EVACUATION", "SUPERVISION", "NO_ACK", "DELIVERY", "VISITOR")]
        self.assertLessEqual(times(), len(others), "somebody has opened it")
        self.api("/api/onscene", {"id": call["id"]})
        self.wait.until(lambda d: "SOS I" not in self.banners(), "somebody is there")

    def test_74_the_way_on_the_phone_leads_to_where_a_found_child_is_brought(self):
        """The message said ARRIVALS-1, the task and the map went on leading to where the child had been lost."""
        self.phone()
        self.assertTrue(self.api("/api/incidents", {"category": "LOST_PERSON", "area": "GATE-A", "details": "girl, 5, green dress"})["ok"])
        case = max(i["id"] for i in self.api("/api/incidents"))
        on_it = next(u for u in self.api("/api/units") if u["id"] == self.api(f"/api/incident?id={case}")["unit"])
        self.scout(on_it)
        task = lambda: self.text("#task")
        self.wait.until(lambda d: "Where: GATE-A" in task())
        finder = next(u for u in self.api("/api/units") if u["status"] == "AVAILABLE" and not u["call"])
        self.assertTrue(self.api("/api/found", {"id": case, "area": "GATE-B", "unit": finder["id"]})["ok"])
        self.wait.until(lambda d: "FOUND at GATE-B: go to ARRIVALS-1 to reunite the person with the reporter, then resolve." in task())
        self.assertIn("Where: ARRIVALS-1", task())
        self.assertNotIn("Where: GATE-A", task())
        self.assertRegex(task(), r"Route: (\[.*-> ARRIVALS-1\]|you are there)")
        self.assertIn(f"bring them to ARRIVALS-1. Route: ", self.api("/api/unit?id=" + finder["id"])["brings"])
        # and a danger is red, also when the scout has scrolled away from it
        self.api("/api/resolve", {"id": case, "note": "reunited"})
        here = next(u["area"] for u in self.api("/api/units") if u["id"] == on_it["id"])
        self.api("/api/position", {"unit": on_it["id"], "area": here})
        self.d.execute_script("scrollTo(0, document.body.scrollHeight)")
        self.assertTrue(self.api("/api/blocked", {"area": here, "why": "smoke", "danger": 1, "officer": "Khalid"})["ok"])
        self.wait.until(lambda d: self.d.execute_script("scrollTo(0, document.body.scrollHeight); const b = document.getElementById('unread'); return !b.hidden && getComputedStyle(b).backgroundColor") == "rgb(213, 0, 0)")

    def test_62_a_photo_that_comes_late_appears_in_the_open_window(self):
        """What a scout had written was kept back until the photo with it had arrived."""
        unit, photo = self.api("/api/units")[0]["id"], base64.b64encode(picture(60, 40, 10)).decode()
        self.assertTrue(self.api("/api/message", {"unit": unit, "from": "unit", "text": "this door does not open", "photo": "data:image/png;base64," + photo})["ok"])
        self.sign_in()
        self.open_view("Units and scouts")
        self.d.execute_script("""const f = window.fetch; window.fetch = (path, how) => !path.startsWith('/api/photo') ? f(path, how)
            : new Promise((come, not) => { const t = setTimeout(() => f(path, how).then(come, not), 7000); how.signal.addEventListener('abort', () => { clearTimeout(t); not(new Error('cut off')); }); });""")
        self.click(f"[data-act=umsg][data-arg='{unit}']")
        self.wait.until(lambda d: "this door does not open" in d.find_element(By.ID, "modal").text)
        self.assertEqual([], self.css("#modal .msg-photo"), "the photo is still on its way")
        self.wait.until(lambda d: d.execute_script("const i = document.querySelector('#modal .msg-photo'); return !!i && i.naturalWidth > 0"))

    def test_20_an_sos_is_heard_in_the_control_room(self):
        """Only the desktop console made a sound."""
        self.sign_in()
        label = lambda: self.d.find_element(By.ID, "soundLabel").get_attribute("textContent")   # hidden while it is on
        self.wait.until(lambda d: label() == "Sound on")
        self.d.execute_script("""window.rang = 0; const make = AudioContext.prototype.createOscillator;
                                 AudioContext.prototype.createOscillator = function () { window.rang++; return make.call(this); };""")
        # What an earlier test has left may ring in between, and should: an order that no phone has heard. Then it is tried again
        urgent = lambda: [(a["time"], a["text"]) for a in self.api("/api/alerts") if a["kind"] in ("SOS", "ALARM", "PROPOSAL", "EVACUATION", "SUPERVISION", "NO_ACK", "DELIVERY", "VISITOR")]
        for n in range(6):
            time.sleep(4)
            before = urgent()
            self.d.execute_script("window.rang = 0")
            self.api("/api/occupancy", {"area": "GATE-B", "count": 5 + n})   # nothing urgent
            time.sleep(4)
            rang = self.d.execute_script("return window.rang")
            if urgent() == before: break
        self.assertEqual(before, urgent())
        self.assertEqual(0, rang)
        self.d.execute_script("window.rang = 0")
        self.api("/api/sos", {"area": "GATE-A", "text": "fight"})
        self.wait.until(lambda d: d.execute_script("return window.rang") > 0)
        self.click("#soundBtn")
        self.assertEqual("Sound off", self.d.find_element(By.ID, "soundLabel").text)   # to be seen
        self.d.execute_script("window.rang = 0")
        self.api("/api/sos", {"area": "GATE-A", "text": "another"})
        time.sleep(4)
        self.assertEqual(0, self.d.execute_script("return window.rang"))

    # ---- fire, blocked doors, and what nobody has chosen -----------------------------------
    def test_43_a_fire_and_a_blocked_door_are_led_around(self):
        """The plan led 900 people through the burning area, and nobody could tell the program that a door was blocked."""
        self.sign_in()
        self.api("/api/alarm", {"area": "DUTYFREE-1", "text": "Fire"})
        self.wait.until(lambda d: "Nobody is led through: DUTYFREE-1 (Fire)" in d.find_element(By.ID, "banners").text)
        self.open_view("SOS and evacuation")
        self.choose("kArea", "ARRIVALS-1")
        self.wait.until(lambda d: [o.get_attribute("textContent") for o in self.css("#kTo option")] == ["the whole place", "BAGGAGE-1", "CURB-1", "TRAIN"], "its neighbours")
        self.choose("kTo", "TRAIN")
        self.steadily(lambda: self.d.find_element(By.ID, "kWhy").send_keys("door jammed"), "to write")
        time.sleep(3.2)    # drawn anew meanwhile: what was chosen stays
        self.click("form[data-form=block] button")
        self.toast("ARRIVALS-1 - TRAIN (door jammed) is marked as blocked: every route leads around it.")
        self.wait.until(lambda d: "BLOCKED ARRIVALS-1 - TRAIN (door jammed)" in self.body())
        self.assertEqual(["", "", ""], [self.d.find_element(By.ID, i).get_attribute("value") for i in ("kArea", "kTo", "kWhy")])
        self.click("main [data-act=propstart]")
        self.click("#modal [data-act=sure]")
        self.wait.until(lambda d: self.css(".exit-tag"), "the live plan")
        ways = self.d.execute_script("return [...document.querySelectorAll('main .tbl-wrap tr')].map(r => r.innerText.replace(/\\s+/g, ' '))")
        gate = [w for w in ways if w.startswith("GATE-A")]
        self.assertEqual(1, len(gate), ways)
        self.assertNotIn("DUTYFREE-1", gate[0])
        self.assertIn("CURB-2", gate[0])
        self.assertEqual(2, len(self.css("main svg.venue-map .no-way")), "a sign for the fire and one for the door")
        self.shot("43-around-the-fire")
        self.click("[data-act=unblock][data-arg='ARRIVALS-1|TRAIN']")
        self.wait.until(lambda d: "Open ARRIVALS-1 - TRAIN again?" in d.find_element(By.ID, "modal").text)
        self.click("#modal [data-act=sure]")
        self.toast("ARRIVALS-1 - TRAIN is open again")
        self.assertEqual(["DUTYFREE-1"], [d["area"] for d in self.api("/api/overview")["dangers"]])
        self.assertNoScriptErrors()

    def test_44_people_without_a_way_out_stand_first_in_the_plan(self):
        """And in Arabic the words for them do not say that there is no danger."""
        self.sign_in()
        self.api("/api/alarm", {"area": "DUTYFREE-1", "text": "Fire"})
        self.api("/api/blocked", {"area": "GATE-B", "to": "GATE-C", "why": "door jammed", "officer": "Khalid"})
        zone = self.api("/api/overview")["proposals"][0]["zone"]
        r = self.api("/api/proposal", {"decision": "start", "zone": zone, "officer": "Khalid"})
        self.assertIn("NO WAY OUT for 2 area(s)", r["message"])
        self.open_view("SOS and evacuation")
        self.wait.until(lambda d: len(self.css("tr.stuck")) == 2)
        self.assertIn("NO WAY OUT that avoids DUTYFREE-1 (Fire); through staff-only areas: [GATE-A -> APRON", self.text("main .tbl-wrap tbody tr:first-child"))
        self.assertTrue(self.css("main .tbl-wrap tbody tr:first-child.stuck"))
        self.in_arabic()
        self.wait.until(lambda d: "لا مخرج" in self.css("tr.stuck")[0].text)
        self.assertNotIn("لا خطر", self.text("tr.stuck"))

    def test_45_nobody_is_sent_into_the_fire_unless_a_person_chooses_who(self):
        """Somebody asked for water in the burning area, and a scout was sent there."""
        self.sign_in()
        self.api("/api/alarm", {"area": "GATE-B", "text": "Fire"})
        self.api("/api/evacuate", {"zone": "GATE-B", "officer": "Khalid"})
        self.click("[data-act=report]")
        Select(self.wait.until(EC.visibility_of_element_located((By.ID, "rCat")))).select_by_value("INFO")
        Select(self.d.find_element(By.ID, "rArea")).select_by_visible_text("GATE-B")
        self.d.find_element(By.ID, "rDetails").send_keys("Where can I buy water?")
        self.d.find_element(By.CSS_SELECTOR, "form[data-form=report] .btn-primary").click()
        self.toast("NOBODY IS SENT: GATE-B is being evacuated (Fire).")
        number = max(i["id"] for i in self.api("/api/incidents") if i["category"] == "INFO")
        self.open_incident(number)
        self.wait.until(lambda d: len(self.css("#bUnit option")) > 2)
        self.assertEqual("Choose a unit", self.text("#bUnit option"))
        self.click("form[data-form=reassign] button")
        time.sleep(0.5)
        self.assertIsNone(self.api(f"/api/incident?id={number}")["unit"], "nobody was chosen")
        unit, words = self.d.execute_script("const o = document.querySelectorAll('#bUnit option')[1]; return [o.value, o.textContent]")
        self.assertRegex(words, r"^A0\d - .+ \([A-Z0-9-]+, \d+ min\)$")
        self.steadily(lambda: Select(self.d.find_element(By.ID, "bUnit")).select_by_value(unit), "to choose the unit")
        time.sleep(0.6)
        self.click("form[data-form=reassign] button")
        self.toast("reassigned from the queue to " + unit)
        self.assertEqual(unit, self.api(f"/api/incident?id={number}")["unit"])

    def test_46_no_place_is_filled_in_by_itself(self):
        """The first area of the list was: whoever only pressed "Send SOS" sent help to the wrong place."""
        incidents = lambda: len(self.api("/api/incidents"))
        self.sign_in()
        before = incidents()
        self.click(".actions [data-act=sos]")
        self.wait.until(lambda d: self.css("#dArea"))
        self.click("form[data-form=sosd] .btn-sos")
        time.sleep(1)
        self.assertEqual(before, incidents(), "no place, no SOS")
        Select(self.d.find_element(By.ID, "dArea")).select_by_visible_text("GATE-C")
        time.sleep(0.6)
        self.click("form[data-form=sosd] .btn-sos")
        self.wait.until(lambda d: [i["area"] for i in self.calls()] == ["GATE-C"])
        self.open_view("SOS and evacuation")
        for field in ("sArea", "aArea", "kArea"):
            self.wait.until(lambda d: self.d.find_element(By.ID, field).get_attribute("value") == "", field)
            self.assertFalse(self.d.execute_script("return document.getElementById(arguments[0]).validity.valid", field), field)
        self.open_view("Lost persons")
        for field in ("lArea", "fpArea"):
            self.wait.until(lambda d: self.d.find_element(By.ID, field).get_attribute("value") == "", field)
        # the simple console
        self.simple_console()
        self.click("[data-act=sos]")
        self.wait.until(lambda d: "Choose where help is needed." in d.find_element(By.ID, "msg").text)
        self.assertEqual(1, len(self.calls()))
        self.steadily(lambda: Select(self.d.find_element(By.ID, "sosArea")).select_by_value("GATE-A"), "to choose")
        time.sleep(0.6)
        self.click("[data-act=sos]")
        self.wait.until(lambda d: len(self.calls()) == 2)
        self.wait.until(lambda d: self.d.find_element(By.ID, "sosArea").get_attribute("value") == "", "the next one asks again")
        # and visitors: neither the place nor what they need
        self.phone()
        self.d.get(self.base + "/help")
        self.d.find_element(By.ID, "details").send_keys("My father has fallen")
        before = incidents()
        self.d.execute_script("document.getElementById('send').scrollIntoView({block: 'center'})")
        self.tap("#send")
        self.wait.until(lambda d: self.in_sight("#ask"))
        self.assertEqual("Tap what you need first.", self.d.find_element(By.ID, "ask").text)
        self.tap("[data-kind=medical]")
        self.d.execute_script("document.getElementById('send').scrollIntoView({block: 'center'})")
        self.tap("#send")
        self.wait.until(lambda d: self.in_sight("#ask") and self.d.find_element(By.ID, "ask").text == "Choose where you are.")
        self.assertEqual(before, incidents())
        Select(self.d.find_element(By.ID, "area")).select_by_value("GATE-C")
        self.d.execute_script("document.getElementById('send').scrollIntoView({block: 'center'})")
        self.tap("#send")
        self.wait.until(lambda d: self.css("#out.ok"))
        self.assertEqual("MEDICAL", max(self.api("/api/incidents"), key=lambda i: i["id"])["category"])

    def test_47_a_visitor_in_an_evacuated_area_is_told_to_leave(self):
        """Everybody was told to stay where they are."""
        self.api("/api/evacuate", {"zone": "PASS-1", "officer": "Khalid"})
        self.phone()
        self.d.get(self.base + "/help?area=PASS-1")
        told = "This area is being evacuated: please leave it now towards Terminal 1 Kerbside and follow the staff. Do not use lifts."
        self.assertTrue(self.in_sight(".leave"))
        self.assertEqual(told, self.text(".leave"))
        self.tap("[data-kind=help]")
        self.d.find_element(By.ID, "details").send_keys("Where is the exit?")
        self.d.execute_script("document.getElementById('send').scrollIntoView({block: 'center'})")
        self.tap("#send")
        self.wait.until(lambda d: self.css("#out.ok"))
        self.assertIn(told, self.d.find_element(By.ID, "out").text)
        self.assertNotIn("stay where you are", self.d.find_element(By.ID, "out").text)
        self.in_arabic()
        self.wait.until(lambda d: "يجري إخلاء هذه المنطقة" in self.css(".leave")[0].text)

    def test_48_a_scout_sees_where_nobody_is_led_through(self):
        self.api("/api/alarm", {"area": "PASS-1", "text": "Fire"})
        self.phone()
        unit = [u for u in self.api("/api/units") if u["id"] == "A06"][0]
        self.scout(unit)
        self.wait.until(lambda d: "Lead nobody through: PASS-1 (Fire)" in d.find_element(By.ID, "blocked").text)
        self.api("/api/evacuate", {"zone": "PASS-1", "officer": "Khalid"})
        self.wait.until(lambda d: "Keep everyone away from PASS-1 (Fire)." in d.find_element(By.ID, "evac").text)
        self.wait.until(lambda d: not d.find_element(By.ID, "blocked").is_displayed(), "the order says it")

    def fire_on_the_way(self, area):
        """Somebody is on the way to a person in an area, and a fire breaks out there. Returns the incident and the unit."""
        number = self.report("MEDICAL", area, "A man has fallen")
        unit = self.api(f"/api/incident?id={number}")["unit"]
        self.assertTrue(unit)
        self.api("/api/ack", {"unit": unit})
        self.api("/api/alarm", {"area": area, "text": "Fire"})
        self.api("/api/evacuate", {"zone": area, "officer": "Khalid"})
        return number, unit

    def test_50_a_scout_who_walks_towards_a_fire_sees_stop_and_no_way_in(self):
        """The order to stop stood at the bottom, under Messages, and the task above it went on showing the way into the fire."""
        self.phone()
        number = self.report("MEDICAL", "GATE-B", "A man has fallen")
        unit = [u for u in self.api("/api/units") if u["id"] == self.api(f"/api/incident?id={number}")["unit"]][0]
        self.scout(unit)
        task = lambda: self.d.find_element(By.ID, "task").text
        self.wait.until(lambda d: "-> GATE-B]" in task())
        self.tap("#ack")
        self.wait.until(lambda d: "(acknowledged)" in task())
        self.d.execute_script("""window.rang = 0; const make = AudioContext.prototype.createOscillator;
                                 AudioContext.prototype.createOscillator = function () { window.rang++; return make.call(this); };""")
        self.api("/api/alarm", {"area": "GATE-B", "text": "Fire"})
        self.api("/api/evacuate", {"zone": "GATE-B", "officer": "Khalid"})
        self.wait.until(lambda d: self.css("#task .halt") and self.in_sight("#task .halt"), "without scrolling")
        self.assertIn("STOP before GATE-B\nGATE-B is being evacuated (Fire)\nDo not go in.", task())
        self.assertNotIn("->", task())
        self.assertEqual([], self.css("#map polyline"))
        self.assertIn("PLEASE ACKNOWLEDGE", task(), "that the task was acknowledged says nothing about this")
        time.sleep(4)
        rang = self.d.execute_script("return window.rang")
        self.assertGreater(rang, 0)
        self.wait.until(lambda d: d.execute_script("return window.rang") > rang, "again and again")
        self.tap("#ack")
        self.wait.until(lambda d: "(acknowledged)" in task())
        self.assertEqual("waits before GATE-B - decide", self.api(f"/api/incident?id={number}")["device"])
        self.in_arabic()
        self.wait.until(lambda d: "توقف قبل GATE-B" in task() and "لا تدخل." in task())
        self.api("/api/stopped", {"id": number, "decision": "go"})
        self.wait.until(lambda d: "-> GATE-B]" in task())
        self.assertEqual("تحذير، حريق في GATE-B: لا تعرّض نفسك للخطر.", self.text("#task .halt"))
        self.assertEqual("ادخل: GATE-B\nقررت غرفة التحكم أن تدخل.", self.text("#task .go"))
        self.d.execute_script("cwLang.set('en')")
        self.wait.until(lambda d: "WARNING, Fire at GATE-B: do not put yourself at risk." in task())
        self.assertEqual("GO IN: GATE-B\nThe control room has decided that you go in.", self.text("#task .go"))

    def test_59_who_waited_before_a_fire_reads_that_they_may_go_in(self):
        """The yellow STOP went away and the phone rang, but the words "GO ON" stood nowhere: a guess, in front of a fire."""
        self.phone()
        number, unit = self.fire_on_the_way("GATE-B")
        self.scout([u for u in self.api("/api/units") if u["id"] == unit][0])
        task = lambda: self.d.find_element(By.ID, "task").text
        self.wait.until(lambda d: "STOP before GATE-B" in task())
        self.tap("#ack")
        self.wait.until(lambda d: "(acknowledged)" in task())
        self.assertEqual([], self.css("#task .go"))
        self.api("/api/evacuate/end", {"officer": "Khalid"})
        self.wait.until(lambda d: self.css("#task .go") and self.in_sight("#task .go"), "without scrolling")
        self.assertEqual("GO ON: GATE-B\nThe STOP is over: you may go in now.", self.text("#task .go"))
        self.assertEqual([], self.css("#task .halt"))
        self.tap("#ack")
        self.wait.until(lambda d: "(acknowledged)" in task())
        self.assertEqual([], self.css("#task .go"), "read")
        # the fire is out, but the door there is jammed: then nobody says "you may go in now"
        self.api("/api/alarm", {"area": "GATE-B", "text": "Fire"})
        self.api("/api/evacuate", {"zone": "GATE-B", "officer": "Khalid"})
        self.wait.until(lambda d: "STOP before GATE-B" in task())
        self.api("/api/blocked", {"area": "GATE-B", "why": "door jammed", "officer": "Khalid"})
        self.api("/api/evacuate/end", {"officer": "Khalid"})
        self.wait.until(lambda d: "GO ON: GATE-B\nGATE-B is blocked: door jammed." == self.text("#task .halt"))
        self.assertEqual([], self.css("#task .go"))
        # whoever says that they are inside a burning place is not told to go on, as if it were safe
        self.api("/api/blocked/end", {"area": "GATE-B", "officer": "Khalid"})
        self.api("/api/alarm", {"area": "GATE-B", "text": "Fire"})
        self.api("/api/evacuate", {"zone": "GATE-B", "officer": "Khalid"})
        self.wait.until(lambda d: "STOP before GATE-B" in task())
        self.api("/api/position", {"unit": unit, "area": "GATE-B"})
        self.wait.until(lambda d: "WARNING, Fire at GATE-B: do not put yourself at risk." == self.text("#task .halt") and "you are there" in task())
        self.assertEqual([], self.css("#task .go"))
        self.assertNotIn("GO ON", task())

    def test_60_what_is_over_is_said_and_what_was_said_before_is_no_news(self):
        """The phone rang and showed nothing: the child had been found, or was to be brought to another place than the one that was
        being evacuated now. And whoever moved in an evacuation read the order for the place they had come from."""
        self.phone()
        news = lambda: self.d.find_element(By.ID, "news").text
        self.assertTrue(self.api("/api/incidents", {"category": "LOST_PERSON", "area": "GATE-A", "details": "boy, 6, red shirt", "contact": "his mother"})["ok"])
        case = max(i["id"] for i in self.api("/api/incidents"))
        on_it = self.api(f"/api/incident?id={case}")["unit"]
        unit = [u for u in self.api("/api/units") if u["status"] == "AVAILABLE" and u["id"] != on_it][0]
        self.scout(unit)
        self.wait.until(lambda d: f"LOOKOUT I{case}: boy, 6, red shirt" in news())
        self.assertTrue(self.api("/api/found", {"id": case, "area": "GATE-A", "by": "a visitor"})["ok"])
        self.wait.until(lambda d: f"STAND DOWN lookout I{case}: found at GATE-A. Thank you." in news())
        self.assertNotIn("LOOKOUT", news(), "neither the search, nor as the first word of its end")
        # the place where the child is brought to
        self.assertTrue(self.api("/api/evacuate", {"zone": "T1 Landside", "officer": "Khalid"})["ok"])
        self.wait.until(lambda d: f"NEW MEETING POINT for I{case}: " in news() and "NOT ARRIVALS-1. Bring the person there." in news())
        # an order for the place where the unit was before
        self.api("/api/position", {"unit": unit["id"], "area": "CHECKIN-1"})
        self.wait.until(lambda d: "guide everyone from CHECKIN-1" in d.find_element(By.ID, "evac").text)
        self.api("/api/position", {"unit": unit["id"], "area": "SEC-1"})
        self.wait.until(lambda d: "guide everyone from SEC-1" in d.find_element(By.ID, "evac").text)
        self.assertNotIn("EVACUAT", news())
        self.assertIn("guide everyone from CHECKIN-1", self.d.find_element(By.ID, "msgs").text, "it is still under Messages")
        shown = lambda kind, text: self.d.execute_script("""const m = { time: '2026-12-27T14:07:30', kind: arguments[0], incident: 0, text: arguments[1] };
            const e = document.createElement('div'); e.innerHTML = line(m); return isElsewhere(m, now) ? '' : e.innerText""", kind, text)
        for kind, text in (("EVACUATE", "Evacuation of B ended by Ann, but the evacuation of A GOES ON."), ("CANCELLED", "STOP: do not go to GATE-B any more, it burns there. Wait for your next task."),
                           ("TASK", "ANOTHER WAY to I1001 at BAR: [GATE -> BAR]."), ("MOVE", "STAND DOWN reinforcement at HALL: it has been calm for 10 min. Stay where you are.")):
            self.assertEqual("14:07 " + text, shown(kind, text))
        self.assertEqual("14:07 MESSAGE CALL ME", shown("MESSAGE", "CALL ME"))
        self.assertNoScriptErrors()

    def test_56_an_old_press_does_not_say_that_stop_was_read(self):
        """A scout acknowledged the task where there is no network. The press arrived after a fire had broken out: it counted for
        STOP, the phone made no sound, and nobody reminded the scout."""
        self.phone()
        number = self.report("MEDICAL", "GATE-B", "A man has fallen")
        unit = [u for u in self.api("/api/units") if u["id"] == self.api(f"/api/incident?id={number}")["unit"]][0]
        self.scout(unit)
        shown = lambda id: self.d.find_element(By.ID, id).text
        self.wait.until(lambda d: "-> GATE-B]" in shown("task") and "PLEASE ACKNOWLEDGE" in shown("task"))
        self.d.execute_script("""window.cut = true; const f = window.fetch;
                                 window.fetch = (...a) => window.cut ? Promise.reject(new TypeError('no network')) : f(...a);""")
        self.tap("#ack")
        self.wait.until(lambda d: "NOT SENT YET: Acknowledge" in shown("wait"))
        self.api("/api/alarm", {"area": "GATE-B", "text": "Fire"})
        self.api("/api/evacuate", {"zone": "GATE-B", "officer": "Khalid"})
        self.d.execute_script("window.cut = false")
        self.wait.until(lambda d: "STOP before GATE-B" in shown("task"))
        self.wait.until(lambda d: shown("wait") == "")
        mine = lambda: self.api("/api/unit?id=" + unit["id"])["task"]
        self.assertFalse(mine()["acknowledged"], "STOP has not been read yet")
        self.assertIn("PLEASE ACKNOWLEDGE", shown("task"))
        self.tap("#ack")
        self.wait.until(lambda d: "(acknowledged)" in shown("task"))
        self.assertTrue(mine()["acknowledged"])
        self.assertNoScriptErrors("/api/ack")

    @only_chrome
    def test_57_a_photo_gets_through_a_slow_connection(self):
        """The server cuts a request off after 5 seconds. A photo that took longer was tried again for ever, always in the same size."""
        photo = os.path.join(self.server.dir, "photo.png")
        with open(photo, "wb") as f: f.write(picture(1600, 1200, 10))
        unit = self.api("/api/units")[1]
        self.scout(unit)
        self.d.find_element(By.ID, "mtext").send_keys("smoke near the stairs")
        self.d.find_element(By.ID, "mphoto").send_keys(photo)
        self.addCleanup(self.offline, False)
        self.d.set_network_conditions(offline=False, latency=20, download_throughput=2_000_000, upload_throughput=30_000)
        self.click("[data-act=send]")
        mine = lambda: [m for m in self.api("/api/messages?unit=" + unit["id"]) if m["text"].startswith("smoke near the stairs")]
        self.wait.until(lambda d: "NOT SENT YET: Message" in d.find_element(By.ID, "wait").text, "it is too large at first")
        WebDriverWait(self.d, 50).until(lambda d: mine())
        self.assertEqual([True], [m["photo"] for m in mine()])
        self.wait.until(lambda d: d.find_element(By.ID, "wait").text == "")

    def test_58_an_open_incident_covers_neither_sos_nor_evacuate(self):
        """Its panel lay over "Report incident", "Evacuate" and "SOS", and in a control room an incident is open most of the time."""
        number = self.report("MEDICAL", "GATE-C", "fainted")
        self.sign_in()
        window = self.d.get_window_size()
        self.addCleanup(self.d.set_window_size, window["width"], window["height"])
        self.open_view("Incidents")
        self.click(f"#main [data-act=inc][data-arg='{number}']")
        self.wait.until(lambda d: f"I{number} - " in d.find_element(By.ID, "blade").text)
        for width in (1440, 1024):
            self.d.set_window_size(width, 900)
            for far in (0, 1):
                self.d.execute_script("scrollTo(0, document.body.scrollHeight * arguments[0])", far)
                for button in ("[data-act=report]", "[data-arg=emergency]", "[data-act=sos]"):
                    self.wait.until(lambda d: self.d.execute_script("""
                        const b = document.querySelector('.page-head ' + arguments[0]), r = b.getBoundingClientRect();
                        return b.contains(document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2));""", button), f"{button}, {width} wide, scrolled by {far}")
            self.assertGreater(self.d.execute_script("const r = document.getElementById('blade').getBoundingClientRect(); return innerHeight - r.top"), 400, "and there is room enough for the incident")
        self.click(".page-head [data-act=sos]")
        self.wait.until(lambda d: "SOS" in d.find_element(By.ID, "modal").text)
        self.click("#modal [data-act=close]")
        self.assertNoScriptErrors()

    def test_51_the_control_room_decides_whether_a_unit_goes_in(self):
        """A unit stood before the fire and waited for a decision that no console asked for."""
        number, unit = self.fire_on_the_way("GATE-B")
        self.sign_in()
        self.wait.until(lambda d: unit + " waits before GATE-B - decide" in self.body())
        self.click(f"[data-act=go][data-arg='incident:{number}']")
        self.wait.until(lambda d: self.css(".decide") and "GATE-B is being evacuated (Fire)" in self.css(".decide")[0].text)
        self.click("[data-act=goin]")
        self.wait.until(lambda d: f"Send {unit} into GATE-B?" in d.find_element(By.ID, "modal").text)
        self.assertTrue(self.api(f"/api/incident?id={number}")["stopped"], "not before the second press")
        self.click("#modal [data-act=sure]")
        self.toast(f"{unit} goes in for I{number}.")
        self.wait.until(lambda d: not self.css(".decide"))
        self.wait.until(lambda d: "waits before GATE-B - decide" not in self.body(), "and nobody asks about the unit that looks after the alarm")
        self.assertNoScriptErrors()
        # and in the simple console, which has no details of an incident
        self.api("/api/evacuate/end", {"officer": "Khalid"})
        self.api("/api/resolve", {"id": number, "note": "he is well"})
        number, unit = self.fire_on_the_way("DUTYFREE-1")
        self.simple_console()
        self.d.find_element(By.ID, "officer").send_keys("Khalid")
        self.wait.until(lambda d: unit + " waits before DUTYFREE-1" in d.find_element(By.ID, "review").text)
        self.click("[data-act=call-back]")
        self.wait.until(lambda d: self.api(f"/api/incident?id={number}")["unit"] is None)
        self.wait.until(lambda d: unit + " waits before DUTYFREE-1" not in d.find_element(By.ID, "review").text)

    def test_52_somebody_to_whom_nobody_is_sent_is_not_forgotten(self):
        """He waited for a free unit when the fire broke out. Nobody was sent any more, and the list said "waiting in the queue"."""
        while "No suitable unit" not in self.api("/api/incidents", {"category": "MEDICAL", "area": "CURB-1", "details": "elsewhere"})["message"]: pass
        number = self.report("MEDICAL", "GATE-B", "A man has fallen")
        self.api("/api/alarm", {"area": "GATE-B", "text": "Fire"})
        self.api("/api/evacuate", {"zone": "GATE-B", "officer": "Khalid"})
        self.assertIn(("EVACUATION", f"I{number} Medical emergency at GATE-B: NOBODY IS SENT, GATE-B is being evacuated (Fire). TELL THE EMERGENCY"
                       " SERVICES: this person may not get out alone. If one of your units must go, choose it yourself"),
                      [(a["kind"], a["text"]) for a in self.api("/api/alerts")])
        self.simple_console()
        self.wait.until(lambda d: f"I{number} Medical emergency at GATE-B: NOBODY IS SENT" in d.find_element(By.ID, "review").text)
        self.sign_in()
        chip = f"[data-act=go][data-arg='incident:{number}']"
        self.wait.until(lambda d: self.css(chip) and self.css(chip)[0].text == f"I{number} at GATE-B: nobody is sent - decide")
        self.click(chip)
        self.wait.until(lambda d: self.css(".decide") and "NOBODY IS SENT to GATE-B" in self.css(".decide")[0].text)
        self.assertIn("TELL THE EMERGENCY SERVICES: this person may not get out alone.", self.text(".decide"))
        self.in_arabic()
        self.wait.until(lambda d: "أبلغ خدمات الطوارئ: قد لا يستطيع هذا الشخص الخروج وحده" in self.css(".decide")[0].text)
        self.assertEqual(f"I{number} في GATE-B: لا يُرسل أحد - قرّر", self.text(chip))
        self.d.execute_script("cwLang.set('en')")
        self.assertNoScriptErrors()
        self.api("/api/evacuate/end", {"officer": "Khalid"})
        self.assertEqual("waiting in the CRITICAL queue", self.api(f"/api/incident?id={number}")["device"])
        self.wait.until(lambda d: not self.css(".decide") and "nobody is sent - decide" not in self.body(), "nothing to decide any more")

    def test_53_an_evacuation_asks_where_the_danger_is(self):
        """An officer heard of a fire by radio and started at once: the plan led through it, and nothing said so."""
        self.sign_in()
        self.open_view("SOS and evacuation")
        unknown = "Nobody has said where the danger is: the ways out may lead through it."
        way = lambda: [w for w in self.d.execute_script("return [...document.querySelectorAll('main .tbl-wrap tr')].map(r => r.innerText.replace(/\\s+/g, ' '))")
                       if w.startswith("GATE-A")]
        def start(place):
            self.choose("eZone", "T1 Airside")
            self.click("form[data-form=preview] [type=submit]")
            self.wait.until(lambda d: self.css("[data-act=evacstart]"))
            self.click("[data-act=evacstart]")
            ask = Select(self.wait.until(lambda d: self.css("#evDanger"))[0])
            self.assertEqual("not known yet: the ways out may lead through it", ask.first_selected_option.text)
            if place: ask.select_by_visible_text(place)
            time.sleep(0.6)
            self.click("[data-act=evacgo]")
            self.wait.until(lambda d: "is in progress" in self.body() and way())
        start(None)
        self.wait.until(lambda d: unknown in self.body())
        self.assertIn("DUTYFREE-1", way()[0])
        self.in_arabic()
        self.wait.until(lambda d: "لم يذكر أحد مكان الخطر: قد تمر طرق الخروج عبره." in self.body())
        self.d.execute_script("cwLang.set('en')")
        self.click(".btn-green[data-act=evacend]")
        self.click("#modal [data-act=sure]")
        self.wait.until(lambda d: not self.api("/api/overview")["evacuations"])
        start("DUTYFREE-1")
        self.wait.until(lambda d: way() and "DUTYFREE-1" not in way()[0])
        self.assertNotIn(unknown, self.body())
        self.assertIn("NOT SAFE DUTYFREE-1 (danger)", self.body())
        self.assertNoScriptErrors()

    def test_54_one_slip_does_not_say_that_the_danger_is_over(self):
        """One press on "End evacuation" told every unit so, and a scout who waited before the fire to go in. "Dismiss" did the same."""
        dangers = lambda: [d["area"] for d in self.api("/api/overview")["dangers"]]
        number, unit = self.fire_on_the_way("GATE-B")
        means = self.api("/api/overview")["ifEnded"]
        self.assertTrue(means.startswith(f"From then on routes and units lead through GATE-B (Fire) again. {unit} goes on into GATE-B at once."), means)
        # the simple console asks in the button, and says what follows
        self.simple_console()
        self.d.find_element(By.ID, "officer").send_keys("Khalid")
        self.click("[data-act=evacuate-end]")
        self.wait.until(lambda d: d.find_element(By.ID, "msg").text == means)
        self.assertEqual("Press again if the danger is over", self.text("[data-act=evacuate-end]"))
        self.assertTrue(self.in_sight("#msg"), "the button is far down the page")
        self.assertEqual("GATE-B", self.api("/api/overview")["evacuation"])
        # the web console in a dialog
        self.sign_in()
        self.open_view("SOS and evacuation")
        self.click(".btn-green[data-act=evacend]")
        asked = self.wait.until(lambda d: "End the evacuation of GATE-B?" in d.find_element(By.ID, "modal").text and d.find_element(By.ID, "modal").text)
        self.assertIn("Every unit is told to resume normal duties. Only do this if you know that the danger is over.", asked)
        self.assertIn(means, asked)
        self.in_arabic()
        self.wait.until(lambda d: f"تواصل {unit} إلى داخل GATE-B فوراً." in d.find_element(By.ID, "modal").text)
        self.d.execute_script("cwLang.set('en')")
        self.click("#modal [data-act=close]")
        time.sleep(1)
        self.assertEqual("GATE-B", self.api("/api/overview")["evacuation"])
        self.assertEqual(["GATE-B"], dangers())
        self.assertEqual("GATE-B is being evacuated (Fire)", self.api(f"/api/incident?id={number}")["stopped"])
        self.click(".btn-green[data-act=evacend]")
        self.click("#modal [data-act=sure]")
        self.wait.until(lambda d: not self.api("/api/overview")["evacuations"])
        self.assertEqual([], dangers())
        # and a fire alarm that somebody dismisses
        self.no_proposals()
        self.api("/api/alarm", {"area": "GATE-C", "text": "Fire"})
        dismiss = f"main [data-act=propdismiss][data-arg='{self.api('/api/overview')['proposals'][0]['zone']}']"
        self.wait.until(lambda d: self.css(dismiss))
        self.click(dismiss)
        self.wait.until(lambda d: "From then on routes and units lead through GATE-C (Fire) again." in d.find_element(By.ID, "modal").text)
        self.click("#modal [data-act=close]")
        self.assertEqual(["GATE-C"], dangers())
        self.click(dismiss)
        self.click("#modal [data-act=sure]")
        self.wait.until(lambda d: not dangers())
        self.assertNoScriptErrors()

    def test_55_a_second_fire_does_not_end_with_the_first(self):
        """It was reported while the question about the first stood on the screen, and "the danger is over" was said of both."""
        no = "NOT DONE: something has changed since you were asked. Look at it, then decide again."
        dangers = lambda: sorted(d["area"] for d in self.api("/api/overview")["dangers"])
        self.fire_on_the_way("GATE-B")
        self.sign_in()
        self.open_view("SOS and evacuation")
        self.click(".btn-green[data-act=evacend]")
        self.wait.until(lambda d: "End the evacuation of GATE-B?" in d.find_element(By.ID, "modal").text)
        self.api("/api/alarm", {"area": "GATE-C", "text": "Smoke"})
        self.wait.until(lambda d: "GATE-C (Smoke)" in self.body())
        self.click("#modal [data-act=sure]")
        self.toast(no)
        self.assertEqual("GATE-B", self.api("/api/overview")["evacuation"])
        self.assertEqual(["GATE-B", "GATE-C"], dangers())
        # the simple console: its question stays on the button, although the page is drawn anew every 3 seconds
        self.simple_console()
        self.d.find_element(By.ID, "officer").send_keys("Khalid")
        zone = [p["zone"] for p in self.api("/api/overview")["proposals"] if "GATE-C" in p["reason"]][0]
        dismiss = f"#banner [data-act=propose-dismiss][data-zone='{zone}']"
        words = lambda: self.d.execute_script("const b = document.querySelector(arguments[0]); return b && b.textContent", dismiss)
        anew = "window.drawn = 0; new MutationObserver(() => window.drawn++).observe(document.getElementById('banner'), {childList: true})"
        self.wait.until(lambda d: words() == "Dismiss")
        self.d.execute_script(anew)
        self.click(dismiss)
        self.wait.until(lambda d: d.execute_script("return window.drawn") >= 2)
        self.assertEqual("Press again if there is no danger", words())
        self.api("/api/alarm", {"area": "GATE-C", "text": "Smoke"})   # a second detector
        self.click(dismiss)
        self.wait.until(lambda d: no in d.find_element(By.ID, "msg").text)
        self.assertEqual(["GATE-B", "GATE-C"], dangers())
        self.wait.until(lambda d: words() == "Dismiss")
        self.wait.until(lambda d: d.execute_script("return got.s.dangerState") == self.api("/api/overview")["dangerState"])
        self.click(dismiss)
        self.wait.until(lambda d: words() == "Press again if there is no danger")
        self.d.execute_script("window.drawn = 0")
        self.wait.until(lambda d: d.execute_script("return window.drawn") >= 1)
        self.click(dismiss)
        self.wait.until(lambda d: dangers() == ["GATE-B"])
        # nobody answers: the button is what it was
        self.click("[data-act=evacuate-end]")
        self.wait.until(lambda d: self.css("[data-act=evacuate-end]")[0].text == "Press again if the danger is over")
        self.wait.until(lambda d: self.css("[data-act=evacuate-end]")[0].text == "End evacuation")
        self.assertEqual(["GATE-B"], dangers())
        self.assertNoScriptErrors("/api/evacuate/end", "/api/proposal")

    def test_49_the_control_room_sees_that_a_phone_is_silent(self):
        """It learned after two minutes that an SOS had gone to a phone that was asleep."""
        self.api("/api/unit?id=A03")    # the phone of A03 asks once, and falls asleep
        self.sign_in()
        silent = lambda: [u for u in self.api("/api/units") if u["id"] == "A03"][0]["silent"]
        WebDriverWait(self.d, 90).until(lambda d: silent())
        self.wait.until(lambda d: re.search(r"\d+ phones? silent - call by radio", self.body()))
        r = self.api("/api/sos", {"area": "DUTYFREE-1", "text": "fight"})
        # A03 stands there, but the program may have moved another unit there meanwhile: its phone is silent as well
        sent = re.search(r"assigned to (A\d+)\. CALL \1 BY RADIO NOW: (its phone has been silent for |it has no phone connected)", r["message"])
        self.assertTrue(sent, r["message"])
        self.open_view("Units and scouts")
        self.wait.until(lambda d: f"phone silent: call {sent.group(1)} by radio" in self.body())



class PersonalLoginsTest(ConsoleCase):
    """A server with users: an officer (needs an authenticator app) and an operator."""
    USERS = (("omar", "OFFICER", "Seven-green-lamps-9"), ("olga", "OPERATOR", "Quiet-river-stones-4"))
    SCOUT_KEY = "the-scouts-of-the-airport"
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

    def test_4_a_console_nobody_touches_goes_on_watching(self):
        """After half an hour it stood on the sign-in page, and an SOS was neither shown nor heard."""
        self.log_in("olga", "Quiet-river-stones-4")
        self.toast("Signed in as olga (OPERATOR)")
        self.wait.until(lambda d: "People on site" in self.body())
        token = self.d.execute_script("return localStorage.getItem('cw.token')")
        # as when the half hour is over: the server answers nothing any more but whether there is an SOS
        self.d.execute_script("""window.rang = 0; let last = -9999; const make = AudioContext.prototype.createOscillator;
            AudioContext.prototype.createOscillator = function () {
                if (performance.now() - last > 1000) window.rang++;   // three tones are one ring
                last = performance.now(); return make.call(this); };
            window.over = true; const ask = window.fetch;
            window.fetch = (p, o) => window.over && !/watch|login|logout|me$/.test(p) ? Promise.resolve(new Response('{"ok":false}', { status: 401 })) : ask(p, o);""")
        self.wait.until(EC.visibility_of_element_located((By.ID, "lgUser")))
        self.wait.until(lambda d: "An SOS is still shown and sounded here." in d.find_element(By.ID, "lgWatch").text)
        self.assertFalse(self.d.find_element(By.ID, "app").is_displayed())
        self.assertEqual("olga", self.d.find_element(By.ID, "lgUser").get_attribute("value"))
        self.d.execute_script("window.rang = 0")
        sos = lambda text: urllib.request.urlopen(urllib.request.Request(self.base + "/api/sos", data=("area=GATE-B&text=" + text).encode(),
                                                                         headers={"Authorization": "Bearer " + token}), timeout=10).read()
        sos("Omar+has+a+knife")
        self.wait.until(lambda d: "SOS: GATE-B - Gates B1-B6" in d.find_element(By.ID, "lgWatch").text)
        self.wait.until(lambda d: d.execute_script("return window.rang") > 0, "and heard")
        self.assertNotIn("knife", self.body(), "anybody may be standing there")
        self.assertIn("SOS", self.d.title)
        # twice more: once it can be another alert, such as that no officer has checked in
        WebDriverWait(self.d, 50).until(lambda d: d.execute_script("return window.rang") >= 3, "again and again, until somebody comes")
        self.d.execute_script("window.over = false")
        self.d.find_element(By.ID, "lgPass").send_keys("Quiet-river-stones-4", Keys.ENTER)
        self.wait.until(lambda d: "People on site" in self.body())
        self.assertFalse(self.d.find_element(By.ID, "lgWatch").is_displayed())
        self.assertNotIn("SOS", self.d.title)
        refused = self.d.execute_async_script("const done = arguments[1]; fetch('/api/watch', {headers: {Authorization: 'Bearer ' + arguments[0]}}).then(r => done(r.status))", token)
        self.assertEqual(401, refused, "the old session has ended")

    def test_5_a_stranger_who_tries_keys_silences_nobody(self):
        """Behind the same router all share one limit. One who tried keys used it up, and a scout's SOS got "too many requests"."""
        self.d.get(self.base + "/scout")
        self.wait.until(EC.visibility_of_element_located((By.ID, "uid"))).send_keys("A03")
        self.d.find_element(By.ID, "key").send_keys(self.SCOUT_KEY)
        self.click("[data-act=start]")
        shown = lambda id: self.d.find_element(By.ID, id).text
        self.wait.until(lambda d: "A03" in shown("who"))
        until, said = time.time() + 14, []
        def stranger(n):
            c = http.client.HTTPConnection(self.base.split("//")[1], timeout=10)
            while time.time() < until:
                c.request("GET", "/api/overview", headers={"X-Api-Key": f"guess-{n}-{len(said)}"})
                r = c.getresponse(); r.read(); said.append(r.status)
                time.sleep(0.02)
            c.close()
        them = [threading.Thread(target=stranger, args=(n,)) for n in range(4)]
        for t in them: t.start()
        self.wait.until(lambda d: said and said[-1] == 429)
        time.sleep(3.5)   # the page has asked again meanwhile
        self.click("#sos")
        self.click("#askYes")
        self.wait.until(lambda d: "assigned to" in shown("out") or "NO UNIT" in shown("out"))
        self.assertLess(time.time(), until, "while it went on")
        self.assertEqual("", shown("wait") + shown("net"))
        for t in them: t.join()
        self.assertGreater(said.count(429), 100)

    def assertNoScriptErrorsExceptRefusals(self):
        errors = [e["message"] for e in self.d.get_log("browser") if e["level"] == "SEVERE" and "/api/login" not in e["message"]]
        self.assertEqual([], errors)


if __name__ == "__main__":
    unittest.main(verbosity=2)
