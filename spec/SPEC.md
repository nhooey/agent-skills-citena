# agent-skills-citena specification

This document defines the language-agnostic skill manifest, linter-fragment compiler, fidelity ladder, ablation ledger, and offline CLI contract for `agent-skills-citena`.
It layers skill-specific semantics on top of `citena`'s `spec/SPEC.md`.
All UTF-8 decoding, byte indexing, AST container slicing, RFC 8785 JCS canonical JSON, 4-state plus `unanchored` drift classification, `watch` gap detection, `citena.privacy` redaction, and `synth.lock.json` verification rules are inherited verbatim from `citena`.
Any compliant implementation must produce byte-for-byte identical outputs across `spec/fixtures/` and conform to the offline Draft 2020-12 JSON Schemas exported by `agent-skills-citena schema export` (published as `packages.<system>.schemas`).

## Hybrid B skill manifest (`skill.yaml`)

A skill project declares a Hybrid B manifest in `skill.yaml` (or `skill.yml` / `skill.json`) combining a skill-specific outer envelope with a standard `citena` IR document body.

### Outer envelope fields

| Field | Required | Contract |
| --- | --- | --- |
| `schema_version` | Yes | Must equal `1` |
| `frontmatter` | Yes | Closed map with `name`, `description`, and optional `tags` and `applies_to` |
| `profile_defs` | Yes | Map from non-empty profile name to `{description?, default_mode?, model_tier?}` |
| `hook_triggers` | No | Vector of allowlisted linter target names (`ruff`, `shellcheck`, `clippy`, `clj-kondo`, `statix`, `golangci-lint`) |

The outer envelope (`frontmatter`, `profile_defs`, `hook_triggers`) is stripped before handing the inner IR document (`id`, `title`, `description`, `tags`, `citations`, `extensions`, `nodes`) to `citena.api`.

### Skill-layer IR node extensions

Every IR node accepts three skill-layer extension keys registered via `citena`'s `:extension-keys` seam:

- **`cue`:** concise reminder text rendered when the node resolves to `cue` fidelity.
- **`profile_modes`:** map from declared profile name to `full`, `cue`, or `omit`.
- **`model_absorbed`:** boolean marking foundational concepts that frontier and smaller models already know without prompt reminder.

Closed Draft 2020-12 JSON Schemas are exported for `ablation-details`, `check-fragments`, `effective-enforcement`, `linter-rule`, and `skill`.

## `linter_rule` leaf nodes and `skill_projection`

`linter_rule` is a custom IR leaf node registered via `citena`'s `:leaf-handlers` seam for rules enforced by deterministic linters.

### Phase 1 target allowlist and emitted files

| Target | Fragment fields | Emitted files under `linters/` |
| --- | --- | --- |
| `ruff` | `select`, `ignore`, `per_file_ignores`, `options` | `ruff.toml` |
| `shellcheck` | `enable`, `disable`, `severity`, `shell`, `external_sources` | `.shellcheckrc`, `shellcheck.flags` |
| `clippy` | `lint_levels`, `config` | `clippy-lints.toml`, `clippy.flags`, `clippy.toml` (when `config` is non-empty) |
| `clj-kondo` | `linters`, `config` | `clj-kondo.edn` |
| `statix` | `disabled`, `ignore` | `statix.toml` |
| `golangci-lint` | `default`, `enable`, `disable`, `settings`, `exclusions_presets`, `formatters_enable`, `formatters_settings` | `.golangci.yaml` |

Every `linter_rule` node declares `id`, `target`, `rule`, and target-typed `fragment`, plus optional `cost_class` (`fast | medium | slow`, default `fast`), `scope` (`file | project | workspace | diff`, default `file`), `autofixable` (default `false`), and `skill_projection` (`omit | rule_name | agent_reason`, shipped default `omit`).

### `skill_projection` rules

Each active `linter_rule` projects into `SKILL.md` according to its effective `skill_projection`:

- **`omit`:** emits no Markdown into `SKILL.md`; when every child of an enclosing `section` projects to nothing, the empty heading collapses recursively.
- **`rule_name`:** emits a single compact bullet `- \`<rule>\``.
- **`agent_reason`:** emits each `:agent`-audience reason as `- <text>`; declaring `skill_projection: agent_reason` without at least one `:agent` reason fails closed with `linters/missing-agent-reason`.

### Conflict detection and `hook_triggers`

- Merging two active `linter_rule` nodes with the same `(target, rule)` and different `fragment` values fails closed with `linters/conflict` (exit `1`).
- Target-specific conflicts—such as overlapping Ruff `select` and `ignore`, overlapping ShellCheck `enable` and `disable`, or conflicting scalar options—also fail closed with `linters/conflict` (exit `1`).
- When `hook_triggers` is non-empty, `linters/hook-triggers.json` is emitted with sorted allowlisted target names (`{"schema_version": 1, "targets": [...]}`) and never embeds shell commands.

## Neutral `check-fragments.json` and `--enforcement`

### Neutral `check-fragments.json`

Whenever a skill or composed skill set contains active `linter_rule` nodes, the compiler emits `linters/check-fragments.json` conforming to `:skill/CheckFragments`.
Entries are sorted canonically by `(target, rule, id)` and include `id`, `target`, `rule`, `cost_class`, `scope`, `autofixable`, `skill_projection`, `fragment`, and optional sorted `tags` and `traces_to`.

### Effective enforcement override (`--enforcement`)

An optional `--enforcement <file>` input conforming to `:skill/EffectiveEnforcement` (or a flat `{rule -> mode}` map) adjusts Markdown projection without altering emitted linter configs:

- **Blocking enforcement (`enforced`, `blocking`, `pre-tool`, `post-edit`, `pre-commit`, `ci`, `error`, `warning`):** compresses a `full`-mode node that defines `cue` down to `cue`.
- **Non-blocking or disabled enforcement (`off`, `periodic`, `none`, `disabled`):** promotes an `omit`-projected `linter_rule` that carries `:agent` reasons to `agent_reason` so conceptual guidance stays visible in `SKILL.md` while the linter is not blocking.

## 3-level fidelity ladder, `model_absorbed`, and `complete` handbook

### Fidelity resolution

Every node resolves per declared profile (shipped defaults: `legacy`, `small`, `frontier`) to one of three modes:

1. **`full`:** renders the full node body.
2. **`cue`:** substitutes `cue` for `body` during the IR pre-pass prior to `{{ref:id}}` interpolation and heading rebasing.
3. **`omit`:** excludes the node from the target AI profile and records a maintainer-audience omission reason in `rationale.md`.

Invariants enforced fail-closed during validation:

- Selecting `cue` in `profile_modes` without a non-empty `cue` string fails with `skill/missing-cue`.
- Referencing an undeclared profile in `profile_modes` or `--profile` fails with `skill/unknown-profile` or `profiles/unknown-profile`.
- Setting `model_absorbed: true` omits the node from all AI profiles while preserving it at `full` fidelity in the built-in `complete` handbook view.
- Omitting a container omits its entire subtree top-down.
- Building with `--all-profiles` emits `profiles/<profile>/SKILL.md` for each configured AI profile and rejects profile-conditional `linter_rule` divergence with `emit/profile-conditional-linter-divergence`.

### Non-pruning `complete` `handbook.md` and Profile Coverage Matrix

- `handbook.md` is rendered under the built-in non-pruning `complete` profile, preserving `model_absorbed` and `profile_modes`-pruned nodes at `full` fidelity while continuing to exclude declared `rejected`, `superseded`, and `omitted` nodes.
- `rationale.md` appends a deterministic `## Profile coverage matrix` GFM table comparing `complete`, every configured AI profile in canonical order (`legacy`, `small`, `frontier`, then custom profiles sorted lexicographically), and `linters`.

## Ablation ledger staleness and executable observations

### Ablation ledger verification

Ablation ledgers reuse `citena`'s 3-state observation ledger (`confirmed`, `changed`, `inconclusive`) with nested `details` validated against `:skill/AblationDetails` (`profile`, `model_id`, `trials_k`, `with_skill.{pass_at_k, pass_pow_k}`, `without_skill.{pass_at_k, pass_pow_k}`, `token_delta`, `grader_kind`).

Freshness and quality checks run strictly offline with zero wall-clock calls:

- **Content-hash freshness:** compares top-level `artifact_hashes` against the SHA-256 of the compiled skill output.
- **Age staleness:** compares `observed_at` plus `max_age_days` (shipped default `90`) against deterministic `--as-of`.
- **Reliability and cost flags:** reports `pass_pow_k_regression`, `zero_pass_pow_k_lift`, `insufficient_pass_pow_k_lift`, `insufficient_trials` (shipped default `min_trials_k: 5`), `excessive_token_delta`, `negative_efficiency`, and `profile_mismatch`.

### `ablation_policy` modes

| Policy | Behavior | Exit code on stale or missing ledger |
| --- | --- | --- |
| `warn` (default) | Emits structured warnings without failing verification | `0` |
| `strict` (`--strict-ablation`) | Escalates missing, stale, expired, changed, inconclusive, or regressed ledgers to failures | `1` |
| `off` | Skips ablation ledger gating | `0` |

### Executable observation parity

`verify` summarizes executable observation parity across `observation` IR leaves, 4-state `verification_status` counts (`verified`, `partial`, `unverified`, `unsupported`), and unified `release_range` evaluations (`since`, `changed_in`, `differs_in`, `fails_in`).

## Output layout and filename conventions

Agent-facing skill documents use uppercase `SKILL.md` with canonical sorted YAML 1.2 frontmatter, while maintainer, audit, handbook, and linter outputs use lowercase filenames:

- **Direct CLI `build` layout:** `SKILL.md` (or `profiles/<profile>/SKILL.md` under `--all-profiles`), `rationale.md`, `provenance.json`, `handbook.md`, and `linters/*`.
- **Partitioned Nix bundle layout (`mkSkillBundle`):**
  - `$out/skills/<name>/SKILL.md` (strictly agent-facing; never contains `rationale.md`, `provenance.json`, `handbook.md`, or `linters/`).
  - `$out/profiles/<profile>/skills/<name>/SKILL.md` (when `allProfiles = true`).
  - `$out/meta/<name>/{rationale.md,provenance.json,handbook.md}`.
  - `$out/linters/<name>/*`.

## Offline CLI exit-code truth table

| Exit code | Meaning |
| --- | --- |
| `0` | Success (including `ablation_policy: warn` warnings without `--strict-ablation`) |
| `1` | Verification or check failure (drift, `watch` gap, `linter_rule` conflict, `synth.lock.json` mismatch, `--check` out-of-date, or ablation failure under `--strict-ablation`) |
| `2` | CLI usage error, invalid manifest or schema input, or path/symlink containment violation |
| `3` | Unexpected I/O error or external `synth --cmd` execution failure |
