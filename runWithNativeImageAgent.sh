#!/bin/bash
[ -f pom.xml ] || { echo "Run this from the repo root (no pom.xml here)" >&2; exit 1; }
VERSION=$(mvn help:evaluate -Dexpression=project.version -q -DforceStdout 2>/dev/null) || { echo "Could not read the project version from pom.xml" >&2; exit 1; }
JAR="target/routeput-${VERSION}.jar"
if [ ! -f "$JAR" ]; then
    echo "$JAR not found; run 'mvn package' first" >&2
    exit 1
fi
java -agentlib:native-image-agent=config-merge-dir=src/main/resources/META-INF/native-image/ -jar "$JAR" $*
