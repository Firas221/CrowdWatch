#!/bin/sh
# Builds program/CrowdWatch.jar from source/src and runs the automatic tests (source/tests), which get a jar of
# their own: the program holds no test code.
# Needs a JDK 21 or newer (javac and jar on the PATH).
#   ./build.sh              build and test
#   ./build.sh --no-tests   build only
set -e
cd "$(dirname "$0")"
command -v javac >/dev/null || { echo "javac was not found: building needs a JDK 21 or newer, not only Java"; exit 1; }
case "$(uname -s)-$(uname -m)" in
  Darwin-arm64) FX=mac-aarch64 ;;
  Darwin-*)     FX=mac ;;
  *)            FX=linux ;;
esac
OUT=build/classes; TOUT=build/test-classes
rm -rf "$OUT" "$TOUT"
mkdir -p "$OUT" "$TOUT"
echo "Compiling..."
find source/src -name '*.java' > build/sources.txt
# classes stay Java 17 so an older Java gets a clear message from App.requireJava instead of a class-version error
javac --release 17 -encoding UTF-8 -Xlint:-options -cp "source/lib/*:program/lib/javafx/$FX/*" -d "$OUT" @build/sources.txt
# resources: venue files and drawings, web console, JavaFX style sheet
mkdir -p "$OUT/crowdwatch/net/web" "$OUT/crowdwatch/fx"
cp -R source/src/crowdwatch/venues "$OUT/crowdwatch/"
cp source/src/crowdwatch/net/web/* "$OUT/crowdwatch/net/web/"
cp source/src/crowdwatch/fx/*.css "$OUT/crowdwatch/fx/"
printf 'Manifest-Version: 1.0\nMain-Class: crowdwatch.gui.App\nClass-Path: lib/derby-10.17.1.0.jar lib/derbyshared-10.17.1.0.jar lib/derbytools-10.17.1.0.jar\n' > build/manifest.txt
jar cfm program/CrowdWatch.jar build/manifest.txt -C "$OUT" crowdwatch
find source/tests -name '*.java' > build/test-sources.txt
javac --release 17 -encoding UTF-8 -Xlint:-options -cp "$OUT:source/lib/*" -d "$TOUT" @build/test-sources.txt
jar cf program/CrowdWatch-tests.jar -C "$TOUT" crowdwatch
echo "Built program/CrowdWatch.jar and program/CrowdWatch-tests.jar"
if [ "$1" != "--no-tests" ]; then
  echo "Running the tests..."
  cd program
  java -cp "CrowdWatch.jar:CrowdWatch-tests.jar:lib/*" crowdwatch.test.TestRunner > ../build/test-output.txt 2>&1 || { tail -40 ../build/test-output.txt; echo "TESTS FAILED (full output in build/test-output.txt)"; exit 1; }
  tail -1 ../build/test-output.txt
fi
echo "To open CrowdWatch: program/run.sh (desktop console) or program/run-server.sh (server and web console)"
