#!/usr/bin/env bash
# Tests for signed releases: scripts/package.sh, scripts/sign-release.sh, packaging/agern (deb and
# tarball layout) and packaging/install.sh, run for real against release directories (file://) made
# here. Keys are generated for the run and thrown away. No root, no network: apt-get, dpkg-query,
# systemctl, flock and the server's HTTP answers are fakes on the PATH, 'id' and 'stat' present the
# caller as root to the deb layout, and its absolute paths point into a temporary directory. What only a real
# system can show (dpkg, systemd) is in packaging/deb/smoke-test.sh and runner-host-test.sh.
#
# Every refusal is checked together with "nothing was installed": no apt call, and not a byte changed
# in the installed files. Prints PASS/FAIL per case; exits non-zero on any failure.
#
#   scripts/signed-release-test.sh [deb|tarball|tools ...]      default: all
#
# Needs bash, git, curl, zip, unzip, tar, python3 (a terminal for the confirmations), ssh-keygen, dpkg-deb.

# shellcheck disable=SC2015,SC2016,SC2123 # 'test && pass || fail': pass always succeeds; literal $( ) in test data; a PATH without docker
set -euo pipefail

ROOT=$(cd -P "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
W=$(mktemp -d "${TMPDIR:-/tmp}/agern-signed-test.XXXXXX")
W=$(cd -P "$W" && pwd -P)
cleanup() {
    [ ! -f "$W/pfx/run/agern.pid" ] || kill "$(cat "$W/pfx/run/agern.pid")" 2>/dev/null || true
    rm -rf "$W"
}
trap cleanup EXIT
umask 022
unset AGERN_PREFIX AGERN_VERSION AGERN_SIGNING_KEY AGERN_RELEASE_REMOTE JOURNAL_STREAM SOURCE_DATE_EPOCH JAVA_HOME || true
PARTS=" ${*:-tools deb tarball} "

failures=0 passes=0
pass() { printf 'PASS %s\n' "$1"; passes=$((passes + 1)); }
fail() { printf 'FAIL %s\n%s\n' "$1" "${2:-}"; failures=$((failures + 1)); }
eq() { if [ "$2" = "$3" ]; then pass "$1"; else fail "$1" "  expected '$2', got '$3'"; fi; }
OUT="" RC=0
run() { RC=0; OUT=$("$@" 2>&1 </dev/null) || RC=$?; }
# on_tty ANSWER CMD... — runs CMD on a terminal and types ANSWER.
on_tty() {
    RC=0
    OUT=$(python3 -I - "$@" 2>&1 <<'PY'
import os, pty, sys
pid, fd = pty.fork()
if pid == 0:
    os.execvp(sys.argv[2], sys.argv[2:])
os.write(fd, (sys.argv[1] + "\n").encode())
while True:
    try:
        data = os.read(fd, 4096)
    except OSError:
        break
    if not data:
        break
    sys.stdout.write(data.decode(errors="replace"))
sys.stdout.flush()
sys.exit(os.waitstatus_to_exitcode(os.waitpid(pid, 0)[1]) if hasattr(os, "waitstatus_to_exitcode") else os.waitpid(pid, 0)[1] >> 8)
PY
    ) || RC=$?
}
ok() { # ok NAME [FRAGMENT] — the last run succeeded and said FRAGMENT
    if [ "$RC" = 0 ] && [[ $OUT == *"${2:-}"* ]]; then pass "$1"; else fail "$1" "  exit $RC, wanted 0 and '${2:-}':
$OUT"; fi
}
said() { if [[ $OUT == *"$2"* ]]; then pass "$1"; else fail "$1" "  wanted '$2':
$OUT"; fi; }

# --- keys and releases -------------------------------------------------------------------------
NS=agern-release-manifest
for k in good other next; do ssh-keygen -q -t ed25519 -N '' -C "$k" -f "$W/$k"; done
signer() { printf 'agern-release namespaces="%s" %s\n' "$NS" "$(cat "$W/$1.pub")"; }

# A repository with this checkout's packaging, whose releases are built and signed by the real scripts. Its jars are
# made up, so its control build is too: it gives $W/control/<version>.jar. The real one is in control-build-test.sh.
REPO="$W/repo"
mkdir -p "$REPO/server/build/libs"
cp -R "$ROOT/packaging" "$ROOT/scripts" "$ROOT/.env.example" "$REPO/"
mv "$REPO/scripts/control-build.sh" "$REPO/scripts/control-build.real.sh"
cat >"$REPO/scripts/control-build.sh" <<'SH'
#!/usr/bin/env bash
[ ! -e "$T_CONTROL/real" ] || exec "$(dirname "$0")/control-build.real.sh" "$@"
printf '%s\n' "$*" >"$T_CONTROL/args"
[ "$1 $3" = "--version --out" ] && cp "$T_CONTROL/$2.jar" "$4"
SH
chmod +x "$REPO/scripts/control-build.sh"
export T_CONTROL="$W/control"
mkdir "$T_CONTROL"
printf 'build/\n' >"$REPO/.gitignore"
g() { git -C "$REPO" -c user.name=Test -c user.email=test@example.invalid -c commit.gpgsign=false -c tag.gpgsign=false "$@"; }
g init -q -b main
g add -A
GIT_AUTHOR_DATE=2025-12-01T00:00:00Z GIT_COMMITTER_DATE=2025-12-01T00:00:00Z g commit -q -m base
SIGNERS_IN_REPO="$REPO/packaging/release-signers"
fake_jar() { # fake_jar VERSION
    rm -rf "$W/jar" && mkdir -p "$W/jar/web"
    printf '%s\n' "$1" >"$W/jar/agern-version.txt"
    echo '<html>' >"$W/jar/web/index.html"
    rm -f "$REPO/server/build/libs/agern.jar"
    (cd "$W/jar" && zip -q -X -r "$REPO/server/build/libs/agern.jar" .)
    cp "$REPO/server/build/libs/agern.jar" "$T_CONTROL/$1.jar"
}
package() { fake_jar "$1"; AGERN_SKIP_JAR=1 "$REPO/scripts/package.sh" --deb "$1"; }
sign_assets() { # sign_assets KEY DIR VERSION [ANSWER [OPTION...]]
    local k=$1 d=$2 v=$3 a=${4-$3}
    shift $(($# < 4 ? 3 : 4))
    RC=0
    OUT=$(cd "$REPO" && printf '%s\n' "$a" | scripts/sign-release.sh --key "$W/$k" --assets "$d" "$@" "$v" 2>&1) || RC=$?
}

if [[ $PARTS == *" tools "* ]]; then
    echo "== verification block, package.sh"
    block() { sed -n '/^# >>> release verification >>>/,/^# <<< release verification <<</p' "$ROOT/$1"; }
    [ -n "$(block packaging/agern)" ] && [ "$(block packaging/agern)" = "$(block packaging/install.sh)" ] &&
        pass "agern and install.sh have the same verification block" || fail "the verification blocks differ"
    # The placeholder: comments only.
    printf '# no key\n' >"$SIGNERS_IN_REPO"
    run package 1.0.0
    [ "$RC" != 0 ] && [[ $OUT == *"has no release key"* ]] && [ ! -e "$REPO/build/release" ] &&
        pass "package.sh refuses a release without a release key" || fail "package.sh with empty signers" "$OUT"
    run package 1.0.0-rc.1
    [ "$RC" != 0 ] && [[ $OUT == *"has no release key"* ]] && pass "package.sh refuses a pre-release without a release key" || fail "package.sh rc with empty signers" "$OUT"
    run package 1.0.1-main.20260101000000.gabcdef0
    ok "package.sh builds a main build without a key, with a warning" "will refuse every upgrade"
    printf '* ssh-ed25519 AAAA\n' >"$SIGNERS_IN_REPO"
    run package 1.0.0
    [ "$RC" != 0 ] && [[ $OUT == *"not a release key"* ]] && pass "package.sh refuses a malformed signers file" || fail "package.sh malformed signers" "$OUT"
fi

signer good >"$SIGNERS_IN_REPO"
REL="$W/releases"
n=0
for v in 1.0.0 1.1.0 1.2.0 1.3.0 1.4.0-rc.1; do
    n=$((n + 1))
    printf '%s\n' "$v" >"$REPO/release-notes"
    g add -A
    GIT_AUTHOR_DATE="2026-0$n-01T00:00:00Z" GIT_COMMITTER_DATE="2026-0$n-01T00:00:00Z" g commit -q -m "Release $v"
    g tag "v$v"
    if ! package "$v" >"$W/package.log" 2>&1; then cat "$W/package.log"; exit 1; fi
    mkdir -p "$REL/download/v$v"
    cp "$REPO/build/release/"* "$REL/download/v$v/"
    sign_assets good "$REL/download/v$v" "$v"
    [ "$RC" = 0 ] || { printf '%s\n' "$OUT"; exit 1; }
done
deb() { printf '%s/download/v%s/agern_%s_all.deb' "$REL" "$1" "$1"; }

# latest VERSION — makes a fresh copy of release VERSION the latest one; the cases below damage it.
L="$REL/latest/download"
latest() { rm -rf "$REL/latest" && mkdir -p "$REL/latest" && cp -R "$REL/download/v$1" "$L"; }
resign() { # resign KEY [NAMESPACE] — signs the (changed) manifest of the latest release
    rm -f "$L/MANIFEST.sig"
    ssh-keygen -q -Y sign -f "$W/$1" -n "${2:-$NS}" "$L/MANIFEST" 2>/dev/null
}
edit_manifest() { sed "$1" "$L/MANIFEST" >"$W/m" && cp "$W/m" "$L/MANIFEST"; }
flip_byte() { # same size, one byte changed
    python3 -I -c 'import sys
f = open(sys.argv[1], "r+b"); f.seek(-20, 2); b = f.read(1); f.seek(-20, 2); f.write(bytes([b[0] ^ 1]))' "$1"
}

if [[ $PARTS == *" tools "* ]]; then
    echo "== sign-release.sh"
    D="$W/assets"
    fresh() { rm -rf "$D" && cp -R "$REL/download/v1.1.0" "$D" && rm -f "$D"/MANIFEST*; }
    refused() { # refused NAME FRAGMENT
        [ "$RC" != 0 ] && [[ $OUT == *"$2"* ]] && [ ! -e "$D/MANIFEST.sig" ] && pass "sign-release: $1" || fail "sign-release: $1" "$OUT"
    }
    fresh; sign_assets good "$D" 1.1.0; ok "sign-release: a correct release is signed" "all checks passed"
    said "sign-release shows the commit" "$(g rev-parse 'v1.1.0^{commit}')"
    fresh; sign_assets good "$D" 1.1.0 no; refused "not confirmed" "nothing was signed"
    fresh; sign_assets other "$D" 1.1.0; refused "a key that is not in release-signers" "does not verify"
    fresh; sign_assets good "$D" 1.2.0; refused "files of another version" "the release has no"
    fresh; echo x >"$D/extra.sh"; sign_assets good "$D" 1.1.0; refused "an unexpected file" "unexpected file extra.sh"
    fresh; echo '# x' >>"$D/install.sh"; sign_assets good "$D" 1.1.0; refused "a changed install.sh" "install.sh differs"
    fresh
    dpkg-deb -R "$D/agern_1.1.0_all.deb" "$W/x" && echo '# x' >>"$W/x/DEBIAN/postinst" && dpkg-deb --build --root-owner-group "$W/x" "$D/agern_1.1.0_all.deb" >/dev/null
    sign_assets good "$D" 1.1.0; refused "a changed maintainer script" "./postinst differs"
    fresh; rm -rf "$W/x"
    dpkg-deb -R "$D/agern_1.1.0_all.deb" "$W/x" && mkdir "$W/x/etc" && echo x >"$W/x/etc/cron" && dpkg-deb --build --root-owner-group "$W/x" "$D/agern_1.1.0_all.deb" >/dev/null
    sign_assets good "$D" 1.1.0; refused "an extra file in the package" "unexpected file ./etc/cron"
    deb_with() { # deb_with COMMAND — changes the unpacked package in $W/x with COMMAND and packs it again
        fresh; rm -rf "$W/x"
        dpkg-deb -R "$D/agern_1.1.0_all.deb" "$W/x" && (cd "$W/x" && eval "$1") && dpkg-deb --build --root-owner-group "$W/x" "$D/agern_1.1.0_all.deb" >/dev/null
        sign_assets good "$D" 1.1.0
    }
    deb_with 'chmod 0666 usr/share/agern/env.example'; refused "a file anyone can write" "unexpected modes or owners"
    deb_with 'chmod 4755 usr/bin/agern'; refused "a setuid file" "unexpected modes or owners"
    deb_with 'rm usr/lib/agern/runner-firewall'; refused "a file that is missing from the package" "lacks ./usr/lib/agern/runner-firewall"

    echo "== sign-release.sh: the control build"
    fresh; sign_assets good "$D" 1.1.0; ok "the same agern.jar" "agern.jar is identical to the one built here"
    grep -qx 'control-build=identical' "$D/MANIFEST" && pass "the manifest says so" || fail "manifest" "$(cat "$D/MANIFEST")"
    eq "it is built from the tag's commit" "$(g rev-parse 'v1.1.0^{commit}')" "$(awk '{print $NF}' "$T_CONTROL/args")"
    # release_with COMMAND — the release's jar, in both packages, after COMMAND in its unpacked contents.
    pack_release() { # pack_release JAR — puts JAR into the tarball and the package
        rm -rf "$W/x" "$W/y"
        dpkg-deb -R "$D/agern_1.1.0_all.deb" "$W/x" && cp "$1" "$W/x/usr/share/agern/agern.jar" && dpkg-deb --build --root-owner-group "$W/x" "$D/agern_1.1.0_all.deb" >/dev/null
        mkdir "$W/y" && tar -xzf "$D/agern-1.1.0.tar.gz" -C "$W/y" && cp "$1" "$W/y/agern-1.1.0/agern.jar"
        if tar --version | grep -q 'GNU tar'; then set -- --owner=0 --group=0; else set -- --uid 0 --gid 0; fi
        (cd "$W/y" && COPYFILE_DISABLE=1 tar "$@" -czf "$D/agern-1.1.0.tar.gz" agern-1.1.0)
    }
    release_with() {
        fresh; rm -rf "$W/j" "$W/j.jar"; mkdir "$W/j"
        (cd "$W/j" && unzip -q "$T_CONTROL/1.1.0.jar" && eval "$1" && zip -q -X -r "$W/j.jar" .)
        pack_release "$W/j.jar"
        sign_assets good "$D" 1.1.0
    }
    differs="agern.jar differs from the control build; nothing was signed"
    release_with 'echo "<script>" >>web/index.html'; refused "a changed file in agern.jar" "$differs"; said "it is named" "other contents:            'web/index.html'"
    release_with 'echo x >Extra.class'; refused "a file added to agern.jar" "$differs"; said "it is named" "only in the release:       'Extra.class'"
    release_with 'rm web/index.html'; refused "a file missing from agern.jar" "$differs"; said "it is named" "missing from the release:  'web/index.html'"
    release_with 'printf x >"$(printf "a\033[2Kb")"'; refused "a name with control characters" "$differs"; said "it is printed harmlessly" "'a\\x1b[2Kb'"
    release_with 'touch -t 200001010000 web/index.html'; refused "only another time" "$differs"; said "it is named" "other time, mode or flags: 'web/index.html'"
    fresh; { cat "$T_CONTROL/1.1.0.jar"; echo x; } >"$W/j.jar"; pack_release "$W/j.jar"; sign_assets good "$D" 1.1.0; refused "bytes after the end of the jar" "$differs"
    fresh; echo "no jar" >"$W/j.jar"; pack_release "$W/j.jar"; sign_assets good "$D" 1.1.0; refused "agern.jar is no jar" "cannot be read as a jar"
    deb_with 'echo x >>usr/share/agern/agern.jar'; refused "another agern.jar in the package only" "carry different agern.jar files"

    mv "$T_CONTROL/1.1.0.jar" "$W/keep.jar"
    fresh; sign_assets good "$D" 1.1.0; refused "a control build that fails" "the control build failed"
    mv "$W/keep.jar" "$T_CONTROL/1.1.0.jar"
    touch "$T_CONTROL/real"
    mkdir "$W/nodocker"
    IFS=: read -r -a dirs <<<"$PATH"
    for d in "${dirs[@]}"; do [ ! -d "$d" ] || ln -s "$d"/* "$W/nodocker/" 2>/dev/null || true; done
    rm -f "$W/nodocker/docker"
    keep_path=$PATH
    fresh; PATH="$W/nodocker"; sign_assets good "$D" 1.1.0; PATH=$keep_path; refused "no Docker" "docker not found"
    mkdir "$W/downdocker" && printf '#!/bin/sh\necho "Cannot connect to the Docker daemon" >&2\nexit 1\n' >"$W/downdocker/docker" && chmod +x "$W/downdocker/docker"
    fresh; PATH="$W/downdocker:$PATH"; DOCKER_HOST=unix:///nowhere sign_assets good "$D" 1.1.0; refused "Docker is not running" "Docker does not answer"
    fresh; DOCKER_HOST=ssh://elsewhere sign_assets good "$D" 1.1.0; PATH=$keep_path; refused "Docker on another machine" "Docker is not on this machine"
    rm "$T_CONTROL/real"

    echo '# changed here' >>"$REPO/packaging/agern"; echo x >"$REPO/untracked"
    fresh; sign_assets good "$D" 1.1.0; ok "a working tree with changes makes no difference" "all checks passed"
    g checkout -q packaging/agern; rm "$REPO/untracked"

    skip=(--without-control-build "Docker Hub is down, ticket 12")
    fresh; rm -f "$T_CONTROL/args"; sign_assets good "$D" 1.1.0 1.1.0 "${skip[@]}"; refused "--without-control-build with the ordinary confirmation" "not confirmed"
    said "it is loud" "NO CONTROL BUILD"
    fresh; sign_assets good "$D" 1.1.0 "unchecked 1.1.0"$'\n'1.1.0 --without-control-build; refused "--without-control-build without a reason" "needs a reason"
    fresh; sign_assets good "$D" 1.1.0 "unchecked 1.1.0"$'\n'1.1.0 --without-control-build $'fake reason\ncontrol-build=identical'; refused "a reason with a line break" "needs a reason"
    fresh; sign_assets good "$D" 1.1.0 "unchecked 1.1.0"$'\n'1.1.0 "${skip[@]}"; ok "--without-control-build, confirmed" "agern.jar was NOT checked"
    grep -qx 'control-build=skipped (Docker Hub is down, ticket 12)' "$D/MANIFEST" && pass "the signed manifest records the reason" || fail "manifest" "$(cat "$D/MANIFEST")"
    cp -R "$D" "$W/skipped"

    echo "== sign-release.sh: the tag"
    old=$(g rev-parse v1.1.0)
    g tag -f v1.1.0 v1.2.0 >/dev/null; fresh; sign_assets good "$D" 1.1.0; refused "the tag names another commit than the one built" "was not built from"
    g tag -f v1.1.0 "$old" >/dev/null
    g checkout -q -b side v1.1.0; echo side >"$REPO/release-notes"; g commit -q -am side; g tag v1.1.5
    package 1.1.5 >/dev/null 2>&1; g checkout -q main
    rm -rf "$D"; cp -R "$REPO/build/release" "$D"
    sign_assets good "$D" 1.1.5; refused "a tag that is not on main" "is not on main"
    g replace "$(g rev-parse 'v1.1.0^{commit}')" "$(g rev-parse 'v1.2.0^{commit}')"
    fresh; sign_assets good "$D" 1.1.0; ok "a replaced commit object is ignored" "all checks passed"
    g replace -d "$(GIT_NO_REPLACE_OBJECTS=1 g rev-parse 'v1.1.0^{commit}')" >/dev/null

    echo "== sign-release.sh: with GitHub (a fake gh and a local origin)"
    git init -q --bare "$W/origin.git"
    g remote add origin "$W/origin.git"
    g push -q origin main v1.1.0 v1.1.5 v1.2.0
    mkdir "$W/gh"
    cat >"$W/gh/gh" <<'SH'
#!/usr/bin/env bash
case "$1 $2" in
    "release view") cat "$T_GH/draft" ;;
    "release download") cp "$T_GH/assets/"* "$5" ;;
    "release upload") cp "$4" "$5" "$T_GH/uploaded/" ;;
esac
SH
    chmod +x "$W/gh/gh"
    export T_GH="$W/gh"
    sign_draft() { # sign_draft VERSION — D holds the draft's files
        rm -rf "$T_GH/assets" "$T_GH/uploaded"; cp -R "$D" "$T_GH/assets"; mkdir "$T_GH/uploaded"
        RC=0
        OUT=$(cd "$REPO" && printf '%s\n' "$1" | PATH="$T_GH:$PATH" scripts/sign-release.sh --key "$W/good" "$1" 2>&1) || RC=$?
    }
    refused_draft() { [ "$RC" != 0 ] && [[ $OUT == *"$2"* ]] && [ -z "$(ls "$T_GH/uploaded")" ] && pass "sign-release: $1" || fail "sign-release: $1" "$OUT"; }
    echo true >"$T_GH/draft"
    fresh; sign_draft 1.1.0; ok "a draft is signed" "signed and uploaded"
    eq "manifest and signature are uploaded" "MANIFEST MANIFEST.sig" "$(ls "$T_GH/uploaded" | tr '\n' ' ' | sed 's/ $//')"
    release_with 'echo x >Extra.class'; sign_draft 1.1.0; refused_draft "a draft with another agern.jar" "$differs"
    echo false >"$T_GH/draft"; fresh; sign_draft 1.1.0; refused_draft "a published release" "is not a draft"; echo true >"$T_GH/draft"
    rm -rf "$D"; cp -R "$REPO/build/release" "$D"; sign_draft 1.1.5; refused_draft "a draft whose tag is not on main" "is not on origin/main"
    git -C "$W/origin.git" update-ref refs/tags/v1.1.0 "$(g rev-parse v1.2.0)"
    fresh; sign_draft 1.1.0; refused_draft "a tag that was moved on GitHub" "on origin"
    g remote remove origin
fi

# --- fakes ---------------------------------------------------------------------------------------
BIN="$W/bin"
mkdir "$BIN"
export T_REAL_CURL T_REAL_STAT T_UID T_STATE="$W/state"
T_REAL_CURL=$(command -v curl) T_REAL_STAT=$(command -v stat) T_UID=$(id -u)
fake() { cat >"$BIN/$1"; chmod +x "$BIN/$1"; }
# The server: healthy with the installed version unless that version is listed in state/broken.
fake curl <<'SH'
#!/usr/bin/env bash
case "$*" in
    */api/health*)
        [ ! -e "$T_STATE/stopped" ] || exit 7
        v=$(cat "$T_VERSION_FILE" 2>/dev/null) || exit 7
        grep -Fxqs "$v" "$T_STATE/broken" && exit 22
        printf '{"status":"ok","version":"%s"}\n' "$v" ;;
    */api/internal/activity*) [ -e "$T_STATE/busy" ] && echo '{"idle":false,"activeRuns":1,"busyAgents":1}' || echo '{"idle":true,"activeRuns":0,"busyAgents":0}' ;;
    */api/internal/upgrade*) printf '%s\n' "$*" >>"$T_STATE/reports"; echo '{"accepted":true}' ;;
    *) printf '%s\n' "$*" >>"$T_STATE/downloads"; exec "$T_REAL_CURL" "$@" ;;
esac
SH
# Root as the deb layout sees it (not used by the tarball tests).
ROOTBIN="$W/rootbin"
mkdir "$ROOTBIN"
rootfake() { cat >"$ROOTBIN/$1"; chmod +x "$ROOTBIN/$1"; }
rootfake id <<'SH'
#!/bin/sh
case "$1" in -u) echo 0 ;; *) echo root ;; esac
SH
rootfake stat <<'SH'
#!/bin/sh
out=$("$T_REAL_STAT" "$@") || exit $?
[ "$2" = %u ] && [ "$out" = "$T_UID" ] && out=0
printf '%s\n' "$out"
SH
rootfake flock <<'SH'
#!/bin/sh
exit 0
SH
rootfake dpkg-query <<'SH'
#!/bin/sh
printf 'ii |%s' "$(cat "$T_STATE/dpkg-version")"
SH
rootfake systemctl <<'SH'
#!/bin/sh
case "$*" in
    "is-active --quiet agern.service") [ ! -e "$T_STATE/stopped" ] ;;
    *agern-upgrade.path*) exit 1 ;;
    *) exit 0 ;;
esac
SH
# apt-get install FILE: unpacks the package into the fake system.
rootfake apt-get <<'SH'
#!/usr/bin/env bash
set -e
printf '%s\n' "$*" >>"$T_STATE/apt"
[ "$1" = install ] || exit 0
[ ! -e "$T_STATE/apt-fails" ] || exit 100
for f in "$@"; do :; done
rm -rf "$T_HOST/unpack"
dpkg-deb -x "$f" "$T_HOST/unpack"
"$T_STATE/../place" "$T_HOST/unpack"
dpkg-deb -f "$f" Version >"$T_STATE/dpkg-version"
SH
# Moves an unpacked package into place, with the script's absolute paths inside the test directory.
cat >"$W/place" <<'SH'
#!/usr/bin/env bash
set -e
sed -e "s#/var/cache/agern#$T_HOST/var/cache/agern#g" -e "s#/etc/agern#$T_HOST/etc/agern#g" \
    -e "s#/var/lib/agern#$T_HOST/var/lib/agern#g" -e "s#/run/systemd/system#$T_HOST/run/systemd/system#g" \
    "$1/usr/bin/agern" >"$1/usr/bin/agern.new"
chmod 0755 "$1/usr/bin/agern.new"
mv -f "$1/usr/bin/agern.new" "$1/usr/bin/agern"
rm -rf "$T_HOST/usr.old"
[ ! -d "$T_HOST/usr" ] || mv "$T_HOST/usr" "$T_HOST/usr.old"
mv "$1/usr" "$T_HOST/usr"
rm -rf "$1" "$T_HOST/usr.old"
SH
chmod +x "$W/place"
export AGERN_RELEASE_BASE_URL="file://$REL" AGERN_HEALTH_TIMEOUT=2 T_HOST="" T_VERSION_FILE=""

# =================================================================================================
if [[ $PARTS == *" deb "* ]]; then
    HOSTS=0
    C=""
    # host VERSION — a fresh system with VERSION installed (as by a first 'apt install'), running healthy.
    host() {
        HOSTS=$((HOSTS + 1))
        T_HOST="$W/host$HOSTS"
        T_VERSION_FILE="$T_HOST/usr/share/agern/VERSION"
        C="$T_HOST/var/cache/agern"
        rm -rf "$T_STATE" && mkdir -p "$T_STATE" "$C" "$T_HOST/etc/agern" "$T_HOST/var/lib/agern" "$T_HOST/run/systemd/system"
        printf 'FACTORY_DB_URL=x\nFACTORY_GITHUB_ORG=x\nAGERN_UPGRADE_CHANNEL=%s\n' "${2:-stable}" >"$T_HOST/etc/agern/agern.env"
        dpkg-deb -x "$(deb "$1")" "$T_HOST/unpack"
        "$W/place" "$T_HOST/unpack"
        dpkg-deb -f "$(deb "$1")" Version >"$T_STATE/dpkg-version"
        : >"$T_STATE/apt"
        : >"$T_STATE/downloads"
    }
    agern() { run env PATH="$ROOTBIN:$BIN:$PATH" "$T_HOST/usr/bin/agern" "$@"; }
    agern_tty() { local a=$1; shift; on_tty "$a" env PATH="$ROOTBIN:$BIN:$PATH" "$T_HOST/usr/bin/agern" "$@"; }
    tree() { (cd "$T_HOST/usr" && find . -type f | LC_ALL=C sort | while IFS= read -r f; do cksum "$f"; done); }
    installed() { cat "$T_STATE/dpkg-version" "$T_VERSION_FILE" | sort -u | tr '\n' ' ' | sed 's/ $//'; }
    SNAP=""
    snap() { SNAP=$(tree; installed); : >"$T_STATE/apt"; }
    refuse() { # refuse NAME FRAGMENT — the last run failed with FRAGMENT and nothing was installed
        local changed=0
        [ "$(tree; installed)" = "$SNAP" ] && [ ! -s "$T_STATE/apt" ] || changed=1
        if [ "$RC" != 0 ] && [[ $OUT == *"$2"* ]] && [ "$changed" = 0 ]; then pass "$1; nothing installed"
        else fail "$1" "  exit $RC, wanted non-zero and '$2'; something installed: $changed
$OUT"; fi
    }
    untouched() { # like refuse, for runs that end without an error
        if [ "$RC" = 0 ] && [[ $OUT == *"$2"* ]] && [ "$(tree; installed)" = "$SNAP" ] && [ ! -s "$T_STATE/apt" ]; then pass "$1; nothing installed"
        else fail "$1" "  exit $RC, wanted 0 and '$2', nothing installed
$OUT"; fi
    }
    kept() { sed -n 's/^version=//p' "$C/$1.deb.manifest" 2>/dev/null || echo none; }
    # Both ways in for a download: by hand and the timer.
    refuse_both() {
        snap; agern upgrade; refuse "upgrade: $1" "$2"
        agern auto-upgrade run; refuse "auto-upgrade: $1" "$2"
    }

    echo "== deb: valid release"
    host 1.0.0; latest 1.1.0
    agern upgrade; ok "a signed release is installed" "signature OK"
    eq "version after the upgrade" 1.1.0 "$(installed)"
    eq "the healthy version before it is kept" 1.0.0 "$(kept previous)"
    snap; agern upgrade; untouched "the installed version again" "already installed"
    host 1.0.0
    edit_manifest 's/^control-build=.*/control-build=skipped (a reason)/'; resign good
    agern upgrade; ok "a release signed without a control build is installed" "now running 1.1.0"; said "and the host says so" "signed without a control build of agern.jar: (a reason)"
    host 1.0.0; latest 1.1.0; edit_manifest 's/^control-build=.*/control-build=perhaps/'; resign good
    refuse_both "an unknown control-build line" "bad control-build"
    host 1.0.0; latest 1.1.0
    agern auto-upgrade run; ok "auto-upgrade installs a signed release" "upgrading automatically"
    eq "version after the automatic upgrade" 1.1.0 "$(installed)"

    echo "== deb: signature and manifest"
    host 1.0.0
    latest 1.1.0; rm "$L/MANIFEST.sig"; refuse_both "missing signature" "download failed"
    latest 1.1.0; rm "$L/MANIFEST" "$L/MANIFEST.sig"; refuse_both "no manifest, only SHA256SUMS" "download failed"
    latest 1.1.0; echo garbage >"$L/MANIFEST.sig"; refuse_both "invalid signature" "not signed by a trusted release key"
    latest 1.1.0; : >"$L/MANIFEST.sig"; refuse_both "empty signature" "not signed by a trusted release key"
    latest 1.1.0; resign other; refuse_both "unknown key" "not signed by a trusted release key"
    latest 1.1.0; resign good file; refuse_both "wrong namespace" "not signed by a trusted release key"
    latest 1.1.0; edit_manifest 's/^date=.*/date=2027-01-01T00:00:00Z/'; refuse_both "manifest changed after signing" "not signed by a trusted release key"
    latest 1.1.0; flip_byte "$L/agern_1.1.0_all.deb"
    snap; agern upgrade; refuse "upgrade: tampered package" "does not match the signed manifest"
    [ -z "$(find "$C" -name '*.deb')" ] && pass "the tampered package is not kept" || fail "tampered package kept"
    agern auto-upgrade run; refuse "auto-upgrade: tampered package" "does not match the signed manifest"
    agern auto-upgrade run; untouched "auto-upgrade: the failed download is not repeated at once" "the next is due in"
    host 1.0.0
    latest 1.1.0; cp "$(deb 1.2.0)" "$L/agern_1.1.0_all.deb"; refuse_both "another signed package under this name" "agern_1.1.0_all.deb"
    host 1.0.0
    latest 1.1.0
    (cd "$L" && flip_byte agern_1.1.0_all.deb && if command -v sha256sum >/dev/null; then sha256sum agern_1.1.0_all.deb; else shasum -a 256 agern_1.1.0_all.deb; fi >SHA256SUMS)
    refuse_both "tampered package with matching SHA256SUMS" "does not match the signed manifest"

    echo "== deb: version, channel, replay"
    host 1.1.0
    latest 1.0.0; snap; agern upgrade; refuse "upgrade: replayed old release" "older than the installed 1.1.0"
    agern auto-upgrade run; untouched "auto-upgrade: replayed old release" "up to date"
    latest 1.2.0; edit_manifest 's/^date=.*/date=2025-01-01T00:00:00Z/'; resign good
    refuse_both "newer version with an older build date" "was built 2025-01-01T00:00:00Z"
    latest 1.4.0-rc.1; refuse_both "pre-release as the latest release" "asked for the latest stable release"
    latest 1.2.0; edit_manifest 's/^channel=.*/channel=main/'; resign good; refuse_both "signed manifest for another channel" "bad channel"
    latest 1.2.0; edit_manifest 's/^channel=.*/channel=prerelease/'; resign good; refuse_both "channel does not fit the version" "does not fit version"
    latest 1.2.0; edit_manifest 's/^product=.*/product=other/'; resign good; refuse_both "signed manifest for another product" "not for agern"
    latest 1.2.0; edit_manifest 's/^format=.*/format=2/'; resign good; refuse_both "unknown manifest format" "unknown manifest format"
    latest 1.2.0; edit_manifest '/_all.deb$/d'; resign good; refuse_both "package not in the manifest" "does not list agern_1.2.0_all.deb"
    # Release 1.3.0's files served as 1.2.0: validly signed, but not what was asked for.
    mv "$REL/download/v1.2.0" "$W/v1.2.0" && cp -R "$REL/download/v1.3.0" "$REL/download/v1.2.0"
    snap; agern upgrade --version 1.2.0; refuse "swapped manifest (another signed release)" "asked for version 1.2.0"
    rm -rf "$REL/download/v1.2.0" && mv "$W/v1.2.0" "$REL/download/v1.2.0"
    agern upgrade --version 1.0.0; refuse "older version by name without --force" "use --force to downgrade"
    agern upgrade --version 1.0.0 --force; refuse "--force without a terminal" "must be confirmed on a terminal"
    agern_tty yes upgrade --version 1.0.0 --force; refuse "--force with another answer than the version" "not confirmed"
    agern_tty 1.0.0 upgrade --version 1.0.0 --force; ok "--force confirmed on a terminal downgrades" "now running 1.0.0"
    eq "version after the downgrade" 1.0.0 "$(installed)"
    agern upgrade --version 1.4.0-rc.1; ok "a signed pre-release by name" "now running 1.4.0-rc.1"
    host 1.0.0; snap
    agern upgrade --channel main; refuse "--channel main" "not signed and are for testing only"
    agern auto-upgrade on --channel main; refuse "auto-upgrade on --channel main" "not signed and are for testing only"
    host 1.0.0 main; latest 1.1.0; snap
    agern auto-upgrade run; refuse "auto-upgrade with AGERN_UPGRADE_CHANNEL=main" "not signed and are for testing only"

    echo "== deb: trusted keys"
    host 1.0.0; latest 1.1.0
    S="$T_HOST/usr/share/agern/release-signers"
    cp "$ROOT/packaging/release-signers" "$W/shipped"
    printf '# only comments\n' >"$S"; : >"$T_STATE/downloads"
    refuse_both "no key configured" "no trusted release key is configured"
    eq "nothing is downloaded without a key" "" "$(cat "$T_STATE/downloads")"
    if ! grep -q '^agern-release' "$W/shipped"; then
        cp "$W/shipped" "$S"; refuse_both "the shipped placeholder" "no trusted release key is configured"
    fi
    rm "$S"; refuse_both "signers file missing" "does not exist"
    signer good >"$W/linked"; ln -s "$W/linked" "$S"; refuse_both "signers file is a link" "is not trusted"
    rm "$S"; signer good >"$S"; chmod 0664 "$S"; refuse_both "signers file writable by the group" "is not trusted"
    chmod 0644 "$S"; { signer good; echo "* $(cat "$W/other.pub")"; } >"$S"; refuse_both "a line that is not a release key" "not a release key"
    { signer next; signer good; } >"$S"; snap; agern upgrade; ok "two keys (rotation): signed with one of them" "now running 1.1.0"

    echo "== deb: local files"
    host 1.0.0
    mkdir "$W/local" && cp "$(deb 1.1.0)" "$W/local/"
    snap; agern upgrade --file "$W/local/agern_1.1.0_all.deb"; refuse "--file without a manifest" "has no signature"
    agern upgrade --allow-unsigned; refuse "--allow-unsigned without --file" "only for a local package"
    agern upgrade --version 1.1.0 --allow-unsigned; refuse "--allow-unsigned with a download" "only for a local package"
    cp "$REL/download/v1.2.0/MANIFEST" "$REL/download/v1.2.0/MANIFEST.sig" "$W/local/"
    agern upgrade --file "$W/local/agern_1.1.0_all.deb"; refuse "--file with another release's manifest" "does not match the signed manifest"
    cp "$REL/download/v1.1.0/MANIFEST" "$REL/download/v1.1.0/MANIFEST.sig" "$W/local/"
    agern upgrade --file "$W/local/agern_1.1.0_all.deb"; ok "--file with its manifest" "now running 1.1.0"
    cp "$(deb 1.2.0)" "$W/unsigned.deb"
    agern upgrade --file "$W/unsigned.deb" --allow-unsigned; ok "--file --allow-unsigned, loudly" "INSTALLING AN UNSIGNED PACKAGE"
    eq "version after the unsigned install" 1.2.0 "$(installed)"
    eq "the unsigned package is not kept" none "$(kept current)"
    snap; agern upgrade --file "$W/local/agern_1.1.0_all.deb" --allow-unsigned; refuse "an older unsigned file without --force" "older than the installed"

    echo "== deb: failed versions and rollback"
    host 1.0.0; latest 1.2.0
    agern upgrade --version 1.1.0; ok "upgrade to 1.1.0"
    echo 1.2.0 >"$T_STATE/broken"
    agern auto-upgrade run
    [ "$RC" != 0 ] && pass "auto-upgrade to a version that does not start fails" || fail "broken version" "$OUT"
    said "it is rolled back" "rolled back to 1.1.0"
    eq "the version before it runs again" 1.1.0 "$(installed)"
    eq "the failed version is not the rollback target" none "$(kept previous)"
    grep -q '"event":"failed"' "$T_STATE/reports" && pass "the server is told about the failure" || fail "failure report"
    snap; agern auto-upgrade run; untouched "the failed version is not retried automatically" "it failed here"
    agern rollback; refuse "rollback never installs the failed version" "nothing to roll back to"
    latest 1.3.0
    agern auto-upgrade run; ok "a newer release is installed automatically" "now running 1.3.0"
    eq "rollback target: the last healthy version" 1.1.0 "$(kept previous)"
    # Tampering with what was kept.
    cp -R "$C" "$W/cache"
    restore() { rm -rf "$C" && cp -R "$W/cache" "$C"; }
    flip_byte "$C/previous.deb"; snap; agern rollback; refuse "rollback: tampered kept package" "does not match the signed manifest"
    restore; rm "$C/previous.deb.manifest.sig"; agern rollback; refuse "rollback: kept package without signature" "no signed manifest"
    restore; cp "$(deb 1.2.0)" "$C/previous.deb"; agern rollback; refuse "rollback: another package swapped in" "does not match the signed manifest"
    restore; cp "$(deb 1.2.0)" "$C/previous.deb"; cp "$REL/download/v1.2.0/MANIFEST" "$C/previous.deb.manifest"; cp "$REL/download/v1.2.0/MANIFEST.sig" "$C/previous.deb.manifest.sig"
    agern rollback; refuse "rollback: a version that failed here, although signed" "failed its health check here"
    restore; signer next >"$T_HOST/usr/share/agern/release-signers"; snap
    agern rollback; refuse "rollback: signed with a key that is no longer trusted" "not signed by a trusted release key"
    signer good >"$T_HOST/usr/share/agern/release-signers"
    agern rollback; ok "rollback to the verified package" "signature OK"
    eq "version after the rollback" 1.1.0 "$(installed)"
    snap; agern auto-upgrade run; untouched "the version a person rolled back from is not brought back" "was rolled back earlier"
    # A version that never ran healthy is not kept either.
    host 1.0.0; agern upgrade --version 1.1.0; ok "upgrade to 1.1.0 again"
    echo 1.1.0 >"$T_STATE/broken"; sed 's/^healthy=1.1.0$//' "$C/versions.state" >"$W/vs" && cat "$W/vs" >"$C/versions.state"
    agern upgrade --version 1.2.0; ok "upgrade away from a version that is not healthy" "not been seen running healthy"
    eq "the healthy one before it stays the rollback target" 1.0.0 "$(kept previous)"

    echo "== deb: installation failures are not repeated endlessly"
    host 1.0.0; latest 1.1.0; touch "$T_STATE/apt-fails"
    calls() { grep -c '^install' "$T_STATE/apt" || true; }
    due() { sed 's/^try_after=.*/try_after=1/' "$C/auto-upgrade.state" >"$W/s" && cat "$W/s" >"$C/auto-upgrade.state"; }
    agern auto-upgrade run; [ "$RC" != 0 ] && pass "apt fails" || fail "apt fails" "$OUT"
    before=$(calls); agern auto-upgrade run; eq "the next run waits" "$before" "$(calls)"
    due; agern auto-upgrade run; due; agern auto-upgrade run
    said "the third failure is the last" "not tried automatically again"
    before=$(calls); due; agern auto-upgrade run; eq "then the version is left alone" "$before" "$(calls)"
    eq "still the old version" 1.0.0 "$(installed)"

    echo "== deb: the upgrade request file"
    request="$T_HOST/none"
    request_case() { # request_case NAME — the run does what it does without the file: the latest signed release
        agern auto-upgrade run
        [ "$RC" = 0 ] && [ "$(installed)" = 1.1.0 ] && ! grep -q evil "$T_STATE/downloads" && ! grep -v '^install' "$T_STATE/apt" | grep -q . &&
            pass "request file: $1 changes nothing" || fail "request file: $1" "$OUT"
    }
    payload=$(printf 'version=1.0.0\nchannel=main\nforce=1\nrollback\nAGERN_RELEASE_BASE_URL=file:///evil\n$(touch %s/pwned)\n`touch %s/pwned`\n--allow-unsigned\n' "$W" "$W")
    host 1.0.0; latest 1.1.0; request="$T_HOST/var/lib/agern/upgrade-request"
    printf '%s\n' "$payload" >"$request"; sum=$(cksum <"$request")
    request_case "malicious contents"
    eq "request file left as it was" "$sum" "$(cksum <"$request")"
    [ ! -e "$W/pwned" ] && pass "request file contents are not executed" || fail "request file contents executed"
    host 1.0.0; request="$T_HOST/var/lib/agern/upgrade-request"
    printf '%s\n' "$payload" >"$W/victim"; chmod 0600 "$W/victim"; sum=$(cksum <"$W/victim"); ln -s "$W/victim" "$request"
    request_case "a symbolic link"
    [ -L "$request" ] && [ "$(cksum <"$W/victim")" = "$sum" ] && [ -n "$(find "$W/victim" -perm 600)" ] && pass "the link's target is untouched" || fail "link target touched"
    host 1.0.0; request="$T_HOST/var/lib/agern/upgrade-request"; mkfifo "$request"
    request_case "a named pipe (reading it would hang)"
    host 1.1.0; request="$T_HOST/var/lib/agern/upgrade-request"; printf '%s\n' "$payload" >"$request"; snap
    agern auto-upgrade run; untouched "a request without a newer release" "up to date"
    agern auto-upgrade run --version 1.0.0; refuse "auto-upgrade run takes no options" "no options"
    if grep -v '^ *#' "$ROOT/packaging/agern" | grep -q 'upgrade-request'; then fail "packaging/agern uses the request file"; else pass "packaging/agern never names the request file outside comments"; fi
fi

# =================================================================================================
if [[ $PARTS == *" tarball "* ]]; then
    echo "== tarball: install.sh"
    P="$W/pfx"
    rm -rf "$T_STATE" && mkdir -p "$T_STATE"
    T_VERSION_FILE="$P/current/VERSION"
    export PATH="$BIN:$PATH" AGERN_PREFIX="$P"
    signer good >"$W/signers"; signer other >"$W/othersigners"; printf '# none\n' >"$W/nosigners"
    # What an administrator downloads: install.sh alone, in an empty directory.
    mkdir "$W/dl" && cp "$REL/download/v1.0.0/install.sh" "$W/dl/"
    none() { # none NAME FRAGMENT
        [ "$RC" != 0 ] && [[ $OUT == *"$2"* ]] && [ ! -e "$P" ] && pass "$1; nothing installed" || fail "$1" "$OUT"
    }
    latest 1.0.0
    run bash "$W/dl/install.sh"; none "fresh host without --signers" "no trusted release key"
    cp "$W/signers" "$W/dl/release-signers"
    run bash "$W/dl/install.sh"; none "a signers file next to the download is not used" "no trusted release key"
    run bash "$W/dl/install.sh" --signers "$W/nosigners"; none "empty signers" "no trusted release key is configured"
    run bash "$W/dl/install.sh" --signers "$W/othersigners"; none "unknown key" "not signed by a trusted release key"
    run bash "$W/dl/install.sh" --signers "$W/signers" --allow-unsigned; none "--allow-unsigned does not apply to downloads" "always verified"
    rm "$L/MANIFEST.sig"; run bash "$W/dl/install.sh" --signers "$W/signers"; none "missing signature" "download failed"
    latest 1.0.0; flip_byte "$L/agern-1.0.0.tar.gz"; run bash "$W/dl/install.sh" --signers "$W/signers"; none "tampered tarball" "does not match the signed manifest"
    latest 1.0.0; resign good wrong; run bash "$W/dl/install.sh" --signers "$W/signers"; none "wrong namespace" "not signed by a trusted release key"
    mkdir "$W/un" && tar -xzf "$REL/download/v1.0.0/agern-1.0.0.tar.gz" -C "$W/un"
    run bash "$W/un/agern-1.0.0/install.sh"; none "unpacked release without a signature check" "was not verified"
    run bash "$W/un/agern-1.0.0/install.sh" --signers "$W/signers" --release-dir "$REL/download/v1.1.0"; none "unpacked release with another release's manifest" "asked for version 1.0.0"
    latest 1.0.0; run bash "$W/dl/install.sh" --signers "$W/signers"; ok "a signed release is installed" "signature OK"
    eq "installed version" 1.0.0 "$(cat "$P/current/VERSION")"

    # A Java that just stays alive; the health answers come from the curl fake.
    printf '#!/bin/sh\nexec sleep 300\n' >"$W/java" && chmod +x "$W/java"
    printf 'AGERN_JAVA=%s\n' "$W/java" >>"$P/etc/agern.env"
    A="$P/bin/agern"
    ptree() { (cd "$P" && echo "$(readlink current) $(readlink previous)"; find versions -type f | LC_ALL=C sort | while IFS= read -r f; do cksum "$f"; done); }
    PSNAP=""
    psnap() { PSNAP=$(ptree); }
    prefuse() {
        [ "$RC" != 0 ] && [[ $OUT == *"$2"* ]] && [ "$(ptree)" = "$PSNAP" ] && pass "$1; nothing installed" || fail "$1" "  exit $RC, wanted '$2'
$OUT"
    }

    echo "== tarball: the pid file"
    echo keep >"$W/victim2"; ln -s "$W/victim2" "$P/run/agern.pid"
    run "$A" start; ok "start" "healthy"
    eq "a linked pid file is replaced, not written through" keep "$(cat "$W/victim2")"
    pid=$(cat "$P/run/agern.pid")
    for _ in $(seq 1 50); do [[ $(ps -o command= -p "$pid") == *sleep* ]] && break; sleep 0.1; done
    kill -0 "$pid" 2>/dev/null && [[ $(ps -o command= -p "$pid") == *sleep* ]] && pass "the pid file has the server's pid" || fail "pid file ($pid)"
    echo 1 >"$P/run/agern.pid"; run "$A" stop
    kill -0 "$pid" 2>/dev/null && [ "$RC" = 0 ] && pass "a pid of another user's process is ignored" || fail "foreign pid" "$OUT"
    echo "$pid" >"$P/run/agern.pid"
    run "$A" stop; ok "stop" "stopped"
    kill -0 "$pid" 2>/dev/null && fail "the server still runs" || pass "the server was stopped"
    run "$A" start; ok "start again" "healthy"

    echo "== tarball: upgrade"
    latest 1.1.0; psnap
    rm "$L/MANIFEST.sig"; run "$A" upgrade; prefuse "missing signature" "download failed"
    latest 1.1.0; resign other; run "$A" upgrade; prefuse "unknown key" "not signed by a trusted release key"
    latest 1.1.0; flip_byte "$L/agern-1.1.0.tar.gz"; run "$A" upgrade; prefuse "tampered tarball" "does not match the signed manifest"
    latest 1.4.0-rc.1; run "$A" upgrade; prefuse "pre-release as the latest" "asked for the latest stable release"
    latest 1.1.0
    cp "$P/current/release-signers" "$W/keep"; printf '# none\n' >"$P/versions/1.0.0/release-signers"; psnap
    run "$A" upgrade; prefuse "no key configured" "no trusted release key is configured"
    cp "$W/keep" "$P/versions/1.0.0/release-signers"
    run "$A" upgrade; ok "a signed release" "now running 1.1.0"
    eq "previous version" versions/1.0.0 "$(readlink "$P/previous")"
    [ -z "$(find "$P" -maxdepth 1 -name '.tmp.*')" ] && pass "no temporary files left" || fail "temporary files left"
    latest 1.0.0; psnap; run "$A" upgrade; prefuse "replayed old release" "older than the installed 1.1.0"
    run "$A" upgrade 1.0.0 --force; prefuse "--force without a terminal" "must be confirmed on a terminal"
    run bash "$W/dl/install.sh"; prefuse "install.sh: older release" "older than the installed 1.1.0"
    run bash "$W/un/agern-1.0.0/install.sh" --allow-unsigned; prefuse "install.sh --allow-unsigned: older release" "older than the installed 1.1.0"

    echo "== tarball: failed versions and rollback"
    echo 1.2.0 >"$T_STATE/broken"
    run "$A" upgrade 1.2.0
    [ "$RC" != 0 ] && [[ $OUT == *"was rolled back"* ]] && pass "a version that does not start is rolled back" || fail "broken version" "$OUT"
    eq "current" versions/1.1.0 "$(readlink "$P/current")"
    eq "previous is not the failed version" versions/1.0.0 "$(readlink "$P/previous")"
    echo '# x' >>"$P/versions/1.0.0/agern"; psnap; run "$A" rollback; prefuse "rollback: changed files" "are not those of the signed release"
    cp "$W/un/agern-1.0.0/agern" "$P/versions/1.0.0/agern"
    mv "$P/versions/1.0.0/release" "$W/r"; psnap; run "$A" rollback; prefuse "rollback: no signed manifest" "no signed manifest"
    mv "$W/r" "$P/versions/1.0.0/release"
    run "$A" rollback; ok "rollback to a verified version" "now running 1.0.0"
    run "$A" stop
fi

printf '\n%s passed, %s failed\n' "$passes" "$failures"
[ "$failures" -eq 0 ]
