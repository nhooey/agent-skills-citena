---
state: proposed
needs:
  - Clojure skill compiler/goal
touches:
  - Cargo.toml
  - Cargo.lock
  - crates/agent-skills-citena/
  - flake.nix
---

# Rust workspace and citena crate integration

## Observed state

No Rust workspace, `Cargo.toml`, or Rust implementation of `agent-skills-citena` exists; Phase 1 runs on Clojure (`io.github.nhooey/citena`).

## Desired state

- `crates/agent-skills-citena/` implements the skill client layer in Rust against `citena`'s Rust library crate using `serde`, `schemars`, and exhaustive `match` over `linter_rule`, `skill_projection`, 3-level profile fidelity (`full | cue | omit` + `model_absorbed`), neutral `check-fragments.json` / `--enforcement`, and ablation-ledger sum types.
- `flake.nix` builds `packages.<system>.agent-skills-citena-rust` offline via `crane` or `buildRustPackage` on `aarch64-darwin` and `x86_64-linux` without breaking existing Clojure comparison packages during transition.
- Source-anchored skills gain access to `citena`'s Phase 2 `tree-sitter` code-form anchors without changing skill manifest ergonomics.

## Transition

- Initialize `Cargo.toml` and `crates/agent-skills-citena/` depending on `citena`'s Rust crate.
- Port 3-level profile fidelity (`full | cue | omit`, `model_absorbed`, `complete` `handbook.md`, Profile Coverage Matrix), `linter_rule` fragment projectors + neutral `check-fragments.json` / `--enforcement`, `SKILL.md` frontmatter emission, ablation-ledger verification, and the offline CLI behind the exact `spec/SPEC.md` contract.
- Add `packages.<system>.agent-skills-citena-rust` to `flake.nix`.
