#!/bin/sh
# Installs CrowdWatch as a launchd service on macOS: it starts when the computer starts.
# ROLE in service.conf says what this computer runs: the server, the standby or the witness.
# Run:     sudo ./install-service-mac.sh          (settings in service.conf)
# Remove:  sudo ./install-service-mac.sh remove
set -e
cd "$(dirname "$0")"
DIR="$(pwd)"
PLIST=/Library/LaunchDaemons/org.crowdwatch.server.plist
if [ "$(id -u)" != "0" ]; then echo "Run with sudo"; exit 1; fi
if [ "$1" = "remove" ]; then launchctl unload "$PLIST" 2>/dev/null || true; rm -f "$PLIST"; echo "CrowdWatch service removed"; exit 0; fi
JAVA="$(/usr/libexec/java_home -v 21+ 2>/dev/null)/bin/java"
[ -x "$JAVA" ] || JAVA="$(command -v java)"
RUNAS="${SUDO_USER:-root}"
sh ./run-service.sh --check
# the service runs as this user and keeps its data in crowdwatch-data here, so it must be able to write both
if [ "$RUNAS" != root ] && { ! sudo -u "$RUNAS" test -w "$DIR" ||
    { [ -d crowdwatch-data ] && [ -n "$(find crowdwatch-data ! -user "$RUNAS" | head -n 1)" ]; }; }; then
  echo "User $RUNAS cannot write $DIR or its crowdwatch-data folder, so the service could not keep its data."
  echo "Give the folder to that user first:   sudo chown -R $RUNAS \"$DIR\""; exit 1
fi
xml() { printf '%s' "$1" | sed 's/&/\&amp;/g; s/</\&lt;/g; s/>/\&gt;/g'; }
cat > "$PLIST" <<PLISTEOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>Label</key><string>org.crowdwatch.server</string>
<key>WorkingDirectory</key><string>$(xml "$DIR")</string>
<key>ProgramArguments</key><array><string>/bin/sh</string><string>$(xml "$DIR/run-service.sh")</string></array>
<key>EnvironmentVariables</key><dict><key>JAVA</key><string>$(xml "$JAVA")</string></dict>
<key>UserName</key><string>$RUNAS</string>
<key>RunAtLoad</key><true/>
<key>KeepAlive</key><dict><key>SuccessfulExit</key><false/></dict>
</dict></plist>
PLISTEOF
chmod 600 "$PLIST" service.conf
chown "$RUNAS" service.conf
launchctl load -w "$PLIST"
echo "CrowdWatch runs as a service now."
