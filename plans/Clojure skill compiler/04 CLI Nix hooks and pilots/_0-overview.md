---
state: implemented
needs:
  - public-library-facade-and-offline-cli
  - three-skill-pilot-validation
  - nix-flake-check-and-skill-packaging-hooks
---

# CLI Nix hooks and pilots

## Observed state

No public Clojure facade (`agent-skills-citena.api`), offline CLI (`agent-skills-citena`), Nix flake helper library (`lib.*`) for `agent-skills-nix` / `agent-skills-nixpkgs`, or 3-skill pilot conformance suite exists yet.

## Non-goals

- Sweeping every skill across all repositories is out of scope until the 3 contrasting pilot skills validate authoring ergonomics, linter-fragment composition, locked synthesis, and 4-state drift checks.
- Implementing custom Nix build runners or bundling compiled `agent-skills-citena` packages into `devShells.default` is out of scope.
- Building the alternative runtime packaging matrix (`tiered1`, `custom-jdk`, `leyden`, platform-gated `graal`) and `github:nhooey/nix-perf` benchmarks and historical statistics belongs to [Runtime packaging and benchmarking](../../Runtime%20packaging%20and%20benchmarking/_0-overview.md).

## Rabbit holes

> [!WARNING]
> Keep `agent-skills-citena.cli` a razor-thin I/O shell with GraalVM-safe static dispatch (zero `requiring-resolve`) over `agent-skills-citena.api`; never put profile filtering, linter merging, or ablation staleness logic in CLI flag handlers, and never let `verify` or `build` perform network I/O.

- Do not couple Nix flake helpers to hardcoded repository paths or private repo names; parameterize every Nix builder over explicit `src`, `sources` (pinned flake inputs), `profile`, optional `enforcement`, and target linter outputs.
- Do not let pilot skills bloat into sprawling multi-hundred-line manifests; use the 3 pilots explicitly to catch and eliminate authoring friction before scaling up.

## Subsystem contract

`04 CLI Nix hooks and pilots` packages the pure skill compiler behind a small deep Clojure facade (`agent-skills-citena.api`), an offline `babashka/cli` binary (`agent-skills-citena` / `packages.<system>.agent-skills-citena-jvm`), deterministic Nix flake helpers for `agent-skills-nix` / `agent-skills-nixpkgs` / `nix flake check`, and a language-agnostic `spec/fixtures/` skill conformance and 3-skill pilot suite.

## Desired state

- `src/agent_skills_citena/api.clj` and `src/agent_skills_citena/cli.clj` expose the complete skill workflow (`verify`, `build`, `compose-linters`, `drift`, `recover`, `synth`, `pairs`, `provenance`, `schema export`) offline with CLI security hardening, a documented exit-code truth table, optional `--enforcement <effective-enforcement.json>` (`norma` seam), and `--format human|json` output modes.
- Three contrasting Hybrid B pilot skills (linter-heavy, principles-heavy, and source-anchored) plus language-agnostic `spec/fixtures/` conformance cases pass byte-for-byte both in-process and via explicit `--bin <path>` external-binary execution.
- `flake.nix` exports pure, zero-IFD Nix library functions (`lib.mkSkillBundle` with partitioned `$out/{skills,profiles,meta,linters}` outputs including `$out/meta/<name>/{rationale.md,provenance.json,handbook.md}` and `$out/linters/<name>/check-fragments.json`, `lib.mkSkillCheck`, and `lib.composeLinterFragments` invoking `agent-skills-citena compose-linters`) verified directly against the 3 pilot fixtures with real linter binary smoke tests (`ruff`, `shellcheck`, `clj-kondo`, `statix`) inside `nix flake check`.

### Check

- `nix flake check` compiles and verifies all three pilot skills, runs the full `spec/fixtures/` skill conformance suite, and executes real linter binary smoke tests offline with zero network access.
- Consumer-style Nix check derivations built with `lib.mkSkillBundle`, `lib.mkSkillCheck`, and `lib.composeLinterFragments` succeed deterministically with zero IFD on `aarch64-darwin` and `x86_64-linux`.
