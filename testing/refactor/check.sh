#!/bin/sh
# Safety net for each refactoring step: rebuild, then the behaviour check against the build saved
# before refactoring (build/pre-refactor), the JUnit suite and the parser fuzzer.
cd "$(dirname "$0")/.."
./run-junit.sh > build/refactor-junit.txt 2>&1
grep -E "tests (successful|failed)" build/refactor-junit.txt | tr -s ' []' ' '
V="../examples/template.venue ../source/src/crowdwatch/venues/airport.venue ../source/src/crowdwatch/venues/stadium.venue ../source/src/crowdwatch/venues/umrah.venue"
java -cp build/fuzz RefactorCheck build/pre-refactor build/main "${1:-1}" 20000 $V 2>&1 | grep -v "Picked up"
java -cp "build/main:build/fuzz:../source/lib/*" DiffFuzz 20261214 2000 2>&1 | grep "distinct"
