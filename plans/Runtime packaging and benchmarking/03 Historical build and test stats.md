---
state: proposed
needs:
  - startup-and-build-benchmarking
touches:
  - dev/flake.nix
  - dev/flake.lock
  - dev/flake-module.nix
  - tests.edn
---

# Historical build and test stats

## Observed state

Test timings and build or startup benchmarks are ephemeral terminal output with no commit-linked `git-perf` recording, regression auditing, or trend visualization wired through `github:nhooey/nix-perf` and `clojure-repl-nix`.

## Desired state

- `dev/flake-module.nix` wires `github:nhooey/nix-perf` (`nixPerf`, matching `citena` `3ed00fc`) together with `github:nhooey/clojure-repl-nix` (`tests-junit`) so commit-linked metrics are stored in `git notes` under `refs/notes/perf-v3` with zero custom `git-perf` Nix derivations or bespoke recording scripts:
  - **Test suite and per-test statistics:** `tests-junit` runs Kaocha with `:kaocha.plugin/profiling` and `:kaocha.plugin/junit-xml` writing into a per-run directory under `${XDG_CACHE_HOME:-$HOME/.cache}/agent-skills-citena/` (never inside Nix `$out` or fixed `/tmp/*`), and `nix-perf` imports suite and individual test-case durations directly into the current commit's `git-perf` note via `git perf import junit`.
  - **Build, closure, and startup statistics:** `nix-perf` records canonical metric names (`cli.<variant>.build_ms`, `cli.<variant>.verify_ms`, `cli.<variant>.help_ms`, `build.<attr>.duration_s`, `closure.<variant>.bytes`) straight into `git-perf` notes from `bench-variants`, `bench-build`, and `nix path-info -S`.
  - **Regression auditing and trend reports:** `nix-perf` exposes `stats-record`, `stats-audit` (`git perf audit` against historical baselines), `stats-report` (`git perf report` rendering self-contained HTML trend charts into `${XDG_CACHE_HOME:-$HOME/.cache}/agent-skills-citena/perf-report.html`), and `stats-sync` (explicitly fetching/pushing `refs/notes/perf-v3` on demand) in `devshells.default`.
- `nix flake check` keeps `$out` strictly deterministic (printing Kaocha `:profiling` summaries only to stdout for `nix log`, never writing JUnit XML or timestamps to `$out`).

## Transition

- Configure `tests.edn` with `:kaocha.plugin/profiling` (always on for stdout timing) and the `tests-junit` toggle from `clojure-repl-nix` targeting the per-run cache directory.
- Configure `nixPerf` in `dev/flake-module.nix` (`stats-record`, `stats-audit`, `stats-report`, `stats-sync`) to ingest `tests-junit` JUnit XML alongside `bench-variants` and `bench-build` metrics into `refs/notes/perf-v3`.
- Verify end-to-end recording, `stats-audit`, and `stats-report` inside `nix develop` without modifying tracked files or Nix `$out` determinism.
