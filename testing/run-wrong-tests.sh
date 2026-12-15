#!/bin/sh
# Runs the deliberately wrong tests in testing/wrong-tests. Every one of them must FAIL:
# this checks that the tests and the harness can fail at all. Run ./run-junit.sh first.
cd "$(dirname "$0")"
rm -rf build/wrong; mkdir -p build/wrong
javac -nowarn --release 21 -cp "build/main:build/test:lib/*" -d build/wrong $(find wrong-tests -name '*.java') || exit 1
java -jar lib/junit-platform-console-standalone-1.11.3.jar execute -cp "build/main:build/test:build/wrong:../source/lib/*" \
  --select-class crowdwatch.core.WrongExpectationsTest --details=tree --disable-banner --disable-ansi-colors > build/wrong-tests.txt 2>&1
FOUND=$(grep -o '[0-9]* tests found' build/wrong-tests.txt | grep -o '[0-9]*'); FAILED=$(grep -o '[0-9]* tests failed' build/wrong-tests.txt | grep -o '[0-9]*')
grep -E '✘|✔|\[X\]|\[OK\]|=>' build/wrong-tests.txt | grep -v 'JUnit\|WrongExpectations'
echo "wrong tests: $FOUND, failed as they should: $FAILED"
[ "$FOUND" = "$FAILED" ] && echo "OK: every wrong test was caught" || { echo "PROBLEM: a wrong test passed"; exit 1; }
