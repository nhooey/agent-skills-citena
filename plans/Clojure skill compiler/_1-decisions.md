# Decisions and alternatives considered

This document records the core architectural trade-offs and prior-art selections for [Clojure skill compiler](_0-overview.md).

## 1. Client integration with `citena`: direct Clojure library (`deps.edn`) vs CLI shelling

| Option | Strengths | Constraint that decides it |
| --- | --- | --- |
| **Direct Clojure library dependency on `io.github.nhooey/citena` (`3ed00fc`, chosen for Phase 1)** | Zero serialization overhead across the extension boundary; injects `:leaf-handlers`, `:extension-keys`, `:node-classifier`, `:primary-output`, `:projectors`, `:ledger-detail-schemas`, `:as-of`, `:synthesizer`, `:source-store`, and `:policy-checks` directly into `citena.api`; shared REPL workflow across both repos (`:local/root` alias for simultaneous dev, `:git/url` + `:git/sha` for `clj-nix`); compiles into one unified uberjar/Leyden/GraalVM binary. | Ties Phase 1 runtime to Clojure (JVM) until [Native Rust client](../Native%20Rust%20client/_0-overview.md) migrates onto `citena`'s Rust crate; mitigated by keeping all manifests, schemas, outputs, and `spec/fixtures/` 100% language-agnostic. |
| **Shelling out to the `citena` CLI over JSON/YAML pipes** | Decouples implementation language immediately. | Cannot pass custom Malli `:leaf-handlers`, composable `:node-classifier` functions, or custom `:projectors` without inventing an IPC plugin protocol; doubles subprocess startup overhead on every `nix flake check`. |
| **Building `agent-skills-citena` in Rust immediately** | `<10 ms` binary from day one. | Cannot consume `citena`'s Clojure core library directly, forcing either premature Rust duplication of `citena` or waiting until `citena`'s Phase 2 Rust port completes. |

## 2. Prior-art reuse map (aligned with `citena` `3ed00fc`)

Following the reuse ladder (`native/built-in → local/estate → shared helper → third-party → custom`), `agent-skills-citena` delegates all domain-agnostic anchoring, YAML 1.2 parsing, RFC 8785 JCS canonicalization, verification, schema bundling, and synthesis machinery to `io.github.nhooey/citena` (`3ed00fc`) and reuses the exact same upstream Clojure/Nix toolchain:

| Subsystem | Prior art selected | What it replaces |
| --- | --- | --- |
| **Core anchoring, drift, ancestry, synthesis, emitters, YAML 1.2, JCS** | `io.github.nhooey/citena` `3ed00fc` (`citena.api`, `citena.parser/ContentParser`, `citena.frontend`, `citena pin`, `citena.yaml` on `org.snakeyaml/snakeyaml-engine`, RFC 8785 JCS via `io.github.erdtman/java-json-canonicalization`) | Reimplementing Markdown/HTML AST hashing, drift states, `mode: absence`, lockfiles, or SnakeYAML 1.1 coercion workarounds |
| **Skill extension schemas & Draft 2020-12 bundling/validation** | `metosin/malli` (`malli.json-schema/transform` configured for `#/$defs/` + `$schema`), `citena schema bundle` against `defs.schema.json` into Nix-generated `packages.<system>.schemas`, `check-jsonschema`, `com.networknt/json-schema-validator` over `test/fixtures/schemas/*.yaml` | Hand-maintained or checked-in parallel skill JSON Schema files |
| **JSON & structured pure-data linter fragment emission** | `cheshire/cheshire`, deterministic sorted TOML/EDN/INI/flags writers (never executable `.nix` code) plus neutral `check-fragments.json`, validated by `org.tomlj/tomlj` in `:test` | Ad-hoc string concatenation, unvalidated TOML formatting, or unsafe Nix IFD code generation |
| **CLI parsing** | `babashka/cli` with static AOT/GraalVM-safe dispatch (zero `requiring-resolve`) | Custom argument parsers or reflection-heavy dynamic dispatch |
| **REPL, testing, profiling, linting** | `github:nhooey/clojure-repl-nix` (warm `nREPL` + `tests-junit`), `lambdaisland/kaocha`, `:kaocha.plugin/profiling`, `org.clojure/test.check`, `clj-kondo` | Hand-rolled REPL wrappers, custom test runners, or manual timing scripts |
| **Packaging, multi-runtime builds, benchmarks, stats** | `jlesquembre/clj-nix` (`jdkRunner = pinnedJdk`, `customJdk.jdkBase = pinnedJdk` via `nix/toolchain.nix`), `dev/flake.nix` + `dev/flake-module.nix` (`partitions.dev`), `numtide/devshell`, `numtide/treefmt-nix` (`programs.rumdl-check`, `markdown-sentence-per-line` from `document-skills`), OpenJDK Leyden `-XX:AOTCache`, GraalVM tracing agent, `github:nhooey/nix-perf` (`inputs.nix-perf.flakeModules.default` + `nixPerf` in `dev/flake-module.nix`) | Bespoke packaging scripts, hand-maintained `hyperfine`/`nix-fast-build`/`git-perf` wrapper scripts, or custom metric stores |

## 3. Linter-to-skill bridging and neutral `check-fragments.json` (`norma` seam)

| Option | Strengths | Constraint that decides it |
| --- | --- | --- |
| **Explicit `skill_projection` mode on `linter_rule` (`omit \| rule_name \| agent_reason`) + 5 built-in pure-data emitters + neutral `check-fragments.json` & optional `--enforcement` (chosen)** | Plugs directly into `citena` `3ed00fc`'s shipped `:leaf-handlers` `:render-markdown` seam where `:render-markdown` owns complete Markdown rendering for the leaf (returning `nil`/blank suppresses all prose and triggers recursive empty-parent heading collapse; non-nil skips automatic duplicate `agent`-reason appending); keeps fast Phase 1 pilots via 5 built-in emitters (`ruff`, `shellcheck`, `clippy`, `clj-kondo`, `statix`) while exporting neutral `check-fragments.json` (`rule_id`, `tool`, `fragment`, `cost_class`, `scope`, `tags`, `autofixable`, `citena` provenance ID) and accepting optional `--enforcement <effective-enforcement.json>` so a future external check-policy composer (`norma`) can take over multi-stage placement (`pre-tool`, `post-edit`, `pre-commit`, `ci`, `periodic`) without rewriting `agent-skills-citena`'s IR. | Requires authors to pick a projection mode when a linter rule also needs proactive model guidance (defaults cleanly to `omit` in `resources/agent_skills_citena/defaults.yaml`). |
| **Always dump raw linter config slices into `SKILL.md`** | Zero author decisions. | Wastes context tokens on cryptic rule IDs and duplicates machine-enforced configs in prose. |
| **Never mention linter-enforced rules in `SKILL.md`** | Minimal `SKILL.md` size. | Models repeatedly violate non-obvious lint rules on first write, causing avoidable lint-fix loops when a one-line `agent` reason would prevent the violation. |

## 4. 3-level fidelity ladder (`full | cue | omit`), `model_absorbed`, and `complete` handbook

Model-tiered compilation (`frontier`, `small`, `legacy`) replaces binary include/omit filtering with a progressive 3-level fidelity ladder wired into `citena` `3ed00fc`:

- **Single source tree with zero authoring ceremony:** every node carries an optional one-line `cue` string and an optional `profile_modes` map (`{profile -> full | cue | omit}`), defaulting to `full` everywhere when omitted, with strict unknown-profile validation, top-down subtree inheritance (`omit` on a section omits its subtree), and Malli validation failing if `cue` mode is selected on a node without a `cue` string.
- **`model_absorbed: true` shorthand:** marks endorsed engineering knowledge (`disposition: included`) explicitly omitted from all AI profiles (`frontier`, `small`, `legacy`) because every target model already knows it—distinct from `disposition: rejected | superseded`—while preserving full `citations`, `traces_to`, and maintainer rationale.
- **Pure pre-pass + `:node-classifier` seam:** `agent-skills-citena.profiles` applies `cue` body substitution in a pure pre-pass over the IR (swapping `:body` → `:cue` for `cue`-mode nodes before `citena.api/compose` runs `{{ref:id}}` interpolation and heading rebasing), while `:node-classifier` handles `omit` dispositions with structured `{:audience :maintainer :text ...}` reasons so `citena.emit.markdown` omits the prose and collapses empty parent headings while `rationale.md` and `provenance.json` keep full provenance.
- **Built-in `complete` human handbook and Profile Coverage Matrix:** a non-pruning `complete` view writes `$out/meta/<name>/handbook.md` at `full` fidelity (including `model_absorbed` concepts and full explanations of `linter_rule` concepts, excluding only `rejected`/`superseded`), kept strictly under `$out/meta/<name>/` so it never leaks into `$out/skills/<name>/`, while `rationale.md` (and optionally `handbook.md`) renders a Profile Coverage Matrix across `complete`, `legacy`, `small`, `frontier`, and `linters`.

## 5. Hybrid B first, Hybrid A deferred

Phase 1 implements Hybrid B (YAML rule tree + Markdown micro-template bodies) exclusively, matching `citena`'s Phase 1 scope.
Hybrid A prose-first authoring (`SKILL.src.md` with custom `{#rule-id}` block attributes) is deferred until real pilot skills validate the shared IR and authoring ergonomics, avoiding premature parser complexity.

## 6. Ablation ledgers: unified `citena` observation ledger + offline verification first

| Option | Strengths | Constraint that decides it |
| --- | --- | --- |
| **Unified `citena` observation ledger (`observed_at`, `outcome`, `artifact_hashes`, `max_age_days`, `release_range`, `:details`) + offline staleness checks (chosen for Phase 1)** | Keeps `verify` and `nix flake check` 100% offline and deterministic via `:as-of` clock injection; shares the exact base ledger schema with `citena` and `agent-harness-specs`, uses top-level `artifact_hashes` (`{"SKILL.md" "sha256:..."}`) as the single hash source of truth, validates nested ablation `:details` (`profile`, `model_id`, `trials_k`, `with_skill: {:pass_at_k :pass_pow_k}`, `without_skill: {:pass_at_k :pass_pow_k}`, `token_delta`, `grader_kind`) via `:ledger-detail-schemas`, and enforces configurable `ablation_policy: warn \| strict \| off`. | Requires human or external script execution to record new trial results until an automated multi-model runner is built. |
| **Built-in multi-model LLM ablation runner in Phase 1** | Automates `pass^k` trials end-to-end. | High API cost, flaky non-deterministic graders, and harness-specific execution complexity that would delay shipping the core skill compiler and Nix linter hooks. |

## 7. Non-blocking runtime packaging and benchmarking plan

Splitting alternative runtime builds (`jvm`, `tiered1`, `custom-jdk`, `leyden`, platform-gated `graal`) and `github:nhooey/nix-perf` benchmarking and historical statistics into [Runtime packaging and benchmarking](../Runtime%20packaging%20and%20benchmarking/_0-overview.md) ensures the core skill compiler and 3-skill pilots are never blocked on GraalVM reflection tuning, while still supplying empirical startup and closure measurements before triggering [Native Rust client](../Native%20Rust%20client/_0-overview.md).
