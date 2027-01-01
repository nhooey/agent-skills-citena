#!/usr/bin/env bash
set -euo pipefail

: "${bundle01:?}" "${bundle01CheckFragments:?}" "${bundle01Enforced:?}"
: "${bundle02:?}" "${bundle03:?}" "${bundle03CheckFragments:?}"
: "${check01:?}" "${check02:?}" "${check03:?}" "${citenaSchemas:?}" "${out:?}"

vm_schema="${citenaSchemas}/view-model.schema.json"
if [ ! -f "${vm_schema}" ]; then
  echo "Missing citena view-model.schema.json at ${vm_schema}" >&2
  exit 1
fi

assert_file() {
  if [ ! -f "$1" ]; then
    echo "Expected file missing: $1" >&2
    exit 1
  fi
}

assert_absent() {
  if [ -e "$1" ]; then
    echo "Unexpected file present: $1" >&2
    exit 1
  fi
}

assert_skill_clean() {
  local skill_md="$1"
  if grep -Eq '\[\^|source_id|witness_id|sha256:[0-9a-fA-F]{8,}|data-(originalurl|versionurl|versiondate)' "${skill_md}"; then
    echo "Forbidden citation or provenance token leaked into ${skill_md}" >&2
    exit 1
  fi
}

assert_only_skill_md() {
  local skill_dir="$1"
  local entries
  entries="$(ls -A "${skill_dir}")"
  if [ "${entries}" != "SKILL.md" ]; then
    printf 'Expected only SKILL.md under %s, found:\n%s\n' "${skill_dir}" "${entries}" >&2
    exit 1
  fi
}

assert_meta_projections() {
  local meta_dir="$1"
  assert_file "${meta_dir}/rationale.md"
  assert_file "${meta_dir}/provenance.yaml"
  assert_file "${meta_dir}/handbook.md"
  assert_file "${meta_dir}/view-model.json"
  assert_file "${meta_dir}/CITATIONS.md"
  check-jsonschema --schemafile "${vm_schema}" "${meta_dir}/view-model.json"
}

# 1. Verify strict $out/{skills,meta,linters} partitioning and passthru.checkFragments on bundle01
assert_file "${bundle01}/skills/hygiene-linter-pilot/SKILL.md"
assert_only_skill_md "${bundle01}/skills/hygiene-linter-pilot"
assert_skill_clean "${bundle01}/skills/hygiene-linter-pilot/SKILL.md"
assert_absent "${bundle01}/skills/hygiene-linter-pilot/CITATIONS.md"
assert_absent "${bundle01}/skills/hygiene-linter-pilot/view-model.json"
assert_absent "${bundle01}/skills/hygiene-linter-pilot/rationale.md"
assert_absent "${bundle01}/skills/hygiene-linter-pilot/provenance.yaml"
assert_absent "${bundle01}/skills/hygiene-linter-pilot/handbook.md"
assert_absent "${bundle01}/skills/hygiene-linter-pilot/linters"
assert_meta_projections "${bundle01}/meta/hygiene-linter-pilot"
grep -Fq "ruff.b006" "${bundle01}/meta/hygiene-linter-pilot/CITATIONS.md"
grep -Fq "shellcheck.sc2086" "${bundle01}/meta/hygiene-linter-pilot/CITATIONS.md"
grep -Fq "ruff.f401" "${bundle01}/meta/hygiene-linter-pilot/CITATIONS.md"
grep -Fq "clj-kondo.unused-binding" "${bundle01}/meta/hygiene-linter-pilot/CITATIONS.md"
assert_file "${bundle01}/linters/hygiene-linter-pilot/check-fragments.yaml"
assert_file "${bundle01CheckFragments}"

# Verify --enforcement override behavior between bundle01 and bundle01Enforced
assert_only_skill_md "${bundle01Enforced}/skills/hygiene-linter-pilot"
assert_skill_clean "${bundle01Enforced}/skills/hygiene-linter-pilot/SKILL.md"
assert_meta_projections "${bundle01Enforced}/meta/hygiene-linter-pilot"
if grep -Fq "Avoid mutable default arguments" "${bundle01}/skills/hygiene-linter-pilot/SKILL.md"; then
  echo "bundle01 unexpectedly included omitted B006 reason" >&2
  exit 1
fi
grep -Fq "Avoid mutable default arguments" "${bundle01Enforced}/skills/hygiene-linter-pilot/SKILL.md"

# 2. Verify allProfiles unified layout on bundle02 (SKILL.md = frontier + model-tiers/{standard,compact}.md)
assert_file "${bundle02}/skills/principles-design-pilot/SKILL.md"
assert_skill_clean "${bundle02}/skills/principles-design-pilot/SKILL.md"
assert_file "${bundle02}/skills/principles-design-pilot/model-tiers/standard.md"
assert_skill_clean "${bundle02}/skills/principles-design-pilot/model-tiers/standard.md"
assert_file "${bundle02}/skills/principles-design-pilot/model-tiers/compact.md"
assert_skill_clean "${bundle02}/skills/principles-design-pilot/model-tiers/compact.md"
grep -Fq "<!-- tier: standard -->" "${bundle02}/skills/principles-design-pilot/model-tiers/standard.md"
grep -Fq "<!-- tier: compact -->" "${bundle02}/skills/principles-design-pilot/model-tiers/compact.md"
assert_absent "${bundle02}/skills/principles-design-pilot/CITATIONS.md"
assert_absent "${bundle02}/skills/principles-design-pilot/view-model.json"
assert_absent "${bundle02}/skills/principles-design-pilot/rationale.md"
assert_absent "${bundle02}/skills/principles-design-pilot/provenance.yaml"
assert_absent "${bundle02}/skills/principles-design-pilot/handbook.md"
assert_absent "${bundle02}/profiles"
assert_meta_projections "${bundle02}/meta/principles-design-pilot"
grep -Fq "## Cited engineering advice" "${bundle02}/meta/principles-design-pilot/CITATIONS.md"
grep -Fq "## Personal preferences" "${bundle02}/meta/principles-design-pilot/CITATIONS.md"

# 3. Verify bundle03 partitioning, passthru.checkFragments, origin buckets, Robust Links, and norma badges
assert_file "${bundle03}/skills/source-anchored-pilot/SKILL.md"
assert_only_skill_md "${bundle03}/skills/source-anchored-pilot"
assert_skill_clean "${bundle03}/skills/source-anchored-pilot/SKILL.md"
assert_meta_projections "${bundle03}/meta/source-anchored-pilot"
grep -Fq "## Cited engineering advice" "${bundle03}/meta/source-anchored-pilot/CITATIONS.md"
grep -Fq "## Personal preferences" "${bundle03}/meta/source-anchored-pilot/CITATIONS.md"
grep -Fq "## Uncited rules" "${bundle03}/meta/source-anchored-pilot/CITATIONS.md"
grep -Fq "archived 2026-04-01T12:00:00Z" "${bundle03}/meta/source-anchored-pilot/CITATIONS.md"
grep -Fq "statix.w01" "${bundle03}/meta/source-anchored-pilot/CITATIONS.md"
assert_file "${bundle03}/linters/source-anchored-pilot/check-fragments.yaml"
assert_file "${bundle03CheckFragments}"

# 4. Verify all three mkSkillCheck derivations succeeded
assert_file "${check01}"
assert_file "${check02}"
assert_file "${check03}"

printf 'nix-hooks ok\n' >"${out}"
