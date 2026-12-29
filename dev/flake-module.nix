{
  inputs,
  self,
  ...
}:
{
  imports = [
    inputs.devshell.flakeModule
    inputs.nix-dev-modules.flakeModules.default
    inputs.treefmt-nix.flakeModule
  ];

  perSystem =
    {
      config,
      lib,
      pkgs,
      system,
      ...
    }:
    let
      toolchain = import ../nix/toolchain.nix { inherit pkgs; };
      inherit (toolchain) pinnedClojure pinnedJdk;
      cljPkgs = pkgs.extend inputs.clj-nix.overlays.default;
      sentencePerLine = inputs.document-skills.packages.${system}.markdown-sentence-per-line;
      sentencePerLineCheck = pkgs.writeShellApplication {
        name = "agent-skills-citena-markdown-sentence-per-line";
        runtimeInputs = [
          pkgs.babashka
          sentencePerLine
        ];
        text = ''exec bb ${../tools/markdown-sentence-per-line-check.clj} "$@"'';
      };

      depsCache = cljPkgs.mk-deps-cache {
        clojure = pinnedClojure;
        jdk = pinnedJdk;
        lockfile = ../deps-lock.json;
      };

      cljSrc = lib.fileset.toSource {
        root = ../.;
        fileset = lib.fileset.unions [
          ../.clj-kondo
          ../.cljfmt.edn
          ../deps.edn
          ../resources
          ../spec
          ../src
          ../test
          ../tests.edn
          ../tools
        ];
      };

      supportsGraal = !(pkgs.stdenv.hostPlatform.isDarwin && pkgs.stdenv.hostPlatform.isx86_64);

      mkConformanceCheck =
        {
          name,
          pkg,
        }:
        pkgs.runCommand "agent-skills-citena-conformance-${name}" {
          inherit depsCache;
          agentSkillsCitenaBin = "${pkg}/bin/agent-skills-citena";
          src = cljSrc;
          nativeBuildInputs = [
            pinnedClojure
            pinnedJdk
          ];
        } (builtins.readFile ../tools/check-conformance-cli);
    in
    {
      clojureRepl = {
        enable = true;
        aliases = "-M:test:dev";
        clojurePackage = pinnedClojure;
        junit = {
          enable = true;
          projectName = "agent-skills-citena";
        };
      };

      nixPerf = {
        enable = true;
        projectName = "agent-skills-citena";
        devShell.name = "default";

        gitPerf = {
          enable = true;
          junit.command = "tests-junit";
        };
      };

      nixDevModules = {
        analysisShell = {
          enable = true;
          name = "agent-skills-citena-analysis";
          languages = [
            "clojure"
          ];
        };
        devFlakeInputShadowing.enable = true;
        flakeLockHygiene.enable = true;
        plansCheck = {
          enable = true;
          root = ../.;
          plansPackage = inputs.declarative-plans.packages.${system}.plans;
        };
        treefmtPresets = {
          enable = true;
          yaml = true;
          markdownSentencePerLinePkg = sentencePerLineCheck;
        };
      };

      checks = {
        citena-pin-parity = pkgs.runCommand "agent-skills-citena-pin-parity" {
          citenaRev = inputs.citena.rev;
          depsEdn = ../deps.edn;
          nativeBuildInputs = [ pkgs.babashka ];
        } (builtins.readFile ../tools/check-citena-pin-parity);

        clj-kondo = pkgs.runCommand "agent-skills-citena-clj-kondo" {
          src = cljSrc;
          citenaKondoExport = "${inputs.citena}/resources/clj-kondo.exports/io.github.nhooey/citena";
          nativeBuildInputs = [ pkgs.clj-kondo ];
        } (builtins.readFile ../tools/check-clj-kondo);

        conformance-jvm = mkConformanceCheck {
          name = "jvm";
          pkg = self.packages.${system}.agent-skills-citena-jvm;
        };

        conformance-leyden = mkConformanceCheck {
          name = "leyden";
          pkg = self.packages.${system}.agent-skills-citena-leyden;
        };

        nix-hooks = import ../test/nix {
          inherit pkgs;
          agent-skills-citena = self.packages.${system}.default;
          skillLib = self.lib;
          fixturesDir = ../spec/fixtures;
        };

        norma-contract = pkgs.runCommand "agent-skills-citena-norma-contract" {
          agentSkillsCitenaBin = "${self.packages.${system}.default}/bin/agent-skills-citena";
          fixturesDir = ../spec/fixtures;
          normaSchemas = inputs.norma.packages.${system}.schemas;
          normaFixtures = inputs.norma.packages.${system}.conformance-fixtures;
          nativeBuildInputs = [
            pkgs.check-jsonschema
            pkgs.gnugrep
          ];
        } (builtins.readFile ../tools/check-norma-contract);

        schemas = pkgs.runCommand "agent-skills-citena-schemas-check" {
          inherit depsCache;
          schemasPackage = self.packages.${system}.schemas;
          src = cljSrc;
          nativeBuildInputs = [
            pinnedClojure
            pinnedJdk
            pkgs.check-jsonschema
            pkgs.diffutils
            pkgs.jq
          ];
        } (builtins.readFile ../tools/check-schemas);

        tests = pkgs.runCommand "agent-skills-citena-tests" {
          inherit depsCache;
          src = cljSrc;
          nativeBuildInputs = [
            pinnedClojure
            pinnedJdk
          ];
        } (builtins.readFile ../tools/check-tests);
      }
      // lib.optionalAttrs supportsGraal {
        conformance-graal = mkConformanceCheck {
          name = "graal";
          pkg = self.packages.${system}.agent-skills-citena-graal;
        };
      };

      devshells.default = {
        devshell = {
          name = "agent-skills-citena";
          motd = ''
            {bold}{14}Entering agent-skills-citena dev shell{reset}
            Run {bold}menu{reset} to list available commands.
          '';
          startup.link-jdk.text = ''
            ln -sfn ${pinnedJdk} "$PRJ_ROOT/nix-jdk"
          '';
        };

        packages = [
          cljPkgs.deps-lock
          config.treefmt.build.wrapper
          inputs.declarative-plans.packages.${system}.plans
          pkgs.babashka
          pkgs.check-jsonschema
          pkgs.clj-kondo
          pkgs.cljfmt
          pkgs.git
          pkgs.jq
        ];

        commands = [
          # dev
          {
            category = "dev";
            command = "clj-kondo --lint src test";
            help = "Lint Clojure source and test namespaces";
            name = "lint";
          }
          {
            category = "dev";
            command = "clojure -M:test";
            help = "Run Kaocha tests with profiling timings";
            name = "tests";
          }
          {
            category = "dev";
            command = ''exec "$PRJ_ROOT/tools/update-deps" "$@"'';
            help = "Regenerate deps-lock.json from deps.edn";
            name = "update-deps";
          }
          {
            category = "dev";
            command = "nix flake update";
            help = "Update root flake.lock inputs";
            name = "update-flake";
          }
        ];
      };

      treefmt = {
        programs.cljfmt.enable = true;
        settings.global.excludes = [
          "spec/fixtures/**"
          "test/nix/samples/**"
        ];
      };
    };
}
