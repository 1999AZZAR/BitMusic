#!/usr/bin/env bash
# Branch promotion rules, enforced on pull requests by .github/workflows/check.yml.
# Usage: check-pr-branches.sh <base-ref> <head-ref>
set -euo pipefail
base="${1:?base ref}"
head="${2:?head ref}"
case "$base" in
  master)
    [ "$head" = staging ] || { echo "pull requests into master must come from staging (got $head)" >&2; exit 1; } ;;
  staging)
    case "$head" in
      feature/?*|fix/?*|dependabot/*) ;;
      *) echo "pull requests into staging must come from feature/<name> or fix/<name> (got $head)" >&2; exit 1 ;;
    esac ;;
  *)
    echo "pull requests must target staging (or master for promotion), not $base" >&2; exit 1 ;;
esac
