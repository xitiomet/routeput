@echo off
setlocal
if not exist pom.xml (
    echo Run this from the repo root ^(no pom.xml here^) 1>&2
    exit /b 1
)
set "VERSION="
for /f "delims=" %%v in ('mvn help:evaluate -Dexpression^=project.version -q -DforceStdout 2^>nul') do set "VERSION=%%v"
if not exist "target\routeput-%VERSION%.jar" (
    echo target\routeput-%VERSION%.jar not found; run 'mvn package' first 1>&2
    exit /b 1
)
java -agentlib:native-image-agent=config-merge-dir=src\main\resources\META-INF\native-image\ -jar target\routeput-%VERSION%.jar %*
