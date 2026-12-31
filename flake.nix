{
  description = "Cited skill composition, provenance tracking, model-tier projections, and norma v1.0 check-fragment emission built on the skill-agnostic citena library";

  inputs = {
    # Track nixos-unstable for JDK 25 and current Clojure toolchain packages.
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";

    flake-parts = {
      url = "github:hercules-ci/flake-parts";
      inputs.nixpkgs-lib.follows = "nixpkgs";
    };

    systems.url = "github:nix-systems/default";

    # Keep `citena`'s own pinned `nixpkgs` and `clj-nix` so `citena-graal` hits
    # the Nix store cache cleanly if any package output is referenced.
    citena = {
      url = "github:nhooey/citena";
      inputs = {
        flake-parts.follows = "flake-parts";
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
      flake-parts,
      systems,
      clj-nix,
      ...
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
          inherit (toolchain) pinnedJdk;
          skillVersion = lib.strings.trim (builtins.readFile ./resources/agent_skills_citena/VERSION);

          projectSrc = lib.fileset.toSource {
            root = ./.;
            fileset = lib.fileset.unions [
              ./deps.edn
              ./deps-lock.json
              ./resources
              ./src
            ];
          };

          baseCljModule = {
            jdk = pinnedJdk;
            inherit projectSrc;
            name = "io.github.nhooey/agent-skills-citena";
            version = skillVersion;
            main-ns = "agent-skills-citena.cli";
          };

          agent-skills-citena-jvm = clj-nix.lib.mkCljApp {
            inherit pkgs;
            modules = [
              (
                baseCljModule
                // {
                  customJdk.enable = false;
                  nativeImage.enable = false;
                }
              )
            ];
          };

          supportsGraal = !(pkgs.stdenv.hostPlatform.isDarwin && pkgs.stdenv.hostPlatform.isx86_64);

          agent-skills-citena-graal = clj-nix.lib.mkCljApp {
            inherit pkgs;
            modules = [
              (
                baseCljModule
                // {
                  customJdk.enable = false;
                  nativeImage = {
                    enable = true;
                    extraNativeImageBuildArgs = [
                      "--initialize-at-build-time"
                      "-H:+ReportExceptionStackTraces"
                    ];
                  };
                }
              )
            ];
          };

          defaultApp = if supportsGraal then agent-skills-citena-graal else agent-skills-citena-jvm;
        in
        {
          packages = {
            inherit agent-skills-citena-jvm;
            agent-skills-citena = defaultApp;
            default = defaultApp;
            schemas = pkgs.runCommand "agent-skills-citena-schemas" { } ''
              export HOME="$TMPDIR"
              "${agent-skills-citena-jvm}/bin/agent-skills-citena" schema export --out "$out"
            '';
          }
          // lib.optionalAttrs supportsGraal {
            inherit agent-skills-citena-graal;
          };
        };
    };
}
