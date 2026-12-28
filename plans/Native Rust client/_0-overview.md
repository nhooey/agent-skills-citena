---
state: proposed
needs:
  - rust-workspace-and-citena-crate-integration
  - skill-conformance-parity-and-nix-cutover
---

# Native Rust client

## Observed state

Phase 1 targets Clojure (JVM) via [Clojure skill compiler](../Clojure%20skill%20compiler/_0-overview.md) to iterate rapidly alongside `citena`'s Clojure core engine; no Rust `Cargo.toml`, Rust skill crate, or native `agent-skills-citena` CLI binary exists yet.

## Non-goals

- Starting the Rust client port before `citena`'s `Native Rust port` crate and `agent-skills-citena`'s `spec/fixtures/` 3-skill pilot conformance suite are complete is out of scope.
- Changing manifest schemas, `linter_rule` semantics, model-tier profile rules, or output formats during the port is out of scope; the Rust client must match the Clojure compiler byte-for-byte on `spec/fixtures/`.

## Rabbit holes

> [!WARNING]
> Do not let the Rust port diverge from `spec/SPEC.md`, `packages.<system>.schemas`, or `spec/fixtures/`; every schema or behavior change must land in the language-agnostic spec and fixtures first.

- Do not re-implement domain-agnostic anchoring, drift detection, or `tree-sitter` code-form resolution inside `agent-skills-citena`; consume them directly from `citena`'s Rust crate.

## Architecture and domain split

Once `citena`'s Rust crate and `agent-skills-citena`'s `spec/fixtures/` stabilize (and empirical data from [Runtime packaging and benchmarking](../Runtime%20packaging%20and%20benchmarking/_0-overview.md) shows when a `<10 ms` zero-JRE binary is warranted for `nix flake check` across consumer repos), this plan ports the thin skill client layer to Rust in two leaves:

- **[01 Rust workspace and citena crate integration](01%20Rust%20workspace%20and%20citena%20crate%20integration.md):** `Cargo.toml`, `crane`/`buildRustPackage` Nix packaging, `serde` + `schemars` skill extension types, and direct integration with `citena`'s Rust library crate (including `tree-sitter` code-form anchors for source-anchored skills).
- **[02 Skill conformance parity and Nix cutover](02%20Skill%20conformance%20parity%20and%20Nix%20cutover.md):** byte-for-byte verification against `spec/fixtures/` and `packages.<system>.schemas`, `nix-perf` comparison against the Clojure runtime variants, and switching `packages.<system>.default` and `nix/lib.nix` over to the native binary.

## Desired state

- A static native Rust `agent-skills-citena` library and CLI binary built on `citena`'s Rust crate achieves `<10 ms` cold startup and minimal Nix closure size on `aarch64-darwin` and `x86_64-linux`.
- The Rust binary passes 100% of `spec/fixtures/` byte-for-byte, validates against `packages.<system>.schemas`, and replaces the Clojure runtime transparently behind `nix/lib.nix` without breaking any skill repository.

### Check

- `nix flake check` builds the Rust `agent-skills-citena` binary offline, passes every fixture in `spec/fixtures/` byte-for-byte, and passes all `test/nix/` consumer checks on `aarch64-darwin` and `x86_64-linux`.
- `nix-perf` (`git perf audit`) confirms `<10 ms` CLI startup and reduced Nix closure size compared to Clojure baselines.
