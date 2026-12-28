---
state: implemented
needs:
  - skill-schemas-and-json-schema-export
touches:
  - src/agent_skills_citena/profiles.clj
  - test/agent_skills_citena/profiles_test.clj
---

# Model-tier profile pruning

## Observed state

No profile fidelity resolution, `cue` IR pre-pass, or `citena.api` `:node-classifier` function exists to compile model-tiered skill profiles (`frontier`, `small`, `legacy`) and the `complete` human handbook from a single source tree.

## Desired state

- `src/agent_skills_citena/profiles.clj` implements the pure, data-driven 3-level fidelity ladder (`full | cue | omit`) wired into `citena` `3ed00fc`:
  - **Built-in tiers and `complete` handbook:** reads default profile definitions (`frontier`, `small`, `legacy`) from `resources/agent_skills_citena/defaults.yaml`, supports project-defined custom profiles without code changes, and provides a built-in non-pruning `complete` handbook view that renders the entire positive engineering concept at `full` fidelity (including `model_absorbed` concepts and full explanations of `linter_rule` concepts, excluding only `rejected`/`superseded`).
  - **Per-node `cue`, `profile_modes`, and `model_absorbed: true`:** evaluates optional per-node `profile_modes` (`{profile -> full | cue | omit}`, defaulting to `full` everywhere when omitted for zero authoring ceremony), optional per-node `cue` (terse one-line reminder; Malli validation fails if `cue` mode is selected on a node without a `cue` string), and `model_absorbed: true` (endorsed `disposition: included` knowledge explicitly omitted from all AI profiles `frontier`, `small`, `legacy` while preserving `citations`, `traces_to`, and maintainer rationale, distinct from `disposition: rejected | superseded`).
  - **Strict validation and subtree inheritance:** rejects unknown profile names strictly against declared `profile_defs` and enforces top-down subtree inheritance (setting a parent section to `omit` omits its entire subtree).
  - **Implementation seam with `citena` `3ed00fc`:** applies `cue` body substitution in a pure pre-pass over the IR (swapping `:body` → `:cue` for `cue`-mode nodes before `citena.api/compose` runs `{{ref:id}}` interpolation and heading rebasing) while returning a pure `:node-classifier` function `(fn [node ctx] {:disposition :included|:omitted :reason {:audience :maintainer :text str}})` (or `nil` to retain existing disposition) to handle `omit` and `model_absorbed` nodes so `citena.emit.markdown` omits the prose and collapses empty parent headings while `rationale.md` and `provenance.json` retain full provenance.
  - **Profile Coverage Matrix data:** computes per-rule coverage rows across `complete`, `legacy`, `small`, `frontier`, and `linters` (`full` / `cue` / `linter` / `omit (absorbed)` / `rejected`) for emission in `rationale.md` (and optionally `handbook.md`).
- `test/agent_skills_citena/profiles_test.clj` verifies `frontier`, `small`, `legacy`, and `complete` compilation from one shared tree, `cue` substitution before `{{ref:id}}` interpolation, missing-`cue` and unknown-profile validation errors, `model_absorbed: true` separation from `rejected`/`superseded`, top-down subtree inheritance, empty-heading collapse via `citena.api`, Profile Coverage Matrix accuracy, and zero lost provenance entries.

## Transition

- Implement `src/agent_skills_citena/profiles.clj` with the pure `cue` IR pre-pass, `:node-classifier` generator, `complete` handbook mode, and Profile Coverage Matrix builder compatible with `citena.api/compose` and `citena.api/build` (`3ed00fc`).
- Add unit and property tests in `test/agent_skills_citena/profiles_test.clj` covering all 3 fidelity levels (`full | cue | omit`), `model_absorbed`, custom profiles, validation failures, and structured omission rationale retention.
