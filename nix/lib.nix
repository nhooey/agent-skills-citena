let
  renderSourceArgs =
    lib: sources:
    lib.concatMapStringsSep " " (id: "--source ${lib.escapeShellArg "${id}=${sources.${id}}"}") (
      builtins.sort builtins.lessThan (builtins.attrNames sources)
    );

  optionalFlag =
    lib: flag: val:
    lib.optionalString (val != null) "${flag} ${lib.escapeShellArg "${val}"}";

  detectCheckFragments =
    src:
    let
      manifestPath = "${src}/skill.yaml";
    in
    builtins.pathExists manifestPath
    && builtins.match ".*linter_rule.*" (builtins.readFile manifestPath) != null;

  mkSkillBundle =
    {
      pkgs,
      agent-skills-citena,
      src,
      name,
      sources ? { },
      profile ? null,
      allProfiles ? false,
      enforcement ? null,
      asOf ? null,
      includeProfileMetadata ? false,
      hasCheckFragments ? null,
    }:
    let
      inherit (pkgs) lib;
      effectiveHasCheckFragments =
        if hasCheckFragments != null then hasCheckFragments else detectCheckFragments src;
      sourceFlags = renderSourceArgs lib sources;
      buildFlags = lib.concatStringsSep " " (
        lib.filter (s: s != "") [
          "--project ${lib.escapeShellArg "${src}"}"
          "--out \"$work/raw\""
          sourceFlags
          (optionalFlag lib "--profile" profile)
          (lib.optionalString allProfiles "--all-profiles")
          (optionalFlag lib "--enforcement" enforcement)
          (optionalFlag lib "--as-of" asOf)
          (lib.optionalString includeProfileMetadata "--include-profile-metadata")
        ]
      );
      drv = pkgs.runCommand "skill-bundle-${name}" { } ''
        set -euo pipefail
        work="$TMPDIR/work"
        mkdir -p "$work/raw"
        ${lib.escapeShellArg "${agent-skills-citena}/bin/agent-skills-citena"} build ${buildFlags}

        mkdir -p "$out/skills/${name}"
        cp "$work/raw/SKILL.md" "$out/skills/${name}/SKILL.md"

        if [ -d "$work/raw/model-tiers" ]; then
          mkdir -p "$out/skills/${name}/model-tiers"
          shopt -s nullglob
          for tier_file in "$work/raw/model-tiers"/*.md; do
            cp "$tier_file" "$out/skills/${name}/model-tiers/$(basename "$tier_file")"
          done
        fi

        mkdir -p "$out/meta/${name}"
        for meta_file in rationale.md provenance.yaml handbook.md; do
          if [ -f "$work/raw/$meta_file" ]; then
            cp "$work/raw/$meta_file" "$out/meta/${name}/$meta_file"
          fi
        done

        if [ -d "$work/raw/linters" ]; then
          mkdir -p "$out/linters/${name}"
          shopt -s dotglob nullglob
          cp -r "$work/raw/linters/"* "$out/linters/${name}/"
        fi

        ${lib.optionalString effectiveHasCheckFragments ''
          if [ ! -f "$out/linters/${name}/check-fragments.yaml" ]; then
            printf 'Expected check-fragments.yaml for skill %s\n' ${lib.escapeShellArg name} >&2
            exit 1
          fi
        ''}
      '';
    in
    assert !(profile != null && allProfiles);
    drv.overrideAttrs (_: {
      passthru = {
        skillName = name;
        skillSrc = src;
      }
      // lib.optionalAttrs effectiveHasCheckFragments {
        checkFragments = "${drv}/linters/${name}/check-fragments.yaml";
      };
    });

  mkSkillCheck =
    {
      pkgs,
      agent-skills-citena,
      src,
      name ? "skill",
      sources ? { },
      profile ? null,
      enforcement ? null,
      asOf ? null,
      targetRelease ? null,
      strict ? true,
      strictAblation ? false,
      ablationPolicy ? null,
      noDrift ? false,
      publicOnly ? false,
    }:
    let
      inherit (pkgs) lib;
      sourceFlags = renderSourceArgs lib sources;
      verifyFlags = lib.concatStringsSep " " (
        lib.filter (s: s != "") [
          "--project ${lib.escapeShellArg "${src}"}"
          sourceFlags
          (optionalFlag lib "--profile" profile)
          (optionalFlag lib "--enforcement" enforcement)
          (optionalFlag lib "--as-of" asOf)
          (optionalFlag lib "--target-release" targetRelease)
          (lib.optionalString strict "--strict")
          (lib.optionalString strictAblation "--strict-ablation")
          (optionalFlag lib "--ablation-policy" ablationPolicy)
          (lib.optionalString noDrift "--no-drift")
          (lib.optionalString publicOnly "--public-only")
        ]
      );
    in
    pkgs.runCommand "skill-check-${name}" { } ''
      set -euo pipefail
      ${lib.escapeShellArg "${agent-skills-citena}/bin/agent-skills-citena"} verify ${verifyFlags}
      printf 'ok\n' > "$out"
    '';
in
{
  inherit
    mkSkillBundle
    mkSkillCheck
    ;
}
