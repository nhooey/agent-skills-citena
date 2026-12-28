# agent-skills-citena

Cited skill composition, provenance tracking, and declarative linter-fragment compiler built in Clojure on the skill-agnostic `io.github.nhooey/citena` library.

- **Cited skill composition:** compose multi-profile agent skills (`frontier`, `small`, `legacy`, plus custom profiles) with a 3-level fidelity ladder (`full`, `cue`, `omit`) and `model_absorbed` shorthand.
- **Provenance tracking:** preserve source ancestry, dispositions, and rationale in lowercase metadata artifacts (`rationale.md`, `provenance.json`, `handbook.md`) alongside `SKILL.md`.
- **Declarative linter fragments:** compile `linter_rule` leaves into target-typed fragments (`ruff`, `shellcheck`, `clippy`, `clj-kondo`, `statix`) and neutral `check-fragments.json` manifests.
- **Offline JSON Schemas:** export Draft 2020-12 JSON Schemas directly from closed Malli definitions via `nix build .#schemas` with zero checked-in generated schema files.

## Development

```bash
nix develop
menu
tests
lint
nix fmt
nix flake check
```
