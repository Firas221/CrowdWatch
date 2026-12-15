#!/bin/sh
# Mutation testing with PIT: changes the compiled code in small ways (mutants) and runs the JUnit
# tests against each change. A mutant the tests notice is "killed"; one they miss "survived".
# Run ./run-junit.sh first (it compiles). Report: testing/build/pit/index.html
cd "$(dirname "$0")"
TARGET="${1:-crowdwatch.ds.*}"
TESTS="${2:-crowdwatch.ds.*Test*}"
java -cp "lib/*:build/main:build/test:../source/lib/*" org.pitest.mutationtest.commandline.MutationCoverageReport \
  --reportDir build/pit --targetClasses "$TARGET" --targetTests "$TESTS" --sourceDirs ../source/src \
  --excludedClasses "*Test*" --mutators STRONGER --outputFormats HTML,CSV --timestampedReports=false --threads 4 --timeoutConst 2000
