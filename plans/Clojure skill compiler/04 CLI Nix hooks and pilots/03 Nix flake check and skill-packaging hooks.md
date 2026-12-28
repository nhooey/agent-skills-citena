---
state: implemented
needs:
  - three-skill-pilot-validation
touches:
  - nix/lib.nix
  - flake.nix
  - test/nix/
---

# Nix flake check and skill-packaging hooks

## Observed state

No Nix library helpers exist to compile skills, compose declarative linter fragments, or run offline `agent-skills-citena verify` gates inside `agent-skills-nix`, `agent-skills-nixpkgs`, or consumer repository `nix flake check` derivations.

## Desired state

- `nix/lib.nix` (re-exported via `flake.nix` `lib`) provides pure, offline Nix helper functions taking explicit `pkgs`, `agent-skills-citena` package, `src`, `sources` (attrset of pinned flake inputs mapped to `--source <id>=<path>`), `profile`, and optional `enforcement` (`--enforcement <effective-enforcement.json>`):
  - **`mkSkillBundle`:** builds a deterministic derivation with strictly partitioned top-level subdirectories preventing maintainer, handbook, or linter artifacts from leaking into `agent-skills-nix` / `agent-skills-nixpkgs`:
    - `$out/skills/<name>/SKILL.md` (strictly agent-facing, directly consumable by `agent-skills-nix` / `agent-skills-nixpkgs`).
    - `$out/profiles/<profile>/skills/<name>/SKILL.md` (multi-profile outputs).
    - `$out/meta/<name>/{rationale.md,provenance.json,handbook.md}` (maintainer/audit out-of-band artifacts and the non-pruning `complete` human handbook, never leaking into `$out/skills/<name>/`).
    - `$out/linters/<name>/*` (pure-data composable linter fragments plus neutral `$out/linters/<name>/check-fragments.json` for `norma`).
  - **`mkSkillCheck`:** runs `agent-skills-citena verify --strict` offline against pinned `sources` inside `checks.<system>` with zero network access and deterministic `$out`.
  - **`composeLinterFragments`:** invokes `agent-skills-citena compose-linters` inside a single build-time `pkgs.runCommand` derivation with zero IFD to merge pure-data linter fragments from one or more skill bundles (`ruff.toml`, `clj-kondo.edn`, `.shellcheckrc` + `shellcheck.flags`, `clippy-lints.toml` + `clippy.flags` + `clippy.toml`, `statix.toml`), failing at build time on conflicting rules.
  - **Thin early-trigger hook export (optional):** maps `hook_triggers` restricted to the closed allowlist of known linter target keywords (`ruff | shellcheck | clippy | clj-kondo | statix`) via Nix-side wrapper templates to fixed binary invocations (`ruff check --config`, `clj-kondo --config`, `shellcheck` with `shellcheck.flags`, `cargo clippy --` with `clippy.flags` + `CLIPPY_CONF_DIR`, `statix check -c`) without embedding arbitrary shell commands or duplicating rule definitions.
- `test/nix/` exercises `mkSkillBundle` (verifying strict `$out/{skills,profiles,meta,linters}` partitioning), `mkSkillCheck`, `composeLinterFragments` (zero IFD), and real linter binary smoke tests (`ruff`, `shellcheck`, `clj-kondo`, `statix`) directly against the 3 pilot fixtures from `spec/fixtures/` in `checks.<system>` offline.

## Transition

- Implement `nix/lib.nix` (partitioned `mkSkillBundle`, `mkSkillCheck`, zero-IFD `composeLinterFragments` via `agent-skills-citena compose-linters`, and allowlisted wrapper templates) and wire it into `flake.nix`'s `lib` and `checks.<system>` outputs.
- Add offline Nix evaluation, build, and real linter binary smoke tests (`ruff`, `shellcheck`, `clj-kondo`, `statix`) under `test/nix/` executing against the 3 pilot fixtures with zero network access.
