#!/usr/bin/env bash
# Runs the installed server with every agent in a container, end to end: a chat, a run with a fix round, reviewers and
# (with --sandbox) build sandboxes. For a throwaway machine with the agern .deb, its agent image and a database
# ('agern setup-db'): it replaces /etc/agern/agern.env settings and the agent image's `claude` by the fake CLI.
#
#   sudo bash packaging/deb/isolation-e2e.sh PATH/TO/fake-claude [--sandbox] [--https]
#
# --https: everything goes through 'agern https setup', with the certificate checked, as in production. It installs Caddy.
# shellcheck disable=SC2009,SC2015,SC2317 # 'test && ok || bad': ok always succeeds; the trap calls cleanup
set -euo pipefail
here=$(cd -P "$(dirname "$0")" && pwd -P)
fake=${1:?the fake CLI (server/src/test/resources/fake-claude)}
R=/var/lib/agern-runner
IMG=$(readlink "$R/images/agent")
[ "$IMG" != agent-e2e ] || { echo "the test image is still in place" >&2; exit 1; }
cp -p /etc/agern/agern.env /etc/agern/agern.env.before-e2e
# shellcheck disable=SC2329 # called by the trap
cleanup() {
    systemctl stop agern || true
    ln -sfn "$IMG" "$R/images/.t" && mv -Tf "$R/images/.t" "$R/images/agent"; chown -h agern-runner:agern-runner "$R/images/agent"
    rm -rf "$R/images/agent-e2e"; mv /etc/agern/agern.env.before-e2e /etc/agern/agern.env
}
trap cleanup EXIT
rc=0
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
$([[ " $* " = *" --sandbox "* ]] && echo FACTORY_SANDBOX=podman || echo FACTORY_SANDBOX=off)
EOF
if [[ " $* " = *" --sandbox "* ]]; then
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
base=http://localhost:8080
if [[ " $* " = *" --https "* ]]; then
    echo "agern https setup"
    ok() { echo "  ok    $*"; }
    bad() { echo "  FAIL  $*"; rc=1; }
    is() { if [ "$2" = "$3" ]; then ok "$1"; else bad "$1 (expected '$2', got '$3')"; fi; }
    host=agern-e2e.test
    base=https://$host
    grep -q " $host\$" /etc/hosts || echo "127.0.0.1 $host" >>/etc/hosts
    out=$(agern https setup "$host" 2>&1) || bad "agern https setup"
    printf '%s\n' "$out" | grep -E '^agern:|^Next|^  ' | sed 's/^/        /'
    [[ $out = *"checked: $base answers, and people can sign in there"* ]] && ok "it answers, and says so" || bad "setup did not confirm the address"
    secret=$(sed -n 's/^FACTORY_PROXY_SECRET=//p' /etc/agern/agern.env)
    is "a proxy secret of 43 characters" 43 "${#secret}"
    [[ $out != *"$secret"* ]] && ok "which is not shown" || bad "the proxy secret was printed"
    is "Caddyfile permissions" "root:caddy 640" "$(stat -c '%U:%G %a' /etc/caddy/Caddyfile)"
    is "agern.env permissions" "root:agern 640" "$(stat -c '%U:%G %a' /etc/agern/agern.env)"
    curl -s -m 5 -o /dev/null http://127.0.0.1:2019/config/ && bad "Caddy's admin endpoint is open to local users" || ok "Caddy's admin endpoint is off"
    agern https ca 2>/dev/null >/tmp/agern-e2e-ca.crt
    export SSL_CERT_FILE=/tmp/agern-e2e-ca.crt
    code() { curl -s -m 20 -o /dev/null -w '%{http_code}' "$@" || true; }
    login=(-H 'X-Factory-Request: 1' -H 'Content-Type: application/json' -d '{"username":"alice","password":"alice-pw"}')
    is "login through the proxy" 200 "$(code --cacert "$SSL_CERT_FILE" "${login[@]}" "$base/api/auth/login")"
    is "login over plain HTTP" 403 "$(code "${login[@]}" http://127.0.0.1:8080/api/auth/login)"
    is "login by a local process that claims to be the proxy" 403 "$(code -H 'X-Forwarded-Proto: https' -H 'X-Forwarded-For: 192.0.2.1' "${login[@]}" http://127.0.0.1:8080/api/auth/login)"
    is "the same with a wrong secret" 403 "$(code -H 'X-Agern-Proxy: x' -H 'X-Forwarded-Proto: https' "${login[@]}" http://127.0.0.1:8080/api/auth/login)"
    is "host-local endpoints through the proxy" 404 "$(code --cacert "$SSL_CERT_FILE" "$base/api/internal/activity")"
    is "and on the host" 200 "$(code http://127.0.0.1:8080/api/internal/activity)"
    is "http:// leads to https://" 308 "$(code "http://$host/")"
    is "a WebSocket without a login gets through to Agern" 401 "$(code --http1.1 --cacert "$SSL_CERT_FILE" -H 'Connection: Upgrade' -H 'Upgrade: websocket' -H 'Sec-WebSocket-Version: 13' -H 'Sec-WebSocket-Key: MDEyMzQ1Njc4OWFiY2RlZg==' -H "Origin: $base" "$base/api/ws/feed")"
    lan=$(hostname -I | awk '{print $1}')
    is "Agern itself is not reachable from the network" 000 "$(code -m 5 "http://$lan:8080/api/health")"
    out=$(agern doctor 2>&1) || true
    [[ $out = *"ok    $base answers, and people can sign in there"* ]] && ok "doctor checks the address" || { bad "doctor"; printf '%s\n' "$out" | grep -A3 PUBLIC_URL; }
    agern https setup "$host" >/dev/null 2>&1 || bad "setup a second time"
    is "a second setup keeps the secret" "$secret" "$(sed -n 's/^FACTORY_PROXY_SECRET=//p' /etc/agern/agern.env)"
    cp -p /etc/caddy/Caddyfile /tmp/agern-e2e-caddyfile
    printf 'example.test {\n\trespond ok\n}\n' >/etc/caddy/Caddyfile
    agern https setup "$host" >/dev/null 2>&1 && bad "an administrator's own Caddyfile was replaced" || ok "an administrator's own Caddyfile is left alone"
    cp -p /tmp/agern-e2e-caddyfile /etc/caddy/Caddyfile; rm -f /tmp/agern-e2e-caddyfile
fi
python3 "$here/server-test.py" "$base" "${@:2}" || rc=1
if ps -u agern -o args= | grep -Ev 'java|^ps|\(sd-pam\)' | grep .; then echo "  FAIL  the server's user has other processes"; rc=1; else echo "  ok    the server's user runs nothing but the server"; fi
[ "${rc:-0}" = 0 ] || { journalctl -u agern -u agern-runner --since "$since" --no-pager -o cat | grep -v 'Flyway\|DbMigrate' | tail -n 60; }
exit "${rc:-0}"
