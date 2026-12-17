# agent-skills-citena

Cited skill composition, provenance tracking, and declarative linter-fragment compiler built on the skill-agnostic `citena` library.

- **Cited skill composition:** compose reusable agent skills from anchored upstream excerpts and local rulebooks.
- **Provenance tracking:** preserve source ancestry, dispositions, and rationale separately from emitted skill artifacts.
- **Declarative linter fragments:** compile skill rules into reproducible linter configurations and checks.

## Development

```bash
nix develop
nix fmt
nix flake check
```
