let
  renderSourceSpecs =
    lib: sources:
    lib.concatMapStringsSep "\n" (id: "${id}=${sources.${id}}") (
      builtins.sort builtins.lessThan (builtins.attrNames sources)
    );

  boolFlag = b: if b then "1" else "0";

  strOrEmpty = val: if val == null then "" else "${val}";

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
      hasCheckFragments ? false,
    }:
    let
      inherit (pkgs) lib;
      drv = pkgs.runCommand "skill-bundle-${name}" {
        agentSkillsCitenaBin = "${agent-skills-citena}/bin/agent-skills-citena";
        skillSrc = "${src}";
        skillName = name;
        sourceSpecs = renderSourceSpecs lib sources;
        skillProfile = strOrEmpty profile;
        allProfiles = boolFlag allProfiles;
        enforcementFile = strOrEmpty enforcement;
        asOf = strOrEmpty asOf;
        includeProfileMetadata = boolFlag includeProfileMetadata;
        hasCheckFragments = boolFlag hasCheckFragments;
      } (builtins.readFile ./scripts/build-skill-bundle.sh);
    in
    assert !(profile != null && allProfiles);
    drv.overrideAttrs (_: {
      passthru = {
        skillName = name;
        skillSrc = src;
      }
      // lib.optionalAttrs hasCheckFragments {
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
    in
    pkgs.runCommand "skill-check-${name}" {
      agentSkillsCitenaBin = "${agent-skills-citena}/bin/agent-skills-citena";
      skillSrc = "${src}";
      sourceSpecs = renderSourceSpecs lib sources;
      skillProfile = strOrEmpty profile;
      enforcementFile = strOrEmpty enforcement;
      asOf = strOrEmpty asOf;
      targetRelease = strOrEmpty targetRelease;
      strict = boolFlag strict;
      strictAblation = boolFlag strictAblation;
      ablationPolicy = strOrEmpty ablationPolicy;
      noDrift = boolFlag noDrift;
      publicOnly = boolFlag publicOnly;
    } (builtins.readFile ./scripts/check-skill.sh);
in
{
  inherit
    mkSkillBundle
    mkSkillCheck
    ;
}
