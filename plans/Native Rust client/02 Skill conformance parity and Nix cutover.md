---
state: proposed
needs:
  - rust-workspace-and-citena-crate-integration
touches:
  - flake.nix
  - dev/flake-module.nix
  - nix/lib.nix
---

# Skill conformance parity and Nix cutover

## Observed state

`packages.<system>.default` and `nix/lib.nix` target the Clojure runtime variants; no byte-for-byte conformance verification or Nix cutover to the Rust client binary exists.

## Desired state

- Running `test/agent_skills_citena/conformance_test.clj` with `--bin ./result/bin/agent-skills-citena` (pointing at `agent-skills-citena-rust`) passes 100% of `spec/fixtures/` byte-for-byte and matches offline Draft 2020-12 `packages.<system>.schemas` validation.
- `nixPerf` in `dev/flake-module.nix` (`github:nhooey/nix-perf`, from [Runtime packaging and benchmarking](../Runtime%20packaging%20and%20benchmarking/_0-overview.md)) records direct side-by-side startup and closure comparisons between `agent-skills-citena-rust` and the Clojure build matrix in `git-perf`.
- `packages.<system>.default` and `nix/lib.nix` switch cleanly to `agent-skills-citena-rust`, keeping all consumer `agent-skills-nix`, `agent-skills-nixpkgs`, and `nix flake check` interfaces unchanged.

## Transition

- Run `test/agent_skills_citena/conformance_test.clj` and `test/nix/` against `agent-skills-citena-rust` and fix any byte-level discrepancies.
- Register `agent-skills-citena-rust` in `nixPerf` (`dev/flake-module.nix`) and record comparative `hyperfine` and closure benchmarks in `git-perf`.
- Switch `packages.<system>.default` and `nix/lib.nix` to the native Rust binary and retire the Clojure runtime packages once parity is confirmed.
