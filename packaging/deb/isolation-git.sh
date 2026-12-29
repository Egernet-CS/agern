#!/usr/bin/env bash
# The server's git code with every repository at the runner, against a real remote: clone, run, push, merge, review copy.
# On a throwaway machine with the installed package and its agent image:
#
#   (another machine)  python3 packaging/deb/git-remote.py /tmp/remote 8099 http://ITS_ADDRESS:8099
#   sudo bash packaging/deb/isolation-git.sh http://ITS_ADDRESS:8099 TEST_CLASSES     (server/build/classes/kotlin/test)
set -euo pipefail
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
cp -r "$2" "$W/classes"; chmod -R a+rX "$W"
systemctl start agern-runner
runuser -u agern -- java -cp "/usr/share/agern/agern.jar:$W/classes" dk.egernet.factory.RunnerGitCheck "$1"
