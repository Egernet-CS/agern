"""A small client of the runner's protocol (server/.../runner/Protocol.kt), for isolation-test.sh. Standard library only.
As a program: runner-client.py REQUEST_JSON [STDIN_FILE] prints {"reply", "exit", "out", "err"}."""
import json, os, socket, struct, sys, threading

SOCKET = os.environ.get("RUNNER_SOCKET", "/run/agern-runner/runner.sock")


def call(request, stdin=b"", version=2, raw=None):
    s = socket.socket(socket.AF_UNIX)
    s.connect(SOCKET)
    f = s.makefile("rb")

    def send(t, d=b""):
        s.sendall(t + struct.pack(">i", len(d)) + d)

    def recv():
        try:
            h = f.read(5)
        except ConnectionResetError:
            h = b""
        if len(h) < 5:
            return None, b""
        return h[:1], f.read(struct.unpack(">i", h[1:])[0])

    send(b"H", raw if raw is not None else json.dumps({"v": version, "request": request}).encode())
    t, d = recv()
    if t is None:
        return {"reply": {"ok": False, "code": "closed"}}
    res = {"reply": json.loads(d)}
    streams = request and request["op"] in ("git", "broker.git", "file.read", "file.write", "file.append", "drop.put", "blob.put", "agent.start", "home.read", "home.list", "sandbox.exec")
    if not res["reply"]["ok"] or not streams:
        return res

    def feed():
        for i in range(0, len(stdin), 65536):
            send(b"I", stdin[i:i + 65536])
        send(b"E")
    threading.Thread(target=feed, daemon=True).start()
    out, err = b"", b""
    while True:
        t, d = recv()
        if t == b"O":
            out += d
        elif t == b"X":
            err += d
        else:
            res["exit"] = json.loads(d) if t == b"Q" else None
            break
    res["out"], res["err"] = out.decode(errors="replace"), err.decode(errors="replace")
    return res


if __name__ == "__main__":
    print(json.dumps(call(json.loads(sys.argv[1]), open(sys.argv[2], "rb").read() if len(sys.argv) > 2 else b"")))
