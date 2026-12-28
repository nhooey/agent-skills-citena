let
  allowedHookTriggers = [
    "ruff"
    "shellcheck"
    "clippy"
    "clj-kondo"
    "statix"
    "golangci-lint"
  ];

  renderSourceArgs =
    lib: sources:
    lib.concatMapStringsSep " " (id: "--source ${lib.escapeShellArg "${id}=${sources.${id}}"}") (
      builtins.sort builtins.lessThan (builtins.attrNames sources)
    );

  optionalFlag =
    lib: flag: val:
    lib.optionalString (val != null) "${flag} ${lib.escapeShellArg "${val}"}";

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
    }:
    let
      inherit (pkgs) lib;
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

        ${
          if allProfiles then
            ''
              for pdir in "$work/raw/profiles"/*; do
                pname="$(basename "$pdir")"
                mkdir -p "$out/profiles/$pname/skills/${name}"
                cp "$pdir/SKILL.md" "$out/profiles/$pname/skills/${name}/SKILL.md"
              done
            ''
          else
            ''
              mkdir -p "$out/skills/${name}"
              cp "$work/raw/SKILL.md" "$out/skills/${name}/SKILL.md"
            ''
        }

        mkdir -p "$out/meta/${name}"
        for meta_file in rationale.md provenance.json handbook.md; do
          if [ -f "$work/raw/$meta_file" ]; then
            cp "$work/raw/$meta_file" "$out/meta/${name}/$meta_file"
          fi
        done

        if [ -d "$work/raw/linters" ]; then
          mkdir -p "$out/linters/${name}"
          shopt -s dotglob nullglob
          cp -r "$work/raw/linters/"* "$out/linters/${name}/"
        fi
      '';
    in
    assert !(profile != null && allProfiles);
    drv.overrideAttrs (_: {
      passthru = {
        skillName = name;
        skillSrc = src;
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

  composeLinterFragments =
    {
      pkgs,
      agent-skills-citena,
      skills,
      name ? "composed-linters",
      enforcement ? null,
    }:
    let
      inherit (pkgs) lib;
      inFlags = lib.concatMapStringsSep " " (
        s:
        let
          target = s.skillSrc or s;
        in
        "--in ${lib.escapeShellArg "${target}"}"
      ) skills;
      composeFlags = lib.concatStringsSep " " (
        lib.filter (s: s != "") [
          inFlags
          (optionalFlag lib "--enforcement" enforcement)
          "--out \"$out\""
        ]
      );
    in
    assert builtins.isList skills && skills != [ ];
    pkgs.runCommand name { } ''
      set -euo pipefail
      ${lib.escapeShellArg "${agent-skills-citena}/bin/agent-skills-citena"} compose-linters ${composeFlags}
    '';

  mkHookTriggers =
    {
      pkgs,
      lintersDir,
      triggers,
      name ? "skill-hook-triggers",
      useLintersSubdir ? true,
    }:
    let
      inherit (pkgs) lib;
      invalidTriggers = builtins.filter (t: !(builtins.elem t allowedHookTriggers)) triggers;
      cfgDir = if useLintersSubdir then "${lintersDir}/linters" else "${lintersDir}";
      wrapperBuilders = {
        ruff = pkgs.writeShellApplication {
          name = "skill-hook-ruff";
          runtimeInputs = [ pkgs.ruff ];
          text = ''
            exec ruff check --config ${lib.escapeShellArg "${cfgDir}/ruff.toml"} "$@"
          '';
        };
        clj-kondo = pkgs.writeShellApplication {
          name = "skill-hook-clj-kondo";
          runtimeInputs = [ pkgs.clj-kondo ];
          text = ''
            exec clj-kondo --config ${lib.escapeShellArg "${cfgDir}/clj-kondo.edn"} --lint "$@"
          '';
        };
        shellcheck = pkgs.writeShellApplication {
          name = "skill-hook-shellcheck";
          runtimeInputs = [ pkgs.shellcheck ];
          text = ''
            mapfile -t flags < ${lib.escapeShellArg "${cfgDir}/shellcheck.flags"}
            exec shellcheck "''${flags[@]}" "$@"
          '';
        };
        clippy = pkgs.writeShellApplication {
          name = "skill-hook-clippy";
          runtimeInputs = [
            pkgs.cargo
            pkgs.clippy
          ];
          text = ''
            mapfile -t flags < ${lib.escapeShellArg "${cfgDir}/clippy.flags"}
            if [ -f ${lib.escapeShellArg "${cfgDir}/clippy.toml"} ]; then
              export CLIPPY_CONF_DIR=${lib.escapeShellArg "${cfgDir}"}
            fi
            exec cargo clippy -- "''${flags[@]}" "$@"
          '';
        };
        statix = pkgs.writeShellApplication {
          name = "skill-hook-statix";
          runtimeInputs = [ pkgs.statix ];
          text = ''
            exec statix check -c ${lib.escapeShellArg "${cfgDir}/statix.toml"} "$@"
          '';
        };
        golangci-lint = pkgs.writeShellApplication {
          name = "skill-hook-golangci-lint";
          runtimeInputs = [ pkgs.golangci-lint ];
          text = ''
            exec golangci-lint run --config ${lib.escapeShellArg "${cfgDir}/.golangci.yaml"} "$@"
          '';
        };
      };
      uniqueTriggers = lib.unique triggers;
    in
    assert builtins.isList triggers;
    assert
      invalidTriggers == [ ]
      || throw "Unsupported hook_triggers: ${builtins.concatStringsSep ", " invalidTriggers}";
    pkgs.symlinkJoin {
      inherit name;
      paths = map (t: wrapperBuilders.${t}) uniqueTriggers;
    };
in
{
  inherit
    allowedHookTriggers
    composeLinterFragments
    mkHookTriggers
    mkSkillBundle
    mkSkillCheck
    ;
}
