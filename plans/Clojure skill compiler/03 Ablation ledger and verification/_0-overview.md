---
state: implemented
needs:
  - ablation-and-observation-ledger-verification
  - reviewer-pairs-and-offline-source-verification
---

# Ablation ledger and verification

## Observed state

No offline ablation-ledger staleness checker, `observation` leaf verifier integration, `:watch` gap check wrapper, or `pairs` claim-vs-source skill reviewer output exists in `src/agent_skills_citena/`.

## Non-goals

- Implementing an automated multi-model LLM ablation runner or live network/API test harness is out of scope for Phase 1; this domain verifies checked-in ablation ledgers strictly offline and leaves live trial execution to external scripts or manual A/B spot checks.
- Reimplementing 4-state + `:unanchored` drift detection, `mode: absence`, `html_element` + `exclude` anchoring, `citena`'s unified observation ledger (`observed_at`, `outcome`, `artifact_hashes`, `max_age_days`, `release_range`, `:as-of`), or `:watch` anchor math is out of scope; this domain delegates to `citena.api` (`3ed00fc`) and adds skill-specific staleness, `pass^k`, and reviewer reporting semantics.

## Rabbit holes

> [!WARNING]
> Never let `verify` or `nix flake check` invoke an LLM or reach out to the network to refresh an ablation ledger or external source tree; stale ledgers and drifted upstream sources must surface as deterministic offline diagnostics.

- Do not treat `inconclusive` ablation or observation entries as silent passes in strict mode; preserve the explicit 3-state `outcome` semantics (`confirmed | changed | inconclusive`) and 4-state `verification_status` (`verified | partial | unverified | unsupported`) aligned with `citena` and `agent-harness-specs`.
- Do not drop proven v1 capabilities from `nhooey/skill-authoring-skills` (`:watch` gap detection, `pairs` claim-vs-source output, `observation` executable examples, unified `release_range` dating `since`/`changed_in`/`differs_in`/`fails_in`, and offline `--source TREE` verification).

## Subsystem contract

`03 Ablation ledger and verification` adds strictly offline skill-verification checks on top of `citena.api/verify` and `citena.api/pairs`: ablation-ledger staleness (`with_skill`/`without_skill` `pass^k` and `pass@k`, token delta, top-level `artifact_hashes` match, `ablation_policy: warn | strict | off` via `:ledger-detail-schemas` and `:as-of`), unified `release_range` checks, `observation` and `:watch` reporting, and reviewer-ready `pairs` output against local `--source TREE` checkouts.

## Desired state

- Checked-in ablation ledgers conforming to `citena`'s unified observation ledger schema (`observed_at`, `outcome`, top-level `artifact_hashes` `{"SKILL.md" "sha256:..."}`, `max_age_days`, `release_range`, nested `:details`) verify offline against the compiled `SKILL.md` content hash, profile, model baseline, and configured `ablation_policy` (`warn | strict | off`, defaulting to `warn` with `--strict-ablation` opt-in for release gates) with zero network calls.
- Skill verification preserves v1 `:watch` gap detection, `observation` executable ledger validation, unified `release_range` dating (`since`, `changed_in`, `differs_in`, `fails_in`), 4-state `verification_status` (including `unsupported`), `pairs` claim-vs-source reviewer output, and offline `--source TREE` overrides.

### Check

- Kaocha unit and property tests verify fresh, hash-stale, age-stale, `changed`, and `inconclusive` ablation ledgers, `:watch` gap reporting, `release_range` validation, and `pairs` output formatting strictly in memory.
