#!/bin/sh
# Asks the running CrowdWatch server of a venue to save and stop (as Ctrl+C in its window does), and waits
# until it has saved.
# usage: ./stop-server.sh [venue] [--drill]      e.g. ./stop-server.sh airport
cd "$(dirname "$0")"
VENUE=${1:-airport}
REQUEST="crowdwatch-data/stop-$VENUE"
[ "$2" = "--drill" ] && REQUEST="$REQUEST-drill"
if [ ! -d crowdwatch-data ]; then echo "No crowdwatch-data folder here: no server has run from this folder."; exit 1; fi
rm -f "$REQUEST.done"
echo stop > "$REQUEST"
echo "Asked the $VENUE server to save and stop..."
# the server looks every second and removes the request; after saving it writes REQUEST.done
i=0
while [ $i -lt 60 ]; do
  if [ -e "$REQUEST.done" ]; then rm -f "$REQUEST.done"; echo "Saved and stopped."; exit 0; fi
  sleep 1; i=$((i + 1))
done
if [ -e "$REQUEST" ]; then
  rm -f "$REQUEST"
  echo "No $VENUE server running from this folder answered within 60 seconds (nothing was changed)."
else
  echo "The $VENUE server took the request but has not finished saving after 60 seconds: see its log."
fi
exit 1
