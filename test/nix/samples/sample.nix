{ lib }:
let
  greeting = "hello";
in
{
  message = lib.strings.toUpper greeting;
}
