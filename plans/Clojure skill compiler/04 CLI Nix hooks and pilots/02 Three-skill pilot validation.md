---
state: implemented
needs:
  - public-library-facade-and-offline-cli
touches:
  - spec/SPEC.md
  - spec/fixtures/
  - test/agent_skills_citena/conformance_test.clj
---

# Three-skill pilot validation

## Observed state

No skill-layer specification, language-agnostic conformance fixtures, or pilot skill reconstructions exist to validate `agent-skills-citena` end-to-end against real skill archetypes.

## Desired state

- `spec/SPEC.md` documents the language-agnostic Hybrid B skill manifest, `linter_rule` projection rules, neutral `check-fragments.json` and `--enforcement` contract (`norma` seam), 3-level fidelity ladder (`full | cue | omit`) + `model_absorbed` + `complete` `handbook.md` + Profile Coverage Matrix rules, ablation ledger staleness semantics, and lowercase metadata output layout conventions (`rationale.md`, `provenance.json`, `handbook.md`) layered on top of `citena`'s `spec/SPEC.md`.
- `spec/fixtures/` contains self-contained, offline, anonymized/public-safe test fixtures covering three contrasting skill archetypes plus edge-case conformance cases:
  - **Linter-heavy pilot** (modeled after `python-hygiene-functional-style` / `shell-hygiene`): exercises `linter_rule` leaves (`ruff` / `shellcheck`), all three `skill_projection` modes (`omit`, `rule_name`, `agent_reason`, including recursive empty-heading collapse on `omit`), deterministic linter-fragment emission plus neutral `check-fragments.json` and optional `--enforcement` override, and a lean `SKILL.md`.
  - **Principles-heavy pilot** (modeled after `design-hygiene`): exercises external skill and bibliographic `Work`/`Witness` `citations`, `traces_to` ancestry chains, `rejected` dispositions with `rejected_alternatives`, the 3-level fidelity ladder (`full | cue | omit` across `frontier`, `small`, `legacy`), `model_absorbed: true`, `complete` `handbook.md`, Profile Coverage Matrix in `rationale.md`, and a locked AI synthesis node (`synth.lock.json`).
  - **Source-anchored pilot** (modeled after `xtdb-skills` / `nix-flakes`): exercises deterministic nested-envelope doc anchoring (`html_element` + `exclude`) against pinned local `--source` snapshots, 4-state + `:unanchored` drift cases, `mode: absence`, `:watch` gap detection, `observation` executable ledger entries, unified `release_range` dating (`since`, `changed_in`, `differs_in`, `fails_in`), 4-state `verification_status` (including `unsupported`), `pairs` output, and checked-in ablation ledger verification with deterministic `--as-of`.
- `test/agent_skills_citena/conformance_test.clj` runs every fixture in `spec/fixtures/` both in-process against `agent-skills-citena.api` and in external-binary mode via an explicit `--bin <path>` argument so every Clojure runtime variant in [Runtime packaging and benchmarking](../../Runtime%20packaging%20and%20benchmarking/_0-overview.md) and the future [Native Rust client](../../Native%20Rust%20client/_0-overview.md) are validated against the exact same byte-for-byte contract.

## Transition

- Author `spec/SPEC.md` and the self-contained 3-skill pilot and edge-case fixtures under `spec/fixtures/`.
- Implement `test/agent_skills_citena/conformance_test.clj` supporting both in-process and external-binary execution modes, and wire it into `nix flake check`.
