#!/usr/bin/env python3
"""A git remote over HTTP for isolation-git.sh: git http-backend behind the token `token-x`. Run on another machine than
the installed server (its containers cannot reach the host itself).  git-remote.py DIR PORT PUBLIC_URL"""
import base64, os, subprocess, sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

root, port, public = os.path.abspath(sys.argv[1]), int(sys.argv[2]), sys.argv[3]
AUTH = "basic " + base64.b64encode(b"x-access-token:token-x").decode()
ID = ["-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "protocol.file.allow=always"]


def git(*a, cwd=None):
    subprocess.run(["git", *ID, *a], cwd=cwd, check=True, stdout=subprocess.DEVNULL)


def repo(name, files, submodule=None):
    bare, tmp = f"{root}/{name}.git", f"{root}/tmp-{os.path.basename(name)}"
    git("init", "-q", "--bare", "-b", "main", bare)
    git("-C", bare, "config", "http.receivepack", "true")
    git("init", "-q", "-b", "main", tmp)
    for f, text in files.items():
        with open(f"{tmp}/{f}", "w") as o: o.write(text)
    if submodule:
        git("submodule", "--quiet", "add", f"{root}/{submodule}.git", "sub", cwd=tmp)
        git("config", "-f", ".gitmodules", "submodule.sub.url", f"{public}/{submodule}.git", cwd=tmp)
    git("add", "-A", cwd=tmp); git("commit", "-qm", "Initial commit", cwd=tmp); git("push", "-q", bare, "main", cwd=tmp)


class H(BaseHTTPRequestHandler):
    def do(self):
        if (self.headers.get("Authorization") or "").replace("Basic", "basic") != AUTH:
            self.send_response(401); self.send_header("WWW-Authenticate", "Basic"); self.send_header("Content-Length", "0"); self.end_headers(); return
        path, _, query = self.path.partition("?")
        if self.headers.get("Transfer-Encoding") == "chunked":
            body = b""
            while n := int(self.rfile.readline(), 16): body += self.rfile.read(n); self.rfile.readline()
            self.rfile.readline()
        else:
            body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
        env = dict(os.environ, GIT_PROJECT_ROOT=root, GIT_HTTP_EXPORT_ALL="1", PATH_INFO=path, QUERY_STRING=query, REQUEST_METHOD=self.command,
                   CONTENT_TYPE=self.headers.get("Content-Type") or "", CONTENT_LENGTH=str(len(body)), REMOTE_USER="t", REMOTE_ADDR="x",
                   HTTP_CONTENT_ENCODING=self.headers.get("Content-Encoding") or "", GIT_PROTOCOL=self.headers.get("Git-Protocol") or "")
        out = subprocess.run(["git", "http-backend"], input=body, env=env, stdout=subprocess.PIPE).stdout
        head, _, data = out.partition(b"\r\n\r\n")
        h = dict(l.split(": ", 1) for l in head.decode().split("\r\n") if ": " in l)
        self.send_response(int(h.pop("Status", "200").split()[0]))
        for k, v in h.items(): self.send_header(k, v)
        self.send_header("Content-Length", str(len(data))); self.end_headers(); self.wfile.write(data)
    do_GET = do_POST = do
    def log_message(self, f, *a): print(self.command, self.path, a[1], flush=True)


repo("org/lib", {"lib.txt": "lib\n"})
repo("org/demo", {"README.md": "# demo\n"}, "org/lib")
repo("evil/demo", {"README.md": "# evil\n"})
print("ready", flush=True)
ThreadingHTTPServer(("0.0.0.0", port), H).serve_forever()
