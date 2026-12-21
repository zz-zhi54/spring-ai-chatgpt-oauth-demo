#!/bin/sh
set -eu
cd "$(dirname "$0")"
umask 077
mvn -q compile dependency:build-classpath -DincludeScope=runtime -Dmdep.outputFile=target/demo.cp
unset OPENAI_API_KEY OPENAI_BASE_URL OPENAI_ORG_ID OPENAI_PROJECT_ID
exec java -cp "target/classes:$(cat target/demo.cp)" demo.Demo
