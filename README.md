<p align="center">
  <img src="web/public/art/logo.svg" width="72" height="72" alt="Agern logo">
</p>

<h1 align="center">Agern</h1>

<p align="center">
  <b>A self-hosted software factory: put Claude agents to work on your GitHub issues.</b><br>
  <sub>"Agern" is Danish for acorn.</sub>
</p>

<p align="center">
  <img src="web/public/art/hero.webp" alt="The Agern factory line: specs arrive, are built, reviewed by four gates and shipped" width="100%">
</p>

https://github.com/user-attachments/assets/2c2fbd83-a048-4737-b094-f7589a5aa1fa

<p align="center">
  <sub>▶ The Agern concept video (67 s). If it doesn't play here, <a href="docs/media/agern-concept.mp4">download it</a>.</sub>
</p>

Agern is a web application you run on your own machine. A GitHub organization is the source of
truth: **repositories are projects** and **issues are the work**. Every project has a terminal-like
chat with a Claude agent, and that agent — or a person — can start a *pipeline run* in which a team
of agents takes an issue from spec to merged pull request:

```
issue ─▶ spec-writer ─▶ builder ─┬─▶ security  ─┐
            (opus)       (opus)  ├─▶ ux         │  all four in parallel,
                           ▲     ├─▶ ui-design  │  read-only, verdict PASS / CHANGES
                           │     └─▶ code      ─┘
                           └──── CHANGES: the same builder conversation fixes (max 2 rounds)
                                 all PASS ─▶ approver (opus) ─┬─ APPROVE  ─▶ squash-merge, close issue
                                                              └─ ESCALATE ─▶ needs-human ─▶ owner approves
```

The orchestration is a deterministic state machine in the server, not something a model decides.
Models per role are a setting. The details are in [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md).

## Manual

**Agern: Getting Started** is a PDF manual for people new to Agern: a guided path, with screenshots,
from installing Agern on Debian or Ubuntu and connecting your GitHub and Claude accounts to your
first project, chat, pipeline run and release, and on to upgrades, backups and troubleshooting.
Download `agern-manual-<version>.pdf` from the assets of the
[latest release](https://github.com/Egernet-CS/agern/releases/latest), or from the
[`main-latest`](https://github.com/Egernet-CS/agern/releases/tag/main-latest) pre-release for the
unsigned test builds of `main`.

Its LaTeX sources are in [`docs/manual/`](docs/manual/); the screenshots are taken from the mock app
by `web/scripts/screenshots.mjs`, never committed. To build it yourself you need Node.js (24), the
Playwright Chromium (`cd web && npm ci && npx playwright install chromium`) and TeX Live with
`latexmk`; on Debian/Ubuntu, the packages listed in
[`docs/manual/apt-packages.txt`](docs/manual/apt-packages.txt):

```sh
sudo apt-get install --no-install-recommends $(cat docs/manual/apt-packages.txt)
scripts/manual.sh                   # screenshots + PDF; or: scripts/manual.sh 1.2.3
```

Or, with Docker and no local TeX, as CI and the release do: `scripts/manual.sh --tex-container`
builds the PDF in the TeX image (`docs/manual/Dockerfile`, pulled from GHCR or built locally by
`scripts/manual-tex-image.sh`).

The PDF lands in `build/manual/agern-manual-<version>.pdf`, the screenshots in
`build/manual/screenshots/`. `--shots-only` needs no TeX, `--pdf-only` reuses the screenshots,
`--help` explains the rest.

## Features

- **Per-user Claude credentials and the ownership rule.** Each person registers their own Claude
  credential (a `claude setup-token` OAuth token or an Anthropic API key) and their own GitHub
  token, stored encrypted (AES-256-GCM). An agent always runs with the credentials of the person
  who started it; nobody can make an agent run on someone else's account. Only the owner can drive
  a session or run (input, interrupt, approve); admins can stop or cancel but never drive.
- **Mandatory two-factor authentication.** Login is a password (OS account via PAM, LDAP) followed by
  a TOTP code from an authenticator app, enrolled on first login, with single-use recovery codes.
  It cannot be switched off outside the development login mode.
- **GitHub is the source of truth.** Projects and issues come from the organization. You see a
  project only if your own GitHub token can read the repository, and every GitHub call made for you
  uses your token, so GitHub enforces access.
- **Live observation.** Chats and pipeline stages stream live over WebSockets, rendered the way the
  terminal shows them (streamed text, tool calls, cost per turn). Anyone who can read the repository
  can watch; sessions owned by someone else are read-only.
- **Agents can use the factory.** The chat agent gets factory tools over MCP (list and create issues,
  start, approve and cancel runs), and `/factory run|status|approve|cancel|retry` works in the chat.
- **Claude on your own computer.** Create a personal MCP token in Settings and add Agern as an MCP
  server in Claude Code on your laptop: it gets the chat agent's factory tools (issues, runs, releases) in
  one project, acting as you. Tokens are stored hashed, can expire and can be revoked at any time
  ([below](#use-agern-from-claude-code-on-your-computer)).
- **Generated images.** Each person can register an image AI under Settings: OpenAI or Google Gemini
  with their own API key and model, or OpenAI Codex signed in with their own ChatGPT account. When a request or issue asks for an icon, illustration or other graphics,
  the chat agent, spec-writer and builder have them generated on the server with the owner's key; chat
  images can be picked for an issue and are handed to its run, run images show on the run page.
- **Talk to an agent when a run needs a human.** Before approving an escalated run, its owner can ask an
  agent about the run's diff and findings, or ask it for a change, which is pushed and reviewed again by the
  four reviewers before the run can be approved. Talking never approves anything.
- **Retry without losing work.** A failed run can retry just the step that failed (a refused push, a
  pull request, a merge), continue from its commits in a new run that reuses its spec, or start over;
  the sensible choice is preselected with a one-line reason. Builders are warned before the stage time
  limit so they can commit and leave a hand-over note.
- **Build and test sandboxes (optional).** A project describes a container for its builds and tests
  in `.agern/sandbox.yml` — toolchain image, setup script, sidecar services such as PostgreSQL with a
  readiness check, caches, a non-root user, and extra *platform* images to test on. After an admin
  approves the file, each run's builder builds and tests in its own rootless Podman container. Off by
  default; see [`docs/SANDBOXES.md`](docs/SANDBOXES.md) (this repository has its own, `.agern/sandbox.yml`).
- **Deploy targets without handing out keys.** A project lists the machines it runs on (a Raspberry Pi,
  a small server) in `.agern/deploy.yml` with their pinned host keys; an admin approves the file and
  puts the project's public key, generated and held by Agern, on each target. A chat agent asked to
  deploy then runs commands and copies files through Agern's MCP tools — it never sees the key, and
  every command and its output is recorded in the chat. See [`docs/DEPLOY.md`](docs/DEPLOY.md).
- **Sandbox VMs for apps that need a whole machine.** A project that only runs meaningfully with systemd,
  nginx or a native database names one VM in `.agern/sandbox-vm.yml`; after an admin approves it, a
  run's builder deploys its committed head there with the project's Agern-held key and checks it, and
  the owner of a run that waits for a human can try it on the VM from the run page. One run holds the
  VM at a time; a `reset` command runs when it lets go. See [`docs/SANDBOX-VMS.md`](docs/SANDBOX-VMS.md).
- **Native and small.** One self-contained `agern.jar` (server with the frontend embedded), Java 17
  and a natively installed PostgreSQL. No Docker needed for Agern itself.

## Security: read this first

Agern runs AI agents that execute commands on your machine and act on GitHub with your token.
Everyone who has an account on an instance, and every agent, must be trusted with everything on that
instance. Run Agern on a **dedicated machine or VM** that holds nothing else of value, on a trusted
network.

**Who can do what.**

- *Users* log in with a password and a mandatory second factor (TOTP). They see exactly the
  repositories their own GitHub token can read, and can chat, create issues and start runs there.
  Only the owner of a chat, run or release can drive or approve it; others who can see the repository
  watch read-only.
- *Admins* (`FACTORY_ADMINS`) can change global settings, reset a user's 2FA, approve sandbox
  definitions, decide software requests, revoke personal MCP tokens, and stop or cancel other
  people's agents and runs. They cannot read stored credentials or run agents on someone else's account.
- *Agents* act with their owner's GitHub token and Claude credential. They can do whatever that token
  allows, not only what Agern's pipeline does. Issue text, comments and repository content are input
  to agents, so anyone who can write them can influence an agent.
- Credentials are stored encrypted (AES-256-GCM under `FACTORY_MASTER_KEY`) and never returned by the API. An
  agent gets its own owner's Claude credential, and nothing of other users or of the server.

**What runs where.**

- Every agent process (chat, spec-writer, builder, reviewers, approver) runs in a rootless Podman container of
  its own, as another OS user (`agern-runner`) than the server, with Claude Code's permission checks bypassed.
  It sees its own work tree and an empty home, and reaches Agern only through its tools endpoint. Without the
  container nothing starts. This needs the `.deb` package on Debian or Ubuntu
  ([docs/ARCHITECTURE.md §9](docs/ARCHITECTURE.md#9-deployment-and-release), "Isolation").
- The installer and package never run Agern as root and keep the program files read-only to the
  service user; the service user has no sudo and the systemd unit adds hardening
  ([docs/INSTALL-LINUX.md §11](docs/INSTALL-LINUX.md#11-security-boundary)). Never add the service users to
  `sudo` or `docker`.
- Sandboxes are optional and off by default. With them, the builder's builds and tests run in a
  per-run rootless Podman container ([docs/SANDBOXES.md](docs/SANDBOXES.md)). They isolate the
  project's toolchain and sidecar services from the host: only the run's worktree is mounted, no
  credentials are passed in, CPU and memory are limited, the definition must be approved by an admin,
  and the containers are never root or privileged.
- Agents, sandboxes and image builds reach the public internet, but not the host and no private address (your LAN, a
  cloud's metadata service), except what the owner lists in `/etc/agern/runner.env`.
- No agent has the GitHub token. Agern's own git uses it in repositories no agent can write to; agents ask through
  tools for a fetch, and chats for a push of their own branch and a pull request.

**GitHub token.** A classic token needs `repo`, plus `workflow` when runs change files under
`.github/workflows/`. A
fine-grained token works too: resource owner the organization, limited to the repositories Agern
should work on; the organization may have to approve it. Limiting it to selected repositories is the
way to narrow what Agern can touch. What each feature needs (runs, checks before a
merge, re-running checks, releases, new projects), for both kinds of token, and what happens when a
permission is missing: [docs/GITHUB-TOKEN.md](docs/GITHUB-TOKEN.md), also shown in Agern at
`/help/github-token` (linked from Settings › GitHub).

With the token, Agern clones and pushes run branches; opens, edits and merges pull requests;
comments; creates and closes issues; sets and creates labels; and creates and deletes run and
`release/…` branches; and creates repositories when you ask for a new project (it never renames or
deletes them). Agents can do everything the token permits.

**What Agern does without asking, and how to restrict it.**

- A run that passes all four reviewers and whose approver approves is squash-merged into the default
  branch and its issue is closed, with no human involved and without waiting for CI. Escalated runs
  wait for their owner.
- A release builds its issues on `release/<name>` unattended. It reaches the default branch when its
  owner approves it (mode *manual*, the default), or by itself if the owner switched that release to
  *automatic*; an automatic release merges only when it merges cleanly and its checks pass.
- There is no Agern setting in this version that turns the approver's merge off. To restrict it:
  - protect the default branch on GitHub (required reviews or status checks, without bypass for the
    token's user): Agern's merge is then refused and the run waits as "needs human";
  - put issues in a release and keep releases manual, so only an explicit approval reaches the
    default branch;
  - narrow the token (above);
  - cancel a run: its owner or an admin can do so at any time.
- The admin setting "agents may install software" is an instruction to agents, not a technical barrier.

**Personal MCP tokens** ([below](#use-agern-from-claude-code-on-your-computer)).

- Created in Settings › Claude on your computer. One token acts as you in one project with the chat
  agent's factory tools except image generation: reading, creating issues, cancelling runs, and asking for
  approvals, which you confirm in the web UI.
- Only a token created with "May start work" can start runs, message running agents and change what a release
  builds. It can therefore cause merges, from any computer it is copied to. Tokens from before this right
  existed do not have it: create a new one.
- It is shown once and stored only as a hash. It expires after 30 days, 90 days or 1 year; Settings
  shows when it was last used.
- Revoke it in Settings (admins can revoke anyone's under Admin); revocation takes effect at once. A
  token also stops working when you lose access to the repository or your account is closed.
- Treat it like a password: do not commit it or paste it into chats or issues. It is sent as a bearer
  header to `<FACTORY_PUBLIC_URL>/mcp`, and is refused over plain HTTP from another machine.

**Network exposure.**

- Agern is made for a trusted network. Do not expose it to the internet; reach it over a LAN or VPN.
- `FACTORY_PUBLIC_URL` is the one address people use. Mutating API requests and WebSocket
  connections from a browser with any other `Origin` are rejected with 403 (`FACTORY_ALLOWED_ORIGINS`
  adds exceptions), and every mutating request needs a custom header. This stops other web pages
  from acting as you.
- The server itself speaks plain HTTP and refuses logins that did not come over HTTPS, except on the machine
  itself. A reverse proxy goes in front: `sudo agern https setup <hostname>`, or your own
  ([docs/INSTALL-LINUX.md §7](docs/INSTALL-LINUX.md#7-network-firewall-and-tls)).
- `/mcp` is the tool endpoint for agents (over loopback, with per-process tokens) and for personal
  tokens (through the public URL). It ignores cookies, refuses browser requests (any `Origin` header)
  and throttles guessed tokens.

**Sessions, approvals and what is recorded.**

- A login lasts 12 hours without use and 7 days at most. Settings › Sign-in security shows where you are
  signed in and signs any of it out at once.
- Only a computer Agern knows can see, start or change anything as you; a stolen session cookie alone shows nothing. A
  computer becomes known with a code from your authenticator app, at login or when Agern asks for it, and is
  forgotten after 30 days without use and after 90 days in any case. Settings lists them and forgets any at once.
- Approving what an agent asked for, merging protected files, deploy settings, credentials, tokens and
  accounts need a code from your authenticator app from the last ten minutes.
- Secrets Agern knows are taken out of agent output before it is stored or shown. That is a safety net, not a
  boundary: an agent that has a secret can write it in a form nothing recognises.
- Security events are in an append-only audit log (Admin) and in the server log.
- A repository name that comes to belong to another repository on GitHub is blocked until an admin decides
  what happens to the old project's data and deploy access.

To report a vulnerability, see [`SECURITY.md`](SECURITY.md).

## Development

Requires JDK 17, Node.js and Docker (only for a throwaway PostgreSQL).

```sh
docker compose -f docker-compose.dev.yml up -d          # PostgreSQL on localhost:54329

export FACTORY_DB_URL=jdbc:postgresql://localhost:54329/factory
export FACTORY_MASTER_KEY=$(openssl rand -base64 32)    # keep it stable across restarts
export FACTORY_GITHUB_ORG=Egernet-CS
export FACTORY_AUTH=dev FACTORY_DEV_USERS=alice:alice-pw,bob:bob-pw FACTORY_ADMINS=alice
export FACTORY_ALLOWED_ORIGINS=http://localhost:5173
# No GitHub and no tokens spent: an in-memory GitHub org and a stand-in for the claude CLI
export FACTORY_DEV_FAKE_GITHUB=true
export FACTORY_CLAUDE_BIN=$PWD/server/src/test/resources/fake-claude
export FACTORY_DEV_HOST_AGENTS=true                     # agents as child processes, with your rights: development only
./gradlew :server:run                                   # API on :8080

cd web && npm ci && npm run dev                         # UI on http://localhost:5173
```

Log in as `alice` / `alice-pw` (the first login enrols TOTP) and register the GitHub token
`fake-alice` in Settings. The fake GitHub has the repositories `demo-app` and `private-lab`; the fake
Claude answers chats and walks pipeline runs through every stage, with switches in the issue body
for review rounds, escalation and failures — see [`server/README.md`](server/README.md).
`npm run dev:mock` runs the UI against simulated data without any backend.

Tests: `./gradlew build` (the server tests start their own embedded PostgreSQL), and
`npm run typecheck && npm run lint` in `web/`.

End-to-end (browser → real server in fake mode), with the dev PostgreSQL container running:

```sh
cd web && npm run e2e
```

The Playwright suite (`web/e2e/`) builds the server and the frontend, starts Agern on a free port
with a fresh database (dropped afterwards), fake GitHub and fake Claude, and drives login with TOTP,
settings, projects, chat (streaming, tools, interrupt, observing), pipeline runs (fix round,
escalation and approval) and the admin page. `npm run e2e:server` starts the same server by itself
for manual use. Playwright needs its Chromium (`npx playwright install chromium`) or
`CHROMIUM_PATH=<chromium binary>`; `E2E_SCREENSHOTS=<dir>` also captures desktop and phone
screenshots of the main screens. Without the dev container, point the suite at any PostgreSQL with
a `factory`/`factory` superuser: `E2E_PG_CONTAINER_CMD` is the command prefix that runs `psql`
(e.g. `env PGHOST=localhost PGPORT=5432 PGPASSWORD=factory`) and `E2E_DB_HOST`/`E2E_DB_HOST_PORT`
where the server reaches it. CI runs the suite on every pull request and push (job `Web (e2e)` in
`.github/workflows/ci.yml`, against a PostgreSQL service).

Flaky tests: in CI (`CI=true`) a failed test is retried once, by Playwright (`retries`) and by Gradle
(`org.gradle.test-retry`, which retries nothing when more than a handful of tests fail). A test that passes
only on retry leaves the job green but is reported by `scripts/flaky-report.mjs`: under "Flaky tests" in the
job summary, as a notice, and, on `main`, as an issue labelled `flaky` (one per test, with a comment for
each later occurrence). A check that is green after a retry is a passed check for Agern. Locally nothing
is retried.

## Production install

Agern runs directly on one host on your network: **Linux with systemd** or **macOS with launchd**.

**Debian 13 (recommended) or Ubuntu 24.04: use the Debian package** — it brings its dependencies,
upgrades with `apt`/`agern upgrade`, can upgrade itself when idle, and is how a machine that
develops Agern with Agern is set up. Step by step, from an empty VM (Proxmox notes included):
**[docs/INSTALL-LINUX.md](docs/INSTALL-LINUX.md)**. In short:

```sh
sudo apt install postgresql
# download the latest release, check the release key's fingerprint and the signature, then install:
#   docs/INSTALL-LINUX.md, section 3
sudo apt install "./$deb"
sudo agern setup-db                 # role, database, FACTORY_DB_* in /etc/agern/agern.env
sudoedit /etc/agern/agern.env       # FACTORY_GITHUB_ORG, FACTORY_PUBLIC_URL, FACTORY_ADMINS, FACTORY_AUTH
sudo agern doctor && sudo agern start
```

**Other Linux distributions and macOS: the tarball installer** below. It installs the server only: agents run in
containers that the Debian package sets up (another user, systemd units, a firewall rule), so on these systems
**no agent starts**, and Agern says so. The host needs:

- Java 17 or newer
- PostgreSQL 16, installed natively
- `git` on the service's `PATH`
- `curl`, `tar`, `openssl` and `ssh-keygen` (OpenSSH) for the installer

**1. Database.** Create a role and a database (Flyway creates and migrates the schema on startup):

```sh
sudo -u postgres createuser --pwprompt factory
sudo -u postgres createdb --owner=factory factory
```

**2. Install** the latest release (the installer downloads the release tarball and verifies its
signature). It needs the public release key(s) in a root-owned file, whose fingerprint you checked with the
maintainers some other way than GitHub, and `install.sh` itself must match the signed manifest: steps 1–3 of
[docs/INSTALL-LINUX.md §3](docs/INSTALL-LINUX.md#3-install-the-package) show how to check both.

```sh
curl -fsSLO https://github.com/Egernet-CS/agern/releases/latest/download/install.sh
sudo bash install.sh --signers /root/agern-release-signers      # and optionally: --version 1.2.3
```

This creates the unprivileged service user `agern`, installs to `/opt/agern`, links
`/usr/local/bin/agern` (when that directory exists), writes `/etc/agern/agern.env` with a freshly generated
`FACTORY_MASTER_KEY` (not readable by other users, never overwritten by later installs, the key is never printed)
and registers the service (`agern.service`, or `dk.egernet.agern` in `/Library/LaunchDaemons`).
It does not start Agern on a first install.

**3. Configure** `/etc/agern/agern.env`: at least `FACTORY_DB_PASSWORD`, `FACTORY_PUBLIC_URL` (the
URL people type in their browser — requests from other origins are rejected), `FACTORY_GITHUB_ORG`,
`FACTORY_ADMINS` and `FACTORY_AUTH`. **Back up `FACTORY_MASTER_KEY`**: without it every stored
credential and 2FA secret is unreadable.

**4. Check and start:**

```sh
sudo agern doctor     # Java, PostgreSQL login, git, data directory, 2FA not disabled, …
sudo agern start      # waits until /api/health answers
```

| Path | Linux | macOS |
|---|---|---|
| Program | `/opt/agern` (`versions/<v>`, `current`, `previous`) | same |
| Configuration | `/etc/agern/agern.env` (root, `0600`, read by systemd) | `/etc/agern/agern.env` (`agern`, `0600`) |
| Data (workspaces, per-user homes) | `/var/lib/agern` | `/usr/local/var/agern` |
| Logs | journald (`agern logs`) | `/usr/local/var/log/agern/agern.log` |

Notes:

- **`os` login on Linux** checks passwords with PAM. `pam_unix` can only verify *other* users'
  passwords when the service user can read `/etc/shadow` (membership in the `shadow` group). The
  installer does not grant this, because every agent would then be able to read the password
  hashes as well; decide for yourself, or use LDAP (`FACTORY_AUTH=ldap`).
- **Java not on the PATH** (e.g. Homebrew's keg-only `openjdk@17`): set `AGERN_JAVA` in
  `agern.env`. `AGERN_JAVA_OPTS` adds JVM options.
- **Tool locations:** the service gets a fixed `PATH` (shown by the installer); set
  `FACTORY_AGENT_PATH` in `agern.env` to change what the server and its agents see.
- **Without root** — for trying it out, or a host without a service manager — set `AGERN_PREFIX`:
  everything (config, data, logs, pid file) then lives under that directory and `agern start` runs
  the server in the background as you.

## Configuration

All configuration is `FACTORY_*` environment variables, read from `/etc/agern/agern.env` by the
service. Every variable is described in [`docs/ARCHITECTURE.md` §3](docs/ARCHITECTURE.md#3-configuration-environment-variables)
and annotated in [`.env.example`](.env.example). The file is plain `KEY=value` lines (no shell
expansion).

## Use Agern from Claude Code on your computer

Claude Code on your own computer can use Agern's factory tools — list and create issues, start, follow,
approve and cancel runs, message a running builder, plan and approve releases — in one project, as you,
with the same permission rules as the chat agent (no image generation).

1. In Agern, open **Settings › Claude on your computer**, give the token a name (e.g. `laptop`), pick the
   project and an expiry, and click **Create token**.
2. The token is shown **once**, inside a ready-made command. Adjust the server name if you like and copy the
   command into a terminal on your computer:

   ```sh
   claude mcp add --transport http agern-example-agern https://agern.example/mcp \
     --header "Authorization: Bearer agern_pat_…"
   ```

3. Check it with `claude mcp list` (the server should show as connected), then ask Claude, e.g. "list the open
   issues in Agern".

Revoke a token in Settings when you no longer need it (an admin can revoke anyone's under Admin); it stops
working at once. The proxy in front of Agern must pass `POST /mcp` unbuffered
([docs/INSTALL-LINUX.md](docs/INSTALL-LINUX.md), "TLS").
What a token can do and how to handle it: see [Security](#security-read-this-first).

**Several servers and projects.** Each token covers one project on one Agern, so register one MCP server per
project. The suggested names (`agern-<host>-<project>`) differ per instance and project, and each server tells
Claude which Agern and project it acts on, so they can sit side by side — e.g. two projects on
`agern.example` and one on a second instance, `lab`:

```sh
claude mcp add --transport http agern-example-agern https://agern.example/mcp \
  --header "Authorization: Bearer agern_pat_…"
claude mcp add --transport http agern-example-website https://agern.example/mcp \
  --header "Authorization: Bearer agern_pat_…"
claude mcp add --transport http agern-lab-internal-tools https://lab/mcp \
  --header "Authorization: Bearer agern_pat_…"
claude mcp list
```

Every tool description starts with its project and instance (e.g. `[Egernet-CS/website on agern.example]`),
so Claude picks the server whose project you mean. See
[`docs/ARCHITECTURE.md` §7](docs/ARCHITECTURE.md#7-chat-agent--factory-mcp) for how tokens are stored,
checked and throttled.

## Operating

```sh
agern status | start | stop | restart
agern logs [-f] [-n 200]
agern version                 # installed, previous, and what /api/health reports
agern upgrade                 # latest release      — or: agern upgrade 1.2.3
agern rollback                # back to the previous version
agern doctor
# .deb installs also:
agern upgrade --file ./agern_1.2.3_all.deb   # a local file (signed, or with --allow-unsigned)
agern setup-db                # PostgreSQL role and database on the local server
agern auto-upgrade on|off|status   # install new signed releases automatically when no agent is working
```

On `.deb` installs `agern upgrade` verifies the release's signature and the package,
installs it with `apt-get` and keeps the previous package for `agern rollback`; it waits while
runs or agents are active (`--force` overrides). See
[docs/INSTALL-LINUX.md §8](docs/INSTALL-LINUX.md#8-upgrades-rollback-and-automatic-upgrades).
For tarball installs:

`agern upgrade` downloads the release tarball from GitHub Releases, verifies the release's signature and
the tarball (refusing before anything is unpacked), unpacks it next to the
current version, switches `current` (the old one becomes `previous`), restarts and waits until
`/api/health` reports the new version. If it does not, it switches back and restarts the previous
version automatically. Database migrations run on startup; a rollback does not undo them, so
rolling back across a schema change is only safe if the older version tolerates the newer schema.
Unfinished pipeline runs are marked failed when the server restarts (v1).

Releases are signed offline by a maintainer; an installed Agern trusts only the release keys it was
installed with, not GitHub ([docs/INSTALL-LINUX.md §14](docs/INSTALL-LINUX.md#14-release-signatures), also for
installations from before signatures). `SHA256SUMS` only detects broken downloads.

## Releasing

```sh
scripts/release.sh 1.2.0              # or --dry-run first; tags, and GitHub builds a draft
scripts/sign-release.sh --key <key> 1.2.0    # builds agern.jar again, compares, signs the draft; needs Docker
gh release edit v1.2.0 --draft=false         # publish
```

The script checks that the version is semantic, the tree is clean, you are on `main` and level with
`origin/main`, and the tag does not exist; then it creates and pushes the annotated tag `v1.2.0`.
Nothing is built locally. The [release workflow](.github/workflows/release.yml) then runs the
frontend checks and server tests, builds the jar with that version in pinned containers
(`scripts/control-build.sh`), packs it (`scripts/package.sh`, which you can also run locally, then with a jar built
without containers; `--deb` needs `dpkg-deb`) and creates a **draft** GitHub Release with
`agern-1.2.0.tar.gz`, `install.sh`, `agern_1.2.0_all.deb`, `SHA256SUMS` and the manual
`agern-manual-1.2.0.pdf` (not in `SHA256SUMS`). `sign-release.sh` builds the jar again from the tag on
your machine and refuses unless it is the same file, byte for byte
([docs/INSTALL-LINUX.md §14](docs/INSTALL-LINUX.md#signing-a-release-maintainers)). It adds `MANIFEST` and
`MANIFEST.sig`; without them no Agern installs the release. The build fails while
[`packaging/release-signers`](packaging/release-signers) has no key. Versions with a suffix
(`1.3.0-rc.1`) become pre-releases, which `agern upgrade` without a version ignores. Every push to
`main` also publishes a `.deb` and the manual as the rolling pre-release `main-latest`: unsigned, for
testing only, never installed by `agern upgrade`.

## Dependencies

Everything the build downloads is pinned by checksum: Gradle and its wrapper, plugins and libraries
(`gradle/verification-metadata.xml`), npm packages (`web/package-lock.json`; their install scripts do not
run, `web/.npmrc`), the containers of a release build (`scripts/control-build/Dockerfile`) and the actions of the workflows
(by commit). Dependabot proposes updates (`.github/dependabot.yml`).

After a change to a Gradle dependency the build fails with "Dependency verification failed" until the new checksums are
added. An empty Gradle home, because Gradle does not list what it already knows:

```sh
GRADLE_USER_HOME=$(mktemp -d) ./gradlew --write-verification-metadata sha256 build shadowJar installDist -x test
git diff gradle/verification-metadata.xml     # only what you meant to change? Remove the versions no longer used
```

## Repository

```
server/      Kotlin + Ktor backend          web/        React + TypeScript frontend
packaging/   installer, agern CLI, service units, deb/ (Debian package)
scripts/     release.sh, sign-release.sh, control-build.sh (agern.jar in pinned containers), package.sh, main-version.sh, manual.sh (builds the manual), manual-tex-image.sh (its TeX image),
             flaky-report.mjs (flaky tests in CI)
docs/        architecture and API contract, INSTALL-LINUX.md, SANDBOXES.md, DEPLOY.md and SANDBOX-VMS.md (for project authors),
             FLOWS.md (the flow definition format),
             manual/ (the getting-started manual, LaTeX)
art/         Blender sources of the artwork
```

## License

Copyright 2026 Egernet.

Agern is licensed under the Apache License, Version 2.0 — see [LICENSE](LICENSE) and
[NOTICE](NOTICE). Unless you explicitly state otherwise, any contribution you intentionally submit
for inclusion in Agern is licensed under the same terms, without any additional terms or conditions.

Not covered by this license: third-party libraries and the bundled fonts (JetBrains Mono and
Hanken Grotesk, SIL Open Font License 1.1) keep their own licenses, and the music in
`docs/media/agern-concept.mp4` ("Technology" by Eliveta) is used under the Pixabay Content License
and may not be extracted or redistributed on its own.
