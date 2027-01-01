{
  pkgs,
  agent-skills-citena,
  citenaSchemas,
  skillLib,
  fixturesDir,
}:
let
  asOf = "2026-05-01T00:00:00Z";
  pilot01Src = "${fixturesDir}/01-linter-heavy";
  pilot02Src = "${fixturesDir}/02-principles-heavy";
  pilot03Src = "${fixturesDir}/03-source-anchored";
  pilot03Sources = {
    docs-web = "${pilot03Src}/sources";
    flake-docs = "${pilot03Src}/sources";
  };

  bundle01 = skillLib.mkSkillBundle {
    inherit pkgs agent-skills-citena asOf;
    name = "hygiene-linter-pilot";
    src = pilot01Src;
    hasCheckFragments = true;
  };

  bundle01Enforced = skillLib.mkSkillBundle {
    inherit pkgs agent-skills-citena asOf;
    name = "hygiene-linter-pilot";
    src = pilot01Src;
    enforcement = "${pilot01Src}/effective-enforcement.yaml";
    hasCheckFragments = true;
  };

  bundle02 = skillLib.mkSkillBundle {
    inherit pkgs agent-skills-citena asOf;
    name = "principles-design-pilot";
    src = pilot02Src;
    allProfiles = true;
  };

  bundle03 = skillLib.mkSkillBundle {
    inherit pkgs agent-skills-citena asOf;
    name = "source-anchored-pilot";
    src = pilot03Src;
    sources = pilot03Sources;
    hasCheckFragments = true;
  };

  check01 = skillLib.mkSkillCheck {
    inherit pkgs agent-skills-citena asOf;
    name = "hygiene-linter-pilot";
    src = pilot01Src;
    strict = true;
  };

  check02 = skillLib.mkSkillCheck {
    inherit pkgs agent-skills-citena asOf;
    name = "principles-design-pilot";
    src = pilot02Src;
    strict = true;
  };

  check03 = skillLib.mkSkillCheck {
    inherit pkgs agent-skills-citena asOf;
    name = "source-anchored-pilot";
    src = pilot03Src;
    sources = pilot03Sources;
    strict = true;
  };
in
assert bundle01.passthru ? checkFragments;
assert !(bundle02.passthru ? checkFragments);
assert bundle03.passthru ? checkFragments;
pkgs.runCommand "agent-skills-citena-nix-hooks-test" {
  inherit
    bundle01
    bundle01Enforced
    bundle02
    bundle03
    check01
    check02
    check03
    citenaSchemas
    ;
  bundle01CheckFragments = bundle01.passthru.checkFragments;
  bundle03CheckFragments = bundle03.passthru.checkFragments;
  nativeBuildInputs = [
    pkgs.check-jsonschema
    pkgs.gnugrep
  ];
} (builtins.readFile ./verify-nix-hooks.sh)
