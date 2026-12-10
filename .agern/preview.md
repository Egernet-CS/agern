# Previewing Agern's UI for review

Read by Agern's ux and ui-design reviewers before they run the app (docs/ARCHITECTURE.md §6 "Screenshots").

The web frontend has a **mock mode**: it runs entirely in the browser against simulated data, so it
needs no server, no database, no GitHub and no login.

```sh
cd web
npm ci
PORT=$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1])')
npm run dev:mock -- --host 127.0.0.1 --port "$PORT" --strictPort > /tmp/agern-preview-$PORT.log 2>&1 &
```

Wait until `http://127.0.0.1:$PORT/` answers (a few seconds), then take screenshots. Stop the dev server
(`kill %1`, or the PID of `vite`) when you are done.

- Never use port 8080 or start `./gradlew :server:run`: that is where a real Agern listens.
- You are logged in as `alice` (an admin) by default. Scenarios via `?mock=<name>`, remembered per tab:
  `default`, `fresh` (new user, nothing set up), `noclaude`, `observer` (logged in as `bob`),
  `loggedout` (the login page: a known user such as `alice`, any password, any six-digit code but
  `000000`), `nosandbox`,
  `usage-none`, `usage-high`, `usage-limit`, `upgrade-failed`, `upgrade-none`, `parallel-releases`.
- Releases building at once (issue #202): `?mock=parallel-releases` is `default` plus: `web-shop` builds up to 2
  releases at once (⚙ popover on `/p/web-shop`: "Releases building at once: 2", with "Change" and its dialog for
  `alice`); a second building release `checkout` (bob's) whose specs name two files that release `1.3`'s specs name
  too; and a release `pickup` paused by alice (held: it uses no building slot). The release page of `1.3` shows
  "Also building in this project (2 of 2 building slots in use)" with `pickup` and `checkout`, and the warning
  "Release "checkout" names the same files". In `default` (limit 1) the same page has no such section, and starting
  the planned release `1.4` of `web-shop` is refused with "This project builds at most 1 release at once, and 1 is in
  progress: "1.3" (building; 1 held). …". As `?mock=observer` the row has no "Change".
- Automatic upgrades: `/admin` has the "Upgrades" card first. `default`: version 0.1.1 is available
  and waits for one run and two agents; `upgrade-failed`: the upgrade to 0.1.1 failed (error notice)
  and release `1.3` of `web-shop` is paused for it (the notice links to it; its release page shows the
  `upgrade` pause line with Resume and Cancel); `upgrade-none`: up to date; `fresh`: no check has
  reported (state unknown, with `sudo agern auto-upgrade on`).
- Useful pages: `/` (projects), `/p/web-shop` (a project with issues and runs), `/agents`
  (live agents; click a run to open its run page), `/settings`, `/admin`. A merged run with the
  warning "UI change reviewed without screenshots" is in `/p/design-system` (issue #12).
  Before/after screenshot pairs: the release `1.2` of `web-shop` (`/p/web-shop`, Releases) has issue #62
  "Receipt page shows prices without VAT", a UI bug; its row has a "screenshots" link to the run page's
  "Screenshots" section (one pair with round tabs "build" and "fix round 1", plus "Other screenshots"), and
  the run's ux stage shows the pair in its stage detail. Runs with only plain screenshots (e.g. issue #61
  of the same release) show just the closed "Other screenshots"; runs without screenshots (e.g. issue #12
  in `/p/design-system`) show no section.
  Partial deliveries are in `/p/web-shop`: issue #70 has a `needs_human` partial run (the approver
  escalated; its delivery plan, "Mark as complete", "Merge & close issue"), issue #71 a merged one
  that left its issue open. Any other `needs_human` run (e.g. `/p/billing-service`, issue #17) shows
  "Merging closes issue #N." with "Mark as partial delivery" and "Merge & keep issue open".
  A workspace project (several repositories side by side) is `/p/shop-workspace`: its members are in
  the "agents & runs" pane, its issues show their member, and issue #5 has a merged workspace run.
  As `observer` (bob) the member `ios` is marked "no access".
  Issue #6's run there (`needs_human`) merges into the long branch `release/2026.12-payments-hotfix`:
  its merge node cuts the target line in the middle with "…".
  Failed checks: in `/p/web-shop`, issue #76 "Invoice PDF cuts off long product names" has a `needs_human`
  run whose merge was blocked by failed checks; its "Needs a human" banner names the check
  "Manual (screenshots and PDF)" as a link, without the backslashes of the Markdown escapes.
  Checks Agern re-ran (cancelled, infrastructure) are in `/p/web-shop`: issue #80 "Print-friendly order
  confirmation" waits for a re-run check (the "Checks re-run by Agern" note), issue #81 "Discount code field
  ignores lower case" needs a human for failed checks while Agern keeps watching its commit, and issue #82
  "Lazy-load the product gallery" needs a human while its checks run again on GitHub ("Waiting: checks were
  re-run on GitHub").
- Review runs (a run that reviews and merges a pull request a person opened on GitHub): `/p/web-shop`, "Runs",
  has two, named "Review of PR #<n> <title>" with "by @<author>": "Review of PR #124 Remember the chosen currency
  across visits" (`changes requested`: the code reviewer asked for changes with two findings; approver, merge and
  needs-human skipped; the "Changes requested:" banner) and "Review of PR #118 Show delivery estimates on the product
  page" (`merged`). On their run pages the spec-writer and builder nodes read "skipped (external pull request)", and the
  first node (`PR #<n>`) opens the pull request detail. In a chat, `/factory review 131` starts a new one (PR #131 is
  open; `/factory review 124` works too, as its earlier run has ended). In `window.__agernMock.runs('web-shop')` they
  have `kind: 'review'`, `issueNumber: 0` and their `prNumber`.
- External pull requests in a release: `/p/web-shop`, release "1.3" (building, started by alice). Its build order
  ends with two pull items, "PR #145 Keep the basket when logging in" (`waiting`) and "PR #141 Translate the checkout
  into Swedish" (a draft: `waiting: draft`). The section "Pull requests from outside Agern" below the order lists the
  open ones: #140 (reviewable, checks passed, "Review" and "Add to release order"), #141 (draft: "Review" disabled with
  the reason, `in release order`), #142 (from the fork `outside-dev/web-shop`, checks failed, "Review" disabled) and
  #145 (`in release order`); the closed "Merged and closed · 2" group holds #143 (merged, with its merged review run)
  and #144 (closed). As `?mock=observer` (bob) there is no "Add to release order" and no order actions. A pull request
  whose title contains `fake:changes` is held at its turn with "changes requested".
- Sandboxes: `web-shop` has an approved sandbox. Its merged run of issue #47 shows "review sandbox ✓"
  in the run page's sandbox line; the `ux` stage's transcript has a command block with the `review`
  chip (the app started in the read-only review sandbox). `/p/web-shop/sandbox` shows the build row
  "in the sandbox"; every `web-shop` run with a builder has the "N sandbox commands" disclosure below
  its sandbox line (e.g. issue #47's run, from `/p/web-shop`).
  `ios-companion` builds on the host (`build: host`): `/p/ios-companion/sandbox` shows the build row
  "on the host". From `/p/ios-companion`, the merged run of issue #9 shows "build on host" and
  "sandbox not used"; the merged run of issue #8 shows "build on host" and the "sandbox used for
  2 commands" disclosure (open it to see the commands). `/p/data-pipeline/sandbox` is pending with
  `build: host`: as an admin (`alice`), "Approve…" opens the dialog with the build-mode sentence.
- The app is a single-page app: with Chromium's `--screenshot`, pass `--virtual-time-budget=8000`,
  or the page is captured before it renders. With Playwright, wait for `networkidle` and a selector.
- There is one (dark) theme. Check narrow layouts at 390 px width.
- `web/scripts/screenshots.mjs` is a Playwright tour of the mock app that shows how to reach most screens. It finds run and release ids through `window.__agernMock` (mock mode only), because they are random per page load.
