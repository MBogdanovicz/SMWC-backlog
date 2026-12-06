#!/usr/bin/env bash
# Commits everything, pushes, and publishes a new release in one go.
#
#   ./release.sh <major|minor|patch> "Commit message"
#
# The next version comes from the latest vX.Y.Z tag. Pushing the tag starts
# .github/workflows/release.yml, which builds the signed APK and creates the GitHub release.
set -euo pipefail

usage() {
    echo "Usage: $0 <major|minor|patch> \"Commit message\"" >&2
    exit 1
}

[[ $# -eq 2 ]] || usage
bump=$1
message=$2
[[ $bump =~ ^(major|minor|patch)$ ]] || usage
[[ -n ${message// /} ]] || { echo "The commit message is empty." >&2; exit 1; }

cd "$(dirname "$0")"

branch=$(git rev-parse --abbrev-ref HEAD)
if [[ $branch != main ]]; then
    echo "Releases are made from main (you are on $branch)." >&2
    exit 1
fi

# Know every tag on GitHub, so the version is never reused.
git fetch --tags --quiet origin

latest=$(git tag --list 'v[0-9]*.[0-9]*.[0-9]*' --sort=-v:refname | head -n 1)
latest=${latest:-v0.0.0}
IFS=. read -r major minor patch <<< "${latest#v}"
case $bump in
    major) major=$((major + 1)); minor=0; patch=0 ;;
    minor) minor=$((minor + 1)); patch=0 ;;
    patch) patch=$((patch + 1)) ;;
esac
version="v$major.$minor.$patch"

echo "Version: $latest -> $version"

git add -A
if git diff --cached --quiet; then
    echo "Nothing to commit; tagging the current commit."
else
    git commit --quiet -m "$message"
    echo "Committed: $message"
fi

git push --quiet origin main
git tag -a "$version" -m "$message"
git push --quiet origin "$version"

echo "Pushed $version. GitHub is building the release:"
echo "https://github.com/MBogdanovicz/SMWC-backlog/actions"
