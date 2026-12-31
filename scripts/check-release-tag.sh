#!/usr/bin/env bash
# Refuses a tag that must not become a release. Needs GITHUB_REPOSITORY, GITHUB_REF_NAME, GITHUB_SHA and GH_TOKEN,
# and a checkout with the full history.
set -euo pipefail
fail() { echo "::error::$1"; exit 1; }
tag="$GITHUB_REF_NAME"

[[ "$tag" =~ ^v[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?$ ]] || fail "Tag $tag is not a version such as v0.4.0"

git merge-base --is-ancestor "$GITHUB_SHA" origin/master || fail "The commit of $tag is not on master."

releases="$(gh api "repos/$GITHUB_REPOSITORY/releases?per_page=100" --jq '.[] | [.tag_name, (.draft or .prerelease)] | @tsv')"
if cut -f1 <<< "$releases" | grep -Fx -- "$tag" > /dev/null; then
  fail "A release for $tag exists already. Phones keep what they installed, so use a new version."
fi
latest="$(awk -F'\t' '$2 == "false" { print $1 }' <<< "$releases" | sort -V | tail -1)"
if [ -n "$latest" ]; then
  # v0.4.0-rc1 counts as 0.4.0 here: a preview of a version that is already out makes no sense.
  base="${tag%%-*}"
  if [ "$base" = "$latest" ] || [ "$(printf '%s\n%s\n' "$base" "$latest" | sort -V | tail -1)" != "$base" ]; then
    fail "$tag is not newer than the latest release $latest."
  fi
fi

passed="$(gh api "repos/$GITHUB_REPOSITORY/actions/workflows/ci.yml/runs?head_sha=$GITHUB_SHA&event=push&status=success" --jq .total_count)"
[ "$passed" -gt 0 ] || fail "CI has not passed on ${GITHUB_SHA:0:7} yet. Wait until it is green, then re-run this workflow."
echo "$tag may be released."
