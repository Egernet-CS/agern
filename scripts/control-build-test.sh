#!/usr/bin/env bash
# Tests for scripts/control-build.sh with the real Docker: two builds of a commit are the same file although the second
# starts from another clone in another directory, with changes in its working tree, another time zone, language and
# umask, and a home directory with planted settings for Gradle, npm, git and Docker. A changed source gives another
# file. Prints PASS/FAIL per case; exits non-zero on any failure. Takes several minutes.
#
#   scripts/control-build-test.sh [--jar FILE --version V] [<commit>]      default: HEAD
#
# --jar: a control build of the commit with version V, made earlier (CI), instead of making the first one here.
#
# Needs git, python3 and Docker.

# shellcheck disable=SC2015 # 'test && pass || fail': pass always succeeds
set -euo pipefail

JAR="" VERSION=9.8.7-test.1 REV=HEAD
while [ $# -gt 0 ]; do
    case $1 in
        --jar) shift; JAR=$1 ;;
        --version) shift; VERSION=$1 ;;
        *) REV=$1 ;;
    esac
    shift
done
[ -z "$JAR" ] || JAR="$(cd "$(dirname "$JAR")" && pwd -P)/${JAR##*/}"
cd "$(dirname "${BASH_SOURCE[0]}")/.."
ROOT=$(pwd -P)
COMMIT=$(git rev-parse "$REV^{commit}")
W=$(mktemp -d "${TMPDIR:-/tmp}/agern-control-test.XXXXXX")
trap 'rm -rf "$W"' EXIT
failures=0
pass() { printf 'PASS %s\n' "$1"; }
fail() { printf 'FAIL %s\n%s\n' "$1" "${2:-}"; failures=$((failures + 1)); }
: "${DOCKER_HOST:=$(docker context inspect --format '{{.Endpoints.docker.Host}}')}" # found before HOME changes
export DOCKER_HOST
ours() { { docker ps -aq --filter name=agern-control-; docker volume ls -q | grep '^agern-control-' | grep -vx agern-control-cache || true; } | wc -l | tr -d ' '; }
before=$(ours)

if [ -z "$JAR" ]; then
    JAR="$W/1.jar"
    scripts/control-build.sh --version "$VERSION" --out "$JAR" "$COMMIT"
fi

# Planted settings: each would change the build or leave a trace in $W/pwned if it were used.
H="$W/home"
mkdir -p "$H/.gradle/init.d" "$H/.docker"
printf 'java.io.File("%s/pwned").writeText("gradle")\nthrow RuntimeException("planted init script")\n' "$W" >"$H/.gradle/init.d/x.init.gradle.kts"
printf 'org.gradle.jvmargs=-Dplanted\nversion=6.6.6\nsystemProp.https.proxyHost=planted.invalid\n' >"$H/.gradle/gradle.properties"
printf 'registry=https://planted.invalid/\nignore-scripts=false\nscript-shell=/planted\n' >"$H/.npmrc"
printf '[core]\n\tattributesFile = %s/attributes\n[tar]\n\tumask = 0077\n[filter "x"]\n\tsmudge = "touch %s/pwned; cat"\n' "$H" "$W" >"$H/.gitconfig"
printf '*.kt filter=x\n*.ts export-ignore\n' >"$H/attributes"
printf '{"proxies":{"default":{"httpsProxy":"http://planted.invalid:1"}},"credsStore":"planted"}' >"$H/.docker/config.json"

C="$W/another place"
git -c advice.detachedHead=false clone -q --no-checkout "$ROOT" "$C"
git -C "$C" fetch -q "$ROOT" "$COMMIT"
git -C "$C" -c advice.detachedHead=false checkout -q "$COMMIT"
cp "$ROOT/scripts/control-build.sh" "$C/scripts/control-build.sh"
mkdir -p "$C/.git/info" && printf '*.kt filter=x\nweb export-ignore\n' >"$C/.git/info/attributes"
echo 'throw RuntimeException("dirty")' >>"$C/server/build.gradle.kts"
echo 'dirty' >"$C/web/src/main.tsx"
echo 'process.exit(1)' >"$C/scripts/control-build/fetch.mjs"
if (cd "$C" && umask 077 && HOME="$H" GRADLE_USER_HOME="$H/.gradle" TZ=Asia/Kathmandu LANG=tr_TR.UTF-8 LC_ALL=tr_TR.UTF-8 NODE_OPTIONS=--planted JAVA_TOOL_OPTIONS=-Dplanted \
    scripts/control-build.sh --version "$VERSION" --out "$W/2.jar" "$COMMIT" 2>"$W/log"); then
    cmp -s "$JAR" "$W/2.jar" && pass "the same commit gives the same agern.jar elsewhere, whatever the working tree and the home directory hold" ||
        fail "the second build differs" "$(python3 -I scripts/control-build/jar-diff.py "$JAR" "$W/2.jar")"
else
    fail "the second build" "$(cat "$W/log")"
fi
[ ! -e "$W/pwned" ] && pass "nothing planted was run" || fail "something planted was run"

# One changed line in one source file.
git -C "$C" checkout -q -f "$COMMIT"
rm "$C/.git/info/attributes"
printf '\nprivate val changed = "changed"\n' >>"$C/server/src/main/kotlin/dk/egernet/factory/Main.kt"
git -C "$C" -c user.name=Test -c user.email=test@example.invalid -c commit.gpgsign=false commit -q -am changed
if (cd "$C" && scripts/control-build.sh --version "$VERSION" --out "$W/3.jar" HEAD 2>"$W/log"); then
    out=$(python3 -I scripts/control-build/jar-diff.py "$W/3.jar" "$JAR")
    [[ $out == *"other contents:            'dk/egernet/factory/MainKt.class'"* ]] && [ "$(wc -l <<<"$out")" -le 3 ] && pass "a changed source is found, and only that" || fail "a changed source" "$out"
else
    fail "the build of a changed source" "$(cat "$W/log")"
fi

# A dependency that is not the one listed.
python3 -I - "$C/gradle/verification-metadata.xml" <<'PY'
import re, sys
text = open(sys.argv[1]).read()
text, n = re.subn(r'(<artifact name="logback-classic-[\d.]+\.jar">\s*<sha256 value=")[0-9a-f]{8}', r"\g<1>00000000", text)
assert n == 1
open(sys.argv[1], "w").write(text)
PY
git -C "$C" -c user.name=Test -c user.email=test@example.invalid -c commit.gpgsign=false commit -q -am checksum
if (cd "$C" && scripts/control-build.sh --version "$VERSION" --out "$W/4.jar" HEAD 2>"$W/log"); then
    fail "a dependency with another checksum is accepted"
else
    grep -q 'logback-classic.*SHA-256 is' "$W/log" && [ ! -e "$W/4.jar" ] && pass "a dependency with another checksum is refused" || fail "another checksum" "$(cat "$W/log")"
fi

[ "$(ours)" = "$before" ] && pass "no containers or volumes are left behind" || fail "containers or volumes are left behind" "$(docker ps -a --filter name=agern-control-; docker volume ls)"
[ "$failures" -eq 0 ]
