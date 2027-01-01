#!/usr/bin/env bash
# The package on a real systemd host: the runner, agents and sandboxes in containers, automatic upgrades, purge. For a
# throwaway VM: it installs packages, creates users, starts services and purges the package at the end. CI runs it on
# GitHub's Ubuntu 24.04 runners; run it by hand on Debian 12/13 VMs, which hosted runners do not offer:
#
#   sudo bash packaging/deb/runner-host-test.sh build/release/agern_<version>_all.deb
#
# What it proves, under the packaged units: the .deb installs with everything the runner needs; 'agern agent-image build';
# 'agern doctor' has no problem with the runner; a hostile agent gets nowhere (isolation-test.sh); containers reach no private address (isolation-net.sh); chats, a run with a fix
# round, reviewers and sandboxes work through 'agern https setup' with the server under the hardened agern.service
# (isolation-e2e.sh, with the fake CLI and a fake GitHub); the image build's retries, their limit and the weekly rebuild; 'agern sandbox enable', prune and disable; 'agern auto-upgrade on' enables agern-upgrade.path, a
# request file written by the agern user starts agern-upgrade.service (pointed at a local release directory, so it finds
# nothing to install), at most 3 times before the path unit's trigger limit stops it, and a run like the timer's still
# starts and re-arms it; an upgrade restarts server and runner and keeps the work trees and the agent image; purge.
#
# Environment: AGERN_SANDBOX_TEST_IMAGE (default docker.io/library/busybox:1.36.1).
# apt: retries (5), a 30 s timeout per connection and 'timeout 900' around the large steps, so a hanging mirror fails the
# matching step instead of the whole job.

# shellcheck disable=SC2015 # 'test && pass || fail': pass always succeeds
set -euo pipefail

DEB=${1:?usage: runner-host-test.sh path/to/agern_<version>_all.deb}
HERE=$(cd -P "$(dirname "$0")" && pwd -P)

PASS=0
FAIL=0
pass() { printf 'PASS  %s\n' "$*"; PASS=$((PASS + 1)); }
fail() { printf 'FAIL  %s\n' "$*"; FAIL=$((FAIL + 1)); }
check() { local d=$1; shift; if "$@" >/dev/null 2>&1; then pass "$d"; else fail "$d"; fi; }
eq() { if [ "$2" = "$3" ]; then pass "$1"; else fail "$1 (expected '$2', got '$3')"; fi; }
section() { printf '\n== %s\n' "$*"; }
as_agern() { (cd / && runuser -u agern -- env -i HOME=/var/lib/agern PATH=/usr/sbin:/usr/bin:/sbin:/bin "$@"); }
setenv() { # setenv KEY VALUE in agern.env
    if grep -q "^$1=" /etc/agern/agern.env; then sed -i "s|^$1=.*|$1=$2|" /etc/agern/agern.env; else printf '%s=%s\n' "$1" "$2" >>/etc/agern/agern.env; fi
}
journal_since() { journalctl -u "$1" --since "@$2" -o cat --no-pager 2>/dev/null || true; }

export DEBIAN_FRONTEND=noninteractive
[ "$(id -u)" -eq 0 ] || { echo "run as root (on a throwaway VM)" >&2; exit 2; }
[ -d /run/systemd/system ] || { echo "needs a host booted with systemd" >&2; exit 2; }
# shellcheck source=/dev/null
. /etc/os-release
echo "runner host test on $PRETTY_NAME ($(uname -m), kernel $(uname -r))"
for s in user.max_user_namespaces kernel.unprivileged_userns_clone kernel.apparmor_restrict_unprivileged_userns; do
    printf '  %s = %s\n' "$s" "$(sysctl -n "$s" 2>/dev/null || echo n/a)"
done
WORK=$(mktemp -d /tmp/agern-host-test.XXXXXX)
cp "$DEB" "$WORK/a.deb"
finish() { printf '\n%s (runner host test): %d passed, %d failed%s\n' "$PRETTY_NAME" "$PASS" "$FAIL" "${1:-}"; [ "$FAIL" -eq 0 ]; }
diagnostics() {
    section "diagnostics"
    journalctl -u agern-runner.service -u agern-agent-image.service -n 80 --no-pager -o cat || true
    journalctl -k --no-pager -o cat 2>/dev/null | grep -i 'apparmor="DENIED"' | tail -n 20 || true
}

section "install the package (apt) and PostgreSQL"
# Mirrors fail now and then: retry, and do not hang on a dead connection.
printf '%s\n' 'Acquire::Retries "5";' 'Acquire::http::Timeout "30";' 'Acquire::https::Timeout "30";' \
    >/etc/apt/apt.conf.d/99agern-test
# Ubuntu's chromium-browser only installs the chromium snap (a large download from the snap store that
# often fails in CI), and 'agern doctor' warns about that launcher anyway. Pinned away, apt leaves the
# 'Recommends: chromium' unsatisfied on Ubuntu; on Debian the pin matches nothing and chromium installs
# as usual. No check here needs a browser.
cat >/etc/apt/preferences.d/agern-test-no-chromium-snap <<'EOF'
Package: chromium-browser
Pin: release a=*
Pin-Priority: -1
EOF
if timeout 900 apt-get update -qq >"$WORK/update.log" 2>&1; then pass "apt-get update"; else fail "apt-get update (exit $?, 124 = timed out after 900 s)"; tail -n 40 "$WORK/update.log"; exit 1; fi
if timeout 900 apt-get install -y -q "$WORK/a.deb" postgresql python3 >"$WORK/install.log" 2>&1; then pass "apt-get install agern postgresql"; else fail "apt-get install (exit $?, 124 = timed out after 900 s)"; tail -n 40 "$WORK/install.log"; exit 1; fi
dpkg-query -W -f='${Status}' chromium-browser 2>/dev/null | grep -q 'install ok installed' &&
    fail "the chromium snap launcher (chromium-browser) was installed" || pass "the chromium snap launcher was not installed"
echo "installed: agern $(dpkg-query -W -f='${Version}' agern)"
dpkg-query -W -f='  ${Package} ${Version}\n' podman uidmap netavark aardvark-dns crun slirp4netns passt conmon nftables systemd 2>/dev/null || true
eq "agern-runner is in its own group only" agern-runner "$(id -nG agern-runner)"
eq "/var/lib/agern-runner" "agern-runner:agern-runner 700" "$(stat -c '%U:%G %a' /var/lib/agern-runner)"
check "agern has no subordinate ids" bash -c '! grep -q "^agern:" /etc/subuid /etc/subgid'
check "agern-runner.socket enabled and listening" bash -c 'systemctl is-enabled --quiet agern-runner.socket && systemctl is-active --quiet agern-runner.socket'
eq "socket owner and mode" "agern:agern 600" "$(stat -c '%U:%G %a' /run/agern-runner/runner.sock)"

section "agent image"
eq "the install started the build in the background" activating "$(systemctl show -p ActiveState --value agern-agent-image.service)"
systemctl stop agern-agent-image.service || true # here in the foreground, for its output
if timeout 1800 agern agent-image build >"$WORK/image.log" 2>&1; then pass "agern agent-image build"; else
    fail "agern agent-image build"; tail -n 60 "$WORK/image.log"; diagnostics; finish " (stopped: no agent image)"; exit 1
fi
tail -n 5 "$WORK/image.log"
check "built again only when needed" bash -c 'agern agent-image build --if-needed 2>&1 | grep -q "is current"'

section "configure: native PostgreSQL, organization, LDAP placeholder (no logins needed)"
systemctl enable --now postgresql >/dev/null 2>&1 || true
if agern setup-db >"$WORK/db.log" 2>&1; then pass "agern setup-db"; else fail "agern setup-db"; cat "$WORK/db.log"; fi
setenv FACTORY_GITHUB_ORG host-test-org
setenv FACTORY_PUBLIC_URL http://127.0.0.1:8080
setenv FACTORY_AUTH ldap
setenv FACTORY_LDAP_URL ldap://127.0.0.1:1
setenv FACTORY_LDAP_USER_DN_TEMPLATE 'uid={0},dc=example'
[ -n "${AGERN_SANDBOX_TEST_IMAGE:-}" ] && setenv AGERN_SANDBOX_TEST_IMAGE "$AGERN_SANDBOX_TEST_IMAGE"
systemctl stop agern.service >/dev/null 2>&1 || true

section "agern doctor"
runner_problems() { agern doctor 2>&1 | sed -n '/^agents and sandboxes/,/^service$/p' >"$WORK/doctor.log" || true; grep 'FAIL' "$WORK/doctor.log" || true; }
eq "doctor: no problem with the runner" "" "$(runner_problems)"
cat "$WORK/doctor.log"

section "a hostile agent (isolation-test.sh)"
if timeout 600 bash "$HERE/isolation-test.sh" >"$WORK/isolation.log" 2>&1; then pass "isolation-test.sh"; else fail "isolation-test.sh"; diagnostics; fi
cat "$WORK/isolation.log"

section "what containers reach on the network (isolation-net.sh)"
if timeout 600 bash "$HERE/isolation-net.sh" "${AGERN_SANDBOX_TEST_IMAGE:-docker.io/library/busybox:1.36.1}" >"$WORK/net.log" 2>&1; then pass "isolation-net.sh"; else fail "isolation-net.sh"; diagnostics; fi
cat "$WORK/net.log"

section "agern sandbox enable"
if agern sandbox enable >"$WORK/enable.log" 2>&1; then pass "agern sandbox enable"; else fail "agern sandbox enable"; diagnostics; fi
cat "$WORK/enable.log"
check "FACTORY_SANDBOX=podman" grep -qx 'FACTORY_SANDBOX=podman' /etc/agern/agern.env
eq "agern.env permissions" "root:agern 640" "$(stat -c '%U:%G %a' /etc/agern/agern.env)"
check "agern-runner-prune.timer enabled" systemctl is-enabled --quiet agern-runner-prune.timer

section "chats, a run and sandboxes, end to end (isolation-e2e.sh)"
if timeout 900 bash "$HERE/isolation-e2e.sh" "$HERE/../../server/src/test/resources/fake-claude" --sandbox --https >"$WORK/e2e.log" 2>&1; then pass "isolation-e2e.sh"; else fail "isolation-e2e.sh"; fi
cut -c1-1500 "$WORK/e2e.log"
systemctl start agern.service
for _ in $(seq 1 60); do curl -fsS http://127.0.0.1:8080/api/health >/dev/null 2>&1 && break; sleep 1; done
eq "agern.service keeps NoNewPrivileges" yes "$(systemctl show -p NoNewPrivileges --value agern.service)"
eq "agern.service keeps an empty capability bounding set" "" "$(systemctl show -p CapabilityBoundingSet --value agern.service)"

section "the agent image: a build that fails, its retries and their limit"
# The unit as packaged, only with short pauses. The first step fails the way a dropped connection does.
CF=/usr/share/agern/agent-image/Containerfile
R=/var/lib/agern-runner
IMAGE=$(readlink $R/images/agent)
image_state() { systemctl show -p "$1" --value agern-agent-image.service; }
builds() { journal_since agern-agent-image.service "$T0" | grep -c 'building the agent image (this' || true; }
eq "attempts within a day" "6 1d" "$(image_state StartLimitBurst) $(image_state StartLimitIntervalUSec)"
eq "pauses" "2min 1h" "$(image_state RestartUSec) $(image_state RestartMaxDelayUSec)"
cp -p "$CF" "$WORK/Containerfile"
sed -i '/^FROM /a RUN echo "npm error code ECONNRESET" >\&2; exit 1' "$CF"
mkdir -p /run/systemd/system/agern-agent-image.service.d
printf '[Service]\nRestartSec=2\nRestartMaxDelaySec=4\n' >/run/systemd/system/agern-agent-image.service.d/zz-host-test.conf
systemctl daemon-reload
systemctl reset-failed agern-agent-image.service >/dev/null 2>&1 || true
sleep 1
T0=$(date +%s)
systemctl start --no-block agern-agent-image.service
for _ in $(seq 1 300); do sleep 1; [ "$(image_state ActiveState)" = failed ] && break; done
eq "it gives up" failed "$(image_state ActiveState)"
eq "after six attempts" 6 "$(builds)"
sleep 10
eq "and stays so" "failed 6" "$(image_state ActiveState) $(builds)"
eq "agents keep the working image" "$IMAGE" "$(readlink $R/images/agent)"
agern doctor >"$WORK/doctor.log" 2>&1 || true
grep -A1 'last build of the agent image' "$WORK/doctor.log" || true
check "doctor shows the failure" grep -q 'warn  the last build of the agent image failed: 20.*ECONNRESET.*agents keep using' "$WORK/doctor.log"
check "and what to run" grep -q 'to build it now: sudo agern agent-image build' "$WORK/doctor.log"
cp -p "$WORK/Containerfile" "$CF"
rm -rf /run/systemd/system/agern-agent-image.service.d
systemctl daemon-reload

section "the agent image: the weekly rebuild"
check "agern-agent-image-refresh.timer enabled" systemctl is-enabled --quiet agern-agent-image-refresh.timer
check "and started" systemctl is-active --quiet agern-agent-image-refresh.timer
rp() { (cd / && nsenter -t "$(systemctl show -p MainPID --value agern-runner.service)" -m -- setpriv --reuid agern-runner --regid agern-runner --clear-groups \
    env -i -C "$R" HOME="$R" PATH=/usr/sbin:/usr/bin:/sbin:/bin XDG_RUNTIME_DIR=/run/agern-runner-podman \
    CONTAINERS_CONF=/usr/share/agern/runner/containers.conf CONTAINERS_STORAGE_CONF=/usr/share/agern/runner/storage.conf "$@"); }
# Two older images, one of them still used by a running container.
rp cp -al "images/$IMAGE" images/agent-inuse
rp cp -al "images/$IMAGE" images/agent-unused
C=$(rp podman run -d --cgroups=disabled --network none --rootfs "$R/images/agent-inuse" sleep 100000) || fail "a container that uses an older image"
RPID=$(systemctl show -p MainPID --value agern-runner.service)
if timeout 1800 systemctl start agern-agent-image-refresh.service; then pass "the weekly build"; else fail "the weekly build"; journalctl -u agern-agent-image-refresh -n 40 --no-pager -o cat; fi
NEW=$(readlink $R/images/agent)
check "agents use a new image" test "$NEW" != "$IMAGE"
eq "of the same Containerfile" "${IMAGE%%.*}" "${NEW%%.*}"
check "the one before is kept" test -d "$R/images/$IMAGE"
check "one in use is kept" test -d "$R/images/agent-inuse"
check "others are removed" test ! -e "$R/images/agent-unused"
eq "a running container goes on" true "$(rp podman inspect --format '{{.State.Running}}' "$C")"
eq "the runner was not restarted" "$RPID" "$(systemctl show -p MainPID --value agern-runner.service)"
rp podman rm -f -t 0 "$C" >/dev/null || true
agern doctor >"$WORK/doctor.log" 2>&1 || true
grep -E 'agent image|every week|file system' "$WORK/doctor.log" || true
check "doctor: the image's age" grep -q "ok    agent image ${NEW#agent-} (0 days old)" "$WORK/doctor.log"
check "doctor: the failure is gone" bash -c "! grep -q 'last build of the agent image failed' '$WORK/doctor.log'"
OLD="${NEW%%.*}.$(date -u -d '30 days ago' +%Y%m%d%H%M%S)"
rp mv "images/$NEW" "images/$OLD" && rp ln -sfn "$OLD" images/agent
agern doctor >"$WORK/doctor.log" 2>&1 || true
check "doctor warns about an old image" grep -q 'warn  agent image .* is 30 days old' "$WORK/doctor.log"
rp mv "images/$OLD" "images/$NEW" && rp ln -sfn "$NEW" images/agent

section "automatic upgrades: agern-upgrade.path, started by the agern user, rate limited"
# The runs started here must not replace the package under test: agern-upgrade.service gets a local
# release directory (runtime drop-in) with an old release, signed with a throwaway key that this test
# trusts on this machine, so every run finds nothing newer. It stays in place until the purge.
INST_SEMVER=$(cat /usr/share/agern/VERSION)
REL="$WORK/releases"
mkdir -p "$REL/latest/download"
ssh-keygen -q -t ed25519 -N '' -C host-test -f "$WORK/key"
printf 'agern-release namespaces="agern-release-manifest" %s\n' "$(cat "$WORK/key.pub")" >"$WORK/release-signers"
install -m 0644 -o root -g root "$WORK/release-signers" /usr/share/agern/release-signers
printf 'format=1\nproduct=agern\nversion=0.0.1\nchannel=stable\ndate=2020-01-01T00:00:00Z\ncommit=%040d\nfile=%064d 1 agern_0.0.1_all.deb\n' 0 0 >"$REL/latest/download/MANIFEST"
ssh-keygen -q -Y sign -f "$WORK/key" -n agern-release-manifest "$REL/latest/download/MANIFEST"
mkdir -p /run/systemd/system/agern-upgrade.service.d
printf '[Service]\nEnvironment=AGERN_RELEASE_BASE_URL=file://%s\n' "$REL" >/run/systemd/system/agern-upgrade.service.d/zz-host-test.conf
systemctl daemon-reload
upg_state() { systemctl show -p ActiveState --value "$1"; }
# The last start of agern-upgrade.service (empty or unchanged: not started since).
upg_last() { systemctl show -p InvocationID -p ExecMainStartTimestampMonotonic --value agern-upgrade.service | tr '\n' ' '; }
# Waits (at most 120 s) until agern-upgrade.service is not starting or running, and the path unit,
# when it is active, watches again.
upg_settle() {
    local s p
    for _ in $(seq 1 240); do
        s=$(upg_state agern-upgrade.service)
        p=$(systemctl show -p SubState --value agern-upgrade.path)
        case $s in activating | active | deactivating | reloading) ;; *) [ "$p" != running ] && return 0 ;; esac
        sleep 0.5
    done
    return 1
}
# What the server does to ask for an upgrade: overwrite the file, as the agern user.
upg_request() { as_agern sh -c 'date +%s.%N >/var/lib/agern/upgrade-request'; }
# upg_request_starts — true when a request starts agern-upgrade.service within 30 s (then waits for the run to end).
upg_request_starts() {
    local before
    upg_settle || return 1
    before=$(upg_last)
    upg_request
    for _ in $(seq 1 60); do
        if [ "$(upg_last)" != "$before" ]; then upg_settle; return 0; fi
        sleep 0.5
    done
    return 1
}

check "agern-upgrade.path not enabled by the install" bash -c '! systemctl is-enabled --quiet agern-upgrade.path'
if agern auto-upgrade on >"$WORK/auto-on.log" 2>&1; then pass "agern auto-upgrade on"; else fail "agern auto-upgrade on"; cat "$WORK/auto-on.log"; fi
# The timer may start a run of its own right away (OnBootSec has passed): stop it, so that every
# start counted below comes from the path unit. It stays stopped (but enabled) for the rest of the
# test: a run of its own could take the upgrade lock during the upgrade below.
systemctl stop agern-upgrade.timer
upg_settle || fail "agern-upgrade.service did not settle after 'auto-upgrade on'"
check "agern-upgrade.timer enabled" systemctl is-enabled --quiet agern-upgrade.timer
check "agern-upgrade.path enabled" systemctl is-enabled --quiet agern-upgrade.path
eq "agern-upgrade.path active (waiting)" "active waiting" "$(upg_state agern-upgrade.path) $(systemctl show -p SubState --value agern-upgrade.path)"
eq "path unit: TriggerLimitBurst" 3 "$(systemctl show -p TriggerLimitBurst --value agern-upgrade.path)"
eq "path unit: TriggerLimitIntervalUSec" 10min "$(systemctl show -p TriggerLimitIntervalUSec --value agern-upgrade.path)"
eq "service: StartLimitBurst above what the path unit and timer can start" 15 "$(systemctl show -p StartLimitBurst --value agern-upgrade.service)"
out=$(agern auto-upgrade status 2>&1 || true)
printf '%s' "$out" | grep -q '^server requests: *agern-upgrade.path waiting' && pass "auto-upgrade status shows the path unit" || fail "auto-upgrade status: $out"
T_UPG=$(date +%s)
started=0
for i in 1 2 3; do
    if upg_request_starts; then started=$((started + 1)); else fail "request $i as agern did not start agern-upgrade.service"; fi
done
eq "3 requests by the agern user start agern-upgrade.service 3 times" 3 "$started"
eq "the started runs succeeded" success "$(systemctl show -p Result --value agern-upgrade.service)"
journal_since agern-upgrade.service "$T_UPG" | grep -q "up to date: $INST_SEMVER installed" && pass "the started runs found nothing newer" || { fail "journal of the started runs"; journal_since agern-upgrade.service "$T_UPG" | tail -n 30; }
eq "the package under test is still installed" "$INST_SEMVER" "$(cat /usr/share/agern/VERSION)"
# The 4th within 10 minutes: refused, and the path unit stops watching (failed, trigger-limit-hit).
before=$(upg_last)
upg_request
for _ in $(seq 1 60); do [ "$(upg_state agern-upgrade.path)" = failed ] && break; sleep 0.5; done
eq "4th request: the path unit stops at its trigger limit" "failed trigger-limit-hit" "$(upg_state agern-upgrade.path) $(systemctl show -p Result --value agern-upgrade.path)"
for _ in 1 2 3 4 5; do upg_request; done
# A start would show within a second or two (the 3 accepted ones did); look for 10 s.
for _ in $(seq 1 20); do [ "$(upg_last)" != "$before" ] && break; sleep 0.5; done
eq "requests past the limit start nothing" "$before" "$(upg_last)"
out=$(agern auto-upgrade status 2>&1 || true)
printf '%s' "$out" | grep -q '^server requests: .*stopped after too many requests' && pass "auto-upgrade status says the path unit stopped" || fail "auto-upgrade status (limit hit): $out"
# What the timer does: start the service. Not locked out by the agern user, and it re-arms the path unit.
T_RE=$(date +%s)
systemctl start agern-upgrade.service && pass "agern-upgrade.service starts (as from the timer) after the limit was hit" || fail "start agern-upgrade.service after the limit"
eq "that run succeeded" success "$(systemctl show -p Result --value agern-upgrade.service)"
journal_since agern-upgrade.service "$T_RE" | grep -q 're-armed agern-upgrade.path' && pass "the run re-armed the path unit" || { fail "re-arm message"; journal_since agern-upgrade.service "$T_RE" | tail -n 20; }
for _ in $(seq 1 20); do [ "$(upg_state agern-upgrade.path)" = active ] && break; sleep 0.5; done
eq "agern-upgrade.path active again" active "$(upg_state agern-upgrade.path)"
# A host upgraded from 0.1.1 with automatic upgrades on has the timer enabled but no path unit:
# the upgrade below must enable and start it.
systemctl disable --now agern-upgrade.path >/dev/null 2>&1
check "path unit disabled (as on 0.1.1) before the upgrade" bash -c '! systemctl is-enabled --quiet agern-upgrade.path'

section "an upgrade restarts server and runner and keeps their data"
IMAGE=$(readlink /var/lib/agern-runner/images/agent)
WORKS=$(ls /var/lib/agern-runner/works)
SPID=$(systemctl show -p MainPID --value agern-runner.service)
ENV_SUM=$(sha256sum /etc/agern/agern.env | cut -d' ' -f1)
SUBID_SUM=$(cat /etc/subuid /etc/subgid | sha256sum | cut -d' ' -f1)
A_SEMVER=$(cat /usr/share/agern/VERSION)
# A real upgrade: the package under test as a higher version, with the version inside agern.jar
# changed too (the health check after the restart compares it).
B_SEMVER=${A_SEMVER%%[-+]*}
B_SEMVER="${B_SEMVER%.*}.$((${B_SEMVER##*.} + 1))"
rm -rf "$WORK/repack"
dpkg-deb -R "$WORK/a.deb" "$WORK/repack"
sed -i "s/^Version: .*/Version: $B_SEMVER/" "$WORK/repack/DEBIAN/control"
printf '%s\n' "$B_SEMVER" >"$WORK/repack/usr/share/agern/VERSION"
cp "$WORK/release-signers" "$WORK/repack/usr/share/agern/release-signers"
command -v python3 >/dev/null 2>&1 || apt-get install -y -q python3 >/dev/null
python3 -I - "$WORK/repack/usr/share/agern/agern.jar" "$B_SEMVER" <<'PY'
import sys, zipfile, shutil
jar, version = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(jar) as src, zipfile.ZipFile(jar + ".new", "w", zipfile.ZIP_DEFLATED) as dst:
    for item in src.infolist():
        data = src.read(item.filename)
        if item.filename == "agern-version.txt":
            data = (version + "\n").encode()
        dst.writestr(item, data)
shutil.move(jar + ".new", jar)
PY
(cd "$WORK/repack" && find usr -type f | LC_ALL=C sort | xargs md5sum) >"$WORK/repack/DEBIAN/md5sums"
dpkg-deb --build --root-owner-group -Zxz "$WORK/repack" "$WORK/b.deb" >/dev/null
SRV_PID=$(systemctl show -p MainPID --value agern.service)
T0=$(date +%s)
if agern upgrade --file "$WORK/b.deb" --allow-unsigned >"$WORK/upgrade.log" 2>&1; then pass "agern upgrade --file --allow-unsigned (to $B_SEMVER)"; else fail "agern upgrade"; fi
grep -v -E '^\(Reading database|^$' "$WORK/upgrade.log" || true
eq "now $B_SEMVER" "$B_SEMVER" "$(dpkg-query -W -f='${Version}' agern)"
journal_since agern.service "$T0" | grep -E 'Stopp|Start|Deactivated|exited' || true
check "the server was restarted" test "$SRV_PID" != "$(systemctl show -p MainPID --value agern.service)"
check "the runner was restarted" test "$SPID" != "$(systemctl show -p MainPID --value agern-runner.service)"
eq "agern.env unchanged" "$ENV_SUM" "$(sha256sum /etc/agern/agern.env | cut -d' ' -f1)"
eq "subordinate ids unchanged" "$SUBID_SUM" "$(cat /etc/subuid /etc/subgid | sha256sum | cut -d' ' -f1)"
eq "agent image kept" "$IMAGE" "$(readlink /var/lib/agern-runner/images/agent)"
eq "work trees kept" "$WORKS" "$(ls /var/lib/agern-runner/works)"
if agern sandbox selftest >"$WORK/selftest.log" 2>&1; then pass "agern sandbox selftest after the upgrade"; else fail "selftest after upgrade"; fi
cat "$WORK/selftest.log"
[ "$(curl -fsS http://127.0.0.1:8080/api/health 2>/dev/null | sed -n 's/.*"version":"\([^"]*\)".*/\1/p')" = "$B_SEMVER" ] && pass "server healthy on $B_SEMVER" || fail "server after upgrade"
check "the upgrade enabled agern-upgrade.path (automatic upgrades were on)" systemctl is-enabled --quiet agern-upgrade.path
eq "and started it" active "$(upg_state agern-upgrade.path)"
check "agern-upgrade.timer still enabled" systemctl is-enabled --quiet agern-upgrade.timer

section "sandboxes: status, prune, disable"
out=$(agern sandbox status 2>&1) || true
printf '%s\n' "$out"
printf '%s' "$out" | grep -q '^sandboxes: *podman$' && pass "status: podman" || fail "status: mode"
printf '%s' "$out" | grep -q '^runner: *active$' && pass "status: runner" || fail "status: runner"
out=$(runuser -u nobody -- agern sandbox status 2>&1) || true
printf '%s' "$out" | grep -q '^containers: *unknown' && pass "status without root: says what it cannot read" || fail "status as nobody: $out"
systemctl start agern-runner-prune.service && pass "agern-runner-prune.service" || fail "prune service"
if agern sandbox prune --all >"$WORK/prune.log" 2>&1; then pass "agern sandbox prune --all"; else fail "agern sandbox prune --all"; fi
cat "$WORK/prune.log"
check "agents still start after the prune" bash -c 'agern doctor 2>&1 | grep -q "ok .*agent CLI starts"'
if agern sandbox disable >"$WORK/disable.log" 2>&1; then pass "agern sandbox disable"; else fail "agern sandbox disable"; fi
cat "$WORK/disable.log"
check "FACTORY_SANDBOX=off" grep -qx 'FACTORY_SANDBOX=off' /etc/agern/agern.env
check "prune timer disabled" bash -c '! systemctl is-enabled --quiet agern-runner-prune.timer'
check "the runner keeps listening" systemctl is-active --quiet agern-runner.socket
check "server healthy with sandboxes off" curl -fsS http://127.0.0.1:8080/api/health

section "purge"
apt-get purge -y -q agern >"$WORK/purge.log" 2>&1 && pass "apt-get purge agern" || { fail "apt-get purge"; cat "$WORK/purge.log"; }
grep '^agern:\|^  - ' "$WORK/purge.log" || true
# shellcheck disable=SC2016 # the inner bash expands it
check "the runner's data removed" bash -c '[ -z "$(ls -A /var/lib/agern-runner 2>/dev/null)" ] && { [ ! -e /var/lib/agern-runner ] || mountpoint -q /var/lib/agern-runner; }'
check "both users removed" bash -c '! getent passwd agern && ! getent passwd agern-runner'
check "subordinate ids removed" bash -c '! grep -Eq "^agern(-runner)?:" /etc/subuid /etc/subgid'
check "firewall table removed" bash -c '! nft list table inet agern_runner'
check "units removed" bash -c '! ls /usr/lib/systemd/system/agern* /etc/systemd/system/*/agern*'
check "no agern unit left running" bash -c '! systemctl is-active --quiet agern.service agern-runner.service agern-runner.socket agern-upgrade.timer agern-upgrade.path'
rm -rf /run/systemd/system/agern-upgrade.service.d
systemctl daemon-reload

finish
