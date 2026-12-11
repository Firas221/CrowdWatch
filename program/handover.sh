#!/bin/sh
# usage: CROWDWATCH_STANDBY_KEY=<key> ./handover.sh <url-of-the-server-in-charge>
# The server in charge pauses changes and its standby takes over with a last copy (the switch back).
cd "$(dirname "$0")"
java -jar CrowdWatch.jar --handover "$@"
