# Project plans

This directory holds version-controlled declarative plan graphs under `plans/<plan>/`.
Each plan organizes work by domain rather than by task kind, keeping observed reality, timeless desired invariants, and concrete transition steps inside each node.

## Active plans

| Plan                                                                                          | Ownership boundary                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                |
| --------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| [Clojure skill compiler](Clojure%20skill%20compiler/_0-overview.md)                           | Skill-specific Clojure library (`io.github.nhooey/agent-skills-citena`) and offline CLI (`agent-skills-citena`) built directly on `io.github.nhooey/citena`, owning `SKILL.md` frontmatter, the 3-level model-tier fidelity ladder (`full \| cue \| omit`) across `frontier` / `standard` / `compact` plus `complete` human `handbook.md` and Profile Coverage Matrix, `norma` v`1.0` `check-fragments.yaml` emission and fail-closed `effective-enforcement.yaml` consumption, ablation-ledger staleness verification, Nix `mkSkillBundle` / `mkSkillCheck` hooks (`passthru.checkFragments`), and pilot conformance validation. |
| [Runtime packaging and benchmarking](Runtime%20packaging%20and%20benchmarking/_0-overview.md) | Multi-runtime Nix package matrix (`agent-skills-citena-jvm`, `agent-skills-citena-jvm-tiered1`, `agent-skills-citena-custom-jdk`, `agent-skills-citena-leyden`, and platform-gated `agent-skills-citena-graal` excluding `x86_64-darwin`), `github:nhooey/nix-perf` benchmarking (`hyperfine`, `nix-fast-build`, Nix evaluation flamegraphs), and commit-linked historical build and test statistics via `nix-dev-modules` (`tests-junit`) and `git-perf`.                                                                                                                                                                        |

## Portfolio dependency map

`Clojure skill compiler` delivers the complete skill-layer schema, `norma` v`1.0` check-fragment seam, Nix hooks, and pilot conformance suite on top of `io.github.nhooey/citena`; `Runtime packaging and benchmarking` adds multi-runtime native packaging and performance telemetry on top:

```mermaid
flowchart LR
  clj["Clojure skill compiler (library, CLI, Nix hooks, 3-skill pilots)"]
  bench["Runtime packaging and benchmarking (variants, nix-perf)"]

  clj --> bench
```

## Cross-repository boundaries

`agent-skills-citena` owns the skill-composition and check-fragment extraction layer between `citena` and `norma`:

- **Core engine, canonical schemas, and conformance (`citena`):** UTF-8 nested-envelope anchoring (`html_element` + `exclude`), 4-state + `:unanchored` drift detection, `mode: absence`, `citena pin`, `citena schema bundle` + `defs.schema.json`, unified work/witness and observation-ledger schemas, dispositions and dual-audience reasons, hybrid-determinism composition IR (`:extension-keys` + `:extensions`), locked synthesis (`synth.lock.yaml`), core multi-output emitters (`rationale.md`, `provenance.yaml`), offline `--source` snapshots, and `citena.api` extension seams.
- **Check composition and stage policy (`norma`):** sole compiler of native linter/check configs (`ruff`, `shellcheck`, `clippy`, `clj-kondo`, `statix`, `golangci-lint`, `rumdl`, `ast-grep`, `command-guard`, `rubric-bundle`), multi-stage policy resolver, wiring auditor, and owner of canonical v`1.0` `check-fragments.yaml` and `effective-enforcement.yaml` schemas and conformance fixtures.
- **Skill composition (`agent-skills-citena`):** `SKILL.md` frontmatter and `model-tiers/{standard,compact}.md` projections, 3-level model-tier fidelity ladder (`full | cue | omit`, `model_absorbed`, `complete` `handbook.md`, Profile Coverage Matrix), `linter_rule` leaves emitting `norma` v`1.0` `check-fragments.yaml`, fail-closed `effective-enforcement.yaml` consumption, ablation-ledger staleness checks, and Nix packaging hooks (`mkSkillBundle` with `passthru.checkFragments` and `mkSkillCheck`).

## CLI commands

```bash
plans [-C <dir>] check  [plan] [--plans <dir>] [--json] [--stale]          # validate schema, links, lifecycle, order, cycles, and staleness
plans [-C <dir>] ready  [plan] [--plans <dir>] [--json]                    # group unblocked transitions into parallel waves
plans [-C <dir>] status [plan] [--open] [--stale] [--plans <dir>] [--json] # render portfolio totals and domain rollups
plans [-C <dir>] graph  [plan] [--plans <dir>] [--format mermaid|dot]      # export the cross-plan dependency DAG
```
