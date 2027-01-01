#!/usr/bin/env bash
# Install smoke test for the agern .deb. Runs as root on a clean, throwaway Debian/Ubuntu system
# (a container: it installs packages, creates users and deletes things). Used by CI and locally:
#
#   docker run --rm -v "$PWD":/src:ro debian:13 bash /src/packaging/deb/smoke-test.sh \
#       /src/build/release/agern_<version>_all.deb [--server]
#
# Checks: apt resolves the dependencies; files, permissions and the 'agern' user; 'agern version'
# and 'agern doctor'; the configuration survives upgrades; unsigned packages and releases are refused;
# 'agern upgrade --file --allow-unsigned', upgrades from a release directory signed with a throwaway
# key (refusal on a changed package); 'agern rollback'; dpkg ordering of main builds; remove and
# purge. Higher versions are made by repacking the given package with another version number and the
# throwaway key as its trusted release key. The many ways a release can be wrong are in
# scripts/signed-release-test.sh; this is the real dpkg and apt.
#
# Runner: only what the package scripts do without systemd: files, the agern-runner user and its subordinate ids (against
# other users' ranges and accounts), an old installation's sandbox settings and units, 'agern sandbox enable' refusing
# with nothing changed, purge. Containers need a real systemd host: packaging/deb/runner-host-test.sh (CI runs it on an
# Ubuntu 24.04 VM).
#
# --server also starts the server against a native PostgreSQL (without systemd: 'agern run' as
# the agern user), checks /api/health and /api/internal/activity, and drives the automatic
# upgrade: postponed while an agent is busy, given up after the maximum wait, installed when idle.
#
# apt retries (5) and times out (30 s) instead of hanging on a mirror. AGERN_TEST_UBUNTU_MIRROR
# (e.g. http://azure.archive.ubuntu.com/ubuntu/, as CI passes it) makes apt on Ubuntu prefer that mirror,
# with archive.ubuntu.com and security.ubuntu.com as fallbacks; Debian and other sources are left as
# they are. It must look like http(s)://host/path/ (exit 2 otherwise).

# shellcheck disable=SC2015 # 'test && pass || fail': pass always succeeds
set -euo pipefail

DEB=${1:?usage: smoke-test.sh path/to/agern_<version>_all.deb [--server]}
SERVER=0
[ "${2:-}" = --server ] && SERVER=1
SRC_DIR=$(cd -P "$(dirname "$0")/../.." && pwd -P)

PASS=0
FAIL=0
pass() { printf 'PASS  %s\n' "$*"; PASS=$((PASS + 1)); }
fail() { printf 'FAIL  %s\n' "$*"; FAIL=$((FAIL + 1)); }
check() { # check "description" command...
    local d=$1
    shift
    if "$@" >/dev/null 2>&1; then pass "$d"; else fail "$d"; fi
}
eq() { # eq "description" expected actual
    if [ "$2" = "$3" ]; then pass "$1"; else fail "$1 (expected '$2', got '$3')"; fi
}
section() { printf '\n== %s\n' "$*"; }
stat_of() { stat -c '%U:%G %a' "$1"; }

export DEBIAN_FRONTEND=noninteractive
[ "$(id -u)" -eq 0 ] || { echo "run as root (in a throwaway container)" >&2; exit 2; }
UBUNTU_MIRROR=${AGERN_TEST_UBUNTU_MIRROR:-}
# Validated before it is written into the apt sources.
if [ -n "$UBUNTU_MIRROR" ] && ! [[ $UBUNTU_MIRROR =~ ^https?://[A-Za-z0-9._/-]+/$ ]]; then
    echo "AGERN_TEST_UBUNTU_MIRROR is not http(s)://host/path/: $UBUNTU_MIRROR" >&2
    exit 2
fi
# shellcheck source=/dev/null
. /etc/os-release
echo "smoke test on $PRETTY_NAME ($(uname -m))"

WORK=$(mktemp -d /tmp/agern-smoke.XXXXXX)
cp "$DEB" "$WORK/a.deb"
A_DEB=$(dpkg-deb -f "$WORK/a.deb" Version)
A_SEMVER=$(dpkg-deb --fsys-tarfile "$WORK/a.deb" | tar -xO ./usr/share/agern/VERSION)
echo "package under test: $A_DEB (semver $A_SEMVER)"

# Same mapping as packaging/agern (taken from there, so the real function is tested).
eval "$(sed -n '/^semver_to_deb() {/,/^}/p' "$SRC_DIR/packaging/agern")"

repack() { # repack SEMVER OUT — the package under test with another version number
    local v=$1 out=$2 d="$WORK/repack"
    rm -rf "$d"
    dpkg-deb -R "$WORK/a.deb" "$d"
    sed -i "s/^Version: .*/Version: $(semver_to_deb "$v")/" "$d/DEBIAN/control"
    printf '%s\n' "$v" >"$d/usr/share/agern/VERSION"
    printf 'agern-release namespaces="agern-release-manifest" %s\n' "$(cat "$WORK/key.pub")" >"$d/usr/share/agern/release-signers"
    if [ -f "$d/DEBIAN/md5sums" ]; then
        (cd "$d" && find usr -type f | LC_ALL=C sort | xargs md5sum) >"$d/DEBIAN/md5sums"
    fi
    dpkg-deb --build --root-owner-group -Zxz "$d" "$out" >/dev/null
    rm -rf "$d"
}

# A release directory with GitHub's layout, served over file://, signed with the throwaway key (made
# below, once ssh-keygen is installed as a dependency of the package).
# change_byte FILE: another byte at offset 1000, whatever is there now; the size stays.
change_byte() {
    local b
    b=$(od -An -tu1 -j1000 -N1 "$1" | tr -d ' ')
    # shellcheck disable=SC2059 # the format is the byte
    printf "\\$(printf %03o $(((b + 1) % 256)))" | dd of="$1" bs=1 seek=1000 conv=notrunc 2>/dev/null
}
REL="$WORK/releases"
publish() { # publish DIR SEMVER [corrupt]
    local dir="$REL/$1" v=$2 f="agern_$2_all.deb"
    rm -rf "$dir"
    mkdir -p "$dir"
    repack "$v" "$dir/$f"
    printf 'format=1\nproduct=agern\nversion=%s\nchannel=stable\n%s\ncommit=%040d\nfile=%s %s %s\n' "$v" "$BUILD_LINE" 0 \
        "$(sha256sum "$dir/$f" | cut -d' ' -f1)" "$(stat -c %s "$dir/$f")" "$f" >"$dir/MANIFEST"
    ssh-keygen -q -Y sign -f "$WORK/key" -n agern-release-manifest "$dir/MANIFEST" 2>/dev/null
    # Same size, other contents: apt must never see it.
    if [ "${3:-}" = corrupt ]; then change_byte "$dir/$f"; fi
}
export AGERN_RELEASE_BASE_URL="file://$REL"

section "version ordering (dpkg --compare-versions)"
while read -r lo hi; do
    if dpkg --compare-versions "$(semver_to_deb "$lo")" lt "$(semver_to_deb "$hi")"; then
        pass "$lo < $hi"
    else
        fail "$lo < $hi"
    fi
done <<'EOF'
0.2.0 0.2.1-main.20261119101500.g1a2b3c4
0.2.1-main.20261119101500.g1a2b3c4 0.2.1-main.20261119101501.g0000000
0.2.1-main.20261119235959.gffffff0 0.2.1-main.20261120000000.g0123456
0.2.1-main.20261119101500.g1a2b3c4 0.2.1
0.2.1-main.20261119101500.g1a2b3c4 0.3.0-rc.1
0.3.0-rc.1 0.3.0-rc.1.main.20261119101500.g1a2b3c4
0.3.0-rc.1.main.20261119101500.g1a2b3c4 0.3.0-rc.2
0.3.0-rc.2 0.3.0
EOF

section "install with apt (dependencies resolve)"
# Mirrors fail now and then: retry, and do not hang on a dead connection.
printf '%s\n' 'Acquire::Retries "5";' 'Acquire::http::Timeout "30";' 'Acquire::https::Timeout "30";' \
    >/etc/apt/apt.conf.d/99agern-test
# Ubuntu's archive and security hosts are often unreachable from CI: prefer the given mirror, keep them
# as fallbacks (apt's mirror+file method tries the list in priority order). Only the default amd64
# sources are touched: not Debian, not ports.ubuntu.com.
UBUNTU_SOURCES=/etc/apt/sources.list.d/ubuntu.sources
if [ -n "$UBUNTU_MIRROR" ] && [ -f "$UBUNTU_SOURCES" ] &&
    grep -qE '^URIs:[[:space:]]*http://(archive|security)\.ubuntu\.com/ubuntu/?[[:space:]]*$' "$UBUNTU_SOURCES"; then
    printf '%s\tpriority:1\nhttp://archive.ubuntu.com/ubuntu/\tpriority:2\nhttp://security.ubuntu.com/ubuntu/\tpriority:3\n' \
        "$UBUNTU_MIRROR" >/etc/apt/agern-test-mirrors.txt
    sed -i -E 's#^URIs:[[:space:]]*http://(archive|security)\.ubuntu\.com/ubuntu/?[[:space:]]*$#URIs: mirror+file:/etc/apt/agern-test-mirrors.txt#' "$UBUNTU_SOURCES"
    echo "apt prefers the mirror $UBUNTU_MIRROR (fallbacks: archive.ubuntu.com, security.ubuntu.com)"
fi
apt-get update -qq
if apt-get install -y -q "$WORK/a.deb" >"$WORK/install.log" 2>&1; then pass "apt-get install ./agern.deb"; else fail "apt-get install ./agern.deb"; tail -n 40 "$WORK/install.log"; exit 1; fi
grep -q 'not configured yet' "$WORK/install.log" && pass "postinst explains the next steps" || fail "postinst next-steps message"
eq "package installed" "install ok installed $A_DEB" "$(dpkg-query -W -f='${Status} ${Version}' agern)"
check "java is installed" command -v java
java -version 2>&1 | head -n 1
check "git is installed" command -v git
check "curl is installed" command -v curl
check "ssh-keygen is installed" command -v ssh-keygen
ssh-keygen -q -t ed25519 -N '' -C smoke-test -f "$WORK/key"
BUILD_LINE=$(grep '^date=' /usr/share/agern/BUILD)
check "postgresql (Recommends) is installed" dpkg-query -W postgresql

section "files, permissions, user"
eq "/usr/bin/agern" "root:root 755" "$(stat_of /usr/bin/agern)"
eq "/usr/share/agern/agern.jar" "root:root 644" "$(stat_of /usr/share/agern/agern.jar)"
eq "/usr/share/agern/release-signers" "root:root 644" "$(stat_of /usr/share/agern/release-signers)"
eq "/usr/share/agern" "root:root 755" "$(stat_of /usr/share/agern)"
check "agern.service at /usr/lib/systemd/system" test -f /usr/lib/systemd/system/agern.service
check "agern-upgrade.timer at /usr/lib/systemd/system" test -f /usr/lib/systemd/system/agern-upgrade.timer
check "agern-upgrade.path at /usr/lib/systemd/system" test -f /usr/lib/systemd/system/agern-upgrade.path
for u in agern-runner.socket agern-runner.service agern-agent-image.service agern-runner-prune.service agern-runner-prune.timer \
    agern-runner-firewall.service agern-runner-firewall.path \
    agern-agent-image-refresh.service agern-agent-image-refresh.timer; do
    check "$u at /usr/lib/systemd/system" test -f "/usr/lib/systemd/system/$u"
done
for f in runner-setup runner-start runner-firewall; do eq "/usr/lib/agern/$f" "root:root 755" "$(stat_of "/usr/lib/agern/$f")"; done
for f in runner/containers.conf runner/storage.conf agent-image/Containerfile; do eq "/usr/share/agern/$f" "root:root 644" "$(stat_of "/usr/share/agern/$f")"; done
check "agern-runner.socket enabled by the install" test -e /etc/systemd/system/sockets.target.wants/agern-runner.socket
check "no prune timer enabled by the install" test ! -e /etc/systemd/system/timers.target.wants/agern-runner-prune.timer
check "weekly rebuild of the agent image enabled by the install" test -e /etc/systemd/system/timers.target.wants/agern-agent-image-refresh.timer
check "Agern listens on loopback only" grep -qx 'FACTORY_HOST=127.0.0.1' /etc/agern/agern.env
check "no proxy installed or configured by the package" bash -c '! command -v caddy && ! test -e /etc/caddy'
eq "/etc/agern (agern-runner cannot look in)" "root:agern 750" "$(stat_of /etc/agern)"
eq "/etc/agern/runner.env" "root:root 640" "$(stat_of /etc/agern/runner.env)"
eq "/var/lib/agern-runner" "agern-runner:agern-runner 700" "$(stat_of /var/lib/agern-runner)"
eq "/etc/agern/agern.env" "root:agern 640" "$(stat_of /etc/agern/agern.env)"
eq "/var/lib/agern" "agern:agern 750" "$(stat_of /var/lib/agern)"
eq "/var/cache/agern" "root:root 755" "$(stat_of /var/cache/agern)"
check "master key generated (44 base64 chars)" grep -Eq '^FACTORY_MASTER_KEY=[A-Za-z0-9+/]{43}=$' /etc/agern/agern.env
check "FACTORY_DATA_DIR=/var/lib/agern" grep -qx 'FACTORY_DATA_DIR=/var/lib/agern' /etc/agern/agern.env
check "FACTORY_GITHUB_ORG left empty" grep -qx 'FACTORY_GITHUB_ORG=' /etc/agern/agern.env
check "FACTORY_DB_URL left empty" grep -qx 'FACTORY_DB_URL=' /etc/agern/agern.env
check "AGERN_UPGRADE_CHANNEL=stable" grep -qx 'AGERN_UPGRADE_CHANNEL=stable' /etc/agern/agern.env
IFS=: read -r _ _ uid _ _ home shell < <(getent passwd agern)
check "agern is a system user (uid $uid < 1000)" test "$uid" -lt 1000
eq "agern home" /var/lib/agern "$home"
case $shell in */nologin) pass "agern shell $shell" ;; *) fail "agern shell $shell" ;; esac
eq "agern groups (not shadow, no sudo)" agern "$(id -nG agern)"
KEY_BEFORE=$(grep '^FACTORY_MASTER_KEY=' /etc/agern/agern.env)
IFS=: read -r _ _ uid _ _ home shell < <(getent passwd agern-runner)
check "agern-runner is a system user (uid $uid < 1000)" test "$uid" -lt 1000
eq "agern-runner home" /var/lib/agern-runner "$home"
case $shell in */nologin) pass "agern-runner shell $shell" ;; *) fail "agern-runner shell $shell" ;; esac
eq "agern-runner groups" agern-runner "$(id -nG agern-runner)"
check "agern-runner cannot read the server's settings" bash -c '! runuser -u agern-runner -- cat /etc/agern/agern.env'
check "agern-runner cannot read the server's data" bash -c '! runuser -u agern-runner -- ls /var/lib/agern'
check "agern cannot read the runner's data" bash -c '! runuser -u agern -- ls /var/lib/agern-runner'
check "agern has no subordinate ids" bash -c '! grep -q "^agern:" /etc/subuid /etc/subgid'
eq "subuid range of agern-runner" "agern-runner:2000000000:67108864" "$(grep '^agern-runner:' /etc/subuid)"
eq "subgid range of agern-runner" "agern-runner:2000000000:67108864" "$(grep '^agern-runner:' /etc/subgid)"

section "agern version / doctor"
out=$(agern version 2>&1) && pass "agern version (root)" || fail "agern version (root)"
printf '%s\n' "$out"
printf '%s' "$out" | grep -q "installed: $A_SEMVER" && pass "reports $A_SEMVER" || fail "reports $A_SEMVER"
check "agern version (as agern)" runuser -u agern -- agern version
set +e
doc=$(agern doctor 2>&1)
rc=$?
set -e
printf '%s\n' "$doc"
eq "doctor exits 1 (problems found, no crash)" 1 "$rc"
printf '%s' "$doc" | grep -q 'Agern doctor (deb install' && pass "doctor detects the deb layout" || fail "doctor detects the deb layout"
printf '%s' "$doc" | grep -q 'ok    owner root:agern, mode 640' && pass "doctor: env file permissions ok" || fail "doctor: env file permissions"
printf '%s' "$doc" | grep -q 'ok    FACTORY_MASTER_KEY is 32 bytes' && pass "doctor: master key read" || fail "doctor: master key read"
printf '%s' "$doc" | grep -q 'ok    agern is in group(s): agern$' && pass "doctor: agern only in its own group" || fail "doctor: agern groups"
printf '%s' "$doc" | grep -q 'ok    agern-runner has its subordinate ids' && pass "doctor: subordinate ids" || fail "doctor: subordinate ids"
if [ "$ID:$VERSION_ID" = debian:12 ]; then
    printf '%s' "$doc" | grep -q 'FAIL  Podman 4\.3.* agents do not start on Debian 12' && pass "doctor: no agents on Debian 12" || fail "doctor: Debian 12"
    grep -q 'agents cannot run on this system' "$WORK/install.log" && pass "the installation says that agents cannot run here" || fail "installation: Debian 12"
else
    printf '%s' "$doc" | grep -q '  ok    Podman ' && pass "doctor: Podman is new enough for agents" || fail "doctor: Podman version"
    grep -q 'agents cannot run on this system' "$WORK/install.log" && fail "the installation says that agents cannot run here" || pass "no warning about Podman at the installation"
fi
printf '%s' "$doc" | grep -q 'FAIL  systemd is not running: agents cannot start' && pass "doctor: no agents without systemd" || fail "doctor: no systemd"
printf '%s' "$doc" | grep -q 'warn  FACTORY_PUBLIC_URL is http://localhost:8080: only a browser on this machine' && pass "doctor: no HTTPS yet" || fail "doctor: public URL"
printf '%s' "$doc" | grep -q 'warn  /var/lib/agern-runner is on the same file system' && pass "doctor: recommends a file system for agents" || fail "doctor: file system"
cp -p /etc/agern/agern.env "$WORK/env.keep"
sed -i 's|^FACTORY_PUBLIC_URL=.*|FACTORY_PUBLIC_URL=http://agern.example|' /etc/agern/agern.env
out=$(agern doctor 2>&1) || true
printf '%s' "$out" | grep -q 'FAIL  FACTORY_PUBLIC_URL=http://agern.example is plain HTTP' && pass "doctor: a plain http address is a problem" || fail "doctor: plain http address"
cp -p "$WORK/env.keep" /etc/agern/agern.env
for h in 'https://agern.lan' '192.168.1.5' 'a b' '-x' 'x;id' 'agern.lan {'; do
    out=$(agern https setup "$h" 2>&1) && fail "agern https setup accepts '$h'" || case $out in *"not a host name"* | *"unknown option"*) pass "agern https setup refuses '$h'" ;; *) fail "agern https setup '$h': $out" ;; esac
done
out=$(agern https setup agern.lan 2>&1) && fail "agern https setup without systemd" || pass "agern https setup needs systemd"
check "and changed nothing" cmp "$WORK/env.keep" /etc/agern/agern.env
printf '%s' "$doc" | grep -q 'FAIL  FACTORY_GITHUB_ORG is not set' && pass "doctor: org not set" || fail "doctor: org not set"
sed -i 's/^AGERN_UPGRADE_CHANNEL=stable$/AGERN_UPGRADE_CHANNEL=main/' /etc/agern/agern.env
# Captured, not piped into 'grep -q': grep exits at the first match and, with pipefail, the SIGPIPE
# agern then gets on its next line (the server and journal lines come after the channel) fails the check.
root_out=$(agern auto-upgrade status 2>&1 || true)
printf '%s' "$root_out" | grep -q '^channel: *main$' && pass "auto-upgrade status (root) reads the channel" || fail "auto-upgrade status as root: $root_out"
nobody_out=$(runuser -u nobody -- agern auto-upgrade status 2>&1 || true)
printf '%s' "$nobody_out" | grep -q '^channel: *unknown (cannot read' && pass "auto-upgrade status without root says it cannot read the channel" || fail "auto-upgrade status without root: $nobody_out"
sed -i 's/^AGERN_UPGRADE_CHANNEL=main$/AGERN_UPGRADE_CHANNEL=stable/' /etc/agern/agern.env

section "the runner: package scripts without systemd"
out=$(agern sandbox status 2>&1) || true
printf '%s' "$out" | grep -q '^sandboxes: *off$' && pass "sandbox status (root): off" || fail "sandbox status: $out"
out=$(runuser -u nobody -- agern sandbox status 2>&1) || true
printf '%s' "$out" | grep -q '^sandboxes: *unknown' && pass "sandbox status without root says it cannot read the setting" || fail "sandbox status as nobody: $out"
ENV_SUM=$(sha256sum /etc/agern/agern.env | cut -d' ' -f1)
set +e
out=$(agern sandbox enable 2>&1)
rc=$?
set -e
[ "$rc" != 0 ] && printf '%s' "$out" | grep -q 'need systemd' && pass "sandbox enable without systemd refuses" || fail "sandbox enable without systemd (rc $rc): $out"
eq "agern.env unchanged by the failed enable" "$ENV_SUM" "$(sha256sum /etc/agern/agern.env | cut -d' ' -f1)"
out=$(runuser -u nobody -- agern sandbox enable 2>&1) || true
printf '%s' "$out" | grep -q 'needs root' && pass "sandbox enable without root refused" || fail "sandbox enable as nobody: $out"
out=$(agern agent-image status 2>&1) || true
printf '%s' "$out" | grep -q '^agent image: *none' && pass "agent-image status: none yet" || fail "agent-image status: $out"
out=$(runuser -u agern -- env FACTORY_DEV_HOST_AGENTS=true agern run 2>&1) || true
printf '%s' "$out" | grep -q 'FACTORY_DEV_HOST_AGENTS' && pass "host agents are refused by the package" || fail "FACTORY_DEV_HOST_AGENTS with the package: $(printf '%s' "$out" | tail -n 3)"

# The allocation of subordinate ids, against other users' ranges and a real uid inside the first block.
printf 'alice:100000:65536\nbob:2000000000:65536\n' >/etc/subuid
printf 'alice:100000:65536\ndave:2000100000:65536\n' >/etc/subgid
useradd --uid 2000200000 --no-create-home --no-log-init bigid
/usr/lib/agern/runner-setup
R1=$(sed -n 's/^agern-runner://p' /etc/subuid)
eq "subuid and subgid ranges are the same block" "$R1" "$(sed -n 's/^agern-runner://p' /etc/subgid)"
check "the block lies after the other ranges and the account ($R1)" test "${R1%%:*}" -gt 2000200000
SUBID_SUM=$(cat /etc/subuid /etc/subgid | sha256sum | cut -d' ' -f1)
/usr/lib/agern/runner-setup
eq "allocation again: nothing changes" "$SUBID_SUM" "$(cat /etc/subuid /etc/subgid | sha256sum | cut -d' ' -f1)"
userdel bigid

# An installation from before the runner, with sandboxes on: what the next upgrade makes of it.
printf 'FACTORY_SANDBOX=podman\nFACTORY_SANDBOX_PODMAN_URL=unix:///run/agern-podman/podman.sock\nFACTORY_SANDBOX_CGROUP_PARENT=/system.slice/agern-sandbox.service/containers\n' >>/etc/agern/agern.env
printf 'agern:300000:65536\n' | tee -a /etc/subuid >>/etc/subgid
runuser -u agern -- mkdir -p /var/lib/agern/workspaces/alice /var/lib/agern/containers
mkdir -p /etc/systemd/system/sockets.target.wants
ln -sfn /usr/lib/systemd/system/agern-sandbox.socket /etc/systemd/system/sockets.target.wants/agern-sandbox.socket

section "configuration survives an upgrade (agern upgrade --file --allow-unsigned)"
sed -i 's/^FACTORY_GITHUB_ORG=$/FACTORY_GITHUB_ORG=smoke-test-org/' /etc/agern/agern.env
printf '# local edit by the smoke test\n' >>/etc/agern/agern.env
SUM_BEFORE=$(sha256sum /etc/agern/agern.env | cut -d' ' -f1)
bump() { local v=${1%%[-+]*}; printf '%s.%s\n' "${v%.*}" "$((${v##*.} + 1))"; }
none_kept() { test ! -e "/var/cache/agern/$1.deb"; }
kept_ver() { dpkg-deb -f "/var/cache/agern/$1.deb" Version 2>/dev/null || echo none; }
# Only a version that answers /api/health is kept for a rollback. The server runs further down (--server);
# here a small responder answers with the installed version.
cat >"$WORK/health.pl" <<'EOF'
use IO::Socket::INET;
my $s = IO::Socket::INET->new(LocalAddr => '127.0.0.1', LocalPort => 8080, Listen => 5, ReuseAddr => 1) or die;
while (my $c = $s->accept) {
    while (my $l = <$c>) { last if $l =~ /^\r?$/ }
    open my $f, '<', '/usr/share/agern/VERSION'; my $v = <$f> // ''; close $f; chomp $v;
    my $b = "{\"status\":\"ok\",\"version\":\"$v\"}";
    print $c "HTTP/1.0 200 OK\r\nContent-Type: application/json\r\nContent-Length: " . length($b) . "\r\n\r\n$b"; close $c;
}
EOF
perl "$WORK/health.pl" &
HEALTH_PID=$!
sleep 1
B_SEMVER=$(bump "$A_SEMVER")
repack "$B_SEMVER" "$WORK/b.deb"
refused() { # refused "description" "message" command... — fails with the message, and the package stays as it is
    local d=$1 m=$2 before rc=0
    shift 2
    before=$(dpkg-query -W -f='${Version}' agern)
    "$@" >"$WORK/refused.log" 2>&1 </dev/null || rc=$?
    if [ "$rc" != 0 ] && grep -q -e "$m" "$WORK/refused.log" && [ "$(dpkg-query -W -f='${Version}' agern)" = "$before" ]; then pass "$d"
    else fail "$d (exit $rc)"; cat "$WORK/refused.log"; fi
}
check "installed files match the package (dpkg --verify)" test -z "$(dpkg --verify agern 2>&1 | grep -v -E '^missing +/usr/share/doc/')"
publish latest/download "$B_SEMVER"
refused "a release signed by an unknown key is refused" "no trusted release key\|not signed by a trusted release key" agern upgrade
refused "the timer's run refuses it too" "no trusted release key\|not signed by a trusted release key" agern auto-upgrade run
refused "a package without a signature is refused" "has no signature" agern upgrade --file "$WORK/b.deb"
if agern upgrade --file "$WORK/b.deb" --allow-unsigned >"$WORK/up1.log" 2>&1; then pass "agern upgrade --file b.deb --allow-unsigned"; else fail "agern upgrade --file b.deb --allow-unsigned"; cat "$WORK/up1.log"; fi
check "the upgrade took the server's subordinate ids" bash -c '! grep -q "^agern:" /etc/subuid /etc/subgid'
eq "and left the others" "$SUBID_SUM" "$(cat /etc/subuid /etc/subgid | sha256sum | cut -d' ' -f1)"
check "the old sandbox unit is no longer enabled" test ! -L /etc/systemd/system/sockets.target.wants/agern-sandbox.socket
check "the old work trees are kept" test -d /var/lib/agern/workspaces/alice
grep -q 'no longer used' "$WORK/up1.log" && pass "and the upgrade says that nothing uses them" || fail "note about the old work trees"
grep -q 'INSTALLING AN UNSIGNED PACKAGE' "$WORK/up1.log" && pass "with a loud warning" || { fail "unsigned warning"; cat "$WORK/up1.log"; }
eq "now $B_SEMVER" "$(semver_to_deb "$B_SEMVER")" "$(dpkg-query -W -f='${Version}' agern)"
eq "env file unchanged" "$SUM_BEFORE" "$(sha256sum /etc/agern/agern.env | cut -d' ' -f1)"
eq "env file permissions kept" "root:agern 640" "$(stat_of /etc/agern/agern.env)"
check "no unsigned package is kept" none_kept current
out=$(agern upgrade --file "$WORK/b.deb" --allow-unsigned 2>&1) && printf '%s' "$out" | grep -q 'already installed' && pass "same version again: nothing to do" || fail "same version again"
refused "downgrade without --force refused" 'older than the installed' agern upgrade --file "$WORK/a.deb" --allow-unsigned
refused "a file that is not an agern package is refused" 'is not an Agern package' agern upgrade --file /usr/share/agern/VERSION --allow-unsigned
refused "rollback without a kept package says how to go back" 'nothing to roll back to.*--version X.Y.Z --force' agern rollback

section "upgrade from a signed release"
C_SEMVER=$(bump "$B_SEMVER")
publish latest/download "$C_SEMVER" corrupt
refused "a changed package is refused" 'does not match the signed manifest' agern upgrade
publish latest/download "$C_SEMVER"
rm "$REL/latest/download/MANIFEST.sig"
refused "a release without a signature is refused" 'download failed' agern upgrade
refused "the main channel is refused" 'not signed and are for testing only' agern upgrade --channel main
publish latest/download "$C_SEMVER"
if agern upgrade >"$WORK/up2.log" 2>&1; then pass "agern upgrade"; else fail "agern upgrade"; cat "$WORK/up2.log"; fi
eq "now $C_SEMVER" "$(semver_to_deb "$C_SEMVER")" "$(dpkg-query -W -f='${Version}' agern)"
eq "current.deb is $C_SEMVER" "$C_SEMVER" "$(kept_ver current)"
out=$(agern upgrade 2>&1) && printf '%s' "$out" | grep -q 'already installed' && pass "again: already installed" || fail "again: already installed"

section "rollback"
D_SEMVER=$(bump "$C_SEMVER")
publish latest/download "$D_SEMVER"
publish "download/v$C_SEMVER" "$C_SEMVER"
rm -f /var/cache/agern/current.deb*
if agern upgrade >"$WORK/up3.log" 2>&1; then pass "agern upgrade to $D_SEMVER"; else fail "agern upgrade to $D_SEMVER"; cat "$WORK/up3.log"; fi
grep -q 'downloaded and verified' "$WORK/up3.log" && pass "the installed release was downloaded again for rollback" || { fail "download copy"; cat "$WORK/up3.log"; }
eq "previous.deb is $C_SEMVER" "$C_SEMVER" "$(kept_ver previous)"
cp /var/cache/agern/previous.deb "$WORK/previous.deb"
change_byte /var/cache/agern/previous.deb
refused "a changed kept package is refused" 'does not match the signed manifest' agern rollback
cp "$WORK/previous.deb" /var/cache/agern/previous.deb
if agern rollback >"$WORK/rb.log" 2>&1; then pass "agern rollback"; else fail "agern rollback"; cat "$WORK/rb.log"; fi
eq "rolled back to $C_SEMVER" "$C_SEMVER" "$(dpkg-query -W -f='${Version}' agern)"
eq "env file unchanged after rollback" "$SUM_BEFORE" "$(sha256sum /etc/agern/agern.env | cut -d' ' -f1)"
check "the package reinstalled its files (dpkg --verify)" test -z "$(dpkg --verify agern 2>&1 | grep -v -E '^missing +/usr/share/doc/')"
eq "VERSION after rollback" "$C_SEMVER" "$(cat /usr/share/agern/VERSION)"
agern version || fail "agern works after rollback"
out=$(agern auto-upgrade run 2>&1) || true
printf '%s' "$out" | grep -q 'was rolled back earlier' && pass "the timer does not bring $D_SEMVER back" || fail "auto-upgrade after rollback ($out)"
eq "still $C_SEMVER" "$C_SEMVER" "$(dpkg-query -W -f='${Version}' agern)"
if agern upgrade >"$WORK/up4.log" 2>&1; then pass "agern upgrade by hand installs $D_SEMVER again"; else fail "upgrade after rollback"; cat "$WORK/up4.log"; fi
eq "env file unchanged after all upgrades" "$SUM_BEFORE" "$(sha256sum /etc/agern/agern.env | cut -d' ' -f1)"
eq "master key unchanged" "$KEY_BEFORE" "$(grep '^FACTORY_MASTER_KEY=' /etc/agern/agern.env)"
LAST=$D_SEMVER
kill "$HEALTH_PID" 2>/dev/null || true
wait "$HEALTH_PID" 2>/dev/null || true

section "sandboxes: settings kept by the upgrades, then 'agern sandbox disable'"
check "FACTORY_SANDBOX=podman kept" grep -qx 'FACTORY_SANDBOX=podman' /etc/agern/agern.env
eq "subordinate ids kept by the upgrades" "$SUBID_SUM" "$(cat /etc/subuid /etc/subgid | sha256sum | cut -d' ' -f1)"
if out=$(agern sandbox disable 2>&1); then pass "agern sandbox disable"; else fail "agern sandbox disable"; fi
printf '%s\n' "$out"
check "FACTORY_SANDBOX=off" grep -qx 'FACTORY_SANDBOX=off' /etc/agern/agern.env
eq "env file permissions after disable" "root:agern 640" "$(stat_of /etc/agern/agern.env)"
eq "master key unchanged by disable" "$KEY_BEFORE" "$(grep '^FACTORY_MASTER_KEY=' /etc/agern/agern.env)"
if [ "$SERVER" = 1 ]; then
    section "server against native PostgreSQL (no systemd: agern run as agern)"
    pgver=$(find /usr/lib/postgresql -mindepth 1 -maxdepth 1 -printf '%f\n' | sort -n | tail -n 1)
    pg_ctlcluster "$pgver" main start
    if agern setup-db >"$WORK/db.log" 2>&1; then pass "agern setup-db"; else fail "agern setup-db"; cat "$WORK/db.log"; fi
    cat "$WORK/db.log"
    check "FACTORY_DB_URL written" grep -Eq '^FACTORY_DB_URL=jdbc:postgresql://localhost:[0-9]+/factory$' /etc/agern/agern.env
    check "FACTORY_DB_PASSWORD generated" grep -Eq '^FACTORY_DB_PASSWORD=[A-Za-z0-9]{32}$' /etc/agern/agern.env
    PW1=$(grep '^FACTORY_DB_PASSWORD=' /etc/agern/agern.env)
    if agern setup-db >"$WORK/db2.log" 2>&1; then pass "agern setup-db again (idempotent)"; else fail "agern setup-db again"; cat "$WORK/db2.log"; fi
    eq "password kept on the second run" "$PW1" "$(grep '^FACTORY_DB_PASSWORD=' /etc/agern/agern.env)"
    eq "env file permissions after setup-db" "root:agern 640" "$(stat_of /etc/agern/agern.env)"
    sed -i 's/^FACTORY_AUTH=os$/FACTORY_AUTH=ldap/' /etc/agern/agern.env
    printf 'FACTORY_LDAP_URL=ldap://127.0.0.1:1\nFACTORY_LDAP_USER_DN_TEMPLATE=uid={0},dc=example\n' >>/etc/agern/agern.env

    mkdir -p /run/agern
    start_server() {
        runuser -u agern -- agern run >"$WORK/server.log" 2>&1 &
        echo $! >/run/agern/agern.pid
        for _ in $(seq 1 90); do
            curl -fsS http://127.0.0.1:8080/api/health >/dev/null 2>&1 && return 0
            sleep 1
        done
        return 1
    }
    stop_server() {
        kill "$(cat /run/agern/agern.pid)" 2>/dev/null || true
        for _ in $(seq 1 30); do kill -0 "$(cat /run/agern/agern.pid)" 2>/dev/null || break; sleep 1; done
    }
    if start_server; then pass "server answers /api/health"; else fail "server did not start"; tail -n 60 "$WORK/server.log"; fi
    curl -fsS http://127.0.0.1:8080/api/health && echo
    jowner=""
    for p in /proc/[0-9]*; do
        if grep -qa 'agern.jar' "$p/cmdline" 2>/dev/null; then jowner=$(stat -c %U "$p"); break; fi
    done
    eq "server (java) runs as agern" agern "$jowner"
    act=$(curl -fsS http://127.0.0.1:8080/api/internal/activity || true)
    echo "$act"
    case $act in *'"idle":true'*) pass "/api/internal/activity: idle" ;; *) fail "/api/internal/activity: $act" ;; esac
    code=$(curl -s -o /dev/null -w '%{http_code}' -H 'X-Forwarded-For: 192.0.2.1' http://127.0.0.1:8080/api/internal/activity)
    eq "activity refused through a proxy" 404 "$code"
    set +e
    doc=$(agern doctor 2>&1)
    set -e
    printf '%s\n' "$doc" | sed -n '/postgresql/,/^agents/p;/^service/,$p'
    printf '%s' "$doc" | grep -q "ok    logged in to database 'factory' as 'factory'" && pass "doctor: database login ok" || fail "doctor: database login"
    printf '%s' "$doc" | grep -q 'ok    activity: idle' && pass "doctor: activity idle" || fail "doctor: activity"

    section "automatic upgrade (agern auto-upgrade run)"
    db_pw=$(sed -n 's/^FACTORY_DB_PASSWORD=//p' /etc/agern/agern.env)
    psql_factory() { PGPASSWORD=$db_pw psql -X -h localhost -U factory -d factory -Atqc "$1"; }
    psql_factory "INSERT INTO users(id, username, display_name, is_admin) VALUES ('00000000-0000-0000-0000-000000000001', 'smoke', 'Smoke', false)" >/dev/null
    psql_factory "INSERT INTO agent_sessions(id, repo, kind, model, status, owner_id, title) VALUES ('00000000-0000-0000-0000-000000000002', 'demo', 'chat', 'sonnet', 'running', '00000000-0000-0000-0000-000000000001', 'busy')" >/dev/null
    act=$(curl -fsS http://127.0.0.1:8080/api/internal/activity || true)
    case $act in *'"idle":false'*'"busyAgents":1'*) pass "activity: busy with one agent" ;; *) fail "activity busy: $act" ;; esac
    NEXT2=${LAST%.*}.$((${LAST##*.} + 1))
    publish latest/download "$NEXT2"
    out=$(agern auto-upgrade run 2>&1) || true
    printf '%s\n' "$out"
    printf '%s' "$out" | grep -q 'postponing the upgrade' && pass "auto-upgrade postponed while busy" || fail "auto-upgrade postponed"
    eq "still on $LAST" "$LAST" "$(dpkg-query -W -f='${Version}' agern)"
    check "state file records the pending upgrade" grep -q "^pending_target=$NEXT2$" /var/cache/agern/auto-upgrade.state
    upg=$(curl -fsS http://127.0.0.1:8080/api/internal/upgrade || true)
    case $upg in *"\"availableVersion\":\"$NEXT2\""*) pass "the server knows the waiting upgrade" ;; *) fail "upgrade status after postponing: $upg" ;; esac
    sed -i 's/^AGERN_UPGRADE_MAX_WAIT_HOURS=.*/AGERN_UPGRADE_MAX_WAIT_HOURS=0/' /etc/agern/agern.env
    out=$(agern auto-upgrade run 2>&1) || true
    printf '%s\n' "$out"
    printf '%s' "$out" | grep -q 'giving up on the automatic upgrade' && pass "auto-upgrade gives up after the maximum wait" || fail "auto-upgrade gives up"
    out=$(agern auto-upgrade run 2>&1) || true
    printf '%s' "$out" | grep -q 'gave up waiting' && pass "the given-up version is not retried" || fail "given-up version not retried ($out)"
    sed -i 's/^AGERN_UPGRADE_MAX_WAIT_HOURS=.*/AGERN_UPGRADE_MAX_WAIT_HOURS=24/' /etc/agern/agern.env
    NEXT3=${NEXT2%.*}.$((${NEXT2##*.} + 1))
    publish latest/download "$NEXT3"
    psql_factory "UPDATE agent_sessions SET status = 'idle'" >/dev/null
    out=$(agern auto-upgrade run 2>&1) || true
    printf '%s\n' "$out"
    eq "a newer release is installed once idle" "$NEXT3" "$(dpkg-query -W -f='${Version}' agern)"
    out=$(agern auto-upgrade run 2>&1) || true
    printf '%s' "$out" | grep -q 'up to date' && pass "auto-upgrade: up to date" || fail "auto-upgrade up to date ($out)"
    upg=$(curl -fsS http://127.0.0.1:8080/api/internal/upgrade || true)
    case $upg in *'"availableVersion":"'*) fail "upgrade status after up to date: $upg" ;; *'"runningVersion"'*) pass "the server no longer reports an available upgrade" ;; *) fail "upgrade status: $upg" ;; esac
    stop_server
    LAST=$NEXT3
fi

section "remove"
apt-get remove -y -q agern >"$WORK/remove.log" 2>&1 && pass "apt-get remove agern" || { fail "apt-get remove agern"; cat "$WORK/remove.log"; }
check "program removed" test ! -e /usr/bin/agern
check "jar removed" test ! -e /usr/share/agern/agern.jar
check "configuration kept" test -f /etc/agern/agern.env
eq "configuration unchanged" "$KEY_BEFORE" "$(grep '^FACTORY_MASTER_KEY=' /etc/agern/agern.env)"
check "data kept" test -d /var/lib/agern
check "user kept" getent passwd agern
eq "package state" "deinstall ok config-files" "$(dpkg-query -W -f='${Status}' agern)"

section "reinstall after remove keeps the configuration"
apt-get install -y -q "$WORK/a.deb" >/dev/null 2>&1 && pass "reinstall" || fail "reinstall"
eq "master key kept" "$KEY_BEFORE" "$(grep '^FACTORY_MASTER_KEY=' /etc/agern/agern.env)"

section "purge"
# As rootless Podman leaves it: files of the subordinate ids. The container storage of versions before the runner goes too.
runuser -u agern-runner -- mkdir -p /var/lib/agern-runner/works
install -o 2100000000 -g 2100000000 -m 0600 /dev/null /var/lib/agern-runner/works/file
install -o 300000 -g 300000 -m 0600 /dev/null /var/lib/agern/containers/file
runuser -u agern -- touch /var/lib/agern/keep-me
apt-get purge -y -q agern >"$WORK/purge.log" 2>&1 && pass "apt-get purge agern" || { fail "apt-get purge agern"; cat "$WORK/purge.log"; }
grep '^agern:\|^  - ' "$WORK/purge.log" || true
grep -q 'removing /var/lib/agern-runner' "$WORK/purge.log" && pass "purge says it removes the runner's data" || fail "purge: message"
check "the runner's data removed" test ! -e /var/lib/agern-runner
check "old container storage removed" test ! -e /var/lib/agern/containers
check "the rest of the data directory is kept" test -e /var/lib/agern/keep-me
check "agern-runner removed" bash -c '! getent passwd agern-runner && ! getent group agern-runner'
check "subordinate ids removed with it" bash -c '! grep -q "^agern" /etc/subuid /etc/subgid'
check "other users' ranges kept" grep -q '^alice:100000:65536$' /etc/subuid
for u in agern-runner.socket agern-runner.service agern-agent-image.service; do
    check "$u removed" test ! -e "/usr/lib/systemd/system/$u"
done
check "configuration removed" test ! -e /etc/agern/agern.env
check "/etc/agern removed" test ! -e /etc/agern
check "package cache removed" test ! -e /var/cache/agern
check "user removed" bash -c '! getent passwd agern'
check "group removed" bash -c '! getent group agern'
check "data directory left in place" test -d /var/lib/agern
backup=$(find /var/backups -maxdepth 1 -name 'agern.env.purged-*' | head -n 1)
check "a root-only copy of the configuration is in /var/backups" test -n "$backup"
[ -n "$backup" ] && eq "backup permissions" "root:root 600" "$(stat_of "$backup")"
[ -n "$backup" ] && eq "backup has the master key" "$KEY_BEFORE" "$(grep '^FACTORY_MASTER_KEY=' "$backup")"
grep -q 'left in place' "$WORK/purge.log" && pass "purge says what it left behind" || fail "purge message"
eq "package gone" "" "$(dpkg-query -W -f='${Status}' agern 2>/dev/null || true)"

printf '\n%s: %d passed, %d failed\n' "$PRETTY_NAME" "$PASS" "$FAIL"
[ "$FAIL" -eq 0 ]
