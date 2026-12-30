#!/bin/sh
# Compiles CrowdWatch and the JUnit 5 tests in testing/junit, then runs them.
# Reports: testing/build/junit-reports (XML) and the console tree. The parts of the evidence suite (source/tests) are
# among the tests (SuiteTest). run-coverage.sh runs this with CROWDWATCH_COVERAGE=1: the same tests, with JaCoCo
# watching which lines they reach, also in the programs they start. DETAILS=summary prints only what failed.
set -e
cd "$(dirname "$0")"
ROOT=..
OUT=build/main; SUITE=build/suite; TOUT=build/test
rm -rf $OUT $SUITE $TOUT; mkdir -p $OUT $SUITE $TOUT build/junit-reports
CP="$ROOT/source/lib/*:$ROOT/program/lib/javafx/linux/*"
find $ROOT/source/src -name '*.java' > build/main-sources.txt
javac -nowarn --release 21 -encoding UTF-8 -cp "$CP" -d $OUT @build/main-sources.txt 2>&1 | grep -v '^Note:' || true
# the same resources as build.sh: venue files, web console, JavaFX style sheet
mkdir -p $OUT/crowdwatch/net/web $OUT/crowdwatch/fx
cp -R $ROOT/source/src/crowdwatch/venues $OUT/crowdwatch/
cp $ROOT/source/src/crowdwatch/net/web/* $OUT/crowdwatch/net/web/
cp $ROOT/source/src/crowdwatch/fx/*.css $OUT/crowdwatch/fx/
find $ROOT/source/tests -name '*.java' > build/suite-sources.txt
javac -nowarn --release 21 -encoding UTF-8 -cp "$OUT:$CP" -d $SUITE @build/suite-sources.txt
find junit -name '*.java' > build/test-sources.txt
javac -nowarn --release 21 -encoding UTF-8 -cp "$OUT:$SUITE:lib/*:$CP" -d $TOUT @build/test-sources.txt
# the launcher's own -cp does not expand "*" as java's does: list the jars (Derby, JavaFX) one by one
JARS=$(ls $ROOT/source/lib/*.jar $ROOT/program/lib/javafx/linux/*.jar lib/openjfx-monocle-*.jar 2>/dev/null | tr '\n' ':')
# the tests get their own data folder (the desktop console tests open a venue database there)
rm -rf build/junit-data
AGENT=
[ -z "$CROWDWATCH_COVERAGE" ] || AGENT="-javaagent:$PWD/lib/org.jacoco.agent-0.8.12-runtime.jar=destfile=$PWD/build/jacoco.exec,append=true"
java ${AGENT:+"$AGENT"} ${AGENT:+"-Dcrowdwatch.test.childAgent=$AGENT"} -Dcrowdwatch.data=build/junit-data -Dsun.net.httpserver.nodelay=true -Dderby.stream.error.file=build/derby-junit.log -jar lib/junit-platform-console-standalone-1.11.3.jar execute \
  -cp "$OUT:$SUITE:$TOUT:$JARS" --scan-classpath "$TOUT" "--details=${DETAILS:-tree}" --disable-banner \
  --reports-dir build/junit-reports "$@"
