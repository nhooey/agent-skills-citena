---
state: implemented
needs:
  - skill-frontmatter-and-multi-output-emitter
  - ablation-and-observation-ledger-verification
  - reviewer-pairs-and-offline-source-verification
touches:
  - src/agent_skills_citena/api.clj
  - src/agent_skills_citena/cli.clj
  - flake.nix
  - test/agent_skills_citena/api_test.clj
  - test/agent_skills_citena/cli_test.clj
---

# Public library facade and offline CLI

## Observed state

No unified public Clojure facade (`agent-skills-citena.api`) or offline CLI (`agent-skills-citena`) exists to run skill builds, verification, drift checks, reviewer pairs, or schema exports.

## Desired state

- `src/agent_skills_citena/api.clj` exposes a small, deep, pure Clojure library interface hiding internal wiring over `citena.api` (`3ed00fc`):
  - **Operations:** `load-skill`, `verify`, `drift`, `recover`, `compose`, `build`, `compose-linters`, `synth-plan`, `synth-lock`, `provenance`, `pairs`, and `export-schemas`.
  - **Pre-wired `citena.api` extensions:** automatically registers `agent-skills-citena`'s `:leaf-handlers` (`linter_rule`), `:extension-keys` (`cue`, `profile_modes`, `model_absorbed`), `cue` IR pre-pass + `:node-classifier` (from `profiles`), `:primary-output` (`SKILL.md` frontmatter wrapping or `:emit-primary? false` for multi-profile matrices + `complete` `handbook.md`), `:projectors` (5 built-in linter fragments + neutral `check-fragments.json` with optional enforcement overrides), `:ledger-detail-schemas` (ablation `:details`), `:policy-checks`, and `:defaults`, while allowing callers to override `:source-store`, `:synthesizer`, `:as-of`, `:show-private`, `:enforcement`, or extra typed linter targets / `:projectors`.
  - **Uniform contract:** zero implicit filesystem, clock, or network I/O; every call returns a `citena.result` envelope (`{:ok true :value ...}` or `{:ok false :errors [...]}`).
- `src/agent_skills_citena/cli.clj` implements a thin effectful shell using `babashka/cli` with static AOT/GraalVM-safe dispatch (zero `requiring-resolve`) aligned with `citena` (`3ed00fc`):
  - **Subcommands:** `verify`, `build`, `compose-linters`, `drift`, `recover`, `synth`, `pairs`, `provenance`, and `schema export`.
  - **Flags:** `--profile <name>`, `--all-profiles`, `--enforcement <effective-enforcement.json>` (optional flat `rule_id -> effective_mode` map for `norma`), `--source <id>=<dir>` (repeatable offline tree overrides), `--out <dir>`, `--as-of <iso-8601>`, `--format human|json`, `--strict`, `--strict-ablation`, and `--show-private`.
  - **Security hardening:** enforces `--source` path and symlink containment (rejecting traversal or symlink escapes outside declared roots), `--out` escape rejection with atomic file writes (temp file + rename), and argv-only non-manifest `synth --cmd` execution with explicit timeouts and environment scrubbing.
  - **Offline guarantee:** `verify`, `build`, `compose-linters`, `drift`, `pairs`, `provenance`, and `schema export` never touch the network; only explicit out-of-band `synth` invokes a configured synthesizer adapter.
  - **Exit-code truth table:**

| Exit code | Meaning                                                                                                                                        |
| --------- | ---------------------------------------------------------------------------------------------------------------------------------------------- |
| `0`       | Command succeeded with no blocking errors (including `ablation_policy: warn` warnings when `--strict-ablation` is not set).                    |
| `1`       | Verification failure (drift, `:watch` gap, `linter_rule` conflict, `synth.lock.json` mismatch, or ablation failure under `--strict-ablation`). |
| `2`       | CLI usage error, invalid manifest/schema input, or path/symlink containment violation.                                                         |
| `3`       | Unexpected I/O or external `synth --cmd` execution failure.                                                                                    |

- `flake.nix` exposes the base `packages.<system>.agent-skills-citena-jvm` (and `packages.<system>.agent-skills-citena` / `default`) via `clj-nix.lib.mkCljApp` (`jdkRunner = pinnedJdk`).
- `test/agent_skills_citena/api_test.clj` and `test/agent_skills_citena/cli_test.clj` verify end-to-end in-memory API calls, `compose-linters` merging/conflict detection, CLI security hardening (symlink/path escapes, atomic writes, argv-only `synth --cmd`), exit-code truth table coverage, `--format human|json` modes, `--strict-ablation`, `--show-private`, and `--source` overrides.

## Transition

- Implement `src/agent_skills_citena/api.clj` and `src/agent_skills_citena/cli.clj` using `babashka/cli`, static dispatch, and `citena.api`.
- Add `packages.<system>.agent-skills-citena-jvm` (aliased to `agent-skills-citena` and `default`) to `flake.nix`.
- Add integration tests in `test/agent_skills_citena/api_test.clj` and `test/agent_skills_citena/cli_test.clj`.
