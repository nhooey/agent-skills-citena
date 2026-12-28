---
state: implemented
needs:
  - model-tier-profile-pruning
  - linter-rule-leaves-and-fragment-projectors
touches:
  - src/agent_skills_citena/emit.clj
  - test/agent_skills_citena/emit_test.clj
---

# Skill frontmatter and multi-output emitter

## Observed state

No skill-layer multi-output projector exists to wrap `citena.emit` with `SKILL.md` YAML frontmatter, profile-aware output layouts, and composable linter fragments.

## Desired state

- `src/agent_skills_citena/emit.clj` composes cleanly with `citena.api/compose` and `citena.api/build` (`3ed00fc`) via `:primary-output`, `:node-classifier`, `:leaf-handlers`, and `:projectors` to return a pure deterministic sorted map `{relative-path -> utf8-content}`:
  - **Single-profile (`--profile <p>`):** applies `agent-skills-citena.profiles`'s pure `cue` pre-pass before executing `citena.api/build` with `<p>`'s `:node-classifier` and `:primary-output {:path "SKILL.md" :transform prepend-frontmatter}`, prepending canonical YAML 1.2 frontmatter (`name`, `description`, optional `tags`, and optional profile metadata) validated against `agent-skills-citena.schema` onto `citena`'s clean composed body.
  - **Multi-profile (`--all-profiles`), `complete` `handbook.md`, and Profile Coverage Matrix:** runs the `cue` pre-pass + `citena.api/compose` (plus `synth.lock.json` verification) once per configured profile `p` to emit `profiles/<p>/SKILL.md`, renders the non-pruning `complete` human handbook view to `handbook.md` (at `full` fidelity, including `model_absorbed` concepts and full explanations of `linter_rule` concepts, excluding only `rejected`/`superseded`, placed strictly under `$out/meta/<name>/handbook.md` so it never leaks into `$out/skills/<name>/`), and runs one unpruned `:emit-primary? false` `citena.api/build` pass for shared `provenance.json`, `rationale.md` (including the Profile Coverage Matrix across `complete`, `legacy`, `small`, `frontier`, and `linters`), and `linters/<target>.*` plus neutral `linters/check-fragments.json` (honoring optional `--enforcement <effective-enforcement.json>`).
  - **Duplicate-path and privacy guards:** relies on `citena.emit`'s duplicate-path failure check and `citena.privacy` universal redaction, guaranteeing zero `maintainer` reasons, zero `handbook.md` leakage, zero inline hashes or border selectors, and zero private witness paths in any emitted `SKILL.md` or linter fragment.
- `test/agent_skills_citena/emit_test.clj` exercises Hybrid B (YAML rule tree + Markdown micro-templates) end-to-end in memory via `citena.api`, confirming byte-identical outputs across repeated runs for single-profile, multi-profile, `complete` `handbook.md`, Profile Coverage Matrix, `check-fragments.json`, and `--enforcement` layouts.

## Transition

- Implement `src/agent_skills_citena/emit.clj` composing `citena.api/build` with `agent-skills-citena.profiles` and `agent-skills-citena.linters`.
- Add Hybrid B snapshot, multi-profile matrix, `handbook.md`, `check-fragments.json`, and privacy-redaction tests in `test/agent_skills_citena/emit_test.clj`.
