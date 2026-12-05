#!/usr/bin/env bash
# Tests for scripts/manual-tex-image.sh: runs the real script against a fake 'docker' on PATH that records
# its arguments and whose 'image inspect', 'pull', 'build' and 'push' results are set by FAKE_* variables.
# No Docker and no network needed. Prints PASS/FAIL per case; exits non-zero on any failure.
#
#   scripts/manual-tex-image-test.sh

set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
script="$here/manual-tex-image.sh"
root="$(cd "$here/.." && pwd)"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

failures=0
ok() { printf 'PASS %s\n' "$1"; }
ko() { printf 'FAIL %s\n' "$1"; [ -z "${2:-}" ] || printf '%s\n' "$2"; failures=$((failures + 1)); }
expect() { # expect <name> <condition...>
    local name=$1
    shift
    if "$@"; then ok "$name"; else ko "$name" "$(printf 'exit %s, stdout:\n%s\ndocker calls:\n%s' "$status" "$out" "$(calls)")"; fi
}

# The fake docker: one line per call in $FAKE_LOG; exit status per subcommand from FAKE_INSPECT, FAKE_PULL,
# FAKE_BUILD, FAKE_PUSH (default 1 = failure, so an unexpected call never looks like success).
mkdir -p "$work/bin"
cat >"$work/bin/docker" <<'EOF'
#!/usr/bin/env bash
printf '%s\n' "$*" >>"$FAKE_LOG"
case $1 in
    image) exit "${FAKE_INSPECT:-1}" ;;
    pull) echo "fake pull output"; exit "${FAKE_PULL:-1}" ;;
    build) echo "fake build output"; exit "${FAKE_BUILD:-1}" ;;
    push) echo "fake push output"; exit "${FAKE_PUSH:-1}" ;;
    *) exit 99 ;;
esac
EOF
chmod +x "$work/bin/docker"
export FAKE_LOG="$work/docker.log"
export AGERN_MANUAL_TEX_PULL_DELAY=0
unset AGERN_MANUAL_TEX_IMAGE

out=""
status=0
# run [VAR=value...] -- [args...]: runs the script from another directory with the fake docker first on PATH.
run() {
    local envs=()
    while [ "$1" != -- ]; do envs+=("$1"); shift; done
    shift
    : >"$FAKE_LOG"
    status=0
    out=$(cd "$work" && env "${envs[@]}" PATH="$work/bin:$PATH" "$script" "$@" 2>"$work/stderr") || status=$?
}
calls() { cat "$FAKE_LOG"; }
count() { grep -c "^$1" "$FAKE_LOG" || true; }

hash=$(cat "$root/docs/manual/Dockerfile" "$root/docs/manual/apt-packages.txt" | sha256sum | cut -c1-16)
ref="ghcr.io/egernet-cs/agern/manual-tex:$hash"

# --- --ref ------------------------------------------------------------------------------------
run -- --ref
expect "--ref: exit 0" test "$status" -eq 0
# shellcheck disable=SC2016 # $out is expanded by eval, not here
expect "--ref: format" eval '[[ $out =~ ^ghcr\.io/egernet-cs/agern/manual-tex:[0-9a-f]{16}$ ]]'
expect "--ref: tag is the hash of Dockerfile + apt-packages.txt" test "$out" = "$ref"
expect "--ref: no docker call" test ! -s "$FAKE_LOG"
run AGERN_MANUAL_TEX_IMAGE=registry.example/x/tex -- --ref
expect "--ref: AGERN_MANUAL_TEX_IMAGE overrides the repository" test "$out" = "registry.example/x/tex:$hash"

# The tag follows the content: a copy of the repository's scripts and docs/manual with one change.
copy="$work/copy"
mkdir -p "$copy/scripts" "$copy/docs/manual"
cp "$script" "$copy/scripts/"
cp "$root/docs/manual/Dockerfile" "$root/docs/manual/apt-packages.txt" "$copy/docs/manual/"
base=$("$copy/scripts/manual-tex-image.sh" --ref)
expect "--ref: a copy has the same reference" test "$base" = "$ref"
printf 'extra-package\n' >>"$copy/docs/manual/apt-packages.txt"
changed=$("$copy/scripts/manual-tex-image.sh" --ref)
expect "--ref: the tag changes with apt-packages.txt" test "$changed" != "$base"
cp "$root/docs/manual/apt-packages.txt" "$copy/docs/manual/"
printf '# a comment\n' >>"$copy/docs/manual/Dockerfile"
changed=$("$copy/scripts/manual-tex-image.sh" --ref)
expect "--ref: the tag changes with the Dockerfile" test "$changed" != "$base"

# --- present locally --------------------------------------------------------------------------
run FAKE_INSPECT=0 --
expect "present: exit 0" test "$status" -eq 0
expect "present: stdout is exactly the reference" test "$out" = "$ref"
expect "present: inspected" test "$(count "image inspect $ref")" -eq 1
expect "present: no pull" test "$(count pull)" -eq 0
expect "present: no build" test "$(count build)" -eq 0
expect "present: says so" grep -q 'already present' "$work/stderr"
run FAKE_INSPECT=0 -- --push
expect "present --push: no push" test "$(count push)" -eq 0
expect "present --push: stdout is exactly the reference" test "$out" = "$ref"

# --- pulled -----------------------------------------------------------------------------------
run FAKE_PULL=0 --
expect "pull: exit 0" test "$status" -eq 0
expect "pull: stdout is exactly the reference" test "$out" = "$ref"
expect "pull: one pull of the reference" test "$(count "pull $ref")" -eq 1
expect "pull: no build" test "$(count build)" -eq 0
expect "pull: says so" grep -q 'pulled' "$work/stderr"
run FAKE_PULL=0 -- --push
expect "pull --push: no push" test "$(count push)" -eq 0

# --- built ------------------------------------------------------------------------------------
run FAKE_BUILD=0 --
expect "build: exit 0" test "$status" -eq 0
expect "build: stdout is exactly the reference" test "$out" = "$ref"
expect "build: two pull attempts" test "$(count pull)" -eq 2
expect "build: docker build -t <ref> -f docs/manual/Dockerfile docs/manual" \
    test "$(count "build -t $ref -f docs/manual/Dockerfile docs/manual\$")" -eq 1
expect "build: no push without --push" test "$(count push)" -eq 0
expect "build: says so" grep -q 'not in the registry: built locally' "$work/stderr"
run FAKE_BUILD=0 FAKE_PUSH=0 -- --push
expect "build --push: exit 0" test "$status" -eq 0
expect "build --push: one push of the reference" test "$(count "push $ref\$")" -eq 1
expect "build --push: push after build" test "$(tail -n 1 "$FAKE_LOG")" = "push $ref"
expect "build --push: stdout is exactly the reference" test "$out" = "$ref"
expect "build --push: says pushed" grep -q 'pushed' "$work/stderr"

# --- failures ---------------------------------------------------------------------------------
run --
expect "build fails: non-zero exit" test "$status" -ne 0
expect "build fails: nothing on stdout" test -z "$out"
expect "build fails: error on stderr" grep -q 'error' "$work/stderr"
run FAKE_BUILD=0 FAKE_PUSH=1 -- --push
expect "push fails: non-zero exit" test "$status" -ne 0
expect "push fails: nothing on stdout" test -z "$out"
run -- --bogus
expect "unknown option: exit 2" test "$status" -eq 2
expect "unknown option: no docker call" test ! -s "$FAKE_LOG"

# --- docker missing ---------------------------------------------------------------------------
# A PATH with the tools the script needs, but no docker.
mkdir -p "$work/nodocker"
for t in bash cat sha256sum cut sed dirname sleep env; do ln -s "$(command -v "$t")" "$work/nodocker/$t"; done
status=0
out=$(cd "$work" && PATH="$work/nodocker" "$script" 2>"$work/stderr") || status=$?
expect "docker missing: exit 1" test "$status" -eq 1
expect "docker missing: clear error" grep -q 'docker not found' "$work/stderr"
status=0
out=$(cd "$work" && PATH="$work/nodocker" "$script" --ref 2>"$work/stderr") || status=$?
expect "docker missing: --ref still works" test "$status" -eq 0 -a "$out" = "$ref"

if [ "$failures" -gt 0 ]; then
    printf '%d failure(s)\n' "$failures"
    exit 1
fi
echo "all manual-tex-image tests passed"
