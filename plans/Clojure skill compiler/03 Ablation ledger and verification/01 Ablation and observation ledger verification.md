---
state: implemented
needs:
  - skill-schemas-and-json-schema-export
touches:
  - src/agent_skills_citena/ablation.clj
  - test/agent_skills_citena/ablation_test.clj
---

# Ablation and observation ledger verification

## Observed state

No pure ablation-ledger evaluator or staleness checker exists to validate checked-in `with-skill` vs `without-skill` trial ledgers against compiled `SKILL.md` outputs.

## Desired state

- `src/agent_skills_citena/ablation.clj` implements pure, offline ablation-ledger verification layered directly on `citena`'s unified observation ledger (`observed_at`, 3-state `outcome` in `confirmed | changed | inconclusive`, top-level `artifact_hashes`, `max_age_days`, `release_range`, and typed nested `:details` via `:ledger-detail-schemas`):
  - **Content-hash freshness:** uses `citena`'s top-level `artifact_hashes` (`{"SKILL.md" "sha256:..."}`) as the single source of truth for compiled `SKILL.md` hashes (with no duplicate hash key in `:details`), comparing it alongside `:details` `profile` against the currently compiled `SKILL.md` bytes and flagging mismatches as stale.
  - **Reliability and cost checks:** validates nested `:details` fields (`profile`, `model_id`, `trials_k`, `with_skill: {:pass_at_k :pass_pow_k}`, `without_skill: {:pass_at_k :pass_pow_k}`, `token_delta`, `grader_kind`) against configurable policy thresholds from `resources/agent_skills_citena/defaults.yaml` (flagging rules or skills with zero measured `pass_pow_k` lift or negative efficiency for review).
  - **Configurable `ablation_policy`:** honors `ablation_policy: warn | strict | off` from `resources/agent_skills_citena/defaults.yaml` (defaulting to `warn` for missing or hash-stale ledgers so everyday skill iteration stays unblocked, with `--strict-ablation` opt-in for release gates).
  - **Deterministic clock injection:** forwards `:as-of` (ISO-8601 instant, default `nil`) directly to `citena.api` when checking `max_age_days` against `observed_at` so `nix flake check` and unit tests remain 100% deterministic without reading wall-clock system time unless requested via CLI `--as-of`.
  - **Executable observation parity:** surfaces `observation` leaf status, 4-state `verification_status` (`verified | partial | unverified | unsupported`), and unified `release_range` (`since`, `changed_in`, `differs_in`, `fails_in`) from `citena.api/verify` in one unified skill verification report.
- `test/agent_skills_citena/ablation_test.clj` tests fresh, missing, hash-drifted, age-stale, regressed (`pass_pow_k` drop), `changed`, and `inconclusive` ledger states across `warn`, `strict`, and `off` policies purely in memory.

## Transition

- Implement `src/agent_skills_citena/ablation.clj` using `citena.result` envelopes, `:ledger-detail-schemas`, and deterministic `:as-of` clock injection.
- Add unit and property tests in `test/agent_skills_citena/ablation_test.clj`.
