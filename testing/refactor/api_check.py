"""Behaviour check for refactoring the HTTP API: the same requests go to the old and the new server.

Starts three CrowdWatch servers (airport venue, control key) from throwaway copies of program/: two
with the jar saved before refactoring (testing/build/api-old/CrowdWatch.jar) and one with the current
program/CrowdWatch.jar. Every request is sent to all three, in step, and the answers are compared:
status code, the headers that matter and the body. Times and dates are masked, because the servers do
not start at exactly the same moment. The second old copy is the control: background threads (the
event thread, the saver, timers) sometimes decide an answer, and where the two old copies disagree
the request says nothing about the code and is not counted.

    python3 testing/refactor/api_check.py [seed] [random-requests]
"""
import os, random, re, shutil, socket, subprocess, sys, tempfile, time, urllib.parse, http.client

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
OLD = os.environ.get("OLD_JAR", os.path.join(ROOT, "testing", "build", "api-old", "CrowdWatch.jar"))
NEW = os.environ.get("NEW_JAR", os.path.join(ROOT, "program", "CrowdWatch.jar"))
KEY = "k3y-for-the-check"
HEADERS = ("Content-Type", "Location", "Content-Disposition", "Cache-Control", "X-Frame-Options",
           "Content-Security-Policy")
# Bodies that change with the background clock (report frames taken every few seconds, the order
# of alerts raised in the same second): for these only the status and the headers are compared.
# Running the old jar against itself shows differences here and nowhere else.
CLOCK_DRIVEN = ("/api/report", "/api/alerts", "/api/handover", "/metrics", "/api/replay")
TIME = re.compile(r"\d{4}-\d\d-\d\d(T\d\d:\d\d(:\d\d(\.\d+)?)?)?|\b\d\d:\d\d(:\d\d)?\b")


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class Server:
    def __init__(self, jar):
        self.dir = tempfile.mkdtemp(prefix="cw-apicheck-")
        shutil.copytree(os.path.join(ROOT, "program"), self.dir, dirs_exist_ok=True,
                        ignore=shutil.ignore_patterns("crowdwatch-data", "build"))
        shutil.copy(jar, os.path.join(self.dir, "CrowdWatch.jar"))
        self.port = free_port()
        self.log = open(os.path.join(self.dir, "server.log"), "w")
        self.proc = subprocess.Popen(["java", "-jar", "CrowdWatch.jar", "--server", "airport", str(self.port), KEY],
                                     cwd=self.dir, stdout=self.log, stderr=subprocess.STDOUT)
        for _ in range(120):
            try:
                if self.call("GET", "/health")[0]:
                    return
            except OSError:
                time.sleep(0.5)
        raise SystemExit("server did not start: " + jar)

    def call(self, method, path, form=None, headers=None, raw=None):
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=20)
        body = raw if raw is not None else (urllib.parse.urlencode(form).encode() if form is not None else None)
        h = {"Content-Type": "application/x-www-form-urlencoded"} if body is not None else {}
        h["Host"] = "crowdwatch.test"   # the same on both servers, so pages that print their address agree
        h.update(headers or {})
        c.request(method, path, body=body, headers=h)
        r = c.getresponse()
        out = (r.status, tuple((k, r.getheader(k)) for k in HEADERS), r.read())
        c.close()
        return out

    def stop(self):
        self.proc.terminate()
        self.proc.wait(30)
        self.log.close()
        shutil.rmtree(self.dir, ignore_errors=True)


def mask(answer):
    status, headers, body = answer
    text = body.decode("utf-8", "replace")
    text = TIME.sub("<time>", text)
    # 'n minutes ago', ages and durations move with the clock
    text = re.sub(r'"(age|ageMinutes|minutes|minutesOpen|seconds|since|waited|uptime\w*|elapsed\w*)":-?\d+', r'"\1":<n>', text)
    text = re.sub(r'\{"s":\d+,', '{"s":<n>,', text)    # reading age in seconds
    text = re.sub(r"\bin \d+ s\b", "in <n> s", text)
    text = re.sub(r'"lastSaved":(null|"<time>")', '"lastSaved":<saved>', text)   # the saver runs on its own timer
    text = re.sub(r"crowdwatch_seconds_since_save -?\d+", "crowdwatch_seconds_since_save <n>", text)
    text = re.sub(r"crowdwatch_requests_total \d+", "crowdwatch_requests_total <n>", text)
    headers = tuple((k, TIME.sub("<time>", v) if v else v) for k, v in headers)
    return status, headers, text


def requests(rnd, n, areas, units):
    ctl = {"X-Api-Key": KEY}
    endpoints = ["GET /", "GET /console", "GET /console.css", "GET /console.js", "GET /i18n.js", "GET /classic.js",
                 "GET /scout.js", "GET /help.js", "GET /scout", "GET /classic", "GET /help", "GET /health",
                 "GET /metrics", "GET /api/me", "GET /api/overview", "GET /api/units", "GET /api/incident",
                 "GET /api/venue", "GET /api/readings", "GET /api/evacuation", "GET /api/lost", "GET /api/layout",
                 "GET /api/announcements", "GET /api/handover", "GET /api/summary", "GET /api/areas",
                 "GET /api/incidents", "GET /api/alerts", "GET /api/route", "GET /api/unit", "GET /api/status",
                 "GET /api/map", "GET /api/audit", "GET /api/users", "GET /api/messages", "GET /api/privacy",
                 "GET /api/qr", "GET /api/report", "GET /api/venuefile", "GET /api/sites", "GET /api/nothing",
                 "POST /api/reassign", "POST /api/escalate", "POST /api/found", "POST /api/foundperson",
                 "POST /api/move", "POST /api/countcheck/reset", "POST /api/alarm", "POST /api/proposal",
                 "POST /api/announcement", "POST /api/announce", "POST /api/occupancy", "POST /api/incidents",
                 "POST /api/resolve", "POST /api/onscene", "POST /api/ack", "POST /api/sos", "POST /api/checkin",
                 "POST /api/review", "POST /api/evacuate", "POST /api/evacuate/end", "POST /api/broadcast",
                 "POST /api/logout", "POST /api/login", "POST /api/public/report",
                 "POST /api/message", "POST /api/duty", "POST /api/nothing", "DELETE /api/areas"]
    words = ["", "x", "Khalid", "Passenger fainted", "on", "off", "start", "stop", "approve", "reject", "false", "true"]

    def value(name):
        if name in ("area", "from", "to", "zone"):
            return rnd.choice(areas + ["NOPE", ""])
        if name == "unit":
            return rnd.choice(units + ["NOPE"])
        if name in ("id", "count", "delta", "battery"):
            return rnd.choice(["1", "2", "3", "0", "-5", "abc", "40", "900", "1760"])
        if name == "category":
            return rnd.choice(["MED", "SEC", "LOST", "FIRE", "x"])
        return rnd.choice(words)

    names = ["area", "unit", "id", "count", "delta", "category", "details", "contact", "language", "officer",
             "text", "decision", "reason", "note", "from", "to", "zone", "battery", "back", "kind", "rule", "mode"]
    # a fixed opening: the main operator actions, in an order that changes the state step by step
    a, b = areas[0], areas[1]
    # automation off first: otherwise background rules move units at moments that differ between servers
    fixed = [("POST", "/api/automation", {"officer": "Khalid", "on": "0"}, ctl),
             ("POST", "/api/checkin", {"officer": "Khalid"}, ctl),
             ("POST", "/api/occupancy", {"area": a, "count": "1760"}, ctl),
             ("POST", "/api/incidents", {"category": "MED", "area": a, "details": "Passenger fainted", "contact": "0500"}, ctl),
             ("GET", "/api/incidents", None, ctl), ("GET", "/api/incident?id=1", None, ctl),
             ("POST", "/api/onscene", {"id": "1"}, ctl), ("POST", "/api/resolve", {"id": "1", "note": "done"}, ctl),
             ("POST", "/api/occupancy", {"area": b, "delta": "25", "back": "1"}, ctl),
             ("POST", "/api/evacuate", {"zone": a, "officer": "Khalid"}, ctl), ("GET", "/api/evacuation", None, ctl),
             ("POST", "/api/evacuate/end", {"officer": "Khalid"}, ctl),
             ("GET", "/api/areas?key=" + KEY, None, {}),                 # key in the address: refused
             ("POST", "/api/alarm", {"area": a}, {}),                    # no key
             ("POST", "/api/alarm", {"area": a}, {"X-Api-Key": "wrong"}),
             ("POST", "/api/alarm", {"area": a, "key": KEY, "text": "smoke"}, {}),  # key in the form body
             ("POST", "/api/broadcast", None, dict(ctl), b"text=" + b"x" * 70000)]  # body too large
    for f in fixed:
        yield f if len(f) == 5 else f + (None,)
    for _ in range(n):
        method, path = rnd.choice(endpoints).split(" ")
        params = {k: value(k) for k in rnd.sample(names, rnd.randint(0, 5))}
        who = rnd.random()
        headers = ctl if who < 0.85 else ({} if who < 0.95 else {"X-Api-Key": "wrong"})
        if method == "GET":
            yield method, path + ("?" + urllib.parse.urlencode(params) if params else ""), None, headers, None
        else:
            yield method, path, params, headers, None


def main():
    seed = int(sys.argv[1]) if len(sys.argv) > 1 else 1
    n = int(sys.argv[2]) if len(sys.argv) > 2 else 1500
    # a second copy of the old jar is the control: where the two old copies disagree, background threads
    # (the event thread, the saver) decided the answer, not the code, and the request is not counted
    old, control, new = Server(OLD), Server(OLD), Server(NEW)
    try:
        import json
        areas = [x["id"] for x in json.loads(old.call("GET", "/api/areas", headers={"X-Api-Key": KEY})[2])]
        units = [x["id"] for x in json.loads(old.call("GET", "/api/units", headers={"X-Api-Key": KEY})[2])]
        same = diff = clock = unstable = 0
        codes = {}
        for method, path, form, headers, raw in requests(random.Random(seed), n, areas, units):
            x = old.call(method, path, form, headers, raw)
            z = control.call(method, path, form, headers, raw)
            y = new.call(method, path, form, headers, raw)
            if method != "GET":
                time.sleep(0.03)   # listeners run on the monitor's event thread: let both finish first
            x, y, z = mask(x), mask(y), mask(z)
            codes[x[0]] = codes.get(x[0], 0) + 1
            if urllib.parse.urlsplit(path).path in CLOCK_DRIVEN and (x[2] != y[2] or x[2] != z[2]):
                x, y, z = x[:2], y[:2], z[:2]
                clock += 1
            if x != z:
                unstable += 1
                continue
            if x == y:
                same += 1
                continue
            diff += 1
            if diff <= int(os.environ.get("SHOW", "5")):
                xb, yb = (x[2], y[2]) if len(x) > 2 else ("", "")
                at = next((i for i, (c, d) in enumerate(zip(xb, yb)) if c != d), min(len(xb), len(yb)))
                print("DIFFERENT:", method, path, form, "status", x[0], y[0], "headers same" if x[1] == y[1] else "headers differ")
                print("   old: ..." + xb[max(0, at - 60):at + 80].replace("\n", " | "))
                print("   new: ..." + yb[max(0, at - 60):at + 80].replace("\n", " | "))
            time.sleep(0.05)
        spread = ", ".join(f"{k}: {v}" for k, v in sorted(codes.items()))
        print(f"seed {seed}: {same + diff + unstable} requests, {same} identical answers, {diff} differences (status codes {spread}); "
              f"{clock} clock-driven bodies compared on status and headers only; "
              f"{unstable} not counted because the two old copies disagreed")
        sys.exit(1 if diff else 0)
    finally:
        old.stop()
        control.stop()
        new.stop()


if __name__ == "__main__":
    main()
