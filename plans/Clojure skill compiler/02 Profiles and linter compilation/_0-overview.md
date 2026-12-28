---
state: implemented
needs:
  - model-tier-profile-pruning
  - linter-rule-leaves-and-fragment-projectors
  - skill-frontmatter-and-multi-output-emitter
---

# Profiles and linter compilation

## Observed state

No model-tier `:node-classifier` predicates, `linter_rule` `:leaf-handlers`, linter-fragment `:projectors`, or `:primary-output` `SKILL.md` frontmatter emitters exist in `src/agent_skills_citena/`.

## Non-goals

- Reimplementing Markdown AST heading rebasing, recursive empty-parent heading collapsing, `rationale.md` rendering, or `provenance.json` serialization is out of scope; this domain injects skill-specific `:leaf-handlers`, `:node-classifier`, `:primary-output`, and `:projectors` into `citena.api` (`3ed00fc`).
- Running linters, invoking external tools during pure compilation, or implementing a full multi-stage check-policy composer (`norma`) is out of scope; execution belongs in Nix `checks.<system>` and consumer repo hooks (Domain `04`), while this domain exports neutral `check-fragments.json` and accepts optional `--enforcement` for `norma`.

## Rabbit holes

> [!WARNING]
> Never emit cryptic raw linter codes (`SIM108`, `D100`, `SC2086`) into `SKILL.md` when `skill_projection` is `omit` or `agent_reason`; only emit self-explanatory rule identifiers when an author explicitly selects `rule_name`.

- Do not hardcode separate rule files per model tier; compile `frontier`, `small`, `legacy`, and the non-pruning `complete` handbook from one source tree via `agent-skills-citena.profiles`'s pure `cue` pre-pass and `citena.api`'s `:node-classifier` seam so pruned and `model_absorbed` rules remain visible in `rationale.md`, `provenance.json`, and `handbook.md` with structured `{:audience :maintainer :text ...}` rationale.
- Do not concatenate linter config fragments with fragile ad-hoc string templates or emit executable `.nix` code when pure-data TOML, JSON, EDN, INI, and flags emitters can merge and sort keys deterministically.

## Subsystem contract

`02 Profiles and linter compilation` wires pure skill-domain plugins into `citena.api` (`3ed00fc`: `:leaf-handlers`, `:node-classifier`, `:primary-output`, `:projectors`) to compile a single Hybrid B skill source tree into model-calibrated `SKILL.md` outputs (`full | cue | omit`), a non-pruning `complete` human `handbook.md`, composable linter config fragments plus neutral `check-fragments.json` (`norma` seam), `rationale.md` (with Profile Coverage Matrix), and `provenance.json`.

## Desired state

- Pure 3-level fidelity resolution (`full | cue | omit`) via `profile_modes`, per-node `cue`, and `model_absorbed: true` runs a pure IR pre-pass (swapping `:body` → `:cue` before `citena.api/compose` runs `{{ref:id}}` interpolation and heading rebasing) paired with `:node-classifier` `omit` dispositions and structured maintainer omission rationale across `frontier`, `small`, `legacy`, custom profiles, and the non-pruning `complete` handbook.
- Pure `linter_rule` `:leaf-handlers` emit strictly pure-data, mergeable linter config fragments (`ruff`, `shellcheck`, `clippy`, `clj-kondo`, `statix`, plus caller-registered typed targets via `opts`) alongside neutral `check-fragments.json` (and optional `--enforcement` input for `norma`), using `citena` `3ed00fc`'s shipped `:render-markdown` seam (returning `nil`/blank suppresses all prose and collapses empty parent headings; non-nil skips duplicate `agent`-reason appending).
- `SKILL.md` frontmatter generation composes cleanly with `citena.api`'s `:primary-output` (for single-profile builds) and multi-profile orchestration (`citena.api/compose` per profile plus `complete` `handbook.md` and one unpruned `:emit-primary? false` `citena.api/build` pass for shared `provenance.json` and matrix `rationale.md` with Profile Coverage Matrix) so repeated builds produce byte-identical multi-output maps `{relative-path -> utf8-content}` with zero disk I/O.

### Check

- Kaocha unit and `test.check` property tests verify 3-level fidelity (`full | cue | omit`), `model_absorbed` handling, `complete` `handbook.md` and Profile Coverage Matrix rendering, recursive empty-parent heading collapse when `:render-markdown` returns `nil`, deterministic linter-fragment and `check-fragments.json` emission (with and without `--enforcement`), and zero leakage of `maintainer` reasons, `handbook.md`, or cryptic linter codes into `SKILL.md`.
