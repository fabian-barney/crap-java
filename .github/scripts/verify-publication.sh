#!/usr/bin/env bash
set -euo pipefail

if [[ $# -lt 1 || $# -gt 2 ]]; then
  echo "Usage: $0 <version> [output-directory]" >&2
  exit 2
fi

version="$1"
if [[ $# -eq 2 ]]; then
  verification_root="$2"
  mkdir -p "$verification_root"
else
  verification_root="$(mktemp -d)"
  trap 'rm -rf -- "$verification_root"' EXIT
fi
central_base="https://repo.maven.apache.org/maven2/media/barney"
# One propagation window for all artifacts, signatures and the portal entry.
deadline=$((SECONDS + 30 * 60))

download_with_retry() {
  local url="$1"
  local destination="$2"
  local expected_text="${3:-}"
  local remaining
  while (( SECONDS < deadline )); do
    remaining=$((deadline - SECONDS))
    (( remaining > 0 )) || break
    if curl --fail --location --silent --show-error \
      --connect-timeout 15 --max-time "$((remaining < 60 ? remaining : 60))" \
      --output "$destination" "$url"; then
      if [[ -z "$expected_text" ]] || grep -Fq -- "$expected_text" "$destination"; then
        return 0
      fi
    fi
    remaining=$((deadline - SECONDS))
    (( remaining > 0 )) || break
    sleep "$((remaining < 15 ? remaining : 15))"
  done
  echo "::error::30-minute registry deadline expired waiting for $url" >&2
  return 1
}

for artifact in crap-java-core crap-java-cli crap-java-maven-plugin crap-java-gradle-plugin; do
  artifact_base="${central_base}/${artifact}/${version}/${artifact}-${version}"
  for suffix in .jar -sources.jar -javadoc.jar; do
    file_name="${artifact}-${version}${suffix}"
    download_with_retry "${artifact_base}${suffix}" "$verification_root/$file_name"
    download_with_retry "${artifact_base}${suffix}.asc" "$verification_root/${file_name}.asc"
    gpg --batch --verify "$verification_root/${file_name}.asc" "$verification_root/$file_name"
  done
done

plugin_portal_url="https://plugins.gradle.org/plugin/media.barney.crap-java/${version}"
download_with_retry "$plugin_portal_url" "$verification_root/gradle-plugin-portal.html" ">$version</p>"
