---
state: proposed
needs:
  - Clojure skill compiler/goal
  - multi-runtime-nix-packages
  - startup-and-build-benchmarking
  - historical-build-and-test-stats
---

# Runtime packaging and benchmarking

Adds multi-runtime JVM, Project Leyden, and GraalVM native-image Nix packages plus `nix-perf` startup benchmarking and commit-linked test statistics.

## Observed state

[Clojure skill compiler](../Clojure%20skill%20compiler/_0-overview.md) ships the base `packages.<system>.agent-skills-citena` (`agent-skills-citena-jvm`) package and deterministic Kaocha `:profiling` checks, with no alternative JVM/Leyden/GraalVM build matrix or `github:nhooey/nix-perf` benchmark and commit-linked `git-perf` configuration wired into `dev/flake-module.nix` yet.

## Non-goals

- Blocking [Clojure skill compiler](../Clojure%20skill%20compiler/_0-overview.md) or 3-skill pilot iteration; this plan runs independently once `packages.<system>.agent-skills-citena-jvm` and `spec/fixtures/` exist.
- Packaging classic AppCDS (superseded by JDK 25 Project Leyden `-XX:AOTCache`), running nanosecond `criterium` loop micro-benchmarks (CLI cold startup dominates), or maintaining a zero-`:deps` Babashka copy of Clojure core namespaces (`bb` is used for standalone `tools/` scripts only).
- Writing bespoke benchmark/stats shell scripts, manual `kaihowl/git-perf` Nix derivations, statistical analyzers, custom time-series databases, or custom plotters; every measurement and history layer reuses `github:nhooey/nix-perf` (`inputs.nix-perf.flakeModules.default` + `nixPerf` in `dev/flake-module.nix`, matching `citena` `3ed00fc`) alongside `clj-nix` and `clojure-repl-nix` (`tests-junit`).
- Requiring an external SaaS server or Docker database for local benchmark tracking (`nix-perf` stores `git-perf` metrics in `git notes`; `bencher-cli` remains an optional future CI upgrade).

## Rabbit holes

> [!WARNING]
> Never write wall-clock timings, timestamps, `hyperfine` outputs, or `junit.xml` files into a Nix derivation's `$out`, and never hardcode predictable `/tmp/agent-skills-citena-*` paths; let `nix-perf` and `clojure-repl-nix` write ephemeral benchmark and JUnit files into per-run `mktemp -d` or `${XDG_CACHE_HOME:-$HOME/.cache}/agent-skills-citena/` directories before recording them into `git-perf`.

- Do not hand-roll `hyperfine`, `nix-fast-build`, `flamegraph`, or `kaihowl/git-perf` packaging and scripts; consume `github:nhooey/nix-perf` via `dev/flake.nix` and `dev/flake-module.nix` (`partitions.dev`) so root `flake.nix` stays consumer-clean.
- Do not expose `packages.<system>.agent-skills-citena-graal` unconditionally on `x86_64-darwin`, because GraalVM 25 dropped Intel macOS (`nix-systems/default` includes `x86_64-darwin`); gate it via `stdenv.hostPlatform`.
- Do not train JDK 25 Leyden `-XX:AOTCacheOutput` against a temporary build-dir jar before copying it to `$out`, because classpath or jar-timestamp mismatches silently disable the cache under default `-XX:AOTMode=auto`.
- Do not include compiled `agent-skills-citena-*` packages in `devShells.default`; invoke `nix build` and `nix-perf` commands from `dev/flake-module.nix` devshell commands so `direnv` stays instant.

## Architecture and domain split

This non-blocking plan builds comparable Clojure runtime distributions for `agent-skills-citena`, measures real latency, build duration, and closure size across the 3-skill pilot fixtures via `github:nhooey/nix-perf`, and records commit-by-commit build and test trends in `git notes`:

- **[01 Multi-runtime Nix packages](01%20Multi-runtime%20Nix%20packages.md):** `agent-skills-citena-jvm`, `agent-skills-citena-jvm-tiered1`, `agent-skills-citena-custom-jdk` (`jlink` with `customJdk.jdkBase = pinnedJdk` from `nix/toolchain.nix`), `agent-skills-citena-leyden` (JDK 25 `-XX:AOTCache`), and platform-gated `agent-skills-citena-graal` (`native-image` via GraalVM tracing agent), each verified by an explicit `checks.<system>.conformance-*` derivation plus `build-*` devshell commands in `dev/flake-module.nix`.
- **[02 Startup and build benchmarking](02%20Startup%20and%20build%20benchmarking.md):** `github:nhooey/nix-perf` (`inputs.nix-perf.flakeModules.default` + `nixPerf` config in `dev/flake-module.nix`) covering `hyperfine` startup and pilot-fixture comparison, `nix-fast-build` per-derivation eval and build timing, `nix path-info -Sh` closure comparison, and Nix evaluation `flamegraph` profiling via `bench-*` devshell commands.
- **[03 Historical build and test stats](03%20Historical%20build%20and%20test%20stats.md):** `nix-perf` + `clojure-repl-nix` (`tests-junit` with `kaocha-junit-xml`) importing test, benchmark, build, and closure metrics into `refs/notes/perf-v3` with `stats-record`, `stats-audit`, `stats-report`, and `stats-sync` devshell commands.

```mermaid
flowchart LR
  core["Clojure skill compiler"]
  p01["01 Multi-runtime Nix packages"]
  p02["02 Startup and build benchmarking"]
  p03["03 Historical build and test stats"]

  core --> p01 --> p02 --> p03
```

## Desired state

- `flake.nix` exposes `agent-skills-citena-jvm`, `agent-skills-citena-jvm-tiered1`, `agent-skills-citena-custom-jdk`, `agent-skills-citena-leyden`, and platform-gated `agent-skills-citena-graal` under `packages.<system>`, while `dev/flake-module.nix` wires `inputs.nix-perf.flakeModules.default` (`nixPerf`), `build-*`, `gen-graal-config`, `bench-*`, and `stats-*` devshell commands.
- Every built runtime variant passes an explicit `checks.<system>.conformance-*` external-binary conformance derivation over `spec/fixtures/` (with `agent-skills-citena-leyden` tested under `-XX:AOTMode=on`).
- `nix-perf` `bench-*` and `stats-*` commands measure startup latency, Nix build time, closure size, and Kaocha JUnit test timings into per-run cache/temp directories and attach historical metrics to `refs/notes/perf-v3` via `git-perf`.

### Check

- Every runtime variant supported on the host platform passes its explicit `checks.<system>.conformance-*` check inside `nix flake check`, and `agent-skills-citena-leyden` passes `-XX:AOTMode=on` verification and `nix build --check`.
- `nix eval --all-systems` succeeds cleanly on `nix-systems/default` (including `x86_64-darwin` without failing on GraalVM 25).
- `bench-variants`, `bench-build`, `stats-record`, `stats-audit`, and `stats-report` run cleanly inside `nix develop` with zero writes to tracked files or Nix `$out`.
