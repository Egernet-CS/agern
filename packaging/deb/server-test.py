#!/usr/bin/env python3
"""Drives an installed Agern (fake GitHub, dev users, fake CLI in the agent image) through its API, to test that chats, runs,
reviewers and sandboxes work with every agent in a container. Used by isolation-e2e.sh. Standard library only."""
import http.cookiejar, json, sys, time, urllib.error, urllib.request

BASE = sys.argv[1]
SANDBOX = "--sandbox" in sys.argv
op = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
fails = 0


def api(method, path, body=None, raw=None, headers=None):
    data = raw if raw is not None else None if body is None else json.dumps(body).encode()
    r = urllib.request.Request(BASE + "/api" + path, data=data, method=method,
                               headers={"X-Factory-Request": "1", "Content-Type": "application/json", **(headers or {})})
    try:
        with op.open(r, timeout=60) as f:
            t = f.read()
            return json.loads(t) if t[:1] in (b"{", b"[") else t
    except urllib.error.HTTPError as e:
        raise SystemExit(f"{method} {path}: {e.code} {e.read()[:500]}")


def check(ok, what, detail=""):
    global fails
    print(("  ok    " if ok else "  FAIL  ") + what + (f": {detail}" if detail and not ok else ""), flush=True)
    fails += not ok


def events(sid):
    return json.dumps(api("GET", f"/sessions/{sid}/events?limit=5000"))


def say(sid, text, want, attachments=(), timeout=60):
    before = len(events(sid))
    t = time.time()
    api("POST", f"/sessions/{sid}/input", {"text": text, "attachmentIds": list(attachments)})
    while time.time() - t < timeout:
        e = events(sid)[max(0, before - 2):]
        if want in e:
            return e, time.time() - t
        time.sleep(0.1)
    return events(sid)[max(0, before - 2):], None


api("POST", "/auth/login", {"username": "alice", "password": "alice-pw"})
api("PUT", "/me/claude-credential", {"kind": "oauth_token", "value": "sk-ant-oat-fake"})
api("PUT", "/me/github-token", {"token": "fake-alice"})

print("chat")
chat = api("POST", "/projects/demo-app/sessions", {})["id"]
e, t = say(chat, "hello", "You said: hello")
check(t is not None, f"a chat answers ({t and round(t, 1)} s from the first message)", e[-1500:])
e, t2 = say(chat, "again", "You said: again")
check(t2 is not None, f"and answers again ({t2 and round(t2, 1)} s)", e[-500:])
e, t = say(chat, "mcp please", "factory_")
check(t is not None, "it reaches Agern's tools through the MCP socket", e[-1500:])
e, t = say(chat, "env", "You said: env")
time.sleep(1)
e = events(chat)
check("FACTORY_MASTER_KEY" not in e and "FACTORY_DB" not in e, "its environment has none of the server's settings")
att = api("POST", f"/sessions/{chat}/attachments?name=notes.txt", raw=b"some notes", headers={"Content-Type": "text/plain", "X-File-Name": "notes.txt"})
e, t = say(chat, "see the file", "FILE ", [att["id"]])
check("FILE ok" in e, "it reads an attachment", e[-1500:])
api("POST", f"/sessions/{chat}/stop")
for _ in range(50):
    if api("GET", f"/sessions/{chat}")["status"] not in ("running", "starting", "idle"):
        break
    time.sleep(0.2)
e, t = say(chat, "back again", "You said: back again")
check(t is not None and "No conversation found" not in e, f"a stopped chat is resumed with its own session files ({t and round(t, 1)} s)", e[-1500:])


def run(title, body, timeout=240):
    n = api("POST", "/projects/demo-app/issues", {"title": title, "body": body, "kind": "task"})["number"]
    t = time.time()
    rid = api("POST", "/projects/demo-app/runs", {"issueNumber": n})["id"]
    while time.time() - t < timeout:
        r = api("GET", f"/runs/{rid}")
        if r["status"] in ("merged", "done", "completed", "failed", "cancelled", "needs_human", "awaiting_approval"):
            break
        time.sleep(0.5)
    return r, time.time() - t


print("run")
marks = "fake:changes fake:screenshots fake:project-files" + (" fake:sandbox fake:review-sandbox" if SANDBOX else "")
if SANDBOX:
    s = api("GET", "/projects/demo-app/sandbox")
    api("POST", "/projects/demo-app/sandbox/approval", {"sha256": s["sha256"]})
r, t = run("Isolation test", marks)
text = json.dumps(r)
stages = [(s["role"], s.get("round"), s["status"]) for s in r["stages"]]
check(r["status"] in ("done", "merged", "completed", "needs_human", "ready"), f"a run with a fix round ends as '{r['status']}' in {t:.0f} s", text[-3000:])
check(all(s[2] in ("done", "passed", "completed", "changes", "succeeded", "skipped") for s in stages), f"stages: {stages}")
check(text.count("screenshot") > 0 and "Attached 1 screenshot" in text, "reviewers' screenshots reach the server", text[-2500:])
for s in r["stages"]:
    if s.get("sessionId") and s["role"] == "builder":
        e = events(s["sessionId"])
        if SANDBOX:
            s["round"] == 0 and check("built in the sandbox" in e and "Sandbox exec:" in e, "the builder uses its sandbox", e[-2500:])
    if SANDBOX and s.get("sessionId") and s["role"] == "ux":
        e = events(s["sessionId"])
        check("reviewed in the sandbox" in e and "Review sandbox exec:" in e, f"the ux reviewer (round {s.get('round')}) uses the review sandbox", e[-2500:])

print(f"{fails} failed" if fails else "passed")
sys.exit(1 if fails else 0)
