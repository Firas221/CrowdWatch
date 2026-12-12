#!/bin/sh
# Installs CrowdWatch as a launchd service on macOS: it starts when the computer starts.
# Run:     sudo ./install-service-mac.sh          (settings in service.conf)
# Remove:  sudo ./install-service-mac.sh remove
set -e
cd "$(dirname "$0")"
DIR="$(pwd)"
PLIST=/Library/LaunchDaemons/org.crowdwatch.server.plist
if [ "$(id -u)" != "0" ]; then echo "Run with sudo"; exit 1; fi
if [ "$1" = "remove" ]; then launchctl unload "$PLIST" 2>/dev/null || true; rm -f "$PLIST"; echo "CrowdWatch service removed"; exit 0; fi
# read service.conf as systemd and run-service.bat do: NAME=value, the value is the rest of the line
xml() { printf '%s' "$1" | sed 's/&/\&amp;/g; s/</\&lt;/g; s/>/\&gt;/g'; }
VENUE=; PORT=; CONTROL_KEY=; SCOUT_KEY=; CROWDWATCH_HTTPS=; ENV=""
while IFS= read -r line || [ -n "$line" ]; do
  case "$line" in ''|'#'*) continue ;; esac
  key="${line%%=*}"; val="${line#*=}"
  case "$key" in
    VENUE) VENUE="$val" ;;
    PORT) PORT="$val" ;;
    CONTROL_KEY) CONTROL_KEY="$val" ;;
    SCOUT_KEY) SCOUT_KEY="$val" ;;
    CROWDWATCH_HTTPS) CROWDWATCH_HTTPS="$val" ;;
    ''|*[!A-Za-z0-9_]*) ;;
    *) [ -z "$val" ] || ENV="$ENV<key>$key</key><string>$(xml "$val")</string>" ;;
  esac
done < service.conf
JAVA="$(/usr/libexec/java_home -v 21+ 2>/dev/null)/bin/java"
[ -x "$JAVA" ] || JAVA="$(command -v java)"
ARGS="<string>$(xml "$JAVA")</string><string>-jar</string><string>CrowdWatch.jar</string><string>--server</string><string>$(xml "${VENUE:-airport}")</string><string>$(xml "${PORT:-8080}")</string>"
[ -n "$CONTROL_KEY" ] && ARGS="$ARGS<string>$(xml "$CONTROL_KEY")</string>"
[ -n "$SCOUT_KEY" ] && ARGS="$ARGS<string>$(xml "$SCOUT_KEY")</string>"
[ -n "$CROWDWATCH_HTTPS" ] && ARGS="$ARGS<string>--https</string>"
cat > "$PLIST" <<PLISTEOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>Label</key><string>org.crowdwatch.server</string>
<key>WorkingDirectory</key><string>$DIR</string>
<key>ProgramArguments</key><array>$ARGS</array>
<key>EnvironmentVariables</key><dict>$ENV</dict>
<key>UserName</key><string>${SUDO_USER:-root}</string>
<key>RunAtLoad</key><true/>
<key>KeepAlive</key><dict><key>SuccessfulExit</key><false/></dict>
</dict></plist>
PLISTEOF
chmod 600 "$PLIST" service.conf
launchctl load -w "$PLIST"
echo "CrowdWatch runs as a service now."
