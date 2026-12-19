"""Selenium end-to-end tests for the CrowdWatch web console.

Starts its own CrowdWatch server (airport venue) on a free port from a throwaway copy of program/,
drives headless Chrome through the console like an operator would, and checks the result through
the JSON API. Run:  python3 testing/selenium/test_web_console.py
Settings: CHROME (browser binary) and CHROMEDRIVER (a driver that matches the browser's major version).
"""
import json, os, shutil, socket, subprocess, sys, tempfile, time, unittest, urllib.parse, urllib.request
import urllib.error
from selenium import webdriver
from selenium.webdriver.chrome.service import Service
from selenium.webdriver.common.by import By
from selenium.webdriver.support import expected_conditions as EC
from selenium.webdriver.support.ui import Select, WebDriverWait

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0)); return s.getsockname()[1]


class WebConsoleTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.dir = tempfile.mkdtemp(prefix="cw-selenium-")
        shutil.copytree(os.path.join(ROOT, "program"), cls.dir, dirs_exist_ok=True,
                        ignore=shutil.ignore_patterns("crowdwatch-data", "build"))
        cls.port = free_port()
        cls.base = f"http://127.0.0.1:{cls.port}"
        cls.log = open(os.path.join(cls.dir, "server.log"), "w")
        cls.server = subprocess.Popen(["java", "-jar", "CrowdWatch.jar", "--server", "airport", str(cls.port)],
                                      cwd=cls.dir, stdout=cls.log, stderr=subprocess.STDOUT)
        for _ in range(60):
            try: urllib.request.urlopen(cls.base + "/api/overview", timeout=1); break
            except OSError: time.sleep(0.5)
        o = webdriver.ChromeOptions()
        if os.environ.get("CHROME"): o.binary_location = os.environ["CHROME"]
        for a in ("--headless=new", "--no-sandbox", "--window-size=1440,900"): o.add_argument(a)
        svc = Service(os.environ["CHROMEDRIVER"]) if os.environ.get("CHROMEDRIVER") else None
        cls.d = webdriver.Chrome(options=o, service=svc) if svc else webdriver.Chrome(options=o)
        cls.wait = WebDriverWait(cls.d, 15)

    @classmethod
    def tearDownClass(cls):
        cls.d.quit(); cls.server.terminate(); cls.server.wait(30); cls.log.close()
        shutil.rmtree(cls.dir, ignore_errors=True)

    # ---- helpers -------------------------------------------------------------------------
    def api(self, path, form=None):
        data = urllib.parse.urlencode(form).encode() if form is not None else None
        try:
            with urllib.request.urlopen(self.base + path, data=data, timeout=10) as r:
                return json.loads(r.read())
        except urllib.error.HTTPError as e:   # a refused change answers 422 with the reason in JSON
            return json.loads(e.read())

    def sign_in(self):
        self.d.get(self.base + "/")
        self.wait.until(EC.visibility_of_element_located((By.ID, "lgOfficer"))).send_keys("Khalid")
        self.d.find_element(By.ID, "lgSubmit").click()
        self.wait.until(EC.invisibility_of_element_located((By.ID, "login")))
        self.wait.until(lambda d: len(d.find_elements(By.CSS_SELECTOR, "#nav button, #nav a")) >= 11)

    def open_view(self, name):
        for b in self.d.find_elements(By.CSS_SELECTOR, "#nav button, #nav a"):
            if b.text.split("\n")[0] == name: b.click(); return
        self.fail("no menu entry " + name)

    def shot(self, name):
        """Saves a screenshot when SCREENSHOTS names a folder (used for the testing report)."""
        if os.environ.get("SCREENSHOTS"): self.d.save_screenshot(os.path.join(os.environ["SCREENSHOTS"], name + ".png"))

    def body(self):
        return self.d.find_element(By.TAG_NAME, "body").text

    def setUp(self):
        self.d.delete_all_cookies()
        self.d.get(self.base + "/")
        self.d.execute_script("localStorage.clear(); sessionStorage.clear();")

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
        errors = [e for e in self.d.get_log("browser") if e["level"] == "SEVERE"]
        self.assertEqual([], errors, "no errors in the browser console")

    def test_03_report_incident_through_the_dialog(self):
        self.sign_in()
        before = {i["id"] for i in self.api("/api/incidents")}
        self.d.find_element(By.CSS_SELECTOR, "[data-act=report]").click()
        Select(self.wait.until(EC.visibility_of_element_located((By.ID, "rCat")))).select_by_value("MEDICAL")
        Select(self.d.find_element(By.ID, "rArea")).select_by_visible_text("GATE-C")
        self.d.find_element(By.ID, "rDetails").send_keys("Passenger fainted at C4")
        self.d.find_element(By.CSS_SELECTOR, "form[data-form=report] .btn-primary").click()
        toast = self.wait.until(EC.visibility_of_element_located((By.ID, "toast")))
        self.assertIn("recorded", toast.text)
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


if __name__ == "__main__":
    unittest.main(verbosity=2)
