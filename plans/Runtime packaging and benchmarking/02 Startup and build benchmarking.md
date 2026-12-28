---
state: proposed
needs:
  - multi-runtime-nix-packages
touches:
  - dev/flake.nix
  - dev/flake.lock
  - dev/flake-module.nix
---

# Startup and build benchmarking

## Observed state

No `github:nhooey/nix-perf` (`nixPerf`) benchmark configuration exists in `dev/flake-module.nix` to measure startup latency, Nix build times, closure sizes, or Nix evaluation flamegraphs for `agent-skills-citena`.

## Desired state

- `dev/flake.nix` and `dev/flake-module.nix` import `inputs.nix-perf.flakeModules.default` and configure `nixPerf` (matching `citena` `3ed00fc`) with zero hand-rolled benchmark shell scripts, writing ephemeral JSON, SVG, and Markdown artifacts only into per-run `mktemp -d` or `${XDG_CACHE_HOME:-$HOME/.cache}/agent-skills-citena/` directories (never fixed `/tmp/*` paths or Nix `$out`):
  - **Variant startup and pilot benchmarks (`bench-variants`):** runs `hyperfine` over `--help`, `build`, and `verify` against the 3-skill pilot fixtures across all host-supported `packages.<system>.agent-skills-citena-*` variants, emitting `hyperfine.json` and a readable Markdown summary table alongside `nix path-info -Sh` closure sizes.
  - **Build and evaluation benchmarks (`bench-build`):** runs `nix-fast-build` over the build matrix and optionally profiles Nix evaluation with `nix eval --eval-profiler flamegraph` + `flamegraph`.
- `devshells.default` in `dev/flake-module.nix` exposes the `nix-perf`-provided `bench` command category (`bench-variants`, `bench-build`) without adding any dev-only inputs to root `flake.nix`.

## Transition

- Pin `github:nhooey/nix-perf` in `dev/flake.nix`, import `inputs.nix-perf.flakeModules.default` in `dev/flake-module.nix`, and declare the `nixPerf` target matrix for `agent-skills-citena-*` variants and pilot fixture workloads.
- Run `bench-variants` and `bench-build` inside `nix develop` and verify all outputs land cleanly in the per-run directory with zero dirty workspace files.
