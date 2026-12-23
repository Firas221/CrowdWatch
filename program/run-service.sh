#!/bin/sh
# Started by the CrowdWatch service (install-service-linux.sh, install-service-mac.sh): reads service.conf
# and starts the server, the standby or the witness, as ROLE says.
#   ./run-service.sh --check   checks service.conf and shows what would start
CHECK=; [ "$1" != "--check" ] || CHECK=1
cd "$(dirname "$0")"
ROLE=; VENUE=; PORT=; MAIN_URL=; CONTROL_KEY=; SCOUT_KEY=; CROWDWATCH_HTTPS=
while IFS= read -r line || [ -n "$line" ]; do
  case "$line" in ''|'#'*) continue ;; esac
  key="${line%%=*}"; val="${line#*=}"
  case "$key" in
    ''|[0-9]*|*[!A-Za-z0-9_]*) ;;
    *) [ -z "$val" ] || export "$key=$val" ;;
  esac
done < service.conf
fail() { echo "service.conf: $1"; exit 1; }
HTTPS=; [ -z "$CROWDWATCH_HTTPS" ] || HTTPS=--https
case "${ROLE:-server}" in
  server)
    set -- --server "${VENUE:-airport}" "${PORT:-8080}"
    SHOW="$*" ;;
  standby)
    [ -n "$MAIN_URL" ] || fail "set MAIN_URL to the main server's address, e.g. http://192.168.1.10:8080"
    [ -n "$CROWDWATCH_STANDBY_KEY" ] || fail "set CROWDWATCH_STANDBY_KEY, the same as on the main server"
    set -- --standby "${VENUE:-airport}" "${PORT:-8080}" "$MAIN_URL"
    SHOW="$*" ;;
  witness)
    [ -n "$CROWDWATCH_STANDBY_KEY" ] || fail "set CROWDWATCH_STANDBY_KEY, the same as on the main server and the standby"
    set -- --witness "${PORT:-8090}"
    SHOW="$*"; CONTROL_KEY=; SCOUT_KEY=; HTTPS= ;;
  *) fail "ROLE must be server, standby or witness" ;;
esac
# through the environment, not as arguments: everybody on this computer can read a program's arguments
[ -z "$CONTROL_KEY" ] || { export CROWDWATCH_CONTROL_KEY="$CONTROL_KEY"; SHOW="$SHOW [control-key]"; }
[ -z "$SCOUT_KEY" ] || { export CROWDWATCH_SCOUT_KEY="$SCOUT_KEY"; SHOW="$SHOW [scout-key]"; }
[ -z "$HTTPS" ] || { set -- "$@" "$HTTPS"; SHOW="$SHOW $HTTPS"; }
if [ -n "$CHECK" ]; then echo "would start: java -jar CrowdWatch.jar $SHOW"; exit 0; fi
exec "${JAVA:-java}" -jar CrowdWatch.jar "$@"
