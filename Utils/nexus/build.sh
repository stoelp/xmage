#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

revision=9c4b0dc737c64c3347833e9abfb364bb6e86c545
mkdir -p target
archive="target/nexus-$revision.tar.gz"
if [[ ! -f "$archive" ]]; then
    curl -fsSL --retry 2 "https://codeload.github.com/Adamychen/xmage-nexus/tar.gz/$revision" -o "$archive.tmp"
    mv "$archive.tmp" "$archive"
fi

rm -rf target/nexus-source
mkdir target/nexus-source
tar -xzf "$archive" --strip-components=1 -C target/nexus-source --wildcards \
    '*/Mage.Proxy/src/main/java/*' '*/LICENSE.txt'
(cd target/nexus-source && patch --batch --forward --fuzz=0 -p1 < ../../embedded.patch)
java_dir=target/nexus-source/Mage.Proxy/src/main/java
# Do not ship the standalone proxy launcher or its JBoss shim.
rm "$java_dir/org/mage/proxy/Main.java" "$java_dir/org/jboss/mx/util/ObjectNameFactory.java"
cp NexusEndpoint.java "$java_dir/org/mage/proxy/"
mkdir -p target/classes/META-INF
cp target/nexus-source/LICENSE.txt target/classes/META-INF/LICENSE-nexus.txt
mvn -f pom.xml "$@" package
