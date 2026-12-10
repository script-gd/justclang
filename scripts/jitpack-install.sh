#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname -- "${BASH_SOURCE[0]}")/.."
source ./jitpack-release.env

: "${GROUP:?JitPack did not supply the group ID}"
: "${ARTIFACT:?JitPack did not supply the artifact ID}"
: "${VERSION:?JitPack did not supply the version}"
if [[ "$ARTIFACT" != justclang || ( "$GROUP" != gd.script && "$GROUP" != com.github.script-gd ) ]]; then
    echo "Build this release as com.github.script-gd:justclang:$JUSTCLANG_RELEASE_VERSION" >&2
    exit 2
fi
if [[ ! "$JUSTCLANG_RELEASE_VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "Invalid JustClang release manifest" >&2
    exit 2
fi
if [[ "$VERSION" != "$JUSTCLANG_RELEASE_VERSION" ]]; then
    ref="$(git ls-remote --refs https://github.com/script-gd/justclang.git "refs/tags/$JUSTCLANG_RELEASE_VERSION")"
    if [[ ! "$VERSION" =~ ^[0-9a-f]{7,40}$ || "${ref%%$'\t'*}" != "${GIT_COMMIT:-}" ||
          "${GIT_COMMIT:-}" != "$VERSION"* ]]; then
        echo "Build this release as com.github.script-gd:justclang:$JUSTCLANG_RELEASE_VERSION" >&2
        exit 2
    fi
fi

work="$PWD/build/jitpack"
mkdir -p "$work"
binary="$work/justclang-all.jar"
sources="$work/justclang-sources.jar"
pom="$work/pom.xml"
release="https://github.com/script-gd/justclang/releases/download/$JUSTCLANG_RELEASE_VERSION"
curl --fail --silent --show-error --location --retry 3 --connect-timeout 20 --max-time 60 \
    "$release/justclang-all.jar.sha256" --output "$work/justclang-all.jar.sha256"
read -r digest asset extra < "$work/justclang-all.jar.sha256"
if [[ ! "$digest" =~ ^[a-f0-9]{64}$ || "$asset" != justclang-all.jar || -n "$extra" ]]; then
    echo "Invalid JustClang release checksum" >&2
    exit 2
fi
curl --fail --silent --show-error --location --retry 3 --connect-timeout 20 --max-time 360 \
    "$release/justclang-all.jar" \
    --output "$binary.download"
printf '%s  %s\n' "$digest" "$binary.download" | sha256sum --check
mv "$binary.download" "$binary"
jar --create --file "$sources" -C src/main/java . LICENSE COPYING THIRD_PARTY_NOTICES.md

cat > "$pom" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>
  <groupId>$GROUP</groupId>
  <artifactId>$ARTIFACT</artifactId>
  <version>$VERSION</version>
  <packaging>jar</packaging>
  <name>JustClang</name>
  <description>In-process C compilation and linking for Java 25</description>
  <url>https://github.com/script-gd/justclang</url>
  <properties>
    <maven.compiler.release>25</maven.compiler.release>
  </properties>
  <licenses>
    <license>
      <name>LGPL-3.0-only</name>
      <url>https://www.gnu.org/licenses/lgpl-3.0.html</url>
    </license>
  </licenses>
</project>
EOF

destination="$HOME/.m2/repository/${GROUP//./\/}/$ARTIFACT/$VERSION"
mkdir -p "$destination"
install -m 644 "$binary" "$destination/$ARTIFACT-$VERSION.jar"
install -m 644 "$sources" "$destination/$ARTIFACT-$VERSION-sources.jar"
install -m 644 "$pom" "$destination/$ARTIFACT-$VERSION.pom"
printf 'Installed %s:%s:%s\n' "$GROUP" "$ARTIFACT" "$VERSION"
