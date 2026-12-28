#!/usr/bin/env bash
set -euo pipefail

greet() {
  local name="$1"
  printf 'hello %s\n' "${name}"
}

greet "world"
