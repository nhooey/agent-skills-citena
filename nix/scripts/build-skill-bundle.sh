#!/usr/bin/env bash
set -euo pipefail

: "${agentSkillsCitenaBin:?}"
: "${skillSrc:?}"
: "${skillName:?}"
: "${out:?}"
: "${TMPDIR:?}"
: "${allProfiles:?}"
: "${includeProfileMetadata:?}"
: "${hasCheckFragments:?}"
: "${sourceSpecs:=}"
: "${skillProfile:=}"
: "${enforcementFile:=}"
: "${asOf:=}"

work="${TMPDIR}/work"
mkdir -p "${work}/raw"

args=(
  build
  --project "${skillSrc}"
  --out "${work}/raw"
)

if [ -n "${sourceSpecs}" ]; then
  while IFS= read -r spec; do
    if [ -n "${spec}" ]; then
      args+=(--source "${spec}")
    fi
  done <<<"${sourceSpecs}"
fi

if [ -n "${skillProfile}" ]; then
  args+=(--profile "${skillProfile}")
fi

if [ "${allProfiles}" = "1" ]; then
  args+=(--all-profiles)
fi

if [ -n "${enforcementFile}" ]; then
  args+=(--enforcement "${enforcementFile}")
fi

if [ -n "${asOf}" ]; then
  args+=(--as-of "${asOf}")
fi

if [ "${includeProfileMetadata}" = "1" ]; then
  args+=(--include-profile-metadata)
fi

"${agentSkillsCitenaBin}" "${args[@]}"

mkdir -p "${out}/skills/${skillName}"
cp "${work}/raw/SKILL.md" "${out}/skills/${skillName}/SKILL.md"

if [ -d "${work}/raw/model-tiers" ]; then
  mkdir -p "${out}/skills/${skillName}/model-tiers"
  shopt -s nullglob
  for tier_file in "${work}/raw/model-tiers"/*.md; do
    cp "${tier_file}" "${out}/skills/${skillName}/model-tiers/$(basename "${tier_file}")"
  done
fi

mkdir -p "${out}/meta/${skillName}"
for required_meta in rationale.md provenance.yaml view-model.json CITATIONS.md; do
  if [ ! -f "${work}/raw/${required_meta}" ]; then
    printf 'Expected %s for skill %s\n' "${required_meta}" "${skillName}" >&2
    exit 1
  fi
  cp "${work}/raw/${required_meta}" "${out}/meta/${skillName}/${required_meta}"
done

if [ -f "${work}/raw/handbook.md" ]; then
  cp "${work}/raw/handbook.md" "${out}/meta/${skillName}/handbook.md"
fi

if [ -d "${work}/raw/linters" ]; then
  mkdir -p "${out}/linters/${skillName}"
  shopt -s dotglob nullglob
  cp -r "${work}/raw/linters/"* "${out}/linters/${skillName}/"
fi

check_fragments_path="${out}/linters/${skillName}/check-fragments.yaml"
if [ "${hasCheckFragments}" = "1" ] && [ ! -f "${check_fragments_path}" ]; then
  printf 'Expected check-fragments.yaml for skill %s (hasCheckFragments = true)\n' "${skillName}" >&2
  exit 1
fi

if [ "${hasCheckFragments}" = "0" ] && [ -f "${check_fragments_path}" ]; then
  printf 'Unexpected check-fragments.yaml for skill %s (set hasCheckFragments = true)\n' "${skillName}" >&2
  exit 1
fi
