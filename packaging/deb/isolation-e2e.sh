#!/usr/bin/env bash
# Runs the installed server with every agent in a container, end to end: a chat, a run with a fix round, reviewers and
# (with --sandbox) build sandboxes. For a throwaway machine with the agern .deb, its agent image and a database
# ('agern setup-db'): it replaces /etc/agern/agern.env settings and the agent image's `claude` by the fake CLI.
#
#   sudo bash packaging/deb/isolation-e2e.sh PATH/TO/fake-claude [--sandbox]
# shellcheck disable=SC2009,SC2015,SC2317 # 'test && ok || bad': ok always succeeds; the trap calls cleanup
set -euo pipefail
here=$(cd -P "$(dirname "$0")" && pwd -P)
fake=${1:?the fake CLI (server/src/test/resources/fake-claude)}
R=/var/lib/agern-runner
IMG=$(readlink "$R/images/agent")
[ "$IMG" != agent-e2e ] || { echo "the test image is still in place" >&2; exit 1; }
cp -p /etc/agern/agern.env /etc/agern/agern.env.before-e2e
cleanup() {
    systemctl stop agern || true
    ln -sfn "$IMG" "$R/images/.t" && mv -Tf "$R/images/.t" "$R/images/agent"; chown -h agern-runner:agern-runner "$R/images/agent"
    rm -rf "$R/images/agent-e2e"; mv /etc/agern/agern.env.before-e2e /etc/agern/agern.env
}
trap cleanup EXIT
rm -rf "$R/images/agent-e2e"; cp -al "$R/images/$IMG" "$R/images/agent-e2e"
rm -f "$R/images/agent-e2e/usr/local/bin/claude"; install -m 0755 "$fake" "$R/images/agent-e2e/usr/local/bin/claude"
ln -sfn agent-e2e "$R/images/.t" && mv -Tf "$R/images/.t" "$R/images/agent"

sed -i -E '/^FACTORY_(GITHUB_ORG|AUTH|2FA|ADMINS|DEV_USERS|DEV_FAKE_GITHUB|PUBLIC_URL|SANDBOX|RELEASE_CHECKS_SETTLE_SECONDS)=/d' /etc/agern/agern.env
cat >>/etc/agern/agern.env <<EOF
FACTORY_GITHUB_ORG=agern-e2e
FACTORY_AUTH=dev
FACTORY_2FA=off
FACTORY_ADMINS=alice
FACTORY_DEV_USERS=alice:alice-pw
FACTORY_DEV_FAKE_GITHUB=true
FACTORY_PUBLIC_URL=http://localhost:8080
FACTORY_RELEASE_CHECKS_SETTLE_SECONDS=0
$([ "${2:-}" = --sandbox ] && echo FACTORY_SANDBOX=podman || echo FACTORY_SANDBOX=off)
EOF
if [ "${2:-}" = --sandbox ]; then
    d=/var/lib/agern/fake-github/demo-app/.agern
    runuser -u agern -- mkdir -p "$d"
    printf 'image: docker.io/library/busybox:1.36.1\nsetup: echo prepared\ncaches: [ /root/.cache ]\nservices:\n  postgres:\n    image: docker.io/library/postgres:17-alpine\n    env: { POSTGRES_PASSWORD: dev }\n    ready: { command: "pg_isready -h 127.0.0.1", timeoutSeconds: 60 }\n' |
        runuser -u agern -- tee "$d/sandbox.yml" >/dev/null
fi
since=$(date '+%F %T'); systemctl restart agern-runner
systemctl restart agern
for _ in $(seq 60); do curl -fsS http://127.0.0.1:8080/api/health >/dev/null 2>&1 && break; sleep 1; done
echo "the listener behind the MCP socket"
s=/run/agern-mcp/mcp/mcp.sock
for p in / /api/health /api/internal/activity /mcp/../api/health; do
    c=$(curl -s --path-as-is -o /dev/null -w '%{http_code}' --unix-socket "$s" "http://x$p")
    [ "$c" = 404 ] && echo "  ok    $p: 404" || { echo "  FAIL  $p: $c"; rc=1; }
done
c=$(curl -s -o /dev/null -w '%{http_code}' --unix-socket "$s" -X POST -d '{}' http://x/mcp)
[ "$c" = 401 ] && echo "  ok    /mcp without a token: 401" || { echo "  FAIL  /mcp without a token: $c"; rc=1; }
python3 "$here/server-test.py" http://127.0.0.1:8080 "${@:2}" || rc=1
if ps -u agern -o args= | grep -Ev 'java|^ps|\(sd-pam\)' | grep .; then echo "  FAIL  the server's user has other processes"; rc=1; else echo "  ok    the server's user runs nothing but the server"; fi
[ "${rc:-0}" = 0 ] || { journalctl -u agern -u agern-runner --since "$since" --no-pager -o cat | grep -v 'Flyway\|DbMigrate' | tail -n 60; }
exit "${rc:-0}"
