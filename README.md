# agent-skills-citena

Cited skill composition, provenance tracking, model-tier projections, and `norma` v`1.0` check-fragment emission built in Clojure on the skill-agnostic `io.github.nhooey/citena` library.

- **Cited skill composition:** compose multi-tier agent skills (`frontier` in `SKILL.md`, plus `standard` and `compact` in `model-tiers/{standard,compact}.md` with `<!-- tier: ... -->` headers) using a 3-level fidelity ladder (`full`, `cue`, `omit`) and `model_absorbed` shorthand while enforcing zero citation or provenance leakage into `SKILL.md`.
- **Companion human projections:** emit `view-model.json` and GitHub-native `CITATIONS.md` under `meta/<name>/` (alongside `rationale.md`, `provenance.yaml`, and `handbook.md`), and inspect skills interactively via `agent-skills-citena render --format <json|md|html> [--single-file]` and `agent-skills-citena serve`.
- **`norma` v`1.0` wire contract:** emit canonical skill-agnostic `linters/check-fragments.yaml` catalogs for `norma` to compile into staged native linter configs, and consume `norma`'s `effective-enforcement.yaml` fail-closed (compressing prose only when `wiring_status == "verified"`, `highest_strength == "deterministic"`, `fail_policy == "fail_closed"`, and an active deterministic gate bucket is present).
- **Nix packaging hooks:** expose `lib.mkSkillBundle` (with `passthru.checkFragments` omitted cleanly when absent) and `lib.mkSkillCheck`, plus GraalVM native-image and JVM packages (`packages.<system>.default`).
- **Offline JSON Schemas:** export Draft 2020-12 skill-owned JSON Schemas (`ablation-details`, `linter-rule`, `skill`) directly from the built binary via `nix build .#schemas`.

## Development

```bash
nix develop
menu
tests
lint
nix fmt
nix flake check
```
