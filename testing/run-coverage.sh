#!/bin/sh
# Runs the JUnit tests (run-junit.sh) once with JaCoCo and reports which lines and branches of the program they
# reached, the programs they start included: servers, a standby, the 25 parts of the evidence suite.
# Reports: testing/build/coverage/index.html and coverage.csv; the totals are printed at the end.
# Extra arguments go to the JUnit launcher, as with run-junit.sh.
set -e
cd "$(dirname "$0")"
ROOT=..
rm -rf build/coverage build/jacoco.exec
mkdir -p build/coverage
CROWDWATCH_COVERAGE=1 ./run-junit.sh "$@"
java -jar lib/org.jacoco.cli-0.8.12-nodeps.jar report build/jacoco.exec \
  --classfiles build/main/crowdwatch --sourcefiles $ROOT/source/src \
  --html build/coverage --csv build/coverage/coverage.csv --name "CrowdWatch" > /dev/null
awk -F, 'NR>1 {lm+=$8; lc+=$9; bm+=$6; bc+=$7} END {
  printf "TOTAL lines %d of %d (%.1f%%), branches %d of %d (%.1f%%)\n", lc, lc+lm, 100*lc/(lc+lm), bc, bc+bm, 100*bc/(bc+bm) }' \
  build/coverage/coverage.csv
echo "Report: testing/build/coverage/index.html"
