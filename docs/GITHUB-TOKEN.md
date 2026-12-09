<!-- Generated from web/src/lib/githubTokenHelp.ts; do not edit by hand. Regenerate with `npm run docs:github-token` in web/. -->

# GitHub token permissions

Agern acts on GitHub with your own personal access token: it lists the repositories you see, and your runs, chats and releases push, open pull requests and comment with it. Below is what the token needs for each feature.

The same content is shown in Agern at `/help/github-token` (linked from Settings › GitHub), which also marks what a classic token already covers.

## A token for everything

*In Agern: `/help/github-token#summary`*

**Classic token:** `repo`, `workflow`, `read:org` (recommended). [Create a classic token on GitHub](https://github.com/settings/tokens/new?scopes=repo,workflow,read:org&description=Agern)

**Fine-grained token:**

- Resource owner: the organization.
- Repository access: **All repositories** (needed only for **New project**; otherwise the selected repositories Agern should work on).
- Repository permissions: **Contents**: read & write, **Issues**: read & write, **Pull requests**: read & write, **Workflows**: read & write, **Actions**: read & write, **Commit statuses**: read, **Administration**: read & write (New project only), **Metadata**: read (GitHub adds it).
- Organization permissions: none.

[Create a fine-grained token on GitHub](https://github.com/settings/personal-access-tokens/new)

The organization may have to approve a fine-grained token, or you may have to authorise a classic token for its single sign-on (SSO). An agent can do everything the token allows, so limiting a fine-grained token to selected repositories is the way to narrow what Agern and its agents can touch.

## Seeing projects in the organization

*In Agern: `/help/github-token#projects`*

Agern lists the repositories of the organization that your token can see as projects; private repositories only when the token may read them.

- **Classic:** `repo`; recommended: `read:org`. Agern itself does not need `read:org`; the `gh` CLI the agents use expects it.
- **Fine-grained:** Repository permissions: **Metadata**: read. Organization permissions: none. Resource owner: the organization; repository access: the repositories Agern should show.
- **If missing:** Only public repositories, or none, are listed: the Projects page says "Only public repositories are listed." or "No repositories are listed.", and Settings warns "This token can only see public repositories and cannot push".

## Chat, issues and labels

*In Agern: `/help/github-token#chat`*

The chat agent reads the project’s code and creates, comments on and labels issues; a workspace project also creates its member labels.

- **Classic:** `repo`.
- **Fine-grained:** Repository permissions: **Contents**: read, **Issues**: read & write, **Metadata**: read. Organization permissions: none.
- **If missing:** The chat agent cannot read the code or create, comment on or label issues; GitHub’s refusal is shown in the chat. Creating a workspace’s member labels fails with `labels_forbidden` ("Your GitHub token cannot create labels in …").

## Runs: branches and pull requests

*In Agern: `/help/github-token#runs`*

A run writes a spec, builds on its own branch, opens a pull request, gets it reviewed and merges it; Agern comments on the issue and the pull request and creates and deletes the run’s branches.

- **Classic:** `repo`.
- **Fine-grained:** Repository permissions: **Contents**: read & write, **Issues**: read & write, **Pull requests**: read & write, **Metadata**: read. Organization permissions: none. Requesting team reviewers (merge policy) may additionally need the organization permission **Members**: read; this is not verified.
- **If missing:** The run fails at its push step, or when it opens or merges the pull request, with GitHub’s refusal as the reason.

## Review runs: pull requests opened by a person

*In Agern: `/help/github-token#review-runs`*

A review run reads a pull request someone opened on GitHub, fetches its head commit, reads the issue it links, gets it reviewed and merges it; Agern comments on and labels only the pull request and never pushes to it.

- **Classic:** `repo`.
- **Fine-grained:** Repository permissions: **Contents**: read & write, **Issues**: read, **Pull requests**: read & write, **Metadata**: read. Organization permissions: none. The same as a run’s reviews and merge, plus reading pull requests: **Contents** to fetch the pull request’s head and merge it, **Issues**: read for the issue it links. The merge also needs the permissions for checks before a merge.
- **If missing:** Starting the review run fails with GitHub’s refusal (or `Pull request #… not found` when the token cannot read it); without write access, commenting on or merging the pull request is refused by GitHub, and the run shows the refusal.

## Changing `.github/workflows/*`

*In Agern: `/help/github-token#workflows`*

Only needed when a run (or a release) changes files under `.github/workflows/`: GitHub accepts such a push only from a token that may change workflows.

- **Classic:** `repo` + `workflow`.
- **Fine-grained:** Repository permissions: **Workflows**: read & write. Organization permissions: none. In addition to the permissions for runs.
- **If missing:** GitHub refuses the push, and the run fails at its push step.

## Checks before a merge

*In Agern: `/help/github-token#checks`*

Before it merges a pull request (of a run, or of a release that is released automatically), Agern reads the commit statuses, check runs and GitHub Actions workflow runs of its head commit.

- **Classic:** `repo`.
- **Fine-grained:** Repository permissions: **Commit statuses**: read, **Actions**: read. Organization permissions: none. Fine-grained tokens have no Checks permission, so Agern reads the GitHub Actions jobs instead; checks reported only by other check apps are not seen.
- **If missing:** The run needs a human: "Could not read the checks of …". An automatic release shows "Could not read the checks: … It is not released automatically until they can be read."

## Re-running failed checks

*In Agern: `/help/github-token#rerun-checks`*

When checks were cancelled or failed for an infrastructure reason, Agern reads their jobs and logs and re-runs them once (project setting "Re-run failed checks").

- **Classic:** `repo`.
- **Fine-grained:** Repository permissions: **Actions**: read & write. Organization permissions: none.
- **If missing:** The checks are not re-run, and the run needs a human with "Agern could not re-run them (…)".

## Releases: branches, tags and GitHub releases

*In Agern: `/help/github-token#releases`*

A release creates its `release/…` branch, opens and merges its pull request, closes the released issues and, when the project asks for it, creates a tag and a GitHub release.

- **Classic:** `repo`. Plus `workflow` when the release contains changes to workflow files.
- **Fine-grained:** Repository permissions: **Contents**: read & write, **Issues**: read & write, **Pull requests**: read & write, **Metadata**: read. Organization permissions: none. An automatic release also needs the permissions for checks before a merge.
- **If missing:** "Your GitHub token cannot create branches in …" (`github_push_denied`); the release page shows "The tag … could not be created: …" or "The GitHub release for … could not be created: …".

## Creating a new project

*In Agern: `/help/github-token#new-project`*

**New project** creates a repository in the organization with your token, empty or from a template repository.

- **Classic:** `repo`. `public_repo` is enough for a public repository.
- **Fine-grained:** Repository permissions: **Administration**: read & write. Organization permissions: none. Resource owner: the organization; repository access: **All repositories**. Creating from a template may additionally need **Contents**: read on the template; this is not verified.
- **If missing:** `github_scope_missing` ("Your GitHub token lacks the `repo` scope …") or `repo_create_forbidden` ("GitHub did not let you create a repository in …"). With either kind of token the organization must allow members to create repositories (Organization settings › Member privileges › Repository creation), a template must be readable by the token, and `visibility_not_allowed` means the organization forbids the chosen visibility.
