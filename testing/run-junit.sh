#!/bin/sh
# Compiles CrowdWatch and the JUnit 5 tests in testing/junit, then runs them.
# Reports: testing/build/junit-reports (XML) and the console tree.
set -e
cd "$(dirname "$0")"
ROOT=..
OUT=build/main; TOUT=build/test
rm -rf build/main build/test; mkdir -p $OUT $TOUT build/junit-reports
CP="$ROOT/source/lib/*:$ROOT/program/lib/javafx/linux/*"
find $ROOT/source/src -name '*.java' > build/main-sources.txt
javac -nowarn --release 21 -encoding UTF-8 -cp "$CP" -d $OUT @build/main-sources.txt 2>&1 | grep -v '^Note:' || true
cp -R $ROOT/source/src/crowdwatch/venues $OUT/crowdwatch/
find junit -name '*.java' > build/test-sources.txt
javac -nowarn --release 21 -encoding UTF-8 -cp "$OUT:lib/*:$CP" -d $TOUT @build/test-sources.txt
java -jar lib/junit-platform-console-standalone-1.11.3.jar execute \
  -cp "$OUT:$TOUT:$CP" --scan-classpath "$TOUT" --details=tree --disable-banner \
  --reports-dir build/junit-reports "$@"
