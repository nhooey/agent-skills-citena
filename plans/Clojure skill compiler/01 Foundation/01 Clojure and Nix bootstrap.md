---
state: implemented
touches:
  - flake.nix
  - flake.lock
  - dev/flake.nix
  - dev/flake.lock
  - dev/flake-module.nix
  - nix/toolchain.nix
  - deps.edn
  - deps-lock.json
  - tests.edn
  - .cljfmt.edn
  - .clj-kondo/config.edn
  - .gitignore
  - .agents/skills.yaml
  - README.md
  - resources/agent_skills_citena/VERSION
  - resources/agent_skills_citena/defaults.yaml
---

# Clojure and Nix bootstrap

## Observed state

`master` (`7f4c252`) already ships the Plan `15` root skeleton (`flake.nix`, `flake.lock`, `dev/flake.nix`, `dev/flake.lock`, `dev/flake-module.nix`, `.agents/skills.yaml` with `family: applications`, `.envrc`, `.gitignore`, `AGENTS.md`, `CLAUDE.md`, `LICENSE`, `README.md`), while `DESIGN.md` is being reconciled or archived (`docs/design.md` or archival header).
No `deps.edn`, `deps-lock.json`, `nix/toolchain.nix`, `tests.edn`, `.cljfmt.edn`, `.clj-kondo/config.edn`, `resources/agent_skills_citena/VERSION`, or `resources/agent_skills_citena/defaults.yaml` exists yet.

## Desired state

- Root `flake.nix` stays consumer-clean (`nixpkgs`, `flake-parts`, `systems`, `clj-nix` with `inputs.devshell.follows = ""`, and `citena` pinned at `3ed00fc` with `.follows` deduplication) and delegates all contributor tooling to `partitions.dev`.
- Dev-only inputs live strictly in `dev/flake.nix` (`dev-nixpkgs`, `dev-flake-parts`, `dev-systems`, `clojure-repl-nix`, `devshell`, `document-skills`, `nix-perf`, `treefmt-nix`) wired via `dev/flake-module.nix`.
- `nix/toolchain.nix` pins `pinnedJdk` (JDK 25, matching `citena` `3ed00fc`) and `pinnedClojure`, threading them into `clj-nix` (`jdkRunner = pinnedJdk`), `clojure-repl-nix`, and a `devshell.startup.link-jdk` hook creating gitignored `$PRJ_ROOT/nix-jdk`.
- `deps.edn` (locked in `deps-lock.json`, documenting `:git/url` + `:git/sha` for `clj-nix` consumption of `io.github.nhooey/citena` at `3ed00fc` plus a `:local/root` alias override for simultaneous multi-repo REPL work) pins maintained upstream libraries:
  - **Runtime:** `io.github.nhooey/citena` (`3ed00fc`, bringing `citena.yaml` on `org.snakeyaml/snakeyaml-engine` and RFC 8785 JCS via `io.github.erdtman/java-json-canonicalization`), `metosin/malli`, `cheshire/cheshire`, and `babashka/cli`.
  - **Development and testing:** `:dev` and `:test` (`lambdaisland/kaocha`, `lambdaisland/kaocha-junit-xml`, `org.clojure/test.check`, `com.networknt/json-schema-validator`, `org.tomlj/tomlj` for validating emitted TOML fragments).
- `dev/flake-module.nix` configures `github:nhooey/clojure-repl-nix` for warm `nREPL` and `tests-junit` (instead of hand-rolling REPL wrappers) alongside `devshells.default` contributor tools (`pinnedClojure`, `babashka`, `clj-kondo`, `cljfmt`, `check-jsonschema`, `jq`, `git`) and categorized dev commands (`tests` with `:kaocha.plugin/profiling`, `lint`, `update-deps`, `update-flake`).
- `treefmt-nix` in `dev/flake-module.nix` formats Nix (`programs.nixfmt`), Clojure (`programs.cljfmt`), YAML (`programs.yamlfmt`), and Markdown (`programs.rumdl-check` plus `treefmt.settings.formatter.markdown-sentence-per-line` from `document-skills`), wired into `checks.<system>` alongside `clj-kondo`, deterministic Kaocha tests, and a `citena` pin-parity check asserting `inputs.citena.rev == deps.edn :git/sha`.
- `resources/agent_skills_citena/VERSION` holds the canonical version string and `resources/agent_skills_citena/defaults.yaml` defines complete shipped defaults (default model-tier profiles `frontier`/`small`/`legacy` with default `full` fidelity, default `linter_rule` `skill_projection: omit`, `ablation_policy: warn` supporting `warn | strict | off`, ablation staleness thresholds, lowercase metadata filenames `rationale.md`/`provenance.json`/`handbook.md` alongside `SKILL.md`, and linter output directory layout), while `.gitignore` anchors `/result`, `/result-*`, `/nix-jdk`, `/target`, and `/.nrepl-port`.
- `.agents/skills.yaml` (`family: applications`) and `README.md` reflect the Clojure Phase 1 skill compiler consuming `io.github.nhooey/citena` (`3ed00fc`).

## Transition

- Update consumer-clean `flake.nix`, add `nix/toolchain.nix` (`pinnedJdk` JDK 25 + `pinnedClojure`), and wire `dev/flake.nix` + `dev/flake-module.nix` (`clojure-repl-nix`, `devshell`, `document-skills`, `nix-perf`, `treefmt-nix`, and the `inputs.citena.rev == deps.edn :git/sha` pin-parity check).
- Create `deps.edn` (including `org.tomlj/tomlj` in `:test`), `tests.edn`, `.cljfmt.edn`, `.clj-kondo/config.edn`, `resources/agent_skills_citena/VERSION`, and `resources/agent_skills_citena/defaults.yaml`, then generate `deps-lock.json` via `clj-nix#deps-lock`.
- Extend `.gitignore`, `.agents/skills.yaml`, and `README.md` for Clojure development, and reconcile repo skills with `agent-skills-nix#reconcile`.
- Verify `nix flake check`, `nix develop -c menu`, and `nix-store --query --requisites` on the devshell derivation.
