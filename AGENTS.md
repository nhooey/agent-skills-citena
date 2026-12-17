# agent-skills-citena

Cited skill composition, provenance tracking, and declarative linter-fragment compiler built on the skill-agnostic `citena` library.
Plans live in `plans/`.

## Build and test

- `nix develop`: enters the development shell; project skills are declared in `.agents/skills.yaml` and reconciled into `.agents/skills/` via `direnv`.
- `nix fmt`: formats Nix and YAML files with `treefmt` (`nixfmt`, `yamlfmt`).
- `nix flake check`: verifies formatting and development-partition checks; stage new files before running it so Nix evaluates tracked paths.

## Layout

- `flake.nix`: root consumer-facing flake using `flake-parts` `partitions.dev`.
- `dev/`: development-only flake inputs (`dev/flake.nix`, `dev/flake.lock`) and contributor module (`dev/flake-module.nix`) holding `devShells` and `treefmt`.
- `plans/`: declarative implementation plans.
