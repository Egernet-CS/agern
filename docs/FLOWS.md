# Flow definitions: the format (version 1)

A *flow* describes how Agern takes an issue from spec to merged pull request: which roles work on it, in which order,
and who checks what. A flow definition is a JSON document in the format below. There is one parser and validator for it
(`dk.egernet.factory.flow.FlowDefinitions`) and a [JSON Schema](#json-schema).

> **Custom flows do not run yet.** Agern can store them, but nothing serves or runs them: every run uses the built-in
> pipeline ([ARCHITECTURE.md §6](ARCHITECTURE.md#6-the-pipeline), "Flow definitions"). Where this page says what a step
> does when it runs, it says what the engine must do.

## Example: `standard`

The built-in definition (`server/src/main/resources/flows/standard.json`), which describes today's pipeline:

```json
{
  "formatVersion": 1,
  "onSuccess": "merge",
  "steps": [
    { "id": "spec",    "kind": "agent",    "role": "spec-writer", "title": "Write spec",
      "description": "Read the issue and the repo and write a short spec.", "postAsComment": true },
    { "id": "build",   "kind": "agent",    "role": "builder", "title": "Build",
      "description": "Implement the spec on the run branch.", "inputs": ["spec"] },
    { "id": "review",  "kind": "review",   "roles": ["security", "ux", "ui-design", "code"],
      "title": "Review", "inputs": ["spec", "build"],
      "onChanges": { "fixStep": "build", "maxRounds": "user" } },
    { "id": "approve", "kind": "approval", "role": "approver", "title": "Approve", "inputs": ["spec", "review"] }
  ]
}
```

## Fields

A field that is not listed for its object is an error. An explicit `null` is a wrong type, also for optional fields.
Lengths are counted in Unicode code points. An integer is a JSON number with an integral value: `1.0` equals `1`, while
`"1"`, `1.5` and `true` are wrong types.

### Top level

| Field | Required | Value |
|---|---|---|
| `formatVersion` | yes | the integer `1` |
| `onSuccess` | yes | `merge` or `open-pr` |
| `steps` | yes | array of 1 to 20 steps, in the order they run |

`onSuccess` says what happens when every step succeeded:

- `merge`: merge the pull request. This always goes through the project's merge policy
  ([ARCHITECTURE.md §6 "Merge policy"](ARCHITECTURE.md#merge-policy)) and the checks gate
  (["Checks before a merge"](ARCHITECTURE.md#checks-before-a-merge)), never around them.
- `open-pr`: stop with the pull request open.

### Every step

| Field | Required | Value |
|---|---|---|
| `id` | yes | `^[a-z][a-z0-9-]{0,40}$`, unique in the flow |
| `kind` | yes | `agent`, `review`, `approval` or `human` |
| `title` | yes | not blank, at most 80 characters, no control characters or line breaks |
| `description` | no | at most 2000 characters, no `\u0000` |

### By kind

| Kind | Required | Optional |
|---|---|---|
| `agent` | `role` | `inputs`, `postAsComment` (boolean, default `false`) |
| `review` | `roles` (1 to 8 role keys, none twice) | `inputs`, `onChanges` |
| `approval` | `role` | `inputs` |
| `human` | none | none |

- **`agent`**: one role does work. Its output is available to later steps through `inputs`; with `postAsComment` it is
  also posted as a comment on the issue. A role with `write` access commits on the run branch; such a step is a *write
  step*.
- **`review`**: the roles run in parallel, and each answers `PASS` or `CHANGES`.
- **`approval`**: the role answers `APPROVE` or `ESCALATE`.
- **`human`**: waits for the run owner. It has no output.

The answers of `review` and `approval` steps are the existing structured verdicts
([ARCHITECTURE.md §6 "Verdicts"](ARCHITECTURE.md#verdicts)); the format defines no schemas of its own.

`inputs` is an array of step ids, none twice: the earlier steps whose output this step gets. Without it the step gets
none.

`onChanges` says what a review step does when a role answers `CHANGES`. It has exactly two fields, both required:

| Field | Value |
|---|---|
| `fixStep` | the id of an earlier write step, which is resumed with the findings |
| `maxRounds` | an integer from 0 to 10, or `"user"` |

`"user"` is the run's own `maxRounds`. A number is capped by the admin's `maxFixRounds` when the run uses it; the
validator does not apply that cap. Without `onChanges` there are no fix rounds: `CHANGES` leads to `needs_human`, as
with `maxRounds: 0`.

## Rules across steps

1. Every role exists. A role key has the same form as a step id.
2. The role of an `agent` step has output `text`, the roles of a `review` step `review`, and the role of an `approval`
   step `approval`.
3. The roles of `review` and `approval` steps have `read_only` access: a reviewer that commits would change what was
   reviewed.
4. Each entry of `inputs` names an earlier step that has an output, so not a `human` step.
5. `fixStep` names an earlier write step.
6. There is at least one write step.
7. No `review` or `approval` step comes before the first write step. `human` steps and `agent` steps with a read-only
   role may.

The built-in roles:

| Role | Access | Output |
|---|---|---|
| `spec-writer` | `read_only` | `text` |
| `builder` | `write` | `text` |
| `security`, `ux`, `ui-design`, `code` | `read_only` | `review` |
| `approver` | `read_only` | `approval` |

## Errors

The validator returns every problem, not only the first, each as `{ path, message }`:

```json
[
  { "path": "formatVersion", "message": "Unsupported format version `2`; must be the integer 1" },
  { "path": "steps[0].title", "message": "Required; must be a string of 1 to 80 characters" },
  { "path": "steps[2].roles[1]", "message": "Unknown role `foo`" },
  { "path": "steps[2].onChanges.fixStep", "message": "Must name an earlier step; `build` comes later" }
]
```

- A missing or unknown field is reported at its own path, a duplicate id at the later step's `id`, a missing write step
  at `steps`, and a `review` or `approval` step that comes too early at the step (`steps[0]`).
- The order is stable: top-level fields, then the steps in order, then the missing write step.
- Text that is not JSON, is nested too deeply or is larger than 256 KiB (UTF-8), and JSON that is not an object, give a
  single error with the path `""`.
- One mistake is reported once. A step whose kind or role is missing or unknown counts as a possible write step,
  references find a step by its `id` even when that id breaks the rule, and a step of unknown kind is only checked for
  the common fields and for fields that no kind has.
- Text from the definition is cut to 80 characters in messages and paths.

## JSON Schema

`server/src/main/resources/flows/flow.schema.json` (draft 2020-12) describes the structure: fields, types, patterns and
limits. Every definition the validator accepts passes the schema, but not the other way round. Only the validator
checks:

- that step ids are unique
- the [rules across steps](#rules-across-steps): roles, `inputs`, `fixStep` and write steps
- titles that are blank but contain other white space than ordinary spaces
- the size of the text
