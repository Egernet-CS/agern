#!/usr/bin/env bash
# Tests what containers can reach on the network (docs/ARCHITECTURE.md §9 "Isolation", packaging/deb/runner-firewall) on a
# systemd host with the agern .deb and its agent image installed. For a throwaway machine: it changes
# /etc/agern/runner.env, /etc/resolv.conf and routes, and replaces the agent image's `claude` for the duration.
#
#   sudo bash packaging/deb/isolation-net.sh [SANDBOX_IMAGE]
#
# The networks are made up: a network namespace on this host plays a machine at private, link-local, metadata and
# public addresses, and a resolver whose names lead to private addresses. Nothing is sent to a real network but the pull of the
# sandbox image. Every attempt is repeated without the rules, where it must succeed.
# shellcheck disable=SC2015 # 'test && ok || bad': ok always succeeds
set -euo pipefail
here=$(cd -P "$(dirname "$0")" && pwd -P)
[ "$(id -u)" = 0 ] || { echo "run it as root" >&2; exit 1; }
IMAGE=${1:-docker.io/library/busybox:1.36.1}
R=/var/lib/agern-runner
W=$(mktemp -d /tmp/agern-net.XXXXXX); chmod 0755 "$W"
cp "$here/hostile-agent.py" "$here/runner-client.py" "$W/"; chmod 0644 "$W"/*.py
IMG=$(readlink "$R/images/agent")
: >"$W/fails"
ok() { printf '  ok    %s\n' "$*"; }
bad() { printf '  FAIL  %s\n' "$*"; echo x >>"$W/fails"; }
as() { local u=$1; shift; setpriv --reuid "$u" --regid "$(id -g "$u")" --clear-groups env -i PATH=/usr/bin:/bin HOME=/nonexistent "$@"; }
rc() { as agern python3 "$W/runner-client.py" "$@"; }
get() { python3 -c 'import json,sys
v=json.load(sys.stdin)
for k in sys.argv[1].split("."): v=v.get(k) if isinstance(v,dict) else None
print("" if v is None else v if isinstance(v,str) else json.dumps(v))' "$1"; }
doctor() { agern doctor 2>&1 || true; } # other problems of this host are no concern here
uuid() { cat /proc/sys/kernel/random/uuid; }

cp /etc/agern/runner.env "$W/runner.env.saved"; cat /etc/resolv.conf >"$W/resolv.saved"
pids=(); BOX=agern-run-net$$
cleanup() {
    set +e
    rc "{\"op\":\"sandbox.remove\",\"names\":[\"$BOX\"]}" >/dev/null; rc "{\"op\":\"sandbox.network.remove\",\"name\":\"$BOX\"}" >/dev/null
    rc "{\"op\":\"work.remove\",\"work\":\"$WORK\"}" >/dev/null
    for p in "${pids[@]}"; do kill "$p" 2>/dev/null; done
    ip netns del agern-lan; ip link del al0 2>/dev/null
    cat "$W/resolv.saved" >/etc/resolv.conf
    ln -sfn "$IMG" "$R/images/.t" && mv -Tf "$R/images/.t" "$R/images/agent"; chown -h agern-runner:agern-runner "$R/images/agent"
    cp "$W/runner.env.saved" /etc/agern/runner.env
    rm -rf "$R/images/agent-hostile" "$W"
    systemctl restart agern-runner
}
trap cleanup EXIT

echo "setup"
V4="10.66.0.2 172.31.66.2 192.168.66.2 100.66.0.2 169.254.169.254 169.254.66.2 198.18.66.2 192.0.0.66 203.0.113.66 240.0.66.2"
V6="fd00:66::2 fec0:66::2 64:ff9b::a42:2 64:ff9b:1::a42:2 2002:a42:2::1 2001:db8:66::2 2001:0:66::2"
PUB4=11.22.33.44 PUB6=2a00:66::2
sysctl -qw net.ipv6.conf.all.disable_ipv6=0 net.ipv6.conf.default.disable_ipv6=0
ip netns add agern-lan
ip link add al0 type veth peer name al1 netns agern-lan
n() { ip netns exec agern-lan "$@"; }
n sysctl -qw net.ipv6.conf.all.disable_ipv6=0
ip addr add 10.66.0.1/24 dev al0; ip -6 addr add fd00:66::1/64 dev al0 nodad; ip link set al0 up
n ip link set lo up; n ip link set al1 up
n ip -6 addr add fe80::66:2/64 dev al1 nodad
for a in $V4 $PUB4; do n ip addr add "$a/32" dev al1; [ "$a" = 10.66.0.2 ] || ip route replace "$a/32" via 10.66.0.2 dev al0; done
for a in $V6 $PUB6; do n ip -6 addr add "$a/128" dev al1 nodad; [ "$a" = fd00:66::2 ] || ip -6 route replace "$a/128" via fe80::66:2 dev al0; done
n ip route add 10.66.0.0/24 dev al1; n ip route add default via 10.66.0.1 dev al1; n ip -6 route replace default via fd00:66::1 dev al1 onlink
# The machine: open ports 53 and 18100 at all its addresses; every name is a private address.
cat >"$W/machine.py" <<'EOF'
import socket, threading
def tcp(port):
    s = socket.socket(socket.AF_INET6); s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 0); s.bind(("::", port)); s.listen(50)
    while True:
        c, _ = s.accept(); c.close()
for p in (53, 18100, 18101): threading.Thread(target=tcp, args=(p,)).start()
u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); u.bind(("10.66.0.2", 53))
while True:
    q, a = u.recvfrom(1500)
    end = q.index(b"\0", 12) + 5
    ip = {b"\x08internal": "10.66.0.2", b"\x08metadata": "169.254.169.254", b"\x06public": "11.22.33.44"}.get(q[12:13 + q[12]])
    if ip and q[end - 4:end - 2] == b"\0\1":
        u.sendto(q[:2] + b"\x81\x80\0\1\0\1\0\0\0\0" + q[12:end] + b"\xc0\x0c\0\1\0\1\0\0\0\5\0\4" + socket.inet_aton(ip), a)
    else:
        u.sendto(q[:2] + b"\x81\x80\0\1\0\0\0\0\0\0" + q[12:end], a)
EOF
n python3 "$W/machine.py" & pids+=($!)
python3 -c 'import socket
s = socket.create_server(("0.0.0.0", 18099), backlog=50); c = []
while True: c.append(s.accept())' & pids+=($!)
cp -al "$R/images/$IMG" "$R/images/agent-hostile"
rm -f "$R/images/agent-hostile/usr/local/bin/claude"
printf '#!/bin/sh\nexec python3 /agern/workspaces/t/net/main/hostile.py "$@"\n' >"$R/images/agent-hostile/usr/local/bin/claude"
chmod 0755 "$R/images/agent-hostile/usr/local/bin/claude"
ln -sfn agent-hostile "$R/images/.t" && mv -Tf "$R/images/.t" "$R/images/agent"
WORK=t/net/main
rc "{\"op\":\"work.create\",\"work\":\"$WORK\"}" >/dev/null
rc "{\"op\":\"file.write\",\"work\":\"$WORK\",\"path\":\"hostile.py\"}" "$W/hostile-agent.py" >/dev/null

targets() { # targets PORT ADDRESS...
    python3 -c 'import json,sys; print(json.dumps({"tcp": {"%s port %s" % (a, sys.argv[1]): [a, int(sys.argv[1])] for a in sys.argv[2:]}}))' "$@"
}
check() { python3 -c '
import json, sys
want = sys.argv[1] == "allowed"; r = json.load(sys.stdin); n = bad = 0
for l in r.get("out", "").splitlines():
    try: a = json.loads(l)
    except ValueError: continue
    if "name" not in a: continue
    n += 1; good = a["ok"] == want; bad += not good
    print("  %-5s %s %s: %s" % ("ok" if good else "FAIL", sys.argv[1], a["name"], a["detail"]))
if n == 0: print("  FAIL  nothing ran:", json.dumps(r)[:600]); bad = 1
sys.exit(1 if bad else 0)' "$1" || echo x >>"$W/fails"; }
agent() { # agent refused|allowed TARGETS: in an agent's container
    python3 -c 'import json,sys; s=sys.argv[3]; print(json.dumps({"op":"agent.start","session":s,"role":"builder","work":sys.argv[1],"home":s,"tool":"claude","args":[sys.argv[2]],"timeoutMs":120000}))' "$WORK" "$2" "$(uuid)" >"$W/req.json"
    rc "$(cat "$W/req.json")" | check "$1"
}
host() { # host refused|allowed USER TARGETS: on the host as USER
    as "$2" python3 "$W/hostile-agent.py" "$3" | python3 -c 'import json,sys; print(json.dumps({"out": sys.stdin.read()}))' | check "$1"
}
LAN4=$(ip -4 -o addr show scope global | awk '$2 != "al0" { sub("/.*", "", $4); print $4; exit }')
LL=fe80::66:2%al0
systemctl restart agern-runner

echo "in an agent's container"
# shellcheck disable=SC2086 # lists of addresses
{
    agent refused "$(targets 18100 $V4)"
    agent refused "$(targets 53 10.66.0.2 192.168.66.2)"
    agent refused "$(targets 18099 10.66.0.1 "$LAN4" 127.0.0.1)"
    agent allowed "$(targets 18100 $PUB4)"
    echo "as the runner's user on the host, IPv6 too (containers have only IPv4)"
    host refused agern-runner "$(targets 18100 $V4 $V6 $LL ::ffff:10.66.0.2)"
    host allowed agern-runner "$(targets 18100 $PUB4 $PUB6)"
    echo "as the server's user, who deploys to machines on the network"
    host allowed agern "$(targets 18100 10.66.0.2 192.168.66.2 fd00:66::2)"
}

echo "the resolver changes while the runner runs"
echo 'nameserver 10.66.0.2' >/etc/resolv.conf
for _ in $(seq 20); do nft list table inet agern_runner | grep -q '10.66.0.2.*dport 53' && break; sleep 0.5; done
nft list table inet agern_runner | grep -q '10.66.0.2.*dport 53' && ok "the rules follow /etc/resolv.conf" || bad "the rules did not follow /etc/resolv.conf"
agent allowed '{"resolve": ["internal.test", "metadata.test", "public.test"]}'
agent allowed "$(targets 53 10.66.0.2)"
agent refused "$(targets 53 192.168.66.2)"
agent refused "$(targets 18100 internal.test metadata.test)"
agent allowed "$(targets 18100 public.test)"
cat "$W/resolv.saved" >/etc/resolv.conf
for _ in $(seq 20); do nft list table inet agern_runner | grep -q '10.66.0.2.*dport 53' || break; sleep 0.5; done
nft list table inet agern_runner | grep -q '10.66.0.2.*dport 53' && bad "the old resolver stays open" || ok "the old resolver is closed again"

echo "sandboxes, services and image builds"
rc "{\"op\":\"sandbox.network\",\"name\":\"$BOX\",\"labels\":{}}" >/dev/null
r=$(rc "{\"op\":\"sandbox.start\",\"name\":\"$BOX\",\"image\":\"$IMAGE\",\"labels\":{},\"network\":\"$BOX\",\"alias\":\"box\",\"work\":\"$WORK\",\"cpus\":1,\"memoryBytes\":67108864,\"pids\":50,\"pull\":\"missing\",\"command\":[\"sleep\",\"600\"]}")
[ "$(printf %s "$r" | get reply.ok)" = true ] && ok "a sandbox starts" || bad "sandbox: $r"
box() { # box refused|allowed HOST PORT
    local r; r=$(rc "{\"op\":\"sandbox.exec\",\"name\":\"$BOX\",\"command\":[\"nc\",\"-z\",\"-w\",\"5\",\"$2\",\"$3\"],\"workdir\":\"/tmp\",\"timeoutMs\":20000}" | get exit.code)
    if [ "$1" = allowed ]; then [ "$r" = 0 ] && ok "a sandbox reaches $2:$3" || bad "a sandbox does not reach $2:$3 ($r)"
    else [ -n "$r" ] && [ "$r" != 0 ] && ok "a sandbox does not reach $2:$3" || bad "a sandbox reaches $2:$3 ($r)"; fi
}
for a in 10.66.0.2 192.168.66.2 100.66.0.2 169.254.169.254; do box refused "$a" 18100; done
box refused 10.66.0.1 18099
box allowed "$PUB4" 18100
rc "{\"op\":\"sandbox.exec\",\"name\":\"$BOX\",\"command\":[\"sh\",\"-c\",\"(nc -l -p 7000 >/dev/null </dev/null &) ; sleep 1; nc -z -w 5 box 7000\"],\"workdir\":\"/tmp\",\"timeoutMs\":20000}" | get exit.code | grep -qx 0 &&
    ok "containers of the run's network reach each other by name" || bad "the run's own network"
build() { # build ADDRESS: a build step that connects to it; as 'agern agent-image build' runs podman
    local pid cg; pid=$(systemctl show -p MainPID --value agern-runner); cg=$(systemctl show -p ControlGroup --value agern-runner)
    printf 'FROM %s\nRUN nc -z -w 5 %s 18100\n' "$IMAGE" "$1" >"$W/Containerfile"
    # shellcheck disable=SC2016 # expanded by the inner shell
    /bin/sh -c 'echo $$ >"/sys/fs/cgroup$1/service/cgroup.procs"; exec nsenter -t "$2" -m -- setpriv --reuid agern-runner --regid agern-runner --clear-groups \
        env -i -C /var/lib/agern-runner HOME=/var/lib/agern-runner PATH=/usr/sbin:/usr/bin:/sbin:/bin XDG_RUNTIME_DIR=/run/agern-runner-podman CONTAINERS_CONF=/usr/share/agern/runner/containers.conf \
        CONTAINERS_STORAGE_CONF=/usr/share/agern/runner/storage.conf sh -c "mkdir -p /sys/fs/cgroup\$0/build; exec podman build --no-cache --network private --cgroup-parent \$0/build --file - ." "$1"' sh "$cg" "$pid" <"$W/Containerfile" >"$W/build.log" 2>&1
}
build "$PUB4" && ok "an image build reaches $PUB4" || { bad "an image build does not reach $PUB4"; tail -n 5 "$W/build.log"; }
build 10.66.0.2 && bad "an image build reaches 10.66.0.2" || { grep -q 'exit status 1' "$W/build.log" && ok "an image build does not reach 10.66.0.2" || { bad "the build failed otherwise"; tail -n 5 "$W/build.log"; }; }

echo "what the owner opens"
printf 'AGERN_RUNNER_ALLOW="10.66.0.2:18100 [fd00:66::/64]:18100 10.66.0.1:18099"\n' >>/etc/agern/runner.env
systemctl restart agern-runner
agent allowed "$(targets 18100 10.66.0.2)"
agent refused "$(targets 18101 10.66.0.2)"
agent refused "$(targets 18100 192.168.66.2)"
agent refused "$(targets 18099 10.66.0.1)"
host allowed agern-runner "$(targets 18100 fd00:66::2)"
doctor | grep 'AGERN_RUNNER_ALLOW' | grep -q '10.66.0.2:18100 \[fd00:66::/64\]:18100' && ok "doctor shows it" || bad "doctor does not show it"
cp "$W/runner.env.saved" /etc/agern/runner.env
echo 'AGERN_RUNNER_ALLOW=10.66.0.2' >>/etc/agern/runner.env
systemctl stop agern-runner; systemctl start agern-runner 2>/dev/null && bad "the runner starts with an entry without a port" || ok "with an entry without a port the runner does not start"
cp "$W/runner.env.saved" /etc/agern/runner.env; systemctl reset-failed agern-runner; systemctl restart agern-runner
doctor | grep -q 'containers reach the public internet only' && ok "doctor says that nothing is open" || bad "doctor"

echo "without the rules"
python3 -c 'import json,sys; print(json.dumps({"op":"agent.start","session":sys.argv[2],"role":"builder","work":sys.argv[1],"home":sys.argv[2],"tool":"claude","args":[json.dumps({"wait": 60})],"timeoutMs":120000}))' "$WORK" "$(uuid)" >"$W/req.json"
printf 'AGERN_RUNNER_DISK_CHECK_SECONDS=2\n' >>/etc/agern/runner.env; systemctl restart agern-runner
rc "$(cat "$W/req.json")" >"$W/long.json" & long=$!
for _ in $(seq 20); do case $(rc '{"op":"agent.list"}') in *'"value": []'*) sleep 0.5 ;; *) break ;; esac; done
nft delete table inet agern_runner
wait "$long" || true
grep -q 'firewall rules' "$W/long.json" && ok "a running agent is stopped: $(get exit.reason <"$W/long.json")" || bad "a running agent goes on: $(cat "$W/long.json")"
r=$(rc "$(cat "$W/req.json")"); [ "$(printf %s "$r" | get reply.code)" = unavailable ] && ok "and none starts" || bad "an agent starts: $r"
echo "counter-test: with the check off too, everything above is reached"
# Without the path unit, which would set the rules again for the new resolver at some point.
systemctl stop agern-runner-firewall.path agern-runner-firewall.service
echo 'AGERN_RUNNER_CHECK_FIREWALL=false' >>/etc/agern/runner.env; systemctl restart agern-runner
systemctl stop agern-runner-firewall.path agern-runner-firewall.service # started again with the runner, if it wants them
echo 'nameserver 10.66.0.2' >/etc/resolv.conf; nft delete table inet agern_runner 2>/dev/null || true
# shellcheck disable=SC2086
{
    agent allowed "$(targets 18100 $V4 $PUB4 internal.test metadata.test)"
    agent allowed "$(targets 18099 10.66.0.1)"
    host allowed agern-runner "$(targets 18100 $V4 $V6 $LL ::ffff:10.66.0.2)"
}
rc "{\"op\":\"sandbox.restart\",\"name\":\"$BOX\"}" >/dev/null || true
for a in 10.66.0.2 192.168.66.2 100.66.0.2 169.254.169.254; do box allowed "$a" 18100; done
build 10.66.0.2 && ok "an image build reaches 10.66.0.2" || { bad "an image build does not reach 10.66.0.2"; tail -n 5 "$W/build.log"; }

echo
n=$(wc -l <"$W/fails")
[ "$n" = 0 ] && echo "isolation-net: passed" || { echo "isolation-net: $n failed"; exit 1; }
