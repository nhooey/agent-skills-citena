---
state: implemented
needs:
  - skill-schemas-and-json-schema-export
touches:
  - src/agent_skills_citena/verify.clj
  - test/agent_skills_citena/verify_test.clj
---

# Reviewer pairs and offline source verification

## Observed state

No skill-level verification coordinator exists to combine `citena.api/verify`, `citena.api/drift`, `citena.api/pairs`, `:watch` gap checks, and offline `--source TREE` overrides into skill-reviewer workflows.

## Desired state

- `src/agent_skills_citena/verify.clj` orchestrates pure skill verification on top of `citena.api` (`3ed00fc`):
  - **Unified skill `verify`:** runs `citena.api/verify` (4-state + `:unanchored` nested-envelope drift, `mode: absence`, `html_element` + `exclude` anchoring, `:watch` gap detection, `synth.lock.json` freshness, `observation` ledgers, 4-state `verification_status` including `unsupported`, `:policy-checks`) together with `linter_rule` conflict checks and `agent-skills-citena.ablation` checks, returning one structured `citena.result` report.
  - **Reviewer `pairs` view:** enriches `citena.api/pairs` (claim-vs-source excerpts side-by-side) with skill profile fidelity (`full | cue | omit`, `model_absorbed`), `linter_rule` `skill_projection` mode, and dual-audience `reasons` (`{:audience :maintainer|:agent :text ...}`) so reviewers can audit claims against upstream citations quickly.
  - **Offline `--source TREE` mapping:** translates local source-tree overrides (`source-id -> local-dir-or-in-memory-map`) directly into `citena.api`'s `:source-store` seam (compatible with `citena` `3ed00fc` offline `--source` snapshots and `citena pin`) so both `nix flake check` and local offline development verify against pinned Nix store paths or sibling checkouts with zero network access.
- `test/agent_skills_citena/verify_test.clj` verifies `:watch` gap detection, `pairs` human/JSON rendering, and offline `:source-store` resolution purely in memory.

## Transition

- Implement `src/agent_skills_citena/verify.clj` composing `citena.api/verify`, `citena.api/drift`, `citena.api/pairs`, and `agent-skills-citena.ablation`.
- Add end-to-end in-memory verification and `pairs` snapshot tests in `test/agent_skills_citena/verify_test.clj`.
