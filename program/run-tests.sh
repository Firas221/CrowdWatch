#!/bin/sh
cd "$(dirname "$0")"
java -cp "CrowdWatch.jar:CrowdWatch-tests.jar:lib/*" crowdwatch.test.TestRunner
