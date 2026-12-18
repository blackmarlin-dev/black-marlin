#!/usr/bin/env bash
# Publishes the framework to Maven Central through the Central Portal.
#
#   CENTRAL_USERNAME, CENTRAL_PASSWORD   a Central Portal user token (central.sonatype.com → Account → Generate User Token)
#   SIGNING_KEY, SIGNING_PASSWORD        the release GPG key (ASCII-armoured private key) and its passphrase
#   CENTRAL_PUBLISHING_TYPE              USER_MANAGED (default: check the deployment in the portal, then press Publish)
#                                        or AUTOMATIC (released as soon as it validates)
#
# The release workflow runs this on a version tag; you can run it locally with the same variables.
set -euo pipefail

repo="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$repo"
: "${CENTRAL_USERNAME:?set CENTRAL_USERNAME to the Central Portal token's username}"
: "${CENTRAL_PASSWORD:?set CENTRAL_PASSWORD to the Central Portal token's password}"
: "${SIGNING_KEY:?set SIGNING_KEY to the ASCII-armoured release key; Maven Central rejects unsigned files}"
type="${CENTRAL_PUBLISHING_TYPE:-USER_MANAGED}"
version="$(sed -n 's/^version=//p' gradle.properties)"
case "$version" in
  ''|*-SNAPSHOT) echo "error: gradle.properties has version '$version'; Maven Central takes release versions only. Set version=X.Y.Z." >&2; exit 1 ;;
esac

staging="build/central-staging"
bundle="build/central-bundle-$version.zip"
rm -rf "$staging" "$bundle"
./gradlew --no-configuration-cache publishAllPublicationsToCentralRepository
if [ -z "$(find "$staging" -name '*.asc' -print -quit)" ]; then
  echo "error: nothing in $staging is signed. Check that SIGNING_KEY holds the private key." >&2
  exit 1
fi
(cd "$staging" && zip -qr "$repo/$bundle" .)
echo "Bundle: $bundle ($(find "$staging" -name '*.jar' | wc -l | tr -d ' ') jars)"

# The header goes through a file descriptor, so the token never shows in the process list.
token="$(printf '%s:%s' "$CENTRAL_USERNAME" "$CENTRAL_PASSWORD" | base64 | tr -d '\n')"
auth() { printf 'Authorization: Bearer %s\n' "$token"; }
api="https://central.sonatype.com/api/v1/publisher"
id="$(curl --fail-with-body -sS -H @<(auth) \
  -F "bundle=@$bundle" \
  "$api/upload?name=black-marlin-$version&publishingType=$type")"
echo "Deployment: $id"

# Validation takes a few minutes; wait for it so a broken bundle fails the release.
for _ in $(seq 1 90); do
  status="$(curl --fail-with-body -sS -X POST -H @<(auth) "$api/status?id=$id")"
  state="$(printf '%s' "$status" | sed -n 's/.*"deploymentState" *: *"\([A-Z]*\)".*/\1/p')"
  case "$state" in
    PUBLISHED) echo "Published $version to Maven Central. Search shows it within a few hours."; exit 0 ;;
    VALIDATED)
      if [ "$type" = USER_MANAGED ]; then
        echo "Validated. Check deployment $id at https://central.sonatype.com/publishing/deployments and press Publish."
        exit 0
      fi ;;
    FAILED) echo "error: Maven Central rejected the bundle:" >&2; printf '%s\n' "$status" >&2; exit 1 ;;
  esac
  sleep 20
done
echo "error: deployment $id still isn't validated after 30 minutes; check it at https://central.sonatype.com/publishing/deployments" >&2
exit 1
