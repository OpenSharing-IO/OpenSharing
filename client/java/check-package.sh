#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
mvn -B -ntp dependency:build-classpath -DincludeScope=runtime -Dmdep.outputFile=target/runtime-classpath.txt
jars=(target/opensharing-client-*.jar)
if [[ "${#jars[@]}" -ne 1 || ! -f "${jars[0]}" ]]; then
  echo "Build the client JAR before checking its runtime package." >&2
  exit 1
fi
client_classpath="${jars[0]}:$(cat target/runtime-classpath.txt)"
mkdir -p target/consumer-classes
javac --release 17 -cp "$client_classpath" -d target/consumer-classes src/it/java/ClientPackagingSmoke.java examples/ListShares.java
java -cp "target/consumer-classes:$client_classpath" ClientPackagingSmoke
