#!/usr/bin/env bash
set -euo pipefail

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

# 1. Verify strict $out/{skills,profiles,meta,linters} partitioning on bundle01
assert_file "${bundle01}/skills/hygiene-linter-pilot/SKILL.md"
assert_absent "${bundle01}/skills/hygiene-linter-pilot/rationale.md"
assert_absent "${bundle01}/skills/hygiene-linter-pilot/provenance.json"
assert_absent "${bundle01}/skills/hygiene-linter-pilot/handbook.md"
assert_absent "${bundle01}/skills/hygiene-linter-pilot/linters"
assert_file "${bundle01}/meta/hygiene-linter-pilot/rationale.md"
assert_file "${bundle01}/meta/hygiene-linter-pilot/provenance.json"
assert_file "${bundle01}/meta/hygiene-linter-pilot/handbook.md"
assert_file "${bundle01}/linters/hygiene-linter-pilot/ruff.toml"
assert_file "${bundle01}/linters/hygiene-linter-pilot/.shellcheckrc"
assert_file "${bundle01}/linters/hygiene-linter-pilot/shellcheck.flags"
assert_file "${bundle01}/linters/hygiene-linter-pilot/clj-kondo.edn"
assert_file "${bundle01}/linters/hygiene-linter-pilot/check-fragments.json"

# Verify --enforcement override behavior between bundle01 and bundle01Enforced
if grep -Fq "Avoid mutable default arguments" "${bundle01}/skills/hygiene-linter-pilot/SKILL.md"; then
  echo "bundle01 unexpectedly included omitted B006 reason" >&2
  exit 1
fi
grep -Fq "Avoid mutable default arguments" "${bundle01Enforced}/skills/hygiene-linter-pilot/SKILL.md"

# 2. Verify allProfiles partitioning on bundle02
assert_absent "${bundle02}/skills"
for profile in frontier legacy small; do
  assert_file "${bundle02}/profiles/${profile}/skills/principles-design-pilot/SKILL.md"
  assert_absent "${bundle02}/profiles/${profile}/skills/principles-design-pilot/rationale.md"
  assert_absent "${bundle02}/profiles/${profile}/skills/principles-design-pilot/provenance.json"
  assert_absent "${bundle02}/profiles/${profile}/skills/principles-design-pilot/handbook.md"
done
assert_file "${bundle02}/meta/principles-design-pilot/rationale.md"
assert_file "${bundle02}/meta/principles-design-pilot/provenance.json"
assert_file "${bundle02}/meta/principles-design-pilot/handbook.md"

# 3. Verify bundle03 partitioning
assert_file "${bundle03}/skills/source-anchored-pilot/SKILL.md"
assert_file "${bundle03}/meta/source-anchored-pilot/rationale.md"
assert_file "${bundle03}/meta/source-anchored-pilot/provenance.json"
assert_file "${bundle03}/meta/source-anchored-pilot/handbook.md"
assert_file "${bundle03}/linters/source-anchored-pilot/statix.toml"
assert_file "${bundle03}/linters/source-anchored-pilot/check-fragments.json"

# 4. Verify all three mkSkillCheck derivations succeeded
assert_file "${check01}"
assert_file "${check02}"
assert_file "${check03}"

# 5. Verify zero-IFD composeLinterFragments merged all 4 linter targets
assert_file "${composedLinters}/linters/ruff.toml"
assert_file "${composedLinters}/linters/.shellcheckrc"
assert_file "${composedLinters}/linters/shellcheck.flags"
assert_file "${composedLinters}/linters/clj-kondo.edn"
assert_file "${composedLinters}/linters/statix.toml"
assert_file "${composedLinters}/linters/check-fragments.json"
assert_file "${composedLinters}/linters/hook-triggers.json"
jq -e '.fragments | length == 5' "${composedLinters}/linters/check-fragments.json" >/dev/null

# 6. Run real offline linter binary smoke tests via mkHookTriggers wrappers
export RUFF_CACHE_DIR="${TMPDIR}/ruff-cache"
"${hookTriggers}/bin/skill-hook-ruff" "${samplesDir}/sample.py"
"${hookTriggers}/bin/skill-hook-shellcheck" "${samplesDir}/sample.sh"
"${hookTriggers}/bin/skill-hook-clj-kondo" "${samplesDir}/sample.clj"
"${hookTriggers}/bin/skill-hook-statix" "${samplesDir}/sample.nix"

printf 'nix-hooks ok\n' > "${out}"
