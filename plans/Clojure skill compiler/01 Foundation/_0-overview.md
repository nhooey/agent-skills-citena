---
state: implemented
needs:
  - clojure-and-nix-bootstrap
  - skill-schemas-and-json-schema-export
---

# Foundation

## Observed state

`master` (`7f4c252`) already ships the Plan `15` root skeleton (`flake.nix`, `flake.lock`, `dev/flake.nix`, `dev/flake.lock`, `dev/flake-module.nix`, `.agents/skills.yaml` with `family: applications`, `.envrc`, `.gitignore`, `AGENTS.md`, `CLAUDE.md`, `LICENSE`, `README.md`), while `DESIGN.md` is being reconciled or archived (`docs/design.md` or archival header).
No Clojure project files (`deps.edn`, `deps-lock.json`, `nix/toolchain.nix`, `src/`, `test/`, `resources/`), skill schemas, or Nix-generated `packages.<system>.schemas` exist yet.

## Non-goals

- Implementing core anchoring, drift detection, ancestry graphs, or synthesis-lock schemas belongs to `citena` (`3ed00fc`); this domain only defines skill-layer extensions that compose with `citena.schema`.
- Implementing linter-fragment projectors, profile filtering logic, or Nix skill-packaging hooks belongs to Domains `02` through `04`.

## Rabbit holes

> [!WARNING]
> Do not hardcode skill-layer defaults (profile names, default linter projection mode, ablation staleness windows, or output filenames) inside Clojure source namespaces; keep every default in `resources/agent_skills_citena/defaults.yaml` and merge sparse overrides cleanly.

- Do not include compiled `agent-skills-citena` package derivations inside `devShells.default`, so `nix develop` and `direnv` remain instant.
- Do not check in generated JSON Schema files or emit remote HTTP/HTTPS `$id` URLs in `packages.<system>.schemas`; keep `src/agent_skills_citena/schema.clj` as the sole checked-in schema source of truth and bundle `packages.<system>.schemas` purely in Nix via `citena schema bundle` so offline validators resolve every `$ref` locally.

## Subsystem contract

`01 Foundation` establishes the reproducible Clojure + `clj-nix` + `partitions.dev` (`dev/flake.nix`, `dev/flake-module.nix`, `clojure-repl-nix`, `numtide/devshell`) workspace depending on `io.github.nhooey/citena` (`3ed00fc`), shipped `VERSION` and `defaults.yaml`, and closed Malli skill-extension schemas bundled purely in Nix as `packages.<system>.schemas`.

## Desired state

- Consumer-clean root `flake.nix`, `nix/toolchain.nix` (`pinnedJdk` JDK 25 + `pinnedClojure`), `dev/flake.nix` + `dev/flake-module.nix`, `deps.edn`, `deps-lock.json`, `tests.edn`, `.cljfmt.edn`, `.clj-kondo/config.edn`, `resources/agent_skills_citena/VERSION`, and `resources/agent_skills_citena/defaults.yaml` bootstrap the Clojure project cleanly with the `citena` (`3ed00fc`) flake input, `clojure-repl-nix` for warm `nREPL` + `tests-junit`, and a `checks.<system>` pin-parity check asserting `inputs.citena.rev == deps.edn :git/sha`.
- `src/agent_skills_citena/schema.clj` is the sole checked-in schema source of truth defining closed Malli schemas for skill frontmatter, `linter_rule` extension leaves, 3-level `profile_modes` (`full | cue | omit`) + `cue` + `model_absorbed`, linter-target configs, and ablation ledgers, generating `packages.<system>.schemas` purely in Nix via `agent-skills-citena schema export` + `citena schema bundle` (resolving `urn:citena:schema:` against `citena`'s `defs.schema.json`) and validating offline in `checks.<system>.schemas` against YAML 1.2 fixtures (`test/fixtures/schemas/*.yaml`).

### Check

- `nix flake check` passes `treefmt`, `clj-kondo`, `citena` pin-parity verification, Kaocha schema/defaults tests, and `checks.<system>.schemas` offline against `test/fixtures/schemas/*.yaml`.
- `nix develop -c menu` displays the `repl` and `dev` command categories with zero builtin shadows, and `devShells.default` does not pull any compiled `agent-skills-citena` derivation.
