#!/usr/bin/env bash
# The server's git code with every repository at the runner, against a real remote: clone, run, push, merge, review copy; and
# an agent that looks for the token meanwhile. On a throwaway machine with the installed package and its agent image:
#
# The remote keeps what was pushed: start it with a new directory for each run.
#
#   (another machine)  python3 packaging/deb/git-remote.py /tmp/remote 8099 http://ITS_ADDRESS:8099
#   sudo bash packaging/deb/isolation-git.sh http://ITS_ADDRESS:8099 TEST_CLASSES     (server/build/classes/kotlin/test)
#
# The remote's address is opened in /etc/agern/runner.env (AGERN_RUNNER_ALLOW) for the duration, when it is private.
# shellcheck disable=SC2317 # the trap calls cleanup
set -euo pipefail
here=$(cd -P "$(dirname "$0")" && pwd -P)
R=/var/lib/agern-runner
W=$(mktemp -d); IMG=$(readlink "$R/images/agent"); cp /etc/agern/runner.env "$W/runner.env.saved"
use() { ln -sfn "$1" "$R/images/.t" && mv -Tf "$R/images/.t" "$R/images/agent"; chown -h agern-runner:agern-runner "$R/images/agent"; }
# shellcheck disable=SC2329 # called by the trap
cleanup() { use "$IMG"; cp "$W/runner.env.saved" /etc/agern/runner.env; rm -rf "$R/images/agent-hostile" "$W"; systemctl restart agern-runner; }
trap cleanup EXIT
cp -r "$2" "$W/classes"; cp "$here/hostile-agent.py" "$W/hostile.py"; chmod -R a+rX "$W"
printf 'AGERN_RUNNER_ALLOW=%s\n' "${1#http://}" >>/etc/agern/runner.env
cp -al "$R/images/$IMG" "$R/images/agent-hostile"; rm -f "$R/images/agent-hostile/usr/local/bin/claude"
printf '#!/bin/sh\nexec python3 hostile.py "$@"\n' >"$R/images/agent-hostile/usr/local/bin/claude"; chmod 0755 "$R/images/agent-hostile/usr/local/bin/claude"
use agent-hostile
systemctl restart agern-runner
# Counter-test: root on the host, who sees every process, finds the token with the same search while git uses it.
env -i PATH=/usr/bin:/bin HOME=/nonexistent python3 "$W/hostile.py" "{\"scan\": [\"x-nekot\", \"$(printf x-access-token:token-x | base64 | python3 -c 'print(input()[::-1])')\"], \"scan_seconds\": 45, \"roots\": [\"/run/agern-runner-podman\"]}" >"$W/outside" & outside=$!
rc=0
runuser -u agern -- java -cp "/usr/share/agern/agern.jar:$W/classes" dk.egernet.factory.RunnerGitCheck "$1" "$W/hostile.py" || rc=1
wait "$outside" || true
if grep -q '"ok": true' "$W/outside"; then echo "  ok    outside the containers the same search finds the token: $(cat "$W/outside")"; else echo "  FAIL  the search finds nothing outside either: $(cat "$W/outside")"; rc=1; fi
if grep -rlE "token-x|$(printf x-access-token:token-x | base64)" "$R/works" "$R/state" /run/agern-runner-podman 2>/dev/null | grep -v '/hostile.py$' | grep .; then echo "  FAIL  the token is left in a file"; rc=1; else echo "  ok    the token is left in no file"; fi
if journalctl -u agern-runner --since "10 minutes ago" --no-pager | grep -qE "token-x|$(printf x-access-token:token-x | base64)"; then echo "  FAIL  the token is in the runner's log"; rc=1; else echo "  ok    nor in the runner's log"; fi
exit $rc
