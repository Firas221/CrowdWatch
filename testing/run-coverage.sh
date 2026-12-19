#!/bin/sh
# Measures test coverage with JaCoCo: runs the main suite (TestRunner, 190 cases) and the JUnit tests
# with the coverage agent, then reports which lines and branches of the program they reached.
# The test classes themselves (crowdwatch.test) are left out of the figures.
# Reports: testing/build/coverage/index.html and coverage.csv; the totals are printed at the end.
set -e
cd "$(dirname "$0")"
ROOT=..
CP="$ROOT/source/lib/*:$ROOT/program/lib/javafx/linux/*"
./run-junit.sh --details=none > build/junit-output.txt 2>&1 || { grep -v "^Picked up" build/junit-output.txt | tail -60; echo "JUnit failed (above; whole output in testing/build/junit-output.txt)"; exit 1; }
rm -rf build/coverage build/jacoco.exec build/coverage-classes
AGENT="-javaagent:lib/org.jacoco.agent-0.8.12-runtime.jar=destfile=build/jacoco.exec,append=true"
# the main suite runs from program/, as build.sh runs it (it reads ../examples)
T="$(pwd)"
(cd $ROOT/program && java -javaagent:"$T/lib/org.jacoco.agent-0.8.12-runtime.jar=destfile=$T/build/jacoco.exec,append=true" \
  -cp "$T/build/main:lib/*" crowdwatch.test.TestRunner > "$T/build/suite-output.txt" 2>&1) \
  || { grep -v "^Picked up" "$T/build/suite-output.txt" | grep -iE "fail|exception|error" | head -40; tail -5 "$T/build/suite-output.txt"; echo "The main suite failed: see testing/build/suite-output.txt"; exit 1; }
rm -rf build/junit-data
# the programs the launcher tests start get the agent too
java $AGENT -Dcrowdwatch.test.childAgent="-javaagent:$T/lib/org.jacoco.agent-0.8.12-runtime.jar=destfile=$T/build/jacoco.exec,append=true" \
  -Dcrowdwatch.data=build/junit-data -Dsun.net.httpserver.nodelay=true -jar lib/junit-platform-console-standalone-1.11.3.jar execute \
  -cp "build/main:build/test:$(ls $ROOT/source/lib/*.jar $ROOT/program/lib/javafx/linux/*.jar lib/openjfx-monocle-*.jar | tr '\n' ':')" --scan-classpath build/test --disable-banner > /dev/null
mkdir -p build/coverage-classes build/coverage
cp -R build/main/crowdwatch build/coverage-classes/
rm -rf build/coverage-classes/crowdwatch/test build/coverage-classes/crowdwatch/venues build/coverage-classes/crowdwatch/net/web
java -jar lib/org.jacoco.cli-0.8.12-nodeps.jar report build/jacoco.exec \
  --classfiles build/coverage-classes --sourcefiles $ROOT/source/src \
  --html build/coverage --csv build/coverage/coverage.csv --name "CrowdWatch" > /dev/null
awk -F, 'NR>1 {lm+=$8; lc+=$9; bm+=$6; bc+=$7; print $2 "." $3 "," $9*100/($8+$9+0.0001) } END {
  printf "TOTAL lines %d of %d (%.1f%%), branches %d of %d (%.1f%%)\n", lc, lc+lm, 100*lc/(lc+lm), bc, bc+bm, 100*bc/(bc+bm) }' \
  build/coverage/coverage.csv | tail -1
echo "Report: testing/build/coverage/index.html"
