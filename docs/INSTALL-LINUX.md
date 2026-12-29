# Installing Agern on Debian or Ubuntu

From an empty virtual machine to a running Agern, using the Debian package, on a host with systemd:

| Distribution | Status |
|---|---|
| **Debian 13 (trixie)** | **Recommended.** Tested on a real machine before each release, including sandboxes. |
| Ubuntu 24.04 LTS | Supported. Tested by CI on every pull request, including sandboxes. |
| Debian 12 (bookworm) | Not tested any more. The package installs (CI still checks that), and sandboxes passed on it once (Podman 4.3), but nothing is verified for new releases: use Debian 13 for a new machine. |

The package is `Architecture: all` (amd64 and arm64 alike). The tarball installer (`install.sh`, also for macOS)
is described in the [README](../README.md#production-install); do not mix the two on one host.

- [1. The machine](#1-the-machine)
- [2. PostgreSQL](#2-postgresql)
- [3. Install the package](#3-install-the-package)
- [4. Database and configuration](#4-database-and-configuration)
- [5. Claude CLI and gh for the agern user](#5-claude-cli-and-gh-for-the-agern-user)
- [6. Start](#6-start)
- [7. Network: firewall and TLS](#7-network-firewall-and-tls)
- [8. Upgrades, rollback and automatic upgrades](#8-upgrades-rollback-and-automatic-upgrades)
- [9. Backup and restore](#9-backup-and-restore)
- [10. Removing Agern](#10-removing-agern)
- [11. Security boundary](#11-security-boundary)
- [12. Developing Agern with Agern](#12-developing-agern-with-agern)
- [13. Sandboxes](#13-sandboxes)
- [14. Release signatures](#14-release-signatures)
- [Appendix: Proxmox](#appendix-proxmox)

## 1. The machine

Agern itself is light (one JVM, ~0.5 GB). The agents are not: every agent is a `claude` process
that clones repositories, runs builds and tests. Size for the agents.

| | Minimum | Recommended (a few people, several pipeline runs at once) |
|---|---|---|
| vCPU | 4 | 8 |
| RAM | 8 GB | 16–32 GB |
| Disk | 64 GB | 128 GB+ (workspaces and tool caches grow: Gradle, npm, Docker images) |

Use a fresh, minimal Debian or Ubuntu server install with SSH, a fixed address or DHCP reservation
and a DNS name on the LAN (e.g. `agern.lan`). Keep the OS updated (`unattended-upgrades`).

## 2. PostgreSQL

Agern needs PostgreSQL 15 or newer, **installed natively** from the distribution (Debian 12: 15,
Ubuntu 24.04: 16, Debian 13: 17). There is no Docker in the production setup.

```sh
sudo apt update
sudo apt install postgresql
```

The Agern package *recommends* `postgresql` and `chromium`, so `apt install ./agern_….deb` installs them
too unless you pass `--no-install-recommends` (e.g. for a database on another host). `chromium` is the
headless browser the UX and UI design reviewers screenshot the app under review with (section 5). On Ubuntu
it resolves to `chromium-browser`, only a launcher for the chromium snap; `agern doctor` points that out.

## 3. Install the package

Download the latest release, check its signature and install it. `apt` (not `dpkg -i`)
resolves the dependencies: a Java 17+ runtime (`default-jre-headless`: OpenJDK 17 on Debian 12,
21 on Debian 13 and Ubuntu 24.04), `git`, `curl`, `ca-certificates`, `openssh-client`.

This first check is yours to make: the machine has no Agern yet, so nothing on it knows Agern's release
key. From then on `agern upgrade` checks every release against the key(s) that came with the installed
package ([section 14](#14-release-signatures)).

```sh
cd "$(mktemp -d)"
base=https://github.com/Egernet-CS/agern/releases/latest/download
curl -fsSLO "$base/MANIFEST" && curl -fsSLO "$base/MANIFEST.sig"
curl -fsSLO https://raw.githubusercontent.com/Egernet-CS/agern/main/packaging/release-signers

# 1. The key. Compare the fingerprint(s) with the ones you got from the maintainers some other way than
#    GitHub (in person, by phone, a signed mail). Stop if they differ, or if you have nothing to compare with.
grep '^agern-release ' release-signers | cut -d' ' -f3- | ssh-keygen -lf -

# 2. The signature. Must print: Good "agern-release-manifest" signature for agern-release ...
ssh-keygen -Y verify -f release-signers -I agern-release -n agern-release-manifest -s MANIFEST.sig <MANIFEST

# 3. Only now read the manifest (is it the version and date you expect?), get the package and check it.
cat MANIFEST
deb=$(sed -n 's/^file=.* \(agern_[^ ]*_all\.deb\)$/\1/p' MANIFEST)
curl -fsSLO "$base/$deb"
sed -n 's/^file=\([0-9a-f]*\) [0-9]* /\1  /p' MANIFEST | sha256sum --check --ignore-missing   # agern_…: OK
sudo apt install "./$deb"
```

`SHA256SUMS` in a release only detects a broken download. It comes from the same place as the package and
proves nothing about who made it.

The package installs:

| Path | What |
|---|---|
| `/usr/bin/agern` | the control command (`agern help`) |
| `/usr/share/agern/agern.jar` | the server, frontend embedded |
| `/etc/agern/agern.env` | configuration, `root:agern 0640`. Created on the first install with a freshly generated `FACTORY_MASTER_KEY` (never printed); **never overwritten** by upgrades |
| `/var/lib/agern` | data: git workspaces, per-user homes; home of the `agern` user (`agern:agern 0750`) |
| `/usr/share/agern/release-signers` | the public release key(s) this installation trusts ([section 14](#14-release-signatures)) |
| `/var/cache/agern` | the installed and the previous package with their signed manifests, for rollback (writable by root only) |
| `agern.service` | the server, as the unprivileged system user `agern`; enabled, but not started until configured |
| `agern-upgrade.timer`, `agern-upgrade.path` | automatic upgrades, **off** by default (the path unit starts an upgrade check as soon as a release pauses for one) |
| logs | journald: `agern logs [-f]` or `journalctl -u agern` |

A fresh install is not started: the configuration is incomplete. Even if something starts it, the
server exits with status 2 on a configuration error and systemd does not restart it in a loop.

## 4. Database and configuration

Create the database role and database on the local PostgreSQL. `agern setup-db` does it as the
`postgres` superuser, generates a password, and writes `FACTORY_DB_URL`, `FACTORY_DB_USER` and
`FACTORY_DB_PASSWORD` into `/etc/agern/agern.env`. Running it again changes nothing.

```sh
sudo agern setup-db                    # role and database 'factory'; --db / --user to change
```

Then edit the configuration:

```sh
sudoedit /etc/agern/agern.env
```

| Variable | Set it to |
|---|---|
| `FACTORY_GITHUB_ORG` | the GitHub organization whose repositories are the projects (for developing Agern itself: the organization that holds the `agern` repository) |
| `FACTORY_PUBLIC_URL` | the URL people type, e.g. `http://agern.lan:8080`. Browser requests from any other origin are rejected, so `localhost` does not work from the LAN. The session cookie is `Secure` only when this is `https://` |
| `FACTORY_ADMINS` | comma list of usernames that are admins |
| `FACTORY_AUTH` | `os` (accounts on this machine, via PAM) and/or `ldap` (see the `FACTORY_LDAP_*` lines) |

Every variable is described in [ARCHITECTURE.md §3](ARCHITECTURE.md#3-configuration-environment-variables).
The file is `KEY=value` lines, no shell syntax.

**Two-factor authentication is mandatory** (TOTP from an authenticator app, enrolled at the first
login). There is no switch to turn it off in production.

**`os` login and the `shadow` group.** With `FACTORY_AUTH=os`, PAM's `pam_unix` checks passwords
against `/etc/shadow`, which the `agern` user can only read as a member of the `shadow` group.
The package does **not** add it, because every agent runs as `agern` too and could then read all
password hashes on the machine. Your choices:

- Use LDAP (`FACTORY_AUTH=ldap`) — no shadow access needed. Preferred when you have a directory.
- Accept it on a machine that has no accounts worth protecting except the Agern users:
  `sudo usermod -aG shadow agern && sudo agern restart`. Give those accounts passwords that are
  used nowhere else.

**Restricting LDAP logins to a group.** With `FACTORY_AUTH=ldap` alone, everyone with an account
in the directory can log in. Whenever the directory is wider than the team (e.g. a whole
organisation), set a required group. Agern checks it after the user's own bind, as that user, so
no service account (and no password for one on this host) is needed; it works with the DN template
as well as with search-then-bind.

```sh
# groupOfNames (member holds user DNs) — the defaults
FACTORY_LDAP_REQUIRED_GROUP=cn=agern,ou=groups,dc=example,dc=com

# posixGroup (memberUid holds login names)
FACTORY_LDAP_REQUIRED_GROUP=cn=agern,ou=groups,dc=example,dc=com
FACTORY_LDAP_GROUP_MEMBER_ATTRIBUTE=memberUid
FACTORY_LDAP_GROUP_MEMBER_VALUE=uid
```

Use `uniqueMember` for `groupOfUniqueNames`. Several groups are separated by `;` (membership of any
one is enough). The directory must let authenticated users compare or read the member attribute of
these group entries; otherwise every login is refused. A refused user sees "Wrong username or
password"; the reason is in the log (`journalctl -u agern | grep 'ldap:'`), e.g.
`ldap: bob is not in cn=agern,ou=groups,dc=example,dc=com`. Membership is checked at every login,
so removing someone from the group takes effect at their next login (sessions last up to 14 days).
`FACTORY_ADMINS` still decides who is an admin, and admins must be in the group too.

## 5. Claude CLI and gh for the agern user

Agents are `claude` processes; they use `git` (installed with the package) and `gh`. Install them
where the service finds them. The service's `PATH` is
`/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/var/lib/agern/.local/bin`.

```sh
# Claude Code, native installer, as the agern user (ends up in /var/lib/agern/.local/bin):
sudo -u agern -H bash -c 'curl -fsSL https://claude.ai/install.sh | bash'
# (without sudo: sudo-less systems can use  runuser -u agern -- env HOME=/var/lib/agern bash -c '…')

# GitHub CLI (Debian 12 ships an old 2.23; GitHub's apt repository has current versions:
# https://github.com/cli/cli/blob/trunk/docs/install_linux.md)
sudo apt install gh

# A headless browser for the UX and UI design reviewers, who run the app under review and attach
# screenshots of it to the run (recommended by the package, so usually installed already on Debian;
# on Ubuntu it is only a launcher for the chromium snap: use Google Chrome's .deb or a project's Playwright):
sudo apt install chromium fonts-noto-core
```

Nobody logs in to `claude` or `gh` as the `agern` user: each person registers their own Claude
credential and GitHub token in Agern's Settings, and agents run with the credentials of the
person who started them. `sudo agern doctor` reports what is missing and how to install it.

## 6. Start

```sh
sudo agern doctor     # configuration, Java, PostgreSQL login, claude/git/gh, headless browser, privileges, …
sudo agern start      # waits until /api/health answers
agern status
```

Open `FACTORY_PUBLIC_URL` in a browser, log in, enrol the second factor, then add your Claude
credential and GitHub token under Settings.

## 7. Network: firewall and TLS

Agern is made for a **trusted LAN**. Do not expose it to the internet. Allow port 8080 (and SSH)
from your LAN only, e.g. with `ufw`:

```sh
sudo apt install ufw
sudo ufw default deny incoming
sudo ufw allow from 192.168.1.0/24 to any port 22 proto tcp
sudo ufw allow from 192.168.1.0/24 to any port 8080 proto tcp
sudo ufw enable
```

**TLS.** Plain HTTP works on a LAN (the second factor is TOTP, which does not need HTTPS). For
HTTPS put a reverse proxy (Caddy, nginx) on the same machine in front of it, set
`FACTORY_PUBLIC_URL=https://agern.lan` (this also makes the session cookie `Secure`) and
`FACTORY_HOST=127.0.0.1` so only the proxy reaches the server. The proxy must pass WebSockets
(`/api/ws/…`) and should send `X-Forwarded-For` (Caddy does by default; nginx:
`proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;`) — besides logging, that header is
what keeps the host-local endpoint `/api/internal/activity` from answering through the proxy.
The proxy must also pass `POST /mcp` (personal MCP tokens: Claude Code on users' own computers reaches
Agern's factory tools through `FACTORY_PUBLIC_URL`, docs/ARCHITECTURE.md §7 "Personal tokens") and must not
buffer its responses: slow tool calls are answered as an event stream that can run for minutes (Caddy
streams by default; nginx: `proxy_buffering off;` and a `proxy_read_timeout` of at least `30m` for
`location /mcp`).

What is exposed on the network (the `Origin` checks, `/mcp`, personal MCP tokens sent as bearer
headers) is summarised in [README.md, "Security: read this first"](../README.md#security-read-this-first).

## 8. Upgrades, rollback and automatic upgrades

```sh
sudo agern upgrade                       # latest release
sudo agern upgrade --version 1.4.0       # a specific release
sudo agern upgrade --file ./agern_1.4.0_all.deb   # a downloaded release, with MANIFEST and MANIFEST.sig next to it
sudo agern rollback                      # reinstall the previous package
agern version
```

`agern upgrade` downloads the release's `MANIFEST` and `MANIFEST.sig` (anonymously; the repository is
public) and checks the signature with the installed release keys before it looks at anything else
([section 14](#14-release-signatures)). The manifest must be for the version asked for (without one: a
stable release), and not older, by version or build date, than what is installed. Then it downloads the
package into a root-only directory, checks its size and SHA-256 against the manifest, installs that
same file with `apt-get install`, so new dependencies resolve, and waits until `/api/health` reports the
new version. Any mismatch stops it before `dpkg` or `apt` has read the package. Without a trusted
release key it refuses every release.

It also refuses while pipeline runs or agents are active (a restart fails runs in progress); `--force`
overrides that and reinstalls the installed version. A **downgrade** needs `--force` *and* typing the version
on the terminal: an old release stays validly signed, so going back to its known holes must be a person's
decision. (Before, `--force` alone was enough; scripts that downgrade no longer work unattended.)

**Rollback.** The installed package and the one before it are kept in `/var/cache/agern` with their signed
manifests, and `agern rollback` verifies them again before it reinstalls. Only a version that was seen running
healthy here is kept; one that did not come up after its installation is replaced by the version
before it at once, never becomes the rollback target, and is not installed automatically again. When the
version being replaced was installed some other way (the first `apt install`), `agern upgrade` downloads
its signed release again. If there is none (an unsigned build), it says so: then neither `agern rollback`
nor the automatic rollback can return to it, and the way back is `agern upgrade --version X.Y.Z --force`.
After `agern rollback` the timer does not bring the version you left back; a newer release it installs.
Database migrations run on startup and are not undone by a rollback.

**A package that is not signed**, such as a build of `main` or your own, is only installed from a local
file and only when you say so:

```sh
sudo agern upgrade --file ./agern_….deb --allow-unsigned
```

Its maintainer scripts run as root, so do this only with a package you built or checked. There is no such option
for downloads or automatic upgrades, and unsigned packages are not kept for a rollback.

You can also upgrade with plain `apt install ./agern_….deb` (`apt` checks no signature: do steps 1–3 of
[section 3](#3-install-the-package) yourself); the configuration is never touched either way.

**Automatic upgrades** (opt-in):

```sh
sudo agern auto-upgrade on                  # signed stable releases, the only channel
agern auto-upgrade status                   # channel, next check, waiting/given up, the server's view, recent log
sudo agern auto-upgrade off
```

`agern-upgrade.timer` runs every 15 minutes (as root). It installs only the latest signed
stable release, never a pre-release, a downgrade or a build of `main`; with `AGERN_UPGRADE_CHANNEL=main`
left from an earlier version it installs nothing and fails with a message
(`sudo agern auto-upgrade on --channel stable`). When there is a newer version, it asks the server (on loopback) whether anybody's work is in progress: runs in `queued`, `spec`,
`building`, `reviewing` or `approving`, or agents that are starting or mid-turn. Runs waiting for a
human and chats between turns survive a restart and do not count. While busy it postpones to the
next tick; after `AGERN_UPGRADE_MAX_WAIT_HOURS` (default 24) of waiting for the same version it
gives up on that version with a warning in the journal (`journalctl -u agern-upgrade -p warning`)
— a newer version starts a new wait, and `sudo agern upgrade` installs it whenever you like.
A version that did not come up is not tried again automatically. A failed download or `apt` run is tried
again after 30 minutes, then an hour, and so on (at most 4 hours apart); after three failed `apt` runs that
version is left alone too. `agern auto-upgrade status` as root lists these versions.

A building release is never idle at a timer tick, so the timer also reports what it found to the
server (`POST /api/internal/upgrade` on loopback). When a newer version is waiting and no other run
is in progress, a building release pauses **between two issues** (nothing running is interrupted),
and the server touches `/var/lib/agern/upgrade-request`; `agern-upgrade.path` then starts the check
at once (at most 3 times per 10 minutes: past that the path unit stops, shows as failed with
`trigger-limit-hit`, and the next timer run starts it again; the timer itself is never limited).
Right before installing, the check asks the server to accept the install; it refuses while
work is in progress, and once it accepts it starts no new run until the restart. After the restart
into the new version the release continues by itself. If the upgrade has not started within 20
minutes, the release continues without it and tries again at its next gap. If the install fails
(or the new version does not come up and is rolled back, or nothing happens for 30 minutes), the
release stays paused with a note saying so until someone presses Resume.
`agern auto-upgrade status` shows the server's view (running version, the available version and
what it waits for, an install in progress, the last failure); so does the "Upgrades" card on the
admin page. With a non-default `FACTORY_DATA_DIR` the path unit does not fire and the next timer
tick installs instead.

## 9. Backup and restore

Back up three things, and keep the key apart from the rest:

1. **The database**, e.g. nightly: `sudo -u postgres pg_dump -Fc factory > /var/backups/agern-db-$(date +%F).dump`
2. **`/etc/agern/agern.env`** — above all `FACTORY_MASTER_KEY`. Every stored Claude credential,
   GitHub token and 2FA secret in the database is encrypted with it; a database backup without
   the key is useless, and the key plus the database gives access to everyone's credentials.
   Store it in your password manager or secrets store, not next to the database dumps.
3. **`/var/lib/agern/project-files`**, the projects' uploaded files (vendor SDKs, licensed libraries,
   test data; [ARCHITECTURE.md §5 "Project files"](ARCHITECTURE.md#project-files)). They exist nowhere
   else — not in git, and no agent can recreate them — and their names, hashes and permissions are in
   the database while their bytes are only here, so back this directory up **together with** the
   database dump (right after it, from the same moment) and restore both. It is plain files and hard
   links (`rsync -aH` or `tar` keep them; `runs/` holds the snapshots of running runs and can be
   left out). Nothing in it is encrypted: protect the backup like the files themselves.

The project files count against the disk of `/var/lib/agern`: by default at most 1 GiB per file,
5 GiB per project and 20 GiB for all projects (`FACTORY_PROJECT_FILES_MAX_FILE_MB`,
`FACTORY_PROJECT_FILES_MAX_PROJECT_MB`, `FACTORY_PROJECT_FILES_MAX_TOTAL_MB` in `agern.env`), and an
upload is refused when it would leave less than 256 MiB free. Size the disk, and the backup, for the
total limit. The admin page's "Project files" card shows what each project uses.

The rest of `/var/lib/agern` holds clones and caches that agents recreate; include it only if you want
interrupted chat sessions to resume after a restore. On a VM, snapshots/backups of the whole
machine (e.g. Proxmox `vzdump`) complement but do not replace a database dump.

Restore on a new machine: install the package (do not start it), put back `agern.env`
(`root:agern 0640`), run `sudo agern setup-db` (creates the role with the password from that file
and an empty database), then
`sudo -u postgres pg_restore --no-owner --role=factory -d factory agern-db-….dump` and
`sudo agern start`.

## 10. Removing Agern

```sh
sudo apt remove agern    # stops and disables the service and timer; keeps config, data, user, database
sudo apt purge agern     # also removes /etc/agern/agern.env, /var/cache/agern and the agern user/group
```

Purge first saves a root-only copy of `agern.env` in `/var/backups/agern.env.purged-<time>`
(the master key is needed to use the database again). It never deletes `/var/lib/agern` or the
database; it prints what it left behind:

```sh
sudo rm -rf /var/lib/agern
sudo -u postgres dropdb factory && sudo -u postgres dropuser factory
```

## 11. Security boundary

The overview (trust model, what is merged without a human, personal MCP tokens) is in
[README.md, "Security: read this first"](../README.md#security-read-this-first); the GitHub token scopes
and permissions each feature needs are in [GITHUB-TOKEN.md](GITHUB-TOKEN.md). This section
covers the machine. Agents can read `/etc/agern/agern.env` and other users' workspaces, so the users
of one instance must trust each other.

Agents run as the unprivileged `agern` user with Claude Code's permission prompts bypassed: treat
everything the `agern` user can do as something an agent can do. The design keeps root out of
reach:

- **No way up.** The `agern` user has no sudo rules and no login shell; the unit sets
  `NoNewPrivileges`, an empty capability bounding set and `RestrictSUIDSGID`, so setuid programs
  (`sudo`, `su`) cannot elevate from inside the service. `agern doctor` fails when `agern` is in
  `sudo`/`wheel`/`admin`/`root` and warns about root-equivalent groups (`docker`, `lxd`, `incus`,
  `libvirt`, `disk`). Adding `agern` to `docker` gives every agent root on the host: use rootless
  Docker or Podman for agents instead.
- **Sandboxes add no privilege.** The optional sandbox unit (§13) runs rootless Podman as `agern`
  without `NoNewPrivileges`, so that `newuidmap`/`newgidmap` can map the subordinate ids root gave
  `agern` — ids that belong to no account. Its socket is `agern`'s alone. No rootful Podman, no
  `docker` group, no privileged helper, no sudo rule.
- **Only root installs packages**, by hand or through the root-owned timer, and only the package of a
  release whose manifest is signed by a key in the root-owned `release-signers` file (section 14), or a
  file the administrator names with `--file … --allow-unsigned`. An agent can build a `.deb`, and even
  someone who can edit the GitHub release cannot get another one installed.
- **Nothing the `agern` user can write is executed or sourced by root** on the upgrade path: the
  units and `/usr/bin/agern` are root-owned package files; `/etc/agern/agern.env` is
  `root:agern 0640` (readable by the service, which has these values in its environment anyway)
  and is parsed as data — only known keys, and only if it is root-owned and not group/world
  writable; downloads and state live in root-only `/var/cache/agern`; the maintainer scripts never
  follow paths inside `/var/lib/agern`.
- **The idle signal is advisory.** `/api/internal/activity` only decides *when* the restart
  happens. An agent that fakes it can at most get its own work interrupted; it cannot choose what
  is installed. The same holds for the upgrade protocol (`/api/internal/upgrade`): its reports are
  validated (strict version pattern, bounded message) and can at most pause or delay work on this
  host. Root never reads `/var/lib/agern/upgrade-request` or anything else the server writes;
  `agern-upgrade.path` only lets the `agern` user cause an extra run of the check the timer runs,
  at most 3 per 10 minutes (`TriggerLimitBurst=`; the timer's own runs are not counted). That run takes no
  version, channel, URL, force or rollback from anywhere the `agern` user can write.
- **What remains:** the `agern` user runs the server, so an agent can claim to be busy (delaying an
  upgrade until `AGERN_UPGRADE_MAX_WAIT_HOURS`, after which that version waits for you) or break the server
  right after an upgrade (the previous healthy version is then reinstalled, once per version). It cannot
  choose what is installed. Watch `agern auto-upgrade status` and `journalctl -u agern-upgrade`.

## 12. Developing Agern with Agern

This machine can run the factory that develops the factory. Point `FACTORY_GITHUB_ORG` at the
organization that contains the `agern` repository, and the loop is:

1. An issue in `agern` is a task. Someone starts a **pipeline run** for it in Agern: spec, build,
   four reviewers and an approver take it to a pull request and merge it into `main`.
2. **CI** on `main` builds, tests and smoke-tests a `.deb` on Debian 12, Debian 13 and Ubuntu 24.04
   and publishes it as the rolling pre-release **`main-latest`**, versioned
   `<next>-main.<commit time UTC>.g<sha>` (package version `<next>~main.<time>.g<sha>`, so it sorts
   after the last release, before the next one, and in commit order). These builds are **not signed**:
   everything merged to `main` ends up there without a person looking at the result, so no Agern
   installs them by itself. To try one, on a machine you can afford to lose: download it and
   `sudo agern upgrade --file <package> --allow-unsigned`.
3. A release is a decision of a person: `scripts/release.sh 1.5.0` pushes the tag `v1.5.0`, the release
   workflow builds a **draft**, and whoever holds a release key checks and signs it on their own machine
   (section 14) and publishes it.
4. Hosts with `sudo agern auto-upgrade on` install it within 15 minutes, **as soon as no run or agent is
   busy**. A host on a `main` build takes the next release too: it sorts after the builds before it.

Keep at least one person able to reach the machine over SSH (the web UI may be what broke), and remember
that database migrations are not undone by a rollback.

## 13. Sandboxes

**What they are.** A project can describe a container for its builds and tests in
`.agern/sandbox.yml` (image, setup script, sidecar services such as a database, cache directories,
CPU and memory). Once an admin has approved that file, the builder agent of each run runs its builds
and tests in that run's own container through two MCP tools, with the run's worktree mounted at
`/workspace` and nothing else from the host. Projects then need no toolchain installed on the
machine, a test database is per run, and a memory-hungry test is killed in its container instead of
taking the machine down. How a project writes its `.agern/sandbox.yml` (platforms, services and their
readiness checks, a non-root user, caches, examples) is in [SANDBOXES.md](SANDBOXES.md); the server's
side is in [ARCHITECTURE.md §5](ARCHITECTURE.md#sandboxes).

**What they are not, in this release.** The agent itself still runs on the host as the `agern`
user, with its permissions bypassed. It can reach everything that user can — including Podman and
the other runs' worktrees. A sandbox is a toolchain, sidecar and resource boundary, **not** a
security boundary against the agent; containing the agent is a later release. What does hold: the
containers are rootless (they belong to `agern`, never to root), never privileged, and Agern — not
the project — decides their mounts, network, capabilities and limits. See also
[README.md, "Security: read this first"](../README.md#security-read-this-first).

**How it runs.** Podman runs as the `agern` user in a unit of its own,
`agern-sandbox.service`, started through `agern-sandbox.socket` (`/run/agern-podman/podman.sock`,
which only `agern` can open). `agern.service` keeps its hardening (`NoNewPrivileges`, no
capabilities): rootless Podman cannot start under it, so the server talks to the sandbox service
over that socket instead. The sandbox unit gives Podman only what rootless containers need, and its
cgroup is delegated to `agern` so per-container limits work. Images, containers and volumes are
stored in `/var/lib/agern/containers`.

### Enabling

Sandboxes are off after installing the package. Install rootless Podman (the package only
*suggests* it), then enable:

```sh
sudo apt install podman uidmap netavark aardvark-dns crun slirp4netns
sudo agern sandbox enable
```

The same package names exist on Debian 13, Ubuntu 24.04 and Debian 12 (the last one is no longer tested, see the top of this guide):

| | Podman | crun | netavark / aardvark-dns | rootless network |
|---|---|---|---|---|
| Debian 12 | 4.3.1 | 1.8.1 | 1.4.0 | `slirp4netns` 1.2.0 |
| Ubuntu 24.04 | 4.9.3 | 1.14.1 | 1.4.0 | `slirp4netns` 1.2.1 |
| Debian 13 | 5.4.2 | 1.21 | 1.14.0 | `slirp4netns` 1.2.1 (not Podman 5's default pasta, see below) |

`agern sandbox enable` never installs packages itself: if one is missing it prints the exact
`apt install` line and changes nothing. Then it

1. gives the `agern` user a range of 65536 subordinate uids and gids (`usermod --add-subuids
   --add-subgids`), choosing a block that overlaps no other user's range and no uid or gid the
   system knows; an existing range is kept. If your directory (LDAP, SSSD) has uids ≥ 100000 that
   `getent passwd` does not list, give `agern` a range yourself first (`usermod --add-subuids
   FIRST-LAST --add-subgids FIRST-LAST agern`) — a range that maps onto real accounts would let
   container files belong to them;
2. enables `agern-sandbox.socket` and starts the service;
3. runs a **self-test as the `agern` user through the socket**: pulls a small image
   (`docker.io/library/busybox`; set `AGERN_SANDBOX_TEST_IMAGE` in `agern.env` when that registry is
   not allowed or not reachable), starts a sidecar and a sandbox on a private network exactly as the
   server does, checks that the sidecar is reachable by name, that the limits are in the container's
   cgroup, that a file written in `/workspace` belongs to `agern`, and that a process allocating more
   than the memory limit is killed — then removes everything again;
4. only if all of that passed, sets `FACTORY_SANDBOX=podman`, `FACTORY_SANDBOX_PODMAN_URL` and
   `FACTORY_SANDBOX_CGROUP_PARENT` in `/etc/agern/agern.env`, enables the daily clean-up timer and
   restarts Agern — if nobody's work is in progress; otherwise it tells you to `sudo agern restart`
   later.

Running it again is harmless (it re-runs the self-test). `sudo agern sandbox selftest` runs only
the self-test. Then approve a project's `.agern/sandbox.yml` in the web UI; runs of that project use
its sandbox from then on.

### Limits and settings

All in `/etc/agern/agern.env` (restart Agern after a change):

| Variable | Default | |
|---|---|---|
| `FACTORY_SANDBOX_MAX_CPUS` | `2` | CPUs per container (cap and default) |
| `FACTORY_SANDBOX_MAX_MEMORY` | `4g` | memory per container, no swap on top |
| `FACTORY_SANDBOX_MAX_CONCURRENT` | `2` | containers that run commands at the same time, over all runs: a run's sandbox counts one, and one more per platform it uses; a builder over the cap is told to wait (a run that holds several gives up its own idle ones first) |
| `FACTORY_SANDBOX_MAX_PLATFORMS` | `4` | platforms a definition may name besides its default image (`0` forbids them) |
| `FACTORY_SANDBOX_EXEC_TIMEOUT_MINUTES` | `30` | longest single command |
| `FACTORY_SANDBOX_REGISTRIES` | `docker.io,ghcr.io,quay.io,mcr.microsoft.com` | registries images may come from |
| `AGERN_SANDBOX_PRUNE_HOURS` | `168` | age after which unused images and volumes are removed |
| `FACTORY_SANDBOX_PREPARED_MAX_AGE_DAYS` | `7` | days a prepared image (a project's sandbox after its setup script ran) is reused before setup runs again; `0` runs setup in every new sandbox |

Every container also gets a limit of 4096 processes. Sidecars and platform containers have the same
limits as the sandbox, so a run with one database uses up to twice the memory, and three times when
it also tests on a platform. Sidecars do not take a slot of `FACTORY_SANDBOX_MAX_CONCURRENT`, so size
the machine for about `(FACTORY_SANDBOX_MAX_CONCURRENT + concurrent runs × sidecars) ×
FACTORY_SANDBOX_MAX_MEMORY` on top of the agents. The admin page shows, per run, its containers and
the memory they may use together.
To cap all sandboxes together, give their unit a limit, e.g. `sudo systemctl edit agern-sandbox`:

```ini
[Service]
MemoryMax=12G
CPUQuota=400%
```

Under memory pressure the kernel kills sandbox processes before the server and PostgreSQL, and the
server gets the CPU first.

### Disk use

Images, per-project cache volumes (e.g. Gradle or npm caches) and prepared images (each project's
sandbox image after its setup script ran, reused by later runs so setup does not run every time) live
in `/var/lib/agern/containers`; plan several GB per project image, and about as much again per prepared
image (one per project, platform and approved definition). The admin page lists the prepared images
with their sizes. `agern sandbox status` shows the
sandboxes that exist, the cache volumes and Podman's disk use; `agern doctor` warns below 10 GB free
and fails below 2 GB.

`agern-sandbox-prune.timer` runs daily (as `agern`) and removes images no container uses that were
*built* more than `AGERN_SANDBOX_PRUNE_HOURS` ago — Podman does not record when an image was last
used, so an idle old base image is removed and simply pulled again on the next run — plus unused
prepared images older than `FACTORY_SANDBOX_PREPARED_MAX_AGE_DAYS` (the shorter of the two ages wins)
and unused volumes of that age that are not caches. Cache volumes are kept until you remove them:

```sh
sudo agern sandbox prune              # what the timer does
sudo agern sandbox prune --prepared   # also every unused prepared image (setup runs again next time)
sudo agern sandbox prune --caches     # also unused cache volumes and prepared images
sudo agern sandbox prune --all        # every unused image and volume, regardless of age
```

### Troubleshooting

```sh
sudo agern sandbox status
sudo agern doctor                     # section "sandboxes"
sudo agern sandbox selftest
journalctl -u agern-sandbox -n 100
```

- *"packages … not installed"*: install exactly the packages named.
- *The self-test cannot create a user namespace*: `sysctl user.max_user_namespaces` must be above 0
  and, on Debian, `kernel.unprivileged_userns_clone` 1. On Ubuntu,
  `kernel.apparmor_restrict_unprivileged_userns=1` (the default) needs the AppArmor profiles that come
  with Ubuntu's Podman and crun packages.
- *"limits not applied"* / doctor: *controllers not enabled*: the unit's cgroup is not delegated
  (a local override removed `Delegate=yes`?) or the host boots with cgroups v1; sandboxes need
  cgroups v2, the default on all supported releases.
- *"setting up Pasta … Permission denied"*, or an `apparmor="DENIED"` line that `agern sandbox
  selftest` or `agern doctor` shows: a distribution AppArmor profile refuses one of the sandbox
  service's paths. Debian 13 confines pasta (Podman 5's default network helper) to `/run/user/<uid>`
  and `/tmp`, and its profile has no `local/` include to extend it, so Agern's Podman configuration
  uses slirp4netns instead (`default_rootless_network_cmd` in `/usr/share/agern/podman/containers.conf`).
  If you see it, check that the package's copy of that file is unmodified (`dpkg --verify agern`) and
  that `slirp4netns` is installed.
- *An image cannot be pulled*: the registry must be in `FACTORY_SANDBOX_REGISTRIES` and reachable
  from the machine; Docker Hub limits anonymous pulls per address.
- *After changing the subordinate ids by hand*: `sudo systemctl restart agern-sandbox` (this stops
  running sandboxes).

### Disabling

```sh
sudo agern sandbox disable            # refuses while runs or agents are busy; --force overrides
```

It sets `FACTORY_SANDBOX=off`, restarts Agern, removes all sandbox containers and networks, and
stops and disables the sandbox units. Images, cache volumes and the subordinate ids are kept, so
enabling again is quick. To free the space as well: `sudo rm -rf /var/lib/agern/containers`
after disabling (the files belong to `agern`'s subordinate ids, so only root can delete them).
`apt purge agern` removes that directory too (and says so), and deleting the `agern` user drops its
subordinate ids.

### Testing a host

The checks CI runs on Ubuntu 24.04 can be run on any machine with the package; this is how
Debian 13 is verified before a release. On a **throwaway** VM — it installs packages, starts services, and purges Agern at the
end — from a checkout of the repository:

```sh
sudo bash packaging/deb/sandbox-host-test.sh ./agern_<version>_all.deb --it .
```

It prints `PASS`/`FAIL` per check: enabling and the self-test, `agern doctor`, the server (under its
hardened unit) reaching the sandbox service, the Podman integration test run as `agern` inside
`agern.service` (needs a JDK; one is installed if missing), an upgrade keeping sandboxes on,
pruning, disabling and purging.

## 14. Release signatures

A release on GitHub can be changed by everyone, and every token, that may write to the repository. So
Agern does not trust GitHub for what it installs as root. Every release carries

- `MANIFEST`: format, product, version, channel (`stable`, or `prerelease` for versions with a suffix), build
  date (the time of the commit), commit, and SHA-256 and size of every file;
- `MANIFEST.sig`: a signature of that file made with `ssh-keygen -Y sign` (namespace
  `agern-release-manifest`) by a person, on their own machine, with a key that is not on GitHub or in CI.

The public keys an installation accepts are in its own `/usr/share/agern/release-signers` (tarball installs:
`/opt/agern/current/release-signers`), root-owned, installed with the package. Keys in a download are never
used to check that download. `sudo agern doctor` prints their fingerprints. With no key in the file, or with a
file others can write, every upgrade and download is refused.

### Moving an existing installation to signed releases

An Agern from before signatures has no key and does not check any. Bring it over **once, by hand**:

1. `sudo agern auto-upgrade off`: the old version would install whatever the release holds.
2. Get the fingerprint of the release key from the maintainers some other way than GitHub.
3. Do steps 1–3 of [section 3](#3-install-the-package) on the machine, comparing the fingerprint, down to
   `sudo apt install "./$deb"`. This replaces the package and keeps the configuration and data. (It restarts
   the server: pick a quiet moment.)
4. `sudo agern doctor` must list the same fingerprint(s) under "trusted release keys".
5. `sudo agern auto-upgrade on --channel stable`, if you want automatic upgrades.

The version you came from has no signed package, so `agern rollback` cannot return to it; keep its `.deb` if
you may need it (`agern upgrade --file … --allow-unsigned --force`).

Tarball installs: put the checked `release-signers` file in a root-owned directory and run the new
`install.sh` (checked against the manifest like the package above) with it, once:

```sh
sudo install -m 0600 -o root release-signers /root/agern-release-signers
sudo bash install.sh --signers /root/agern-release-signers
```

### Signing a release (maintainers)

Create the key once, preferably on a FIDO security key, where it cannot be copied. Make a second one as a
backup, kept somewhere else, and add both:

```sh
ssh-keygen -t ed25519-sk -O verify-required -C "agern release key 1" -f ~/.ssh/agern-release-1
# packaging/release-signers, one line per key:
printf 'agern-release namespaces="agern-release-manifest" %s\n' "$(cat ~/.ssh/agern-release-1.pub)"
ssh-keygen -lf ~/.ssh/agern-release-1.pub    # the fingerprint to give to administrators, not only on GitHub
```

Then for every release:

```sh
scripts/release.sh 1.5.0                                          # tag; the workflow builds a draft
scripts/sign-release.sh --key ~/.ssh/agern-release-1 1.5.0        # download, check, show, sign, upload
gh release edit v1.5.0 --draft=false                              # publish
```

`sign-release.sh` compares every script, unit and key file in the packages with the tag, but it cannot do so for
`agern.jar`: the signature says "this is what CI built from that commit, and I meant to release it". Look at
what changed since the last release before you sign, and at the hashes in the workflow's summary.

**Rotation.** Hosts check with the keys of the version they run. Add the new key next to the old one, publish at
least one release signed with the **old** key, then sign with the new one, and remove the old line later. A host
that skipped that release needs the manual step above. **A lost or stolen key:** publish a release without its
line, signed with the backup key, and tell administrators to install it at once; a host accepts the stolen key
until it runs that release.

## Appendix: Proxmox

Nothing Proxmox-specific is required; any VM with a supported distribution works. Two ways:

**From an installer ISO.** Upload the Debian netinst or Ubuntu Server ISO, create a VM (machine
`q35`, BIOS `OVMF (UEFI)` or SeaBIOS, CPU type `host` — the JVM and build tools benefit from the
host's instruction set), SCSI controller `VirtIO SCSI single`, a disk with *Discard* and *IO thread*
on, a `virtio` network card on the LAN bridge, and the sizes from §1. Install with only "SSH
server" and "standard system utilities", then `apt install qemu-guest-agent` and enable the
*QEMU Guest Agent* option.

**From a cloud image with cloud-init** (repeatable, also as a template):

```sh
# on the Proxmox host; VM id 9000, storage local-lvm, bridge vmbr0 — adjust
wget https://cloud.debian.org/images/cloud/trixie/latest/debian-13-genericcloud-amd64.qcow2
qm create 9000 --name agern --memory 16384 --cores 8 --cpu host --net0 virtio,bridge=vmbr0 \
  --scsihw virtio-scsi-single --agent enabled=1 --ostype l26
qm importdisk 9000 debian-13-genericcloud-amd64.qcow2 local-lvm
qm set 9000 --scsi0 local-lvm:vm-9000-disk-0,discard=on,iothread=1 --boot order=scsi0 \
  --ide2 local-lvm:cloudinit --serial0 socket --vga serial0
qm resize 9000 scsi0 128G
qm set 9000 --ciuser admin --sshkeys ~/.ssh/authorized_keys --ipconfig0 ip=dhcp
qm start 9000          # or: qm template 9000, then qm clone 9000 <new id> --full
```

Then follow this guide from §2 inside the VM. Proxmox backups (`vzdump`) of the VM are a good
addition to the database dump in §9.
