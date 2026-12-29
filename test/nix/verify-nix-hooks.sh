#!/usr/bin/env bash
set -euo pipefail

: "${bundle01:?}" "${bundle01CheckFragments:?}" "${bundle01Enforced:?}"
: "${bundle02:?}" "${bundle03:?}" "${bundle03CheckFragments:?}"
: "${check01:?}" "${check02:?}" "${check03:?}" "${out:?}"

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

# 1. Verify strict $out/{skills,meta,linters} partitioning and passthru.checkFragments on bundle01
assert_file "${bundle01}/skills/hygiene-linter-pilot/SKILL.md"
assert_absent "${bundle01}/skills/hygiene-linter-pilot/rationale.md"
assert_absent "${bundle01}/skills/hygiene-linter-pilot/provenance.yaml"
assert_absent "${bundle01}/skills/hygiene-linter-pilot/handbook.md"
assert_absent "${bundle01}/skills/hygiene-linter-pilot/linters"
assert_file "${bundle01}/meta/hygiene-linter-pilot/rationale.md"
assert_file "${bundle01}/meta/hygiene-linter-pilot/provenance.yaml"
assert_file "${bundle01}/meta/hygiene-linter-pilot/handbook.md"
assert_file "${bundle01}/linters/hygiene-linter-pilot/check-fragments.yaml"
assert_file "${bundle01CheckFragments}"

# Verify --enforcement override behavior between bundle01 and bundle01Enforced
if grep -Fq "Avoid mutable default arguments" "${bundle01}/skills/hygiene-linter-pilot/SKILL.md"; then
  echo "bundle01 unexpectedly included omitted B006 reason" >&2
  exit 1
fi
grep -Fq "Avoid mutable default arguments" "${bundle01Enforced}/skills/hygiene-linter-pilot/SKILL.md"

# 2. Verify allProfiles unified layout on bundle02 (SKILL.md = frontier + model-tiers/{standard,compact}.md)
assert_file "${bundle02}/skills/principles-design-pilot/SKILL.md"
assert_file "${bundle02}/skills/principles-design-pilot/model-tiers/standard.md"
assert_file "${bundle02}/skills/principles-design-pilot/model-tiers/compact.md"
grep -Fq "<!-- tier: standard -->" "${bundle02}/skills/principles-design-pilot/model-tiers/standard.md"
grep -Fq "<!-- tier: compact -->" "${bundle02}/skills/principles-design-pilot/model-tiers/compact.md"
assert_absent "${bundle02}/skills/principles-design-pilot/rationale.md"
assert_absent "${bundle02}/skills/principles-design-pilot/provenance.yaml"
assert_absent "${bundle02}/skills/principles-design-pilot/handbook.md"
assert_absent "${bundle02}/profiles"
assert_file "${bundle02}/meta/principles-design-pilot/rationale.md"
assert_file "${bundle02}/meta/principles-design-pilot/provenance.yaml"
assert_file "${bundle02}/meta/principles-design-pilot/handbook.md"

# 3. Verify bundle03 partitioning and passthru.checkFragments
assert_file "${bundle03}/skills/source-anchored-pilot/SKILL.md"
assert_file "${bundle03}/meta/source-anchored-pilot/rationale.md"
assert_file "${bundle03}/meta/source-anchored-pilot/provenance.yaml"
assert_file "${bundle03}/meta/source-anchored-pilot/handbook.md"
assert_file "${bundle03}/linters/source-anchored-pilot/check-fragments.yaml"
assert_file "${bundle03CheckFragments}"

# 4. Verify all three mkSkillCheck derivations succeeded
assert_file "${check01}"
assert_file "${check02}"
assert_file "${check03}"

printf 'nix-hooks ok\n' >"${out}"
