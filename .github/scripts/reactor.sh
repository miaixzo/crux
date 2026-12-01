#!/bin/sh
set -eu

workspace="$(CDPATH='' cd "$(dirname "$0")/../.." && pwd)"
reactor_dir="$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/crux-reactor.XXXXXX")"
trap 'result=$?; if [ "$result" -ne 0 ]; then rm -rf "$reactor_dir"; fi' 0

: > "$reactor_dir/modules"
{
  cat <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
    <modelVersion>4.0.0</modelVersion>
    <groupId>org.miaixz.maven</groupId>
    <artifactId>crux-reactor</artifactId>
    <version>1</version>
    <packaging>pom</packaging>
    <name>Crux</name>
    <properties>
        <maven.deploy.skip>true</maven.deploy.skip>
    </properties>
    <modules>
XML
  for pom in "$workspace/"*-maven-plugin/pom.xml; do
    [ -f "$pom" ] || continue
    module_dir="${pom%/pom.xml}"
    module="${module_dir##*/}"
    case "$module" in
      *[!a-zA-Z0-9._-]*) echo "::error::Invalid plugin module name: $module" >&2; exit 1 ;;
    esac
    ln -s "$module_dir" "$reactor_dir/$module"
    printf '%s\n' "$module" >> "$reactor_dir/modules"
    printf '        <module>%s</module>\n' "$module"
  done
  printf '%s\n' '    </modules>' '</project>'
} > "$reactor_dir/pom.xml"

if [ ! -s "$reactor_dir/modules" ]; then
  echo '::error::No *-maven-plugin modules were found.' >&2
  exit 1
fi
printf '%s\n' "$reactor_dir/pom.xml"
