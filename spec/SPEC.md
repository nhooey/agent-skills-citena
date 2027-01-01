# agent-skills-citena specification

This document defines the language-agnostic skill manifest, `norma` v`1.0` check-fragment emitter, fail-closed `effective-enforcement.yaml` consumer, model-tier fidelity ladder, ablation ledger, and offline CLI contract for `agent-skills-citena`.
It layers skill-specific semantics on top of `citena`'s `spec/SPEC.md`.
All UTF-8 decoding, byte indexing, AST container slicing, RFC 8785 JCS canonical JSON digests, 4-state plus `unanchored` drift classification, `watch` gap detection, and `citena.privacy` redaction rules are inherited verbatim from `citena`.
Any compliant implementation must produce byte-for-byte identical outputs across `spec/fixtures/` and conform to the offline Draft 2020-12 JSON Schemas exported by `agent-skills-citena schema export` (published as `packages.<system>.schemas`).

## Hybrid B skill manifest (`skill.yaml`)

A skill project declares a Hybrid B manifest in `skill.yaml` combining a skill-specific outer envelope with a standard `citena` IR document body.

### Outer envelope fields

| Field            | Required | Contract                                                                        |
| ---------------- | -------- | ------------------------------------------------------------------------------- |
| `schema_version` | Yes      | Must equal `1`                                                                  |
| `frontmatter`    | Yes      | Closed map with `name`, `description`, and optional `tags` and `applies_to`     |
| `profile_defs`   | Yes      | Map from non-empty profile name to `{description?, default_mode?, model_tier?}` |

The outer envelope (`frontmatter`, `profile_defs`) is stripped before handing the inner IR document (`id`, `title`, `description`, `tags`, `citations`, `extensions`, `nodes`) to `citena.api`.

### Skill-layer IR node extensions

Every IR node accepts three skill-layer extension keys registered via `citena`'s `:extension-keys` seam:

- **`cue`:** concise reminder text rendered when the node resolves to `cue` fidelity.
- **`profile_modes`:** map from declared profile name to `full`, `cue`, or `omit`.
- **`model_absorbed`:** boolean marking foundational concepts that frontier and smaller models already know without prompt reminder.

Closed Draft 2020-12 JSON Schemas are exported for the skill-owned artifacts `ablation-details`, `linter-rule`, and `skill`.
The `check-fragments` and `effective-enforcement` v`1.0` schemas are owned by `norma` and verified cross-repo in `nix flake check`.

## `linter_rule` leaf nodes and `norma` v`1.0` `check-fragments.yaml`

`linter_rule` is a custom IR leaf node registered via `citena`'s `:leaf-handlers` seam for rules enforced by deterministic tools.
Native tool configuration compilation (`ruff.toml`, `.golangci.yaml`, `.shellcheckrc`, etc.) is owned exclusively by `norma`; `agent-skills-citena` emits strictly `linters/check-fragments.yaml`.

### Reconciled built-in tool fragment schemas

| Tool            | Closed `fragment` keys                                                                     |
| --------------- | ------------------------------------------------------------------------------------------ |
| `ruff`          | `select`, `ignore`, `extend_select`, `per_file_ignores`, `options`                         |
| `shellcheck`    | `enable`, `disable`, `severity`, `dialect`, `external_sources`, `source_path`              |
| `clippy`        | `lints`, `config`                                                                          |
| `clj-kondo`     | `linters`, `config`                                                                        |
| `statix`        | `disabled`, `ignore`                                                                       |
| `golangci-lint` | `default`, `enable`, `disable`, `settings`, `exclusions`, `formatters`                     |
| `rumdl`         | `enable`, `disable`, `config`                                                              |
| `ast-grep`      | `language`, `rule`, `message`, `severity`, `fix`, `note`, `files`, `ignores`               |
| `command-guard` | `parser`, `action`, `match`, `deny_commands`, `deny_patterns`, `allow_commands`, `message` |
| `rubric-bundle` | `rubric`, `verdict_schema`                                                                 |

Every `linter_rule` node declares `id`, `tool`, `rule_id` (`^[a-z][a-z0-9._:/-]*$`), and tool-typed `fragment`, plus optional `check_kind` (`linter_rule | ast_pattern | command_guard | custom`), `determinism` (`deterministic | bounded_nondeterministic | probabilistic`), `sandbox_safe` (default `true`), `cost_class` (`instant | fast | medium | slow`, default `fast`), `scope` (`file | changed_files | package | repo`, default `file`), `supports_scopes`, `canonical_tools`, `autofix` (`safe | unsafe | none`), `default_placement`, `description`, `provenance_ref`, `skill_projection` (`omit | rule_name | agent_reason`, shipped default `agent_reason`), and `universal_enforcement` (boolean, default `false`).

### `skill_projection` rules

`skill_projection` and `universal_enforcement` stay strictly inside `skill.yaml` and never appear in `check-fragments.yaml`.
Each active `linter_rule` projects into `SKILL.md` according to its effective `skill_projection`:

- **`omit`:** emits no Markdown into `SKILL.md`; static `skill_projection: omit` fails closed with `linters/unverified-omit` unless `universal_enforcement: true` is declared or `--enforcement` proves verified deterministic fail-closed enforcement in `rule_summary.enforced_buckets`; when every child of an enclosing `section` projects to nothing, the empty heading collapses recursively.
- **`rule_name`:** emits a single compact bullet `- \`<rule_id>\``.
- **`agent_reason` (default):** emits each `:agent`-audience reason as `- <text>`; resolving to `agent_reason` without at least one `:agent` reason fails closed with `linters/missing-agent-reason`.

### Canonical `check-fragments.yaml` and conflict detection

- Whenever a skill contains active `linter_rule` nodes, the compiler emits `linters/check-fragments.yaml` conforming strictly to `norma` v`1.0` (`schema_version: "1.0"`, `catalog_id`, `provenance_ref`, `checks[]`).
- Merging two active `linter_rule` nodes with the same `rule_id` and different `(tool, fragment)` values fails closed with `linters/conflict` (exit `1`).

### Fail-closed `effective-enforcement.yaml` (`--enforcement`)

An optional `--enforcement <file>` input is validated strictly fail-closed against `norma` v`1.0` `effective-enforcement` (invalid documents, v1 `rules[]` files, or flat maps exit `2`).
A rule is treated as **blocking/enforced** if and only if `rule_summary[rule_id]` satisfies all four invariants:

1. `wiring_status == "verified"`
2. `highest_strength == "deterministic"`
3. `fail_policy == "fail_closed"`
4. `enforced_buckets` includes `"in_loop"`, `"local_vcs"`, or `"nix_check"`

- **Verified deterministic fail-closed enforcement:** compresses a `full`-mode node that defines `cue` down to `cue`.
- **Unverified, `fail_open`, non-deterministic, or non-active enforcement:** retains full conceptual prose and promotes an `omit`-projected `linter_rule` with `:agent` reasons to `agent_reason`.

## 3-level fidelity ladder, `model_absorbed`, and `complete` handbook

### Fidelity resolution

Every node resolves per declared profile (shipped defaults: `compact`, `standard`, `frontier`) to one of three modes:

1. **`full`:** renders the full node body.
2. **`cue`:** substitutes `cue` for `body` during the IR pre-pass prior to `{{ref:id}}` interpolation and heading rebasing.
3. **`omit`:** excludes the node from the target AI profile and records a maintainer-audience omission reason in `rationale.md`.

Invariants enforced fail-closed during validation:

- Selecting `cue` in `profile_modes` without a non-empty `cue` string fails with `skill/missing-cue`.
- Referencing an undeclared profile in `profile_modes` or `--profile` fails with `skill/unknown-profile` or `profiles/unknown-profile`.
- Setting `model_absorbed: true` omits the node from all AI profiles while preserving it at `full` fidelity in the built-in `complete` handbook view.
- Omitting a container omits its entire subtree top-down.
- Building with `--all-profiles` emits `SKILL.md` (`frontier`) plus `model-tiers/<tier>.md` (prefixed with `<!-- tier: <tier> -->`) for non-primary tiers, and rejects profile-conditional `linter_rule` divergence with `emit/profile-conditional-linter-divergence`.

### Non-pruning `complete` `handbook.md` and Profile Coverage Matrix

- `handbook.md` is rendered under the built-in non-pruning `complete` profile, preserving `model_absorbed` and `profile_modes`-pruned nodes at `full` fidelity while continuing to exclude declared `rejected`, `superseded`, and `omitted` nodes.
- `rationale.md` appends a deterministic `## Profile coverage matrix` GFM table comparing `complete`, every configured AI profile in canonical order (`compact`, `standard`, `frontier`, then custom profiles sorted lexicographically), and `linters`.

## Ablation ledger staleness and executable observations

### Ablation ledger verification

Ablation ledgers reuse `citena`'s 3-state observation ledger (`confirmed`, `changed`, `inconclusive`) with nested `details` validated against `:skill/AblationDetails` (`profile`, `model_id`, `trials_k`, `with_skill.{pass_at_k, pass_pow_k}`, `without_skill.{pass_at_k, pass_pow_k}`, `token_delta`, `grader_kind`).

Freshness and quality checks run strictly offline with zero wall-clock calls:

- **Content-hash freshness:** compares top-level `artifact_hashes` against the SHA-256 of the compiled skill output.
- **Age staleness:** compares `observed_at` plus `max_age_days` (shipped default `90`) against deterministic `--as-of`.
- **Reliability and cost flags:** reports `pass_pow_k_regression`, `zero_pass_pow_k_lift`, `insufficient_pass_pow_k_lift`, `insufficient_trials` (shipped default `min_trials_k: 5`), `excessive_token_delta`, `negative_efficiency`, and `profile_mismatch`.

### `ablation_policy` modes

| Policy                         | Behavior                                                                                   | Exit code on stale or missing ledger |
| ------------------------------ | ------------------------------------------------------------------------------------------ | ------------------------------------ |
| `warn` (default)               | Emits structured warnings without failing verification                                     | `0`                                  |
| `strict` (`--strict-ablation`) | Escalates missing, stale, expired, changed, inconclusive, or regressed ledgers to failures | `1`                                  |
| `off`                          | Skips ablation ledger gating                                                               | `0`                                  |

## Output layout and dual-audience split

Agent-facing skill documents use uppercase `SKILL.md` with canonical sorted YAML 1.2 frontmatter and remain strictly token-lean, while human audit projections, metadata, handbook, and check catalogs live outside the agent skill directory:

- **Zero-citation `SKILL.md` invariant:** `SKILL.md` (and any `model-tiers/<tier>.md`) must contain zero inline Markdown citation footnotes, zero `source_id` or `witness_id` tags, zero SHA-256 provenance digests, and zero Robust Links (`data-originalurl`, `data-versionurl`, `data-versiondate`) attributes; any leakage from node bodies or custom transforms fails closed with `emit/citation-leakage-in-skill` (exit `1`) across both `verify` and `build`.
- **Direct CLI `build` layout:** `SKILL.md`, optional `model-tiers/<tier>.md` under `--all-profiles`, `rationale.md`, `provenance.yaml`, `handbook.md`, `view-model.json` (validated against `citena`'s `view-model.schema.json`), `CITATIONS.md` (GitHub-native origin-separated human projection with `norma` badges wired from `check-fragments.yaml` and optional `--enforcement`), and `linters/check-fragments.yaml`.
- **Partitioned Nix bundle layout (`mkSkillBundle`):**
  - `$out/skills/<name>/SKILL.md` (always `frontier`; strictly agent-facing; never contains `CITATIONS.md`, `view-model.json`, `rationale.md`, `provenance.yaml`, `handbook.md`, or `linters/`).
  - `$out/skills/<name>/model-tiers/<tier>.md` (when `allProfiles = true`).
  - `$out/meta/<name>/{rationale.md,provenance.yaml,handbook.md,view-model.json,CITATIONS.md}`.
  - `$out/linters/<name>/check-fragments.yaml` (when check rules exist, exposed via `passthru.checkFragments` and omitted from `passthru` when absent).

## Human projections and interactive viewer (`render` and `serve`)

- **`render --format <json|md|html> [--out <path>] [--single-file] [--check]`:** derives the skill's `:citena/ViewModel` (automatically merging `check-fragments.yaml` rule metadata with optional `--enforcement`) and exports canonical `view-model.json`, GitHub-native `CITATIONS.md`, or a static ClojureScript viewer bundle (multi-file directory or self-contained `--single-file` HTML).
- **`serve [--bind 127.0.0.1] [--port 8080] [--allow-non-loopback]`:** serves the interactive ClojureScript provenance viewer locally over read-only `GET`/`HEAD` HTTP via JDK 25 `com.sun.net.httpserver.HttpServer` across both JVM and GraalVM native binaries, failing closed with `serve/non-loopback-refused` (exit `2`) when binding non-loopback addresses without `--allow-non-loopback`.

## Offline CLI formats and exit-code truth table

Verification and query commands support `--format human | yaml | json`, `render` supports `--format json | md | html`, and `serve` supports `--format human | json`.

| Exit code | Meaning                                                                                                                                                                                                                 |
| --------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `0`       | Success (including `ablation_policy: warn` warnings without `--strict-ablation`)                                                                                                                                        |
| `1`       | Verification or check failure (drift, `watch` gap, `linter_rule` conflict, unverified `skill_projection: omit`, `emit/citation-leakage-in-skill`, `--check` out-of-date, or ablation failure under `--strict-ablation`) |
| `2`       | CLI usage error, invalid manifest or schema input (including invalid `--enforcement` files), non-loopback `serve` refusal, or path/symlink containment violation                                                        |
| `3`       | Unexpected I/O error                                                                                                                                                                                                    |
