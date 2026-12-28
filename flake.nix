{
  description = "Cited skill composition, provenance tracking, and declarative linter-fragment compiler built on the skill-agnostic citena library";

  inputs = {
    # Track nixos-unstable for JDK 25 and current Clojure toolchain packages.
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";

    flake-parts = {
      url = "github:hercules-ci/flake-parts";
      inputs.nixpkgs-lib.follows = "nixpkgs";
    };

    systems.url = "github:nix-systems/default";

    citena = {
      url = "git+ssh://git@github.com/nhooey/citena.git";
      inputs = {
        clj-nix.follows = "clj-nix";
        flake-parts.follows = "flake-parts";
        nixpkgs.follows = "nixpkgs";
        systems.follows = "systems";
      };
    };

    clj-nix = {
      url = "github:jlesquembre/clj-nix";
      inputs = {
        devshell.follows = "";
        nixpkgs.follows = "nixpkgs";
      };
    };
  };

  outputs =
    {
      self,
      nixpkgs,
      flake-parts,
      systems,
      citena,
      clj-nix,
    }@inputs:
    flake-parts.lib.mkFlake { inherit inputs; } {
      systems = import systems;

      imports = [
        flake-parts.flakeModules.partitions
      ];

      partitionedAttrs = {
        checks = "dev";
        devShells = "dev";
        formatter = "dev";
      };

      partitions.dev = {
        extraInputsFlake = ./dev;
        module = {
          imports = [ ./dev/flake-module.nix ];
        };
      };

      flake.lib = import ./nix/lib.nix;

      perSystem =
        {
          lib,
          pkgs,
          ...
        }:
        let
          toolchain = import ./nix/toolchain.nix { inherit pkgs; };
          inherit (toolchain) pinnedClojure pinnedJdk;
          cljPkgs = pkgs.extend clj-nix.overlays.default;
          skillVersion = lib.strings.trim (builtins.readFile ./resources/agent_skills_citena/VERSION);

          depsCache = cljPkgs.mk-deps-cache {
            clojure = pinnedClojure;
            jdk = pinnedJdk;
            lockfile = ./deps-lock.json;
          };

          projectSrc = lib.fileset.toSource {
            root = ./.;
            fileset = lib.fileset.unions [
              ./deps.edn
              ./deps-lock.json
              ./resources
              ./src
            ];
          };

          schemaSrc = lib.fileset.toSource {
            root = ./.;
            fileset = lib.fileset.unions [
              ./deps.edn
              ./resources
              ./src
            ];
          };

          agent-skills-citena-jvm = clj-nix.lib.mkCljApp {
            inherit pkgs;
            modules = [
              {
                jdk = pinnedJdk;
                inherit projectSrc;
                name = "io.github.nhooey/agent-skills-citena";
                version = skillVersion;
                main-ns = "agent-skills-citena.cli";
                customJdk.enable = false;
                nativeImage.enable = false;
              }
            ];
          };
        in
        {
          packages = {
            inherit agent-skills-citena-jvm;
            agent-skills-citena = agent-skills-citena-jvm;
            default = agent-skills-citena-jvm;
            schemas = pkgs.runCommand "agent-skills-citena-schemas" {
              inherit depsCache;
              src = schemaSrc;
              nativeBuildInputs = [
                pinnedClojure
                pinnedJdk
              ];
            } (builtins.readFile ./tools/export-schemas);
          };
        };
    };
}
