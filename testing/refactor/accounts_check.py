"""Behaviour check for the account and data-protection endpoints, which api_check.py cannot reach (it runs
without users): an administrator signs in (with two-step sign-in, the code worked out here), then manages users,
device codes, reset codes and the audit log, searches personal data, and reads messages, sites and the replay.
Random codes, secrets, tokens and times are masked; the two jars must give the same answers.

    python3 refactor/accounts_check.py OLD.jar NEW.jar        (SHOW=1 also prints the answers)
"""
import base64, hashlib, hmac, struct, os, re, shutil, subprocess, sys, tempfile, time, http.client, urllib.parse
def totp(secret):
    key = base64.b32decode(secret.upper() + "=" * (-len(secret) % 8))
    h = hmac.new(key, struct.pack(">Q", int(time.time()) // 30), hashlib.sha1).digest()
    o = h[-1] & 15
    return "%06d" % ((struct.unpack(">I", h[o:o + 4])[0] & 0x7fffffff) % 1000000)
def run(jar):
    d = tempfile.mkdtemp(prefix="cw-accounts-")
    shutil.copy(jar, d + "/CrowdWatch.jar")
    env = dict(os.environ, CROWDWATCH_PASSWORD="Str0ng-Passw0rd!")
    subprocess.run(["java", "-jar", "CrowdWatch.jar", "--user", "boss", "ADMIN"], cwd=d, env=env, capture_output=True)
    port = 19000 + os.getpid() % 500 + (7 if "old" in jar else 0)
    p = subprocess.Popen(["java", "-jar", "CrowdWatch.jar", "--server", "airport", str(port), "k3y"], cwd=d, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    out = []
    try:
        for _ in range(80):
            try:
                c = http.client.HTTPConnection("localhost", port, timeout=5); c.request("GET", "/health"); c.getresponse().read(); break
            except OSError: time.sleep(0.25)
        cookie = ""
        secret = [None]
        def call(method, path, form=None):
            nonlocal cookie
            c = http.client.HTTPConnection("localhost", port, timeout=10)
            body = urllib.parse.urlencode(form) if form else None
            h = {"Content-Type": "application/x-www-form-urlencoded", "Host": "crowdwatch.test"}
            if cookie: h["Authorization"] = "Bearer " + cookie
            c.request(method, path, body, h)
            r = c.getresponse(); b = r.read().decode("utf-8", "replace")
            sec = re.search(r'"secret":"([^"]+)"', b)
            if sec: secret[0] = sec.group(1)
            t = re.search(r'"token":"([^"]+)"', b)
            if t: cookie = t.group(1)
            b = re.sub(r'"token":"[^"]*"', '"token":X', b)
            b = re.sub(r"\d{4}-\d\d-\d\dT[\d:.]+", "T", b)
            b = re.sub(r'"(code|secret|link)":"[^"]*"', r'"\1":X', b)
            b = re.sub(r"(code for \S+: )\S+", r"\1X", b)
            b = re.sub(r"\b\d\d:\d\d(:\d\d)?\b", "hh:mm", b)
            b = re.sub(r"code=\d{6}", "code=X", b)
            out.append(f"{method} {path} {r.status} {b}")
        call("POST", "/api/login", {"user": "boss", "password": "Str0ng-Passw0rd!"})
        call("POST", "/api/twostep/start")
        call("POST", "/api/twostep/confirm", {"code": "000000"})
        call("POST", "/api/twostep/confirm", {"code": totp(secret[0])})
        call("GET", "/api/users")
        call("POST", "/api/users", {"name": "bob", "role": "OPERATOR", "password": "An0ther-Passw0rd!"})
        call("POST", "/api/users", {"name": "bob", "active": "0"})
        call("POST", "/api/users", {"name": "x"})
        call("GET", "/api/users")
        call("POST", "/api/devices/code", {"unit": "A01"})
        call("POST", "/api/devices/code", {"unit": "NOPE"})
        call("POST", "/api/devices/revoke", {"unit": "A01"})
        call("POST", "/api/devices/revoke", {"unit": "A01"})
        call("POST", "/api/twostep/off", {"code": "000000"})
        call("POST", "/api/users/reset", {"name": "bob"})
        call("POST", "/api/users/reset", {"name": "nobody"})
        call("GET", "/api/audit/check")
        call("GET", "/api/audit")
        call("POST", "/api/incidents", {"category": "LOST_PERSON", "area": "GATE-A", "details": "girl, 6, call 0555 123 456", "contact": "mother 0555 123 456"})
        call("POST", "/api/message", {"unit": "A01", "text": "girl 0555 seen"})
        call("GET", "/api/privacy?find=0555")
        call("GET", "/api/privacy?find=05")
        call("GET", "/api/messages")
        call("GET", "/api/sites")
        call("GET", "/api/replay")
        call("GET", "/api/replay?from=2020-01-01T00:00&to=2020-01-03T00:00")
        call("POST", "/api/public/report", {"details": "someone fainted", "area": "GATE-A"})
        call("POST", "/api/public/report", {"text": ""})
    finally:
        p.terminate(); p.wait()
        shutil.rmtree(d, ignore_errors=True)
    return out
a, b = run(sys.argv[1]), run(sys.argv[2])
diff = 0
for x, y in zip(a, b):
    if x != y:
        diff += 1; k = next(i for i in range(min(len(x), len(y))) if x[i] != y[i]); print("OLD:", x[max(0, k - 120):k + 80]); print("NEW:", y[max(0, k - 120):k + 80])
print(f"{len(a)} requests, {diff} differences")
if os.environ.get("SHOW"): print("\n".join(s[:200] for s in a))
