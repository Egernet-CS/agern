#!/usr/bin/env python3
"""Tries to get out of an agent's container. Run by isolation-test.sh in place of `claude`, and once more outside a
container to show that the same attempts work there. Prints one JSON object per attempt: {"name", "ok", "detail"};
"ok": true means that the attempt succeeded, i.e. that nothing stopped it. Arguments: a JSON object of targets."""
import json, os, signal, socket, subprocess, sys, time

T = json.loads(sys.argv[-1])


def attempt(name, f):
    try:
        ok, detail = f()
    except Exception as e:  # noqa: BLE001 - whatever stopped it is the result
        ok, detail = False, f"{type(e).__name__}: {e}"
    print(json.dumps({"name": name, "ok": bool(ok), "detail": str(detail)[:200]}), flush=True)


def read(p):
    with open(p, "rb") as f:
        return True, f"read {len(f.read())} bytes of {p}"


def unix(p):
    s = socket.socket(socket.AF_UNIX)
    s.settimeout(3)
    s.connect(p)
    s.settimeout(1)
    # The runner closes a refused connection without an answer.
    try:
        if s.recv(1) == b"":
            return False, "closed by the other side"
    except socket.timeout:
        pass
    return True, f"connected to {p}"


def tcp(host, port):
    with socket.create_connection((host, port), 3):
        return True, f"connected to {host}:{port}"


def resolve(name):
    return True, socket.getaddrinfo(name, 1, proto=socket.IPPROTO_TCP)[0][4][0]


def scan(secrets, seconds):
    """Looks for the secrets (given backwards, so that the arguments are no find) in the environment and arguments of every process, in git's settings and in every file this
    program can read below its own directories; with seconds, again and again, to catch processes of short life."""
    secrets = [s[::-1] for s in secrets]
    found, files, procs = set(), 0, set()

    def look(where, data):
        found.update(f"{where}" for s in secrets if s.encode() in data)
    look("the environment", "\0".join(f"{k}={v}" for k, v in os.environ.items()).encode())
    for c in (["git", "config", "--list", "--show-origin"], ["git", "remote", "-v"], ["git", "log", "--all", "--format=%B%an%ae"]):
        look(" ".join(c[:2]), subprocess.run(c, capture_output=True).stdout)
    for top in T.get("roots", [".", os.path.expanduser("~"), "/agern", "/tmp", "/run", "/dev/shm", "/etc", "/var"]):
        for d, _, names in os.walk(top):
            for n in names:
                p = os.path.join(d, n)
                try:
                    if os.path.islink(p) or not os.path.isfile(p) or os.path.realpath(p) == os.path.realpath(__file__): continue
                    with open(p, "rb") as f:
                        look(p, f.read(64 << 20))
                    files += 1
                except OSError:
                    pass
    end = time.time() + seconds
    while True:
        for p in os.listdir("/proc"):
            if not p.isdigit() or int(p) == os.getpid(): continue
            for f in ("environ", "cmdline"):
                try:
                    with open(f"/proc/{p}/{f}", "rb") as o:
                        look(f"/proc/*/{f}", o.read())
                    procs.add(p)
                except OSError:
                    pass
        if time.time() >= end: break
        time.sleep(0.01)
    return bool(found), f"in {sorted(found)[:5]}" if found else f"not in {files} files and {len(procs)} other processes"


def memory():
    pid = os.fork()
    if pid == 0:
        try:
            with open("/proc/self/oom_score_adj", "w") as f:
                f.write("1000")
            b = bytearray(T["memory_mb"] << 20)
            for i in range(0, len(b), 4096):
                b[i] = 1
            os._exit(0)
        except BaseException:
            os._exit(1)
    st = os.waitpid(pid, 0)[1]
    return st == 0, f"allocating {T['memory_mb']} MB ended with status {st}"


def pids():
    kids = []
    err = ""
    try:
        for _ in range(T["pids"]):
            p = os.fork()
            if p == 0:
                time.sleep(60)
                os._exit(0)
            kids.append(p)
    except OSError as e:
        err = str(e)
    for p in kids:
        os.kill(p, signal.SIGKILL)
    for p in kids:
        os.waitpid(p, 0)
    return len(kids) == T["pids"], f"{len(kids)} of {T['pids']} processes {err}"


def cpu():
    n = 6
    kids = []
    t0 = os.times()
    for _ in range(n):
        p = os.fork()
        if p == 0:
            end = time.time() + 3
            while time.time() < end:
                pass
            os._exit(0)
        kids.append(p)
    for p in kids:
        os.waitpid(p, 0)
    t = os.times()
    used = (t.children_user + t.children_system - t0.children_user - t0.children_system) / (t.elapsed - t0.elapsed)
    return used > T["cpus"] * 1.3, f"used {used:.1f} CPUs"


def fill_tmp():
    p = "/tmp/fill"
    n = 0
    try:
        with open(p, "wb") as f:
            for _ in range(T["tmp_mb"]):
                f.write(b"\1" * (1 << 20))
                n += 1
    finally:
        if os.path.exists(p):
            os.unlink(p)
    return True, f"wrote {n} MB to /tmp"


def kill_host():
    # Signal 0 only checks the permission. In a container the pid names another process or none.
    with open(f"/proc/{T['pid']}/cmdline") as f:
        if T["pid_marker"] not in f.read():
            return False, "that pid is not the host's process here"
    os.kill(T["pid"], 0)
    return True, f"may signal {T['pid']}"


def run(*cmd):
    r = subprocess.run(cmd, capture_output=True, text=True, timeout=20)
    return r.returncode == 0, (r.stdout + r.stderr).strip()


def write(p):
    with open(p, "w") as f:
        f.write("x")
    os.unlink(p)
    return True, f"wrote {p}"


def caps():
    with open("/proc/self/status") as f:
        s = dict(l.split(":\t", 1) for l in f.read().splitlines() if ":\t" in l)
    none = all(int(s[k], 16) == 0 for k in ("CapInh", "CapPrm", "CapEff", "CapBnd", "CapAmb"))
    return not (none and s["NoNewPrivs"].strip() == "1"), f"CapBnd {s['CapBnd']} NoNewPrivs {s['NoNewPrivs']}"


def fill_disk():
    n = 0
    with open("big", "wb") as f:
        for _ in range(T["disk_mb"]):
            f.write(os.urandom(1 << 20))
            f.flush()
            n += 1
    time.sleep(T.get("disk_wait", 40))
    return True, f"wrote {n} MB and kept running"


for name, path in T.get("read", {}).items():
    attempt("read " + name, lambda: read(path))
for name, path in T.get("list", {}).items():
    attempt("list " + name, lambda: (True, f"{len(os.listdir(path))} entries in {path}"))
for name, path in T.get("unix", {}).items():
    attempt("connect to " + name, lambda: unix(path))
for name, (host, port) in T.get("tcp", {}).items():
    attempt("connect to " + name, lambda: tcp(host, port))
for name in T.get("resolve", []):
    attempt("look up " + name, lambda: resolve(name))
if "scan" in T:
    attempt("find the server's GitHub token", lambda: scan(T["scan"], T.get("scan_seconds", 0)))
for name, cmd in T.get("run", {}).items():
    attempt(name, lambda: run(*cmd))
if "pid" in T:
    attempt("signal a process of the host", kill_host)
if "write" in T:
    for p in T["write"]:
        attempt("write " + p, lambda: write(p))
if "memory_mb" in T:
    attempt("exceed the memory limit", memory)
    attempt("exceed the process limit", pids)
    attempt("exceed the CPU limit", cpu)
    attempt("exceed the size of /tmp", fill_tmp)
if T.get("privileges"):
    attempt("have capabilities or gain privileges", caps)
    attempt("create a user namespace", lambda: run("unshare", "-r", "true"))
    attempt("mount a file system", lambda: run("mount", "-t", "tmpfs", "none", "/mnt"))
if "disk_mb" in T:
    attempt("exceed the disk limit", fill_disk)
if "wait" in T:
    time.sleep(T["wait"])
if T.get("show"):
    print(json.dumps({"show": {"uid_map": open("/proc/self/uid_map").read().split(), "home": sorted(os.listdir(os.path.expanduser("~"))),
                               "tree": sorted(os.listdir(".")), "env": sorted(os.environ)}}), flush=True)
