#!/usr/bin/env bash
# Run only from a new copy of this Android-only source. Requires an authenticated gh CLI.
set -euo pipefail
cd "$(dirname "$0")"
repo="${1:?Usage: ./publish.sh OWNER/NEW-REPO APK [TAG]}"
apk="${2:?Path to a signed APK is required}"
tag="${3:-v0.1.0}"
test -f "$apk"
[[ "$apk" = /* ]] || apk="$PWD/$apk"
test ! -e .git || { echo "Use a fresh unpacked copy, not an existing Git repository." >&2; exit 1; }
gh auth status
if gh repo view "$repo" >/dev/null 2>&1; then
  echo "Refusing to overwrite an existing repository: $repo" >&2
  exit 1
fi
git init -b main
git add -- .github .gitignore README.md publish.sh gradle gradlew gradlew.bat build.gradle.kts settings.gradle.kts gradle.properties app
git diff --cached --name-only | grep -Eq '(^|/)(google-services\.json|[^/]*\.(jks|keystore|p12|pem)|\.env)$' && {
  echo "Refusing to publish credentials." >&2
  exit 1
}
git commit -m "Initial ZETchat Android source"
gh repo create "$repo" --public --source=. --remote=origin --push
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
cp "$apk" "$stage/ZETchat.apk"
gh release create "$tag" "$stage/ZETchat.apk" -R "$repo" --title "ZETchat Android $tag" --prerelease --notes "Android beta. Push requires a Firebase-configured build and an enabled ZETchat backend."
gh release view "$tag" -R "$repo" --json assets --jq '.assets[] | select(.name=="ZETchat.apk") | .url'
