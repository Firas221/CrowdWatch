#!/bin/sh
# usage: CROWDWATCH_STANDBY_KEY=<key> ./run-witness.sh [port]
# Run on a third computer; set CROWDWATCH_WITNESS=http://<this-pc>:<port> on the main server and the standby.
cd "$(dirname "$0")"
java -jar CrowdWatch.jar --witness "${1:-8090}"
