# Project plans

This directory holds version-controlled declarative plan graphs under `plans/<plan>/`.
Each plan organizes work by domain rather than by task kind, keeping observed reality, timeless desired invariants, and concrete transition steps inside each node.

## Active plans

| Plan | Ownership boundary |
| --- | --- |
| [Clojure skill compiler](Clojure%20skill%20compiler/_0-overview.md) | Skill-specific Clojure (JVM) library (`io.github.nhooey/agent-skills-citena`) and offline CLI (`agent-skills-citena`) built directly on `io.github.nhooey/citena` (`3ed00fc`), owning `SKILL.md` frontmatter, the 3-level model-tier fidelity ladder (`full \| cue \| omit`) with `model_absorbed` and `complete` human `handbook.md` + Profile Coverage Matrix, declarative `linter_rule` fragment projection plus neutral `check-fragments.json` (`norma` seam), ablation-ledger staleness verification, Nix `agent-skills-nix` / `agent-skills-nixpkgs` integration hooks, and 3-skill pilot conformance validation. |
| [Runtime packaging and benchmarking](Runtime%20packaging%20and%20benchmarking/_0-overview.md) | Non-blocking multi-runtime Nix package matrix (`agent-skills-citena-jvm`, `agent-skills-citena-jvm-tiered1`, `agent-skills-citena-custom-jdk`, `agent-skills-citena-leyden`, and platform-gated `agent-skills-citena-graal` excluding `x86_64-darwin`), `github:nhooey/nix-perf` benchmarking (`hyperfine`, `nix-fast-build`, Nix evaluation flamegraphs), and commit-linked historical build and test statistics via `clojure-repl-nix` (`tests-junit`) and `git-perf`. |
| [Native Rust client](Native%20Rust%20client/_0-overview.md) | Recorded ideal-state port migrating `agent-skills-citena` onto `citena`'s native Rust crate and `<10 ms` zero-JRE binary once the shared IR and skill conformance fixtures stabilize across real skills. |

## Portfolio dependency map

`Clojure skill compiler` delivers the complete skill-layer schema, linter-fragment emitters, Nix hooks, and pilot conformance suite on top of `io.github.nhooey/citena` at REPL speed; `Runtime packaging and benchmarking` and `Native Rust client` branch off independently once the core skill compiler lands:

```mermaid
flowchart LR
  clj["Clojure skill compiler (library, CLI, Nix hooks, 3-skill pilots)"]
  bench["Runtime packaging and benchmarking (variants, nix-perf)"]
  rust["Native Rust client (native binary, Rust citena crate)"]

  clj --> bench
  clj --> rust
```

## Cross-repository boundaries

`agent-skills-citena` owns the skill-composition and linter-compilation client layer consuming `citena`:

- **Core engine, canonical schemas, and conformance (`citena` `3ed00fc`):** UTF-8 nested-envelope anchoring (`html_element` + `exclude`), 4-state + `:unanchored` drift detection, `mode: absence`, `citena pin`, `citena schema bundle` + `defs.schema.json`, unified work/witness and observation-ledger schemas, dispositions and dual-audience reasons, hybrid-determinism composition IR (`:extension-keys` + `:extensions`), locked synthesis (`synth.lock.json`), core multi-output emitters (`rationale.md`, `provenance.json`), offline `--source` snapshots, and `citena.api` extension seams.
- **Skill composition and linter compilation (`agent-skills-citena`):** `SKILL.md` frontmatter and manifest conventions, 3-level model-tier fidelity ladder (`full | cue | omit`, `model_absorbed`, `complete` `handbook.md`, Profile Coverage Matrix), `linter_rule` extension leaves and selective linter-to-skill bridging, composable linter-fragment emitters plus neutral `check-fragments.json` and optional `--enforcement` seam for `norma`, ablation-ledger staleness checks, Nix packaging hooks for `agent-skills-nix` and `agent-skills-nixpkgs`, and the 3-skill pilot suite.
- **Declarative harness specifications (`agent-harness-specs`):** harness-agnostic taxonomies, per-harness YAML leaves, claim-level citations, and experiment observation ledgers sharing the unified `citena` witness and ledger schemas.

## CLI commands

```bash
plans [-C <dir>] check  [plan] [--plans <dir>] [--json] [--stale]          # validate schema, links, lifecycle, order, cycles, and staleness
plans [-C <dir>] ready  [plan] [--plans <dir>] [--json]                    # group unblocked transitions into parallel waves
plans [-C <dir>] status [plan] [--open] [--stale] [--plans <dir>] [--json] # render portfolio totals and domain rollups
plans [-C <dir>] graph  [plan] [--plans <dir>] [--format mermaid|dot]      # export the cross-plan dependency DAG
```
