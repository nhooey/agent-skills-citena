#!/usr/bin/env bash
set -euo pipefail

: "${agentSkillsCitenaBin:?}"
: "${skillSrc:?}"
: "${out:?}"
: "${strict:?}"
: "${strictAblation:?}"
: "${noDrift:?}"
: "${publicOnly:?}"
: "${sourceSpecs:=}"
: "${skillProfile:=}"
: "${enforcementFile:=}"
: "${asOf:=}"
: "${targetRelease:=}"
: "${ablationPolicy:=}"

args=(
  verify
  --project "${skillSrc}"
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

if [ -n "${enforcementFile}" ]; then
  args+=(--enforcement "${enforcementFile}")
fi

if [ -n "${asOf}" ]; then
  args+=(--as-of "${asOf}")
fi

if [ -n "${targetRelease}" ]; then
  args+=(--target-release "${targetRelease}")
fi

if [ "${strict}" = "1" ]; then
  args+=(--strict)
fi

if [ "${strictAblation}" = "1" ]; then
  args+=(--strict-ablation)
fi

if [ -n "${ablationPolicy}" ]; then
  args+=(--ablation-policy "${ablationPolicy}")
fi

if [ "${noDrift}" = "1" ]; then
  args+=(--no-drift)
fi

if [ "${publicOnly}" = "1" ]; then
  args+=(--public-only)
fi

"${agentSkillsCitenaBin}" "${args[@]}"
printf 'ok\n' >"${out}"
