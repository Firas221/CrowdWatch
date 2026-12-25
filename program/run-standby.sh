#!/bin/sh
# usage: CROWDWATCH_STANDBY_KEY=<key> CROWDWATCH_WITNESS=http://<witness>:8090 ./run-standby.sh <main-server-url> [venue] [port] [control-key] [scout-key]
# Set the same CROWDWATCH_STANDBY_KEY and CROWDWATCH_WITNESS on the main server, and copy its crowdwatch-data/data.key here first.
# HTTPS: CROWDWATCH_HTTPS=1 ./run-standby.sh ...   (see the guide, section on the standby server)
# Better than keys as arguments, which everybody on this computer can read: set CROWDWATCH_CONTROL_KEY and CROWDWATCH_SCOUT_KEY
cd "$(dirname "$0")"
java -jar CrowdWatch.jar --standby "${2:-airport}" "${3:-8080}" "$1" ${4:+"$4"} ${5:+"$5"} ${CROWDWATCH_HTTPS:+--https}
