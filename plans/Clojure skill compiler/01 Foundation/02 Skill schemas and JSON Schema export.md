---
state: implemented
needs:
  - clojure-and-nix-bootstrap
touches:
  - flake.nix
  - dev/flake-module.nix
  - src/agent_skills_citena/defaults.clj
  - src/agent_skills_citena/schema.clj
  - test/agent_skills_citena/schema_test.clj
  - test/fixtures/schemas/
---

# Skill schemas and JSON Schema export

## Observed state

No Clojure source namespaces, defaults loader, Malli skill-extension schemas, YAML 1.2 schema fixtures, or Nix-generated `packages.<system>.schemas` exist in the repository.

## Desired state

- `src/agent_skills_citena/defaults.clj` loads `resources/agent_skills_citena/defaults.yaml` via `citena.yaml` (YAML 1.2 Core Schema) and merges sparse caller/project overrides recursively for maps while replacing vectors whole, delegating core defaults to `citena.defaults` with zero hardcoded defaults in Clojure code.
- `src/agent_skills_citena/schema.clj` is the sole checked-in schema source of truth (zero checked-in `schemas/*.schema.json`), defining strict, closed Malli schemas (`:map {:closed true}` and explicit `{:kind :...}` tagged unions) that compose with `citena.schema` (`3ed00fc`) and plug directly into `citena.api`'s `:leaf-handlers`, `:extension-keys`, and `:ledger-detail-schemas` seams:
  - **`skill.yaml` contract layering:** separates the outer skill envelope (`frontmatter` with `name`, `description`, optional `tags`, `applies_to`; `profile_defs` declaring `frontier | small | legacy` plus extensible named profiles; and optional `hook_triggers` restricted to a closed allowlist of known linter target keywords `ruff | shellcheck | clippy | clj-kondo | statix`) stripped before calling `citena.api`, from standard `citena` IR nodes (`prose`, `excerpt`, `section`, `combine`, `synthesize`) that carry skill-layer metadata via `citena` `3ed00fc`'s shipped `:extension-keys` + `:extensions` seam on every IR node without violating `:map {:closed true}`.
  - **`linter_rule` extension leaf:** `{:kind :linter_rule}`, closed Phase 1 target linter union (`ruff | shellcheck | clippy | clj-kondo | statix`, allowing callers to register additional typed targets explicitly via `opts`), rule identifier, target-typed pure-data config fragment payload (e.g., splitting `clippy` `lint_levels` from `config` thresholds), intrinsic neutral check metadata (`cost_class`, `scope`, `tags`, `autofixable`) for `check-fragments.json`, `skill_projection` (`omit | rule_name | agent_reason`, defaulting to `omit`), optional `reasons` (canonical vector of `{:audience :maintainer|:agent :text str}`), optional `cue` / `profile_modes` / `model_absorbed`, and optional `traces_to` / `citations` inherited from `citena.schema`.
  - **3-level fidelity ladder (`full | cue | omit`) and `model_absorbed`:** optional per-node `cue` (terse one-line reminder string), optional `profile_modes` map (`{profile -> full | cue | omit}`, defaulting to `full` everywhere when omitted), and optional `model_absorbed: true` shorthand (endorsed `disposition: included` knowledge omitted from all AI profiles while retained in `complete` `handbook.md`), validated strictly against declared `profile_defs` names (unknown profile names fail; `cue` mode without a `cue` string fails; top-down subtree inheritance applies).
  - **Ablation ledger `:details` schema:** plugs into `citena`'s unified observation ledger (`observed_at`, 3-state `outcome` in `confirmed | changed | inconclusive`, top-level `artifact_hashes` `{"SKILL.md" "sha256:..."}` as the single source of truth for compiled `SKILL.md` hashes, optional `max_age_days`, unified `release_range` with `since`/`changed_in`/`differs_in`/`fails_in`) via `:ledger-detail-schemas`, typing nested skill ablation metrics (`profile`, `model_id`, `trials_k`, `with_skill: {:pass_at_k :pass_pow_k}`, `without_skill: {:pass_at_k :pass_pow_k}`, `token_delta`, `grader_kind`).
- `agent-skills-citena.schema/export-json-schemas` configures `malli.json-schema/transform` for Draft 2020-12 (`#/$defs/` and `$schema`, zero remote HTTP/HTTPS `$id` fields) and `flake.nix` generates `packages.<system>.schemas` purely in Nix via `agent-skills-citena schema export` + `citena schema bundle` (resolving `urn:citena:schema:` references against `citena`'s `defs.schema.json`).
- `checks.<system>.schemas` (in `dev/flake-module.nix`) and `test/agent_skills_citena/schema_test.clj` validate `packages.<system>.schemas` offline against YAML 1.2 fixtures under `test/fixtures/schemas/*.yaml` using both `check-jsonschema` and `com.networknt/json-schema-validator`.

## Transition

- Implement `src/agent_skills_citena/defaults.clj` and `src/agent_skills_citena/schema.clj` using `metosin/malli`, `citena.yaml`, and `citena.schema` building blocks.
- Wire Nix-generated `packages.<system>.schemas` (`agent-skills-citena schema export` + `citena schema bundle` against `defs.schema.json`) into `flake.nix` and offline `checks.<system>.schemas` into `dev/flake-module.nix`.
- Add YAML 1.2 schema fixtures under `test/fixtures/schemas/*.yaml` and closed-map, `cue`/unknown-profile validation, `check-jsonschema` / `json-schema-validator`, and `test.check` round-trip property tests in `test/agent_skills_citena/schema_test.clj`.
