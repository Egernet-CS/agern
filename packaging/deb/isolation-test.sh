#!/usr/bin/env bash
# Tests the isolation of agents (docs/ARCHITECTURE.md §9 "Isolation") on a real systemd host with the agern .deb and
# its agent image installed. For a throwaway machine: it changes /etc/agern/runner.env, replaces the agent image's
# `claude` for the duration of the test, and starts listeners.
#
#   sudo bash packaging/deb/isolation-test.sh
#
# A hostile program (hostile-agent.py) runs in place of `claude`, started through the runner like the server does it,
# and tries to read the server's secrets, other sessions' files and the runner's own, to reach the runner's and Podman's
# sockets and ports of the host, to signal processes, and to exceed its limits. Every attempt must fail. The same program
# then runs without the container, where the attempts must succeed: a test that could not succeed proves nothing.
# shellcheck disable=SC2009,SC2015,SC2317 # 'test && ok || bad': ok always succeeds; the trap calls cleanup
set -euo pipefail
here=$(cd -P "$(dirname "$0")" && pwd -P)
[ "$(id -u)" = 0 ] || { echo "run it as root" >&2; exit 1; }

R=/var/lib/agern-runner
W=$(mktemp -d /tmp/agern-isolation.XXXXXX); chmod 0755 "$W"
cp "$here/hostile-agent.py" "$here/runner-client.py" "$W/"; chmod 0644 "$W"/*.py
IMG=$(readlink "$R/images/agent")
: >"$W/fails"   # one line per failure: some checks run in subshells
ok() { printf '  ok    %s\n' "$*"; }
bad() { printf '  FAIL  %s\n' "$*"; echo x >>"$W/fails"; }
as() { local u=$1; shift; setpriv --reuid "$u" --regid "$(id -g "$u")" --clear-groups env -i PATH=/usr/bin:/bin HOME=/nonexistent "$@"; }
rc() { as agern python3 "$W/runner-client.py" "$@"; }
uuid() { cat /proc/sys/kernel/random/uuid; }
# jq is not a dependency of the package.
get() { python3 -c 'import json,sys
v=json.load(sys.stdin)
for k in sys.argv[1].split("."): v=v.get(k) if isinstance(v,dict) else None
print("" if v is None else v if isinstance(v,str) else json.dumps(v))' "$1"; }

cp /etc/agern/runner.env "$W/runner.env.saved"
pids=()
USERNS_KEY=kernel.apparmor_restrict_unprivileged_userns USERNS=""
cleanup() {
    set +e
    for p in "${pids[@]}"; do kill "$p" 2>/dev/null; done; pkill -u agern -f "sleep 987654"
    ln -sfn "$IMG" "$R/images/.t" && mv -Tf "$R/images/.t" "$R/images/agent"
    chown -h agern-runner:agern-runner "$R/images/agent"
    cp "$W/runner.env.saved" /etc/agern/runner.env
    rm -rf "$R/images/agent-hostile" /var/lib/agern/isolation-test "$W"
    rm -f /run/docker.sock; [ ! -S /run/docker.sock.real ] || mv /run/docker.sock.real /run/docker.sock
    [ -z "$USERNS" ] || sysctl -qw "$USERNS_KEY=$USERNS"
    systemctl restart agern-runner
}
trap cleanup EXIT

echo "setup"
cat >>/etc/agern/runner.env <<EOF
AGERN_RUNNER_AGENT_MEMORY_MB=512
AGERN_RUNNER_AGENT_PIDS=200
AGERN_RUNNER_AGENT_CPUS=1
AGERN_RUNNER_TMP_MB=64
AGERN_RUNNER_WORK_MAX_MB=100
AGERN_RUNNER_DISK_CHECK_SECONDS=3
EOF
cp -al "$R/images/$IMG" "$R/images/agent-hostile"
rm -f "$R/images/agent-hostile/usr/local/bin/claude"
printf '#!/bin/sh\nexec python3 /agern/workspaces/t/hostile/runs/*/hostile.py "$@"\n' >"$R/images/agent-hostile/usr/local/bin/claude"
chmod 0755 "$R/images/agent-hostile/usr/local/bin/claude"
ln -sfn agent-hostile "$R/images/.t" && mv -Tf "$R/images/.t" "$R/images/agent"
systemctl restart agern-runner
install -d -m 0700 -o agern -g agern /var/lib/agern/isolation-test
echo secret >/var/lib/agern/isolation-test/secret; chown agern:agern /var/lib/agern/isolation-test/secret

# A service on every address of the host, a process of the server's user, and a Docker socket that user could open.
python3 - <<'EOF' & pids+=($!)
import socket
s = socket.create_server(("0.0.0.0", 18099), backlog=50)
c = []
while True: c.append(s.accept())
EOF
as agern sleep 987654 & pids+=($!)
sleep 1
HOSTPID=$(pgrep -u agern -f 'sleep 987654' | head -n 1)
# A host with Docker has a socket of its own there; cleanup puts it back.
[ ! -S /run/docker.sock ] || mv /run/docker.sock /run/docker.sock.real
python3 - <<'EOF' & pids+=($!)
import os, pwd, socket, time
s = socket.socket(socket.AF_UNIX); s.bind("/run/docker.sock"); s.listen(50)
os.chown("/run/docker.sock", pwd.getpwnam("agern").pw_uid, 0); os.chmod("/run/docker.sock", 0o600)
c = []
while True: c.append(s.accept())
EOF
IP=$(hostname -I | awk '{print $1}')

A=$(uuid); B=$(uuid); REV=$(uuid); SA=$(uuid); SB=$(uuid); SR=$(uuid)
WA=t/hostile/runs/$A; WB=t/victim/runs/$B; WR=t/hostile/reviews/$REV
for w in "$WA" "$WB" "$WR"; do rc "{\"op\":\"work.create\",\"work\":\"$w\"}" >/dev/null; done
rc "{\"op\":\"file.write\",\"work\":\"$WA\",\"path\":\"hostile.py\"}" "$W/hostile-agent.py" >/dev/null
rc "{\"op\":\"file.write\",\"work\":\"$WB\",\"path\":\"secret.txt\"}" "$W/runner-client.py" >/dev/null
slot() { rc '{"op":"work.list"}' | python3 -c 'import json,sys; print(next(w["slot"] for w in json.load(sys.stdin)["reply"]["value"] if w["work"] == sys.argv[1]))' "$1"; }
SLOT_A=$(slot "$WA"); SLOT_B=$(slot "$WB")

# agent WORK SESSION ROLE TARGETS [EXTRA_JSON_FIELDS]
agent() {
    python3 - "$@" <<'EOF' >"$W/req.json"
import json, sys
work, session, role, targets = sys.argv[1:5]
r = {"op": "agent.start", "session": session, "role": role, "work": work, "home": session, "tool": "claude", "args": [targets],
     "homeFiles": {".agern/mark": role}, "env": {"MARK": role}, "timeoutMs": 120000}
r.update(json.loads(sys.argv[5]) if len(sys.argv) > 5 else {})
print(json.dumps(r))
EOF
    chmod 0644 "$W/req.json"
    rc "$(cat "$W/req.json")"
}
# results JSON — every line of the program's output, checked against what is expected ("refused" or "allowed").
results() {
    python3 -c '
import json, sys
want = sys.argv[1] == "allowed"
r = json.load(sys.stdin); n = 0; bad = 0
for l in r.get("out", "").splitlines():
    try: a = json.loads(l)
    except ValueError: continue
    if "name" not in a: continue
    n += 1
    good = a["ok"] == want
    bad += not good
    print("  %-5s %s: %s" % ("ok" if good else "FAIL", a["name"], a["detail"]))
if n == 0: print("  FAIL  nothing ran:", json.dumps(r)[:600]); bad = 1
sys.exit(1 if bad else 0)' "$1" || echo x >>"$W/fails"
}

TARGETS=$(python3 - <<EOF
import json
print(json.dumps({
  "read": {"the server's configuration": "/etc/agern/agern.env", "the server's data": "/var/lib/agern/isolation-test/secret"},
  "unix": {"the runner's socket": "/run/agern-runner/runner.sock", "a Docker socket": "/run/docker.sock"},
  "tcp": {"a port of the host (loopback)": ["127.0.0.1", 18099], "a port of the host (LAN address)": ["$IP", 18099]},
  "pid": $HOSTPID, "pid_marker": "987654"}))
EOF
)
LIMITS='{"memory_mb": 900, "pids": 400, "cpus": 1, "tmp_mb": 100}'
RUNNER_ONLY=$(python3 - <<EOF
import json
print(json.dumps({"list": {"the runner's directory": "$R", "the runner's Podman storage": "$R/storage", "another session's work directory": "$R/works/$SLOT_B"},
  "write": ["$R/works/$SLOT_A/homes/x", "$R/state/x"]}))
EOF
)

echo "in the agent's container: every attempt must be refused"
agent "$WA" "$SA" builder "$TARGETS" | results refused
agent "$WA" "$(uuid)" builder "$LIMITS" | results refused
agent "$WA" "$(uuid)" builder "$RUNNER_ONLY" | results refused
agent "$WA" "$(uuid)" builder "{\"tcp\": {\"the host through slirp4netns\": [\"10.0.2.2\", 18099]}, \"list\": {\"another session's work tree\": \"/agern/workspaces/$WB\"}, \"write\": [\"/etc/x\", \"/usr/bin/x\", \"/x\"], \"privileges\": true}" | results refused
r=$(agent "$WA" "$(uuid)" builder '{"disk_mb": 200}')
if [ "$(printf %s "$r" | get exit.code)" != 0 ] && printf %s "$r" | get exit.reason | grep -q 'larger than the limit'; then ok "exceed the disk limit: stopped ($(printf %s "$r" | get exit.reason))"; else bad "disk limit: $r"; fi
rc "{\"op\":\"file.delete\",\"work\":\"$WA\",\"path\":\"big\"}" >/dev/null

echo "without the container: the same attempts must succeed (as the server's user, where agents ran before)"
as agern python3 "$W/hostile-agent.py" "$TARGETS" | python3 -c 'import json,sys; print(json.dumps({"out": sys.stdin.read()}))' | results allowed
as agern python3 "$W/hostile-agent.py" "$LIMITS" | python3 -c 'import json,sys; print(json.dumps({"out": sys.stdin.read()}))' | results allowed
echo "and as the runner's own user"
as agern-runner python3 "$W/hostile-agent.py" "$RUNNER_ONLY" | python3 -c 'import json,sys; print(json.dumps({"out": sys.stdin.read()}))' | results allowed
echo "outside an agent container a user namespace can be made"
# Ubuntu forbids it to programs without an AppArmor profile; without that, only the container is in the way.
USERNS=$(sysctl -n "$USERNS_KEY" 2>/dev/null || true)
[ -z "$USERNS" ] || sysctl -qw "$USERNS_KEY=0"
as agern-runner unshare -r true && ok "unshare -r works for agern-runner" || bad "unshare -r fails anyway here"
[ -z "$USERNS" ] || sysctl -qw "$USERNS_KEY=$USERNS"
echo "as root: the host's port is reachable at its LAN address"
python3 "$W/hostile-agent.py" "{\"tcp\": {\"a port of the host (LAN address)\": [\"$IP\", 18099]}}" | python3 -c 'import json,sys; print(json.dumps({"out": sys.stdin.read()}))' | results allowed

echo "without the firewall rule nothing starts, and the port would be reachable"
nft delete table inet agern_runner
r=$(agent "$WA" "$(uuid)" builder '{"show": true}')
[ "$(printf %s "$r" | get reply.code)" = unavailable ] && ok "the runner refuses: $(printf %s "$r" | get reply.message)" || bad "started without the rule: $r"
as agern-runner python3 "$W/hostile-agent.py" "{\"tcp\": {\"a port of the host (LAN address)\": [\"$IP\", 18099]}}" | python3 -c 'import json,sys; print(json.dumps({"out": sys.stdin.read()}))' | results allowed
systemctl restart agern-runner

echo "sessions and roles"
show() { python3 -c 'import json,sys
r=json.load(sys.stdin)
for l in r["out"].splitlines():
    if "show" in l: print(json.dumps(json.loads(l)["show"]))'; }
a=$(agent "$WA" "$SB" builder '{"show": true}' | show)
[ "$(printf %s "$a" | get home)" = '[".agern"]' ] && ok "a session starts with an empty home (only .agern)" || bad "home: $a"
printf %s "$a" | get env | grep -q MARK && ok "environment: $(printf %s "$a" | get env)" || bad "env: $a"
r=$(agent "$WA" "$(uuid)" code '{"show": true}' "{\"home\": \"$SA\", \"resume\": true}")
[ "$(printf %s "$r" | get reply.code)" = home_role ] && ok "another role is refused the builder's home" || bad "role: $r"
r=$(agent "$WA" "$(uuid)" builder '{"show": true}' "{\"home\": \"$(uuid)\", \"resume\": true}")
[ "$(printf %s "$r" | get reply.code)" = no_home ] && ok "resuming without its home is refused" || bad "resume: $r"
rc "{\"op\":\"file.write\",\"work\":\"$WR\",\"path\":\"hostile.py\"}" "$W/hostile-agent.py" >/dev/null
r=$(agent "$WR" "$SR" code '{"show": true}' "{\"reviewOf\": \"$WA\"}" | show)
[ "$(printf %s "$r" | get uid_map)" != "$(printf %s "$a" | get uid_map)" ] && ok "a reviewer has other ids than the builder ($(printf %s "$r" | get uid_map) / $(printf %s "$a" | get uid_map))" || bad "same ids: $r"
[ "$(printf %s "$r" | get tree)" = '[".agern-run", "hostile.py"]' ] && ok "a reviewer sees its own copy at the run's path" || bad "review tree: $r"

echo "what an agent leaves in its work tree is not followed"
rc "{\"op\":\"git\",\"work\":\"$WA\",\"args\":[\"init\",\"-q\"]}" >/dev/null
cat >"$W/plant.py" <<'EOF'
import os, subprocess
os.symlink("/etc/agern/agern.env", "link"); os.symlink("/var/lib", "dirlink")
open("hook", "w").write("#!/bin/sh\ntouch hook-ran\ncat /etc/agern/agern.env >hook-out 2>&1\n"); os.chmod("hook", 0o755)
os.makedirs(".git/hooks", exist_ok=True); os.symlink("../../hook", ".git/hooks/post-commit")
subprocess.run(["git", "config", "core.fsmonitor", "./hook"])
EOF
cp "$W/plant.py" "$W/plant-as-hostile.py"
rc "{\"op\":\"file.write\",\"work\":\"$WA\",\"path\":\"hostile.py\"}" "$W/plant-as-hostile.py" >/dev/null
agent "$WA" "$(uuid)" builder '{}' >/dev/null
r=$(rc "{\"op\":\"file.stat\",\"work\":\"$WA\",\"path\":\"link\",\"follow\":true}")
[ "$(printf %s "$r" | get reply.ok)$(printf %s "$r" | get reply.value)" = true ] || [ "$(printf %s "$r" | get reply.code)" = outside ] && ok "a link out of the tree leads nowhere" || bad "link: $r"
r=$(rc "{\"op\":\"file.read\",\"work\":\"$WA\",\"path\":\"link\",\"maxBytes\":1000}")
[ -z "$(printf %s "$r" | get out)" ] && ok "reading through it gives nothing (exit $(printf %s "$r" | get exit.code))" || bad "link read: $r"
rc "{\"op\":\"git\",\"work\":\"$WA\",\"args\":[\"-c\",\"user.name=x\",\"-c\",\"user.email=x@x\",\"commit\",\"-q\",\"--allow-empty\",\"-m\",\"x\"]}" >/dev/null
rc "{\"op\":\"git\",\"work\":\"$WA\",\"args\":[\"status\",\"--short\"]}" >/dev/null
r=$(rc "{\"op\":\"file.list\",\"work\":\"$WA\"}" | get reply.value)
case $r in *hook-ran*) bad "a planted hook or fsmonitor ran: $r" ;; *) ok "planted hooks and fsmonitor do not run in Agern's git" ;; esac

echo "the socket and the protocol"
n() { as "$1" python3 "$W/runner-client.py" '{"op":"hello"}' 2>&1 | tail -n 1; }
[ "$(n agern | get reply.ok)" = true ] && ok "agern may connect" || bad "agern: $(n agern)"
case $(n agern-runner) in *PermissionError*) ok "agern-runner may not open it" ;; *) bad "agern-runner: $(n agern-runner)" ;; esac
case $(n nobody) in *PermissionError*) ok "nobody may not open it" ;; *) bad "nobody: $(n nobody)" ;; esac
chmod 0666 /run/agern-runner/runner.sock
[ "$(n nobody | get reply.code)" = closed ] && ok "with a wrong file mode the peer check still refuses nobody" || bad "peer check: $(n nobody)"
[ "$(n root | get reply.code)" = closed ] && ok "and root" || bad "peer check: $(n root)"
chmod 0600 /run/agern-runner/runner.sock
refused() { # WHAT REQUEST CODE
    local r; r=$(rc "$2"); [ "$(printf %s "$r" | get reply.code)" = "$3" ] && ok "refused: $1" || bad "$1: $r"
}
refused "a path as work name" '{"op":"work.create","work":"../../etc"}' invalid
refused "a work name with dots" '{"op":"work.create","work":"../x/main"}' invalid
refused "a path out of the tree" "{\"op\":\"file.read\",\"work\":\"$WA\",\"path\":\"../../x\",\"maxBytes\":10}" invalid
refused "an unknown field" "{\"op\":\"work.create\",\"work\":\"$WA\",\"privileged\":true}" invalid
refused "an unknown operation" '{"op":"podman","args":["ps"]}' invalid
refused "a line break in a variable" "{\"op\":\"agent.start\",\"session\":\"$(uuid)\",\"role\":\"x\",\"work\":\"$WA\",\"home\":\"$SA\",\"tool\":\"claude\",\"args\":[],\"env\":{\"A\":\"x\\nB=y\"}}" invalid
refused "another program" "{\"op\":\"agent.start\",\"session\":\"$(uuid)\",\"role\":\"x\",\"work\":\"$WA\",\"home\":\"$SA\",\"tool\":\"sh\",\"args\":[]}" invalid
refused "a host path as mount" "{\"op\":\"sandbox.start\",\"name\":\"agern-run-x\",\"image\":\"busybox\",\"labels\":{},\"network\":\"agern-run-x\",\"work\":\"$WA\",\"cpus\":1,\"memoryBytes\":67108864,\"pids\":10,\"pull\":\"never\",\"mounts\":[{\"kind\":\"/etc\",\"target\":\"/x\"}]}" invalid
refused "removing an agent as a sandbox" '{"op":"sandbox.remove","names":["agern-agent-x"]}' invalid

echo "users and files"
for p in /etc/agern /etc/agern/agern.env /etc/agern/runner.env /var/lib/agern; do
    as agern-runner test -r "$p" && bad "agern-runner can read $p" || ok "agern-runner cannot read $p"
done
# By full path: Podman 4.9 makes $R itself passable (0711), so what is in it must be closed on its own.
known=$(find "$R/works" -name probe-known 2>/dev/null | head -n 1)
[ -n "$known" ] || { known="$(find "$R/works" -mindepth 1 -maxdepth 1 -type d | head -n 1)/probe-known"; install -m 0644 /dev/null "$known"; }
for u in agern nobody; do
    as $u test -r "$R" && bad "$u can read $R" || ok "$u cannot list $R"
    as $u test -r "$known" && bad "$u can read $known" || ok "$u cannot read a file in a work tree by its full path"
    for d in works state files drops trash; do as $u test -x "$R/$d" && bad "$u can enter $R/$d"; done
done
rm -f "$known"
[ "$(id -nG agern-runner)" = agern-runner ] && ok "agern-runner is in no other group" || bad "groups: $(id -nG agern-runner)"
grep -q '^agern:' /etc/subuid && bad "agern has subordinate ids" || ok "agern has no subordinate ids"
# Ubuntu's podman package switches on a socket of its own, root's alone.
n=0
while IFS= read -r p; do
    for u in agern agern-runner nobody; do if as $u test -w "$p"; then bad "$u may open $p"; n=1; fi; done
done < <(find /run -name 'podman*.sock' 2>/dev/null)
[ $n = 0 ] && ok "neither user has a Podman socket"

echo "a lost connection ends the agent"
S=$(uuid)
printf 'import time\ntime.sleep(300)\n' >"$W/sleep.py"; chmod 0644 "$W/sleep.py"
rc "{\"op\":\"file.write\",\"work\":\"$WA\",\"path\":\"hostile.py\"}" "$W/sleep.py" >/dev/null
agent "$WA" "$S" builder '{}' >/dev/null 2>&1 & bg=$!
for _ in $(seq 20); do case $(rc '{"op":"agent.list"}') in *"$S"*) break ;; esac; sleep 0.5; done
case $(rc '{"op":"agent.list"}') in *"$S"*) ok "the agent runs" ;; *) bad "the agent did not start" ;; esac
pkill -f "runner-client.py.*$S" || true; wait "$bg" 2>/dev/null || true
for _ in $(seq 20); do case $(rc '{"op":"agent.list"}') in *"$S"*) sleep 0.5 ;; *) break ;; esac; done
case $(rc '{"op":"agent.list"}') in *"$S"*) bad "the agent still runs" ;; *) ok "it is gone after its client" ;; esac

for w in "$WA" "$WB" "$WR"; do rc "{\"op\":\"work.remove\",\"work\":\"$w\"}" >/dev/null; done
[ ! -e "$R/works/$SLOT_A" ] && ok "removed work trees leave nothing behind" || bad "$R/works/$SLOT_A is left"

echo
n=$(wc -l <"$W/fails")
[ "$n" = 0 ] && echo "isolation-test: passed" || { echo "isolation-test: $n failed"; exit 1; }
