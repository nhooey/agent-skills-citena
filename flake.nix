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

          depsCache = cljPkgs.mk-deps-cache {
            clojure = pinnedClojure;
            jdk = pinnedJdk;
            lockfile = ./deps-lock.json;
          };

          schemaSrc = lib.fileset.toSource {
            root = ./.;
            fileset = lib.fileset.unions [
              ./deps.edn
              ./resources
              ./src
            ];
          };
        in
        {
          packages = {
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
