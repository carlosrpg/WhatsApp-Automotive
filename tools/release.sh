#!/usr/bin/env bash
# Finishes the draft release CI left for main: builds that very commit here, offline and signed, and publishes it.
#   tools/release.sh            Needs gh signed in to the repository's owner, JDK 21 (JAVA_HOME) and the release key.
set -euo pipefail
cd "$(dirname "$0")/.."
repo=carlosrpg/WhatsApp-Automotive
GH_TOKEN="$(gh auth token --user carlosrpg)"; export GH_TOKEN

git diff --quiet HEAD || { echo "Commit or stash your changes first."; exit 1; }
tag="$(gh release list --repo "$repo" --json tagName,isDraft -q '[.[] | select(.isDraft)][0].tagName')"
[ -n "$tag" ] || { echo "No draft release is waiting."; exit 1; }
commit="$(gh release view "$tag" --repo "$repo" --json targetCommitish -q .targetCommitish)"
[ "$(git rev-parse HEAD)" = "$commit" ] || { echo "$tag is for $commit: check that out first (git checkout main && git pull)."; exit 1; }

./gradlew --offline clean :app:testDebugUnitTest :app:lintDebug :app:assembleRelease -PappVersionName="${tag#v}"
mkdir -p dist
apk="dist/WhatsAppAutomotive-${tag#v}.apk"
cp app/build/outputs/apk/release/app-release.apk "$apk"
gh release upload "$tag" "$apk" --repo "$repo" --clobber
gh release edit "$tag" --repo "$repo" --draft=false --latest
echo "Published $tag: $apk"
