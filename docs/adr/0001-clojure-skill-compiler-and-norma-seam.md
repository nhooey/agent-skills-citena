# ADR 0001: Clojure skill compiler architecture and `norma` v`1.0` seam

## Status

Accepted.

## Context

`agent-skills-citena` compiles cited, multi-profile agent skills on top of `io.github.nhooey/citena` while keeping check compilation and enforcement placement decoupled from skill prose authoring.

## Decisions

### Direct Clojure library dependency on `io.github.nhooey/citena`

`agent-skills-citena` embeds `io.github.nhooey/citena` directly via `deps.edn` instead of shelling out to a `citena` CLI over JSON/YAML pipes.
Direct embedding injects `:leaf-handlers`, `:extension-keys`, `:node-classifier`, `:primary-output`, `:projectors`, `:ledger-detail-schemas`, `:as-of`, `:source-store`, and `:policy-checks` with zero serialization overhead and compiles into a single native or Leyden binary.
All manifests, Draft 2020-12 JSON Schemas, emitted outputs, and `spec/fixtures/` remain language-agnostic.

### `norma` v`1.0` wire boundary for check catalogs and enforcement

`agent-skills-citena` owns skill prose, citations, model-tier projection, and `linter_rule` IR leaves, while `norma` owns native tool config compilation (`ruff.toml`, `.golangci.yaml`, `.shellcheckrc`, and peers) and multi-stage check placement.
`agent-skills-citena` emits strictly `linters/check-fragments.yaml` conforming to `norma` v`1.0` and never leaks skill-only fields (`skill_projection`, `universal_enforcement`).
Optional `--enforcement <file>` inputs are validated fail-closed against `norma` v`1.0` `effective-enforcement.yaml`.

### Fail-closed `agent_reason` default projection and `frontier`-only default

`linter.default_skill_projection` defaults to `agent_reason` so unverified rules retain conceptual agent guidance rather than silently vanishing from `SKILL.md`.
Static `skill_projection: omit` fails closed unless the rule explicitly declares `universal_enforcement: true` or `--enforcement` proves verified deterministic fail-closed enforcement in `rule_summary.enforced_buckets`.
Default builds emit `frontier`-only `SKILL.md` (`allProfiles = false`), with `model-tiers/<tier>.md` opted in explicitly via `--all-profiles` or `allProfiles = true`.

### 3-level fidelity ladder, `model_absorbed`, and `complete` handbook

Nodes resolve per declared profile (`compact`, `standard`, `frontier`) across `full`, `cue`, and `omit` via a pure `cue` IR pre-pass and `:node-classifier`.
`model_absorbed: true` omits foundational basics from AI profiles while preserving full prose, citations, and maintainer rationale in the non-pruning `complete` view (`handbook.md`) and the Profile Coverage Matrix in `rationale.md`.

### Offline ablation ledgers via `citena` observation ledgers

Ablation verification reuses `citena`'s 3-state observation ledger with nested `:skill/AblationDetails` and deterministic `:as-of` clock injection, keeping `verify` and `nix flake check` completely offline.
