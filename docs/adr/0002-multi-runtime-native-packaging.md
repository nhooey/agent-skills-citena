# ADR 0002: Multi-runtime JVM, Project Leyden, and GraalVM native packaging

## Status

Accepted.

## Context

`agent-skills-citena` runs inside offline `nix flake check` hooks across many skill repositories, so cold CLI startup latency, deterministic builds, and cross-platform availability directly affect developer and CI feedback loops.

## Decisions

### Multi-runtime package matrix with platform-gated GraalVM default

`flake.nix` exposes `agent-skills-citena-jvm`, `agent-skills-citena-jvm-tiered1`, `agent-skills-citena-custom-jdk` (`jlink`), `agent-skills-citena-leyden` (JDK 25 `-XX:AOTCache`), and platform-gated `agent-skills-citena-graal` (`native-image`).
`packages.<system>.default` selects `agent-skills-citena-graal` on supported platforms and falls back to `agent-skills-citena-leyden` on `x86_64-darwin` where GraalVM 25 is unavailable.
Every CLI namespace avoids `requiring-resolve` so AOT uberjars and GraalVM closed-world analysis remain static and verifiable.

### Strict `partitions.dev` split and external-binary conformance

Root `flake.nix` carries only consumer runtime inputs (`nixpkgs`, `flake-parts`, `systems`, `clj-nix`, `citena`), while development, formatting, schema parity, and cross-repo `norma` contract inputs live in `dev/flake.nix`.
`checks.<system>.conformance-{jvm,leyden,graal}` run the full `spec/fixtures/` suite against each packaged binary and assert byte-for-byte parity with the in-process Clojure API.

### Standalone Nix hook scripts and explicit `hasCheckFragments`

`nix/lib.nix` delegates `mkSkillBundle` and `mkSkillCheck` shell logic to standalone `nix/scripts/build-skill-bundle.sh` and `nix/scripts/check-skill.sh` files invoked via `builtins.readFile` and derivation environment variables.
`mkSkillBundle` requires an explicit boolean `hasCheckFragments` (default `false`) verified bidirectionally at build time rather than regex-scanning `skill.yaml`, keeping `passthru.checkFragments` accurate and fail-closed.
