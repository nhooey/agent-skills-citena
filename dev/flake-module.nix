{
  inputs,
  self,
  ...
}:
{
  imports = [
    inputs.clojure-repl-nix.flakeModules.default
    inputs.devshell.flakeModule
    inputs.nix-perf.flakeModules.default
    inputs.treefmt-nix.flakeModule
  ];

  perSystem =
    {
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

      checks = {
        citena-pin-parity = pkgs.runCommand "agent-skills-citena-pin-parity" {
          citenaRev = inputs.citena.rev;
          depsEdn = ../deps.edn;
          nativeBuildInputs = [ pkgs.babashka ];
        } (builtins.readFile ../tools/check-citena-pin-parity);

        clj-kondo = pkgs.runCommand "agent-skills-citena-clj-kondo" {
          src = cljSrc;
          nativeBuildInputs = [ pkgs.clj-kondo ];
        } (builtins.readFile ../tools/check-clj-kondo);

        conformance-jvm = pkgs.runCommand "agent-skills-citena-conformance-jvm" {
          inherit depsCache;
          agentSkillsCitenaBin = "${self.packages.${system}.agent-skills-citena-jvm}/bin/agent-skills-citena";
          src = cljSrc;
          nativeBuildInputs = [
            pinnedClojure
            pinnedJdk
          ];
        } (builtins.readFile ../tools/check-conformance-cli);

        nix-hooks = import ../test/nix {
          inherit pkgs;
          agent-skills-citena = self.packages.${system}.agent-skills-citena-jvm;
          skillLib = self.lib;
          fixturesDir = ../spec/fixtures;
        };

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
        projectRootFile = "flake.nix";
        programs = {
          cljfmt.enable = true;
          nixfmt.enable = true;
          rumdl-check.enable = true;
          yamlfmt.enable = true;
        };
        settings = {
          global.excludes = [
            "spec/fixtures/**"
            "test/nix/samples/**"
          ];
          formatter.markdown-sentence-per-line = {
            command = lib.getExe sentencePerLineCheck;
            includes = [ "*.md" ];
          };
        };
      };
    };
}
