#!/usr/bin/env bash
# The container image with TeX Live in which the manual's PDF is built (scripts/manual.sh --tex-container),
# defined by docs/manual/Dockerfile and docs/manual/apt-packages.txt. Used by .github/workflows/{ci,release}.yml
# and locally.
#
#   scripts/manual-tex-image.sh [--ref] [--push]
#
#   (no option)  make the image available locally: use it when already present, else pull it (2 attempts),
#                else build it from docs/manual/Dockerfile
#   --push       as above, then push the image if this invocation built it (CI: only on pushes to main)
#   --ref        only print the image reference (no Docker needed)
#   -h, --help   this text
#
# The reference is ghcr.io/egernet-cs/agern/manual-tex:<tag>; the tag is the first 16 hex characters of the
# SHA-256 of docs/manual/Dockerfile followed by docs/manual/apt-packages.txt, so a change to either names a
# new image. AGERN_MANUAL_TEX_IMAGE overrides the repository part (everything before ':<tag>');
# AGERN_MANUAL_TEX_PULL_DELAY the pause between the pull attempts (default 10 s).
#
# stdout carries only the reference, as its one line; progress goes to stderr.

set -euo pipefail

die() { printf 'manual-tex-image: error: %s\n' "$*" >&2; exit 1; }
info() { printf 'manual-tex-image: %s\n' "$*" >&2; }
usage() { sed -n '2,19p' "$0" | sed 's/^# \{0,1\}//'; }

REF_ONLY=no
PUSH=no
for arg in "$@"; do
    case $arg in
        --ref) REF_ONLY=yes ;;
        --push) PUSH=yes ;;
        -h | --help) usage; exit 0 ;;
        *) printf 'manual-tex-image: unknown option %s\n' "$arg" >&2; usage >&2; exit 2 ;;
    esac
done

ROOT=$(cd -P "$(dirname "$0")/.." && pwd -P)
cd "$ROOT"
CONTEXT=docs/manual
for f in Dockerfile apt-packages.txt; do
    [ -f "$CONTEXT/$f" ] || die "$ROOT/$CONTEXT/$f missing"
done
TAG=$(cat "$CONTEXT/Dockerfile" "$CONTEXT/apt-packages.txt" | sha256sum | cut -c1-16)
REF="${AGERN_MANUAL_TEX_IMAGE:-ghcr.io/egernet-cs/agern/manual-tex}:$TAG"

if [ "$REF_ONLY" = yes ]; then
    printf '%s\n' "$REF"
    exit 0
fi

command -v docker >/dev/null 2>&1 || die "docker not found: install Docker (or use scripts/manual-tex-image.sh --ref for the reference only)"
DELAY=${AGERN_MANUAL_TEX_PULL_DELAY:-10}

BUILT=no
if docker image inspect "$REF" >/dev/null 2>&1; then
    info "$REF already present"
else
    pulled=no
    for attempt in 1 2; do
        if docker pull "$REF" >&2; then pulled=yes; break; fi
        if [ "$attempt" -eq 1 ]; then
            info "pull attempt $attempt failed; retrying in ${DELAY}s"
            sleep "$DELAY"
        fi
    done
    if [ "$pulled" = yes ]; then
        info "$REF pulled"
    else
        info "$REF not in the registry: building it locally"
        docker build -t "$REF" -f "$CONTEXT/Dockerfile" "$CONTEXT" >&2 || die "building $REF failed (docker build, see above)"
        info "$REF not in the registry: built locally"
        BUILT=yes
    fi
fi

if [ "$PUSH" = yes ]; then
    if [ "$BUILT" = yes ]; then
        docker push "$REF" >&2 || die "pushing $REF failed"
        info "$REF pushed"
    else
        info "not pushing $REF: this run did not build it"
    fi
fi

printf '%s\n' "$REF"
