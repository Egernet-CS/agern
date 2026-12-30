#!/usr/bin/env bash
# Build agern.jar from a commit in the pinned build environment. CI builds a release's jar with this script, and the
# person who signs the release runs it again on their own machine (scripts/sign-release.sh does): the same commit and
# version give the same file, byte for byte, on Linux and macOS, amd64 and arm64.
#
#   scripts/control-build.sh [--out FILE] <tag>                       e.g. v1.2.0; the version is the tag's
#   scripts/control-build.sh [--out FILE] --version V <commit>
#
#   --out FILE      where to write the jar (default build/control/agern.jar)
#   --platform P    linux/amd64 or linux/arm64 instead of the machine's own (emulated, slow)
#
# Needs git and Docker (Docker Desktop will do), and the network for the downloads.
#
# What is built and with what comes from the commit, never from the working tree: the sources, the images
# (scripts/control-build/Dockerfile, by digest) and the dependencies (gradle/verification-metadata.xml and
# web/package-lock.json, by checksum). What the build runs, npm packages and Gradle plugins, runs in containers
#   - without a network: everything is downloaded first, by code of this repository and npm, which run none of it;
#   - without any file of this machine: sources go in and the jar comes out through a pipe, nothing is mounted;
#   - without credentials: not even Docker's own login is used;
#   - as an ordinary user without capabilities, on a read-only system.
# Between builds Docker keeps the two images and the volume agern-control-cache with the downloads, which are checked
# again every time; 'docker volume rm agern-control-cache' removes them.

set -euo pipefail

die() { printf 'control-build: error: %s\n' "$*" >&2; exit 1; }
info() { printf 'control-build: %s\n' "$*" >&2; }

OUT="" VERSION="" REV="" PLATFORM=""
while [ $# -gt 0 ]; do
    case $1 in
        --out) shift; OUT=${1:?--out needs a file} ;;
        --version) shift; VERSION=${1:?--version needs a version} ;;
        --platform) shift; PLATFORM=${1:?--platform needs a platform} ;;
        -h | --help) sed -n '2,/^$/p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        -*) die "unknown option $1" ;;
        *) [ -z "$REV" ] || die "only one tag or commit, please"; REV=$1 ;;
    esac
    shift
done
[ -n "$REV" ] || die "usage: scripts/control-build.sh [--out FILE] [--version V] <tag or commit>"
case $OUT in '' | /*) ;; *) OUT="$(pwd -P)/$OUT" ;; esac

# The commit's objects and nothing else of the repository: no replaced objects, attributes, filters or settings.
export GIT_NO_REPLACE_OBJECTS=1
cd "$(git rev-parse --show-toplevel 2>/dev/null)" || die "not inside a git repository"
: "${OUT:=$PWD/build/control/agern.jar}"
if [ -z "$VERSION" ]; then
    case $REV in v[0-9]*) VERSION=${REV#v} ;; *) die "'$REV' is not a version tag; give --version" ;; esac
    REV="refs/tags/$REV"
fi
[[ $VERSION =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?$ ]] || die "not a version: $VERSION"
COMMIT=$(git rev-parse -q --verify "$REV^{commit}") || die "no commit $REV here"

command -v docker >/dev/null 2>&1 || die "docker not found: the control build needs Docker"
TMP=$(mktemp -d "${TMPDIR:-/tmp}/agern-control.XXXXXX")
ID="agern-control-${TMP##*.}"
ID=$(printf %s "$ID" | tr '[:upper:]' '[:lower:]')-$$
STEPS="" VOLUMES=""
cleanup() {
    local n
    for n in $STEPS; do docker rm -f "$n" >/dev/null 2>&1 || true; done
    for n in $VOLUMES; do docker volume rm -f "$n" >/dev/null 2>&1 || true; done
    rm -rf "$TMP"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM HUP

# The same Docker, without the user's configuration: that holds registry logins and proxy settings, which Docker
# would hand to a registry or to the containers.
if [ -z "${DOCKER_HOST:-}" ]; then
    DOCKER_HOST=$(docker context inspect --format '{{.Endpoints.docker.Host}}' 2>/dev/null) || die "cannot find Docker's socket (docker context inspect)"
fi
case $DOCKER_HOST in unix://*) ;; *) die "Docker is not on this machine ($DOCKER_HOST): the control build is only worth something here" ;; esac
unset DOCKER_CONTEXT
export DOCKER_HOST DOCKER_CONFIG="$TMP/docker"
mkdir "$DOCKER_CONFIG"
arch=$(docker version --format '{{.Server.Arch}}' 2>"$TMP/log") || die "Docker does not answer; is it running? ($(head -n 1 "$TMP/log"))"
: "${PLATFORM:=linux/$arch}"
case $PLATFORM in linux/amd64 | linux/arm64) ;; *) die "unsupported platform $PLATFORM" ;; esac

git init -q --bare "$TMP/src.git"
SOURCE_OBJECTS=$(cd "$(git rev-parse --git-path objects)" && pwd -P)
source_git() {
    env GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_ATTR_NOSYSTEM=1 GIT_DIR="$TMP/src.git" GIT_OBJECT_DIRECTORY="$SOURCE_OBJECTS" git "$@"
}
source_git archive --format=tar --output="$TMP/src.tar" "$COMMIT" || die "cannot export $COMMIT"

image() { # image NAME — as named by the commit; only the public registry, only by digest
    local ref
    ref=$(source_git cat-file blob "$COMMIT:scripts/control-build/Dockerfile" 2>/dev/null | sed -n "s/^FROM \(.*\) AS $1\$/\1/p") || true
    [[ $ref =~ ^docker\.io/library/[a-z-]+:[A-Za-z0-9._-]+@sha256:[0-9a-f]{64}$ ]] || die "$COMMIT names no usable image '$1' (scripts/control-build/Dockerfile)"
    printf '%s\n' "$ref"
}
NODE=$(image node)
JDK=$(image jdk)

# step NAME ARGS... — runs a container; its output is kept, and shown without control characters when it fails.
step() {
    local name="$ID-$1" what=$1
    shift
    STEPS="$STEPS $name"
    if ! docker run --rm -i --name "$name" --platform "$PLATFORM" --cap-drop ALL --security-opt no-new-privileges \
        --read-only --tmpfs /tmp:rw,nosuid,nodev,mode=1777 --pids-limit 4096 -e TZ=UTC -e LC_ALL=C.UTF-8 "$@" >"$TMP/out" 2>"$TMP/log"; then
        cat "$TMP/out" "$TMP/log" | LC_ALL=C tr -cd '\11\12\40-\176' | tail -n 40 >&2
        die "step '$what' failed (see above)"
    fi
}
own_volume() {
    docker volume create "$1" >/dev/null || die "cannot create a Docker volume"
    step "own-${1##*-}" --network none --cap-add CHOWN -v "$1:/v" "$NODE" chown 1000:1000 /v </dev/null
}
volume() {
    VOLUMES="$VOLUMES $1"
    own_volume "$1"
    step "source-${1##*-}" --network none -u 1000:1000 -v "$1:/v" "$NODE" sh -c 'umask 022 && mkdir /v/src /v/home && tar -x -C /v/src' <"$TMP/src.tar"
}

info "agern.jar $VERSION from $COMMIT on $PLATFORM"
info "images: $NODE"
info "        $JDK"
for i in "$NODE" "$JDK"; do
    docker pull -q --platform "$PLATFORM" "$i" >/dev/null 2>"$TMP/log" || die "cannot pull $i: $(LC_ALL=C tr -cd '\40-\176' <"$TMP/log" | cut -c1-300)"
done
W="$ID-web" S="$ID-server" CACHE=agern-control-cache
own_volume "$CACHE"
volume "$W"
volume "$S"

info "downloading the dependencies"
step npm -u 1000:1000 -e HOME=/v/home -e npm_config_cache=/cache/npm -v "$CACHE:/cache" -v "$W:/v" -w /v/src/web "$NODE" npm ci --ignore-scripts --no-audit --no-fund </dev/null
step maven -u 1000:1000 -e HOME=/v/home -v "$CACHE:/cache" -v "$S:/v" -w /v/src "$NODE" node scripts/control-build/fetch.mjs /v/fetched /cache/files </dev/null
info "building the frontend (no network)"
step web --network none -u 1000:1000 -e HOME=/v/home -v "$W:/v" -w /v/src/web "$NODE" npm run build </dev/null
info "building the server (no network)"
# shellcheck disable=SC2016 # expanded in the container
step server --network none -u 1000:1000 -e HOME=/v/home -e GRADLE_USER_HOME=/v/home/.gradle -e VERSION="$VERSION" -v "$S:/v" -v "$W:/web:ro" -w /v/src "$JDK" \
    sh -euc 'mkdir /v/gradle && cd /v/gradle && jar xf /v/fetched/gradle.zip && cd /v/src &&
        exec sh /v/gradle/*/bin/gradle --no-daemon --offline --console=plain --init-script scripts/control-build/offline.init.gradle.kts \
            :server:shadowJar -Pversion="$VERSION" -PwebDist=/web/src/web/dist' </dev/null
step result --network none -u 1000:1000 -v "$S:/v:ro" "$NODE" cat /v/src/server/build/libs/agern.jar </dev/null
[ -s "$TMP/out" ] || die "the build made no jar"

mkdir -p "$(dirname "$OUT")"
cp "$TMP/out" "$OUT.part" && mv -f "$OUT.part" "$OUT"
if command -v sha256sum >/dev/null 2>&1; then sum=$(sha256sum <"$OUT"); else sum=$(shasum -a 256 <"$OUT"); fi
info "sha256 ${sum%% *}  $OUT"
