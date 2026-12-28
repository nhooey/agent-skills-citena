{
  pkgs,
  agent-skills-citena,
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
    profile = "frontier";
  };

  bundle01Enforced = skillLib.mkSkillBundle {
    inherit pkgs agent-skills-citena asOf;
    name = "hygiene-linter-pilot";
    src = pilot01Src;
    profile = "frontier";
    enforcement = "${pilot01Src}/enforcement.json";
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
    profile = "frontier";
    sources = pilot03Sources;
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

  composedLinters = skillLib.composeLinterFragments {
    inherit pkgs agent-skills-citena;
    name = "pilot-composed-linters";
    skills = [
      bundle01
      bundle03
    ];
  };

  hookTriggers = skillLib.mkHookTriggers {
    inherit pkgs;
    name = "pilot-hook-triggers";
    lintersDir = composedLinters;
    triggers = [
      "ruff"
      "shellcheck"
      "clj-kondo"
      "statix"
    ];
  };
in
pkgs.runCommand "agent-skills-citena-nix-hooks-test" {
  inherit
    bundle01
    bundle01Enforced
    bundle02
    bundle03
    check01
    check02
    check03
    composedLinters
    hookTriggers
    ;
  samplesDir = ./samples;
  nativeBuildInputs = [
    pkgs.gnugrep
    pkgs.jq
  ];
} (builtins.readFile ./verify-nix-hooks.sh)
