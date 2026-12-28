---
state: implemented
needs:
  - foundation-goal
  - profiles-and-linter-compilation-goal
  - ablation-ledger-and-verification-goal
  - cli-nix-hooks-and-pilots-goal
---

# Clojure skill compiler

## Observed state

`master` (`7f4c252`) already ships the Plan `15` root skeleton (`flake.nix`, `flake.lock`, `dev/flake.nix`, `dev/flake.lock`, `dev/flake-module.nix`, `.agents/skills.yaml` with `family: applications`, `.envrc`, `.gitignore`, `AGENTS.md`, `CLAUDE.md`, `LICENSE`, `README.md`), while `DESIGN.md` is being reconciled or archived (`docs/design.md` or archival header).
No Clojure project files (`deps.edn`, `deps-lock.json`, `nix/toolchain.nix`, `src/`, `test/`, `resources/`), CLI entrypoint, Nix skill-packaging hooks, or pilot fixtures exist yet.

## Non-goals

- Domain-agnostic UTF-8 Markdown anchoring, 4-state + `:unanchored` drift detection, `mode: absence`, ancestry graphs, Hybrid B IR lowering, locked synthesis (`synth.lock.json`), and `tree-sitter` code-form anchoring belong to `citena` (`io.github.nhooey/citena`, Phase 1 merged on `master` at `3ed00fc`).
- Harness taxonomies, per-harness YAML specification leaves, and `tmux` probe runners belong to `agent-harness-specs`.
- Alternative runtime packages (`TieredStopAtLevel=1`, `customJdk`, JDK Leyden AOT cache, GraalVM `native-image`) and `github:nhooey/nix-perf` benchmarking and historical statistics belong to [Runtime packaging and benchmarking](../Runtime%20packaging%20and%20benchmarking/_0-overview.md) so they never block core delivery or pilot iteration.
- Rewriting `agent-skills-citena` in Rust belongs to [Native Rust client](../Native%20Rust%20client/_0-overview.md); this plan implements the complete skill layer in Clojure as a direct `deps.edn` client of `citena` so schemas, linter projectors, and pilot skills iterate at REPL speed.
- Hybrid A prose-first authoring (`SKILL.src.md` with custom `{#rule-id}` block attributes) is deferred until Phase 1 Hybrid B validates the 3 pilot skills.
- Zero-dependency Babashka direct loading of Clojure core namespaces is out of scope (`bb` is used for standalone `tools/` scripts only).
- Automated multi-model `pass^k` orchestration runners, full 4-level FRBR modeling, formal Toulmin/AIF argumentation sub-graphs, and self-hosting spec-to-code generation are out of scope for Phase 1; this plan verifies checked-in ablation ledgers offline and validates pilots with manual or semi-automated A/B spot checks first.

## Rabbit holes

> [!WARNING]
> Never duplicate or fork `citena`'s anchoring, hashing, drift detection, ancestry traversal, YAML 1.2 parsing, or synthesis-lock logic inside `agent-skills-citena`; consume `citena.api` (`3ed00fc`) exclusively through its documented extension seams (`:leaf-handlers`, `:extension-keys`, `:node-classifier`, `:primary-output`, `:projectors`, `:ledger-detail-schemas`, `:as-of`, `:synthesizer`, `:source-store`, `:policy-checks`) so improvements and a future Rust port stay decoupled.

- Do not parse YAML manifests with SnakeYAML 1.1 (`clj-yaml` defaults), because it silently coerces unquoted ISO dates to `java.util.Date` and `on`/`no` to booleans; reuse `citena.yaml` (`org.snakeyaml/snakeyaml-engine`, YAML 1.2 Core Schema).
- Do not dump cryptic raw linter codes (`SIM108`, `D100`, `SC2086`) verbatim into `SKILL.md`; project cryptic rules through concise `agent` reasons via `:leaf-handlers` `:render-markdown` while keeping raw rule syntax in the emitted linter config fragments.
- Do not make agent hooks own or duplicate lint rules, and never emit executable `.nix` code or arbitrary shell commands from skill manifests; emit strictly pure data config files and restrict `hook_triggers` to a closed allowlist of known linter target keywords mapped by Nix-side wrapper templates while `nix flake check` remains the single source of truth.
- Do not require network calls, live LLM calls, or live ablation execution during `verify`, `build`, or `nix flake check`; both synthesis (`synth.lock.json`) and ablation ledgers are verified strictly offline against committed snapshots.
- Do not check in generated JSON Schema files or put remote HTTP/HTTPS `$id` URLs in `packages.<system>.schemas` (`#/$defs/` + `$schema`, bundled via `citena schema bundle` against `defs.schema.json`), and never write wall-clock timings, timestamps, or `junit.xml` files into any Nix derivation `$out`.
- Do not require heavy YAML ceremony for simple rules; every skill metadata field beyond the minimal rule body must stay optional with sensible defaults in `resources/agent_skills_citena/defaults.yaml`.

## Architecture and domain split

`agent-skills-citena` follows the same **pure functional core, thin effectful shell** architecture as `citena`, structured as a downstream Clojure library (`io.github.nhooey/agent-skills-citena`) and offline CLI (`agent-skills-citena`) wired into `citena.api`:

- **[01 Foundation](01%20Foundation/_0-overview.md):** consumer-clean root `flake.nix` (`nixpkgs`, `flake-parts`, `systems`, `clj-nix` with `inputs.devshell.follows = ""`, `citena` at `3ed00fc` with pin-parity check), `nix/toolchain.nix` (`pinnedJdk` JDK 25 + `pinnedClojure`), dev-only `dev/flake.nix` + `dev/flake-module.nix` (`partitions.dev`, `clojure-repl-nix`, `devshell`, `document-skills`, `nix-perf`, `treefmt-nix`), `resources/agent_skills_citena/VERSION` + `defaults.yaml`, Malli skill-extension schemas (`linter_rule`, `cue`, `profile_modes`, `model_absorbed`, `SKILL.md` frontmatter, ablation `:details`), and purely Nix-generated `packages.<system>.schemas` (`agent-skills-citena schema export` + `citena schema bundle`) validated offline in `checks.<system>.schemas` against YAML 1.2 fixtures (`test/fixtures/schemas/*.yaml`).
- **[02 Profiles and linter compilation](02%20Profiles%20and%20linter%20compilation/_0-overview.md):** 3-level fidelity ladder (`full | cue | omit`) via `profile_modes`, `cue` pre-pass before `citena.api/compose`, `:node-classifier` `omit` handling with `model_absorbed: true`, non-pruning `complete` human handbook (`$out/meta/<name>/handbook.md`), Profile Coverage Matrix in `rationale.md`, `linter_rule` `:leaf-handlers` using `citena` `3ed00fc`'s shipped `:render-markdown` seam, 5 built-in pure-data composable linter-fragment `:projectors` (`ruff`, `shellcheck`, `clippy`, `clj-kondo`, `statix`) plus neutral `check-fragments.json` and optional `--enforcement` seam for `norma`, and `SKILL.md` frontmatter via `:primary-output` and multi-profile orchestration.
- **[03 Ablation ledger and verification](03%20Ablation%20ledger%20and%20verification/_0-overview.md):** offline ablation-ledger staleness verification (`with_skill`/`without_skill` `pass^k`/`pass@k`, token delta, top-level `artifact_hashes` match, `ablation_policy: warn | strict | off`, deterministic `:as-of` clock) extending `citena`'s unified observation ledger (`observed_at`, `outcome`, `artifact_hashes`, `max_age_days`, `release_range`, `:details`), `:watch` gap checks, `observation` leaf verification, 4-state + `:unanchored` drift and `mode: absence`, 4-state `verification_status` (including `unsupported`), and reviewer-ready `pairs` output with offline `--source TREE` overrides.
- **[04 CLI Nix hooks and pilots](04%20CLI%20Nix%20hooks%20and%20pilots/_0-overview.md):** deep public library facade (`agent-skills-citena.api`), hardened GraalVM-safe static-dispatch offline `agent-skills-citena` CLI (`babashka/cli`, `--format human|json`, `--enforcement`, `compose-linters`, `schema export`), base `packages.<system>.agent-skills-citena` (`agent-skills-citena-jvm`), end-to-end Hybrid B validation across three contrasting pilot skills plus language-agnostic skill conformance fixtures, and zero-IFD composable Nix library hooks (`mkSkillBundle` with partitioned `$out/{skills,profiles,meta,linters}` outputs including `handbook.md` and `check-fragments.json`, `mkSkillCheck`, `composeLinterFragments`) for `agent-skills-nix` / `agent-skills-nixpkgs` / `nix flake check`.

```mermaid
flowchart LR
  d01["01 Foundation"]
  d02["02 Profiles and linter compilation"]
  d03["03 Ablation ledger and verification"]
  d04["04 CLI Nix hooks and pilots"]

  d01 --> d02
  d01 --> d03
  d02 --> d04
  d03 --> d04
```

See [`_1-decisions.md`](_1-decisions.md) for client integration trade-offs, prior-art reuse selections, linter-to-skill bridging policy, 3-level fidelity ladder design, neutral `check-fragments.json` (`norma` seam), and Hybrid B staging.

## Desired state

- Consumer-clean root `flake.nix`, `nix/toolchain.nix`, `dev/flake.nix` + `dev/flake-module.nix` (`partitions.dev`), `deps.edn`, and `deps-lock.json` package `agent-skills-citena` cleanly on top of `io.github.nhooey/citena` (`3ed00fc`) using `clj-nix` (`jdkRunner = pinnedJdk`), `clojure-repl-nix`, `numtide/devshell`, and `treefmt-nix` (`programs.rumdl-check`, `markdown-sentence-per-line` via `document-skills`), keeping `devShells.default` free of built package derivations.
- Pure Clojure namespaces under `src/agent_skills_citena/` extend `citena.api` cleanly via `:leaf-handlers`, `:extension-keys`, `:node-classifier`, `:primary-output`, `:projectors`, `:ledger-detail-schemas`, `:policy-checks`, and `:as-of` to compile Hybrid B skill trees into lean model-tiered `SKILL.md` files, pure-data composable linter fragments + neutral `check-fragments.json`, `rationale.md` (with Profile Coverage Matrix), `provenance.json`, and `handbook.md` with zero filesystem, clock, or network I/O.
- `src/agent_skills_citena/schema.clj` is the sole checked-in schema source of truth, and `packages.<system>.schemas` generates self-contained offline Draft 2020-12 JSON Schema definitions (`#/$defs/`, `$schema`, zero remote `$id`) purely in Nix via `agent-skills-citena schema export` + `citena schema bundle` (resolving `urn:citena:schema:` against `citena`'s `defs.schema.json`), validated offline in `checks.<system>.schemas` against `test/fixtures/schemas/*.yaml`.
- Nix flake library helpers (`lib.*`) compile skills into partitioned `$out/{skills,profiles,meta,linters}` bundles (`$out/meta/<name>/{rationale.md,provenance.json,handbook.md}`, `$out/linters/<name>/check-fragments.json`) and compose linter fragments offline via `agent-skills-citena compose-linters` with zero IFD inside `nix flake check` for `agent-skills-nix`, `agent-skills-nixpkgs`, and consumer repositories.
- Three contrasting pilot skills (linter-heavy, principles-heavy, and source-anchored) and `spec/fixtures/` skill conformance fixtures pass byte-for-byte both in-process and via the external CLI binary.

### Check

- `nix flake check` passes on `aarch64-darwin` and `x86_64-linux`, running `treefmt`, `clj-kondo`, Kaocha unit and `test.check` property tests (with `:kaocha.plugin/profiling` stdout timings and deterministic `$out`), offline Draft 2020-12 schema validation (`checks.<system>.schemas` with `check-jsonschema` and `com.networknt/json-schema-validator` against `test/fixtures/schemas/*.yaml`), and the full 3-skill pilot and conformance suite with zero network access.
- `nix-store --query --requisites "$(nix eval --raw .#devShells.<system>.default.drvPath)"` does not contain any `agent-skills-citena` package derivation.
- Every schema in `packages.<system>.schemas` validates offline with zero remote `$id` references, and every pilot and conformance fixture in `spec/fixtures/` passes byte-for-byte.
- `plans check` passes with zero errors.
