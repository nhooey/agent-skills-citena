# agent-skills-citena

Cited skill composition, provenance tracking, model-tier projections, and `norma` v`1.0` check-fragment emission built on the skill-agnostic `io.github.nhooey/citena` library.
Architecture decision records live in `docs/adr/`.

## Build and test

- `nix develop`: enters the development shell; project skills are declared in `.agents/skills.yaml` and reconciled into `.agents/skills/` via `direnv`.
- `nix fmt`: formats Clojure, Nix, Markdown, and YAML files with `treefmt` (`cljfmt`, `nixfmt`, `rumdl-check`, `yamlfmt`, `markdown-sentence-per-line`).
- `nix flake check`: verifies formatting, `clj-kondo`, unit and property tests, Draft 2020-12 schema parity, `jvm`/`leyden`/`graal` CLI conformance, `nix-hooks`, `citena-pin-parity`, and cross-repo `norma` v`1.0` schema and conformance fixture parity; stage new files before running it so Nix evaluates tracked paths.

## Layout

- `flake.nix`: root consumer-facing flake using `flake-parts` `partitions.dev`, exporting `default` (`agent-skills-citena-graal` or `agent-skills-citena-leyden`), `agent-skills-citena-{jvm,jvm-tiered1,custom-jdk,leyden,graal}`, `schemas`, and `lib.{mkSkillBundle,mkSkillCheck}`.
- `dev/`: development-only flake inputs (`dev/flake.nix`, `dev/flake.lock`, including `nix-dev-modules` and `norma`) and contributor module (`dev/flake-module.nix`).
- `src/agent_skills_citena/`: pure Clojure core (`defaults`, `schema`, `profiles`, `linters`, `ablation`, `verify`, `emit`, `api`) and static AOT/GraalVM-safe CLI shell (`cli`).
- `spec/`: specification (`SPEC.md`) and offline conformance pilot fixtures (`spec/fixtures/`).
- `docs/adr/`: architecture decision records.
