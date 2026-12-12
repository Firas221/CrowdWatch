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
sh ./run-service.sh --check
xml() { printf '%s' "$1" | sed 's/&/\&amp;/g; s/</\&lt;/g; s/>/\&gt;/g'; }
cat > "$PLIST" <<PLISTEOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>Label</key><string>org.crowdwatch.server</string>
<key>WorkingDirectory</key><string>$(xml "$DIR")</string>
<key>ProgramArguments</key><array><string>/bin/sh</string><string>$(xml "$DIR/run-service.sh")</string></array>
<key>EnvironmentVariables</key><dict><key>JAVA</key><string>$(xml "$JAVA")</string></dict>
<key>UserName</key><string>${SUDO_USER:-root}</string>
<key>RunAtLoad</key><true/>
<key>KeepAlive</key><dict><key>SuccessfulExit</key><false/></dict>
</dict></plist>
PLISTEOF
chmod 600 "$PLIST" service.conf
chown "${SUDO_USER:-root}" service.conf
launchctl load -w "$PLIST"
echo "CrowdWatch runs as a service now."
