---
state: implemented
needs:
  - skill-schemas-and-json-schema-export
touches:
  - src/agent_skills_citena/linters.clj
  - src/agent_skills_citena/linters/ruff.clj
  - src/agent_skills_citena/linters/shellcheck.clj
  - src/agent_skills_citena/linters/clippy.clj
  - src/agent_skills_citena/linters/clj_kondo.clj
  - src/agent_skills_citena/linters/statix.clj
  - test/agent_skills_citena/linters_test.clj
---

# Linter rule leaves and fragment projectors

## Observed state

No `linter_rule` `:leaf-handlers` or composable linter config fragment `:projectors` exist in `src/agent_skills_citena/`.

## Desired state

- `src/agent_skills_citena/linters.clj` implements a data-driven target registry (dispatching by linter target map rather than conditional chains, emitting strictly pure data config files and never executable `.nix` code or arbitrary shell commands) that plugs into `citena.api`'s `:leaf-handlers` (`{:schema MalliSchema :render-markdown (fn [node ctx] string-or-nil)}`) and `:projectors` seams:
  - **Closed Phase 1 built-in targets (additional typed targets registered explicitly via `opts`):**
    - **`ruff`:** sorted `ruff.toml` (`ruff check --config <path>`).
    - **`clj-kondo`:** sorted `clj-kondo.edn` (`clj-kondo --config <path>`, natively repeatable).
    - **`shellcheck`:** emits both `.shellcheckrc` (for repo/editor use) and deterministic `shellcheck.flags` (for sandboxed `nix flake check`).
    - **`clippy`:** splits `lint_levels` (emitting both `clippy-lints.toml` reference `[lints.clippy]` and `clippy.flags` `-D`/`-W`/`-A` args for `cargo clippy --`) from `config` thresholds (`clippy.toml` via `CLIPPY_CONF_DIR`).
    - **`statix`:** sorted `statix.toml` (`statix check -c <path>`).
  - **Conflict detection:** merges multiple `linter_rule` leaves targeting the same linter deterministically and fails fast with a `citena.result` error when two active rules assign conflicting severities or parameters to the same rule ID.
  - **Neutral `check-fragments.json` export and `--enforcement` seam (`norma`):** alongside Phase 1's 5 built-in emitters, projects a neutral, tool-agnostic `check-fragments.json` (`$out/linters/<name>/check-fragments.json`) carrying each rule's `rule_id`, `tool`, pure-data `fragment`, intrinsic `cost_class`, `scope`, `tags`, `autofixable`, and `citena` provenance ID, and accepts an optional `--enforcement <effective-enforcement.json>` input (flat `rule_id -> effective_mode` map) so a future external check-policy composer (`norma`) can take over multi-stage placement (`pre-tool`, `post-edit`, `pre-commit`, `ci`, `periodic`) cleanly without rewriting `agent-skills-citena`'s IR.
  - **Selective linter-to-skill bridging (`:render-markdown`):** uses `citena` `3ed00fc`'s shipped `:leaf-handlers` `:render-markdown` seam where `:render-markdown` owns complete Markdown and `agent`-reason rendering (returning `nil`/blank suppresses all prose and collapses empty sections; non-nil output skips automatic duplicate `agent`-reason appending), projecting each rule strictly according to `skill_projection`:
    - `omit` (default): returns `nil` so zero prose enters `SKILL.md` and `citena` recursively collapses any parent heading left empty, while the linter fragment, `check-fragments.json`, and full rationale/provenance still emit out-of-band.
    - `rule_name`: returns a concise Markdown bullet referencing the self-explanatory rule identifier (e.g. `clippy::unwrap_used = "deny"`).
    - `agent_reason`: returns only the rule's `{:audience :agent :text ...}` reason clauses without dumping cryptic raw rule codes (`SIM108`, `D100`, `SC2086`), failing validation if `agent_reason` is requested without an `:agent` reason present.
  - **Thin early-trigger hook projection (optional):** validates `hook_triggers` against the closed allowlist of known linter target keywords (`ruff | shellcheck | clippy | clj-kondo | statix`) and emits pure target-keyword metadata mapped by Nix-side wrapper templates to fixed binary invocations without embedding shell commands or duplicating rule definitions.
- `test/agent_skills_citena/linters_test.clj` verifies byte-identical fragment output across input orderings, real TOML parser validation (`org.tomlj/tomlj` in `:test`) over `ruff.toml`/`clippy-lints.toml`/`clippy.toml`/`statix.toml`, neutral `check-fragments.json` schema/determinism and `--enforcement` overrides, conflict errors, all three `skill_projection` modes (including recursive empty-heading collapse and non-duplicated `agent` reasons), and zero leakage of cryptic codes into `SKILL.md`.

## Transition

- Implement the target registry and `:leaf-handlers` / `:projectors` adapters in `src/agent_skills_citena/linters.clj` and per-target pure emitters under `src/agent_skills_citena/linters/`.
- Add unit, conflict, empty-heading collapse, and determinism property tests in `test/agent_skills_citena/linters_test.clj`.
