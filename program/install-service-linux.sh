#!/bin/sh
# Installs CrowdWatch as a systemd service: it starts when the computer starts and restarts if it stops.
# ROLE in service.conf says what this computer runs: the server, the standby or the witness.
# Run as root:   sudo ./install-service-linux.sh        (settings in service.conf)
# Remove:        sudo ./install-service-linux.sh remove
# Logs:          journalctl -u crowdwatch   and   crowdwatch-data/logs/
set -e
cd "$(dirname "$0")"
DIR="$(pwd)"
UNIT=/etc/systemd/system/crowdwatch.service
if [ "$(id -u)" != "0" ]; then echo "Run with sudo"; exit 1; fi
if [ "$1" = "remove" ]; then
  systemctl disable --now crowdwatch 2>/dev/null || true
  rm -f "$UNIT"; systemctl daemon-reload; echo "CrowdWatch service removed"; exit 0
fi
RUNAS="${SUDO_USER:-root}"
JAVA="$(command -v java || true)"
[ -n "$JAVA" ] || { echo "Java 21 or newer is needed (e.g. apt install openjdk-21-jre)"; exit 1; }
sh ./run-service.sh --check
# the service runs as this user and keeps its data in crowdwatch-data here, so it must be able to write both
if [ "$RUNAS" != root ] && { ! sudo -u "$RUNAS" test -w "$DIR" ||
    { [ -d crowdwatch-data ] && [ -n "$(find crowdwatch-data ! -user "$RUNAS" | head -n 1)" ]; }; }; then
  echo "User $RUNAS cannot write $DIR or its crowdwatch-data folder, so the service could not keep its data."
  echo "Give the folder to that user first:   sudo chown -R $RUNAS \"$DIR\""; exit 1
fi
cat > "$UNIT" <<UNITEOF
[Unit]
Description=CrowdWatch crowd monitoring (server, standby or witness, see service.conf)
After=network-online.target
Wants=network-online.target

[Service]
User=$RUNAS
WorkingDirectory=$DIR
Environment="JAVA=$JAVA"
ExecStart=/bin/sh "$DIR/run-service.sh"
Restart=on-failure
# Java ends with 143 when systemd stops it (after saving): that is a normal stop
SuccessExitStatus=143
RestartSec=10
TimeoutStopSec=60

[Install]
WantedBy=multi-user.target
UNITEOF
chmod 600 service.conf
chown "$RUNAS" service.conf
systemctl daemon-reload
systemctl enable --now crowdwatch
echo "CrowdWatch runs as a service now (user $RUNAS). Status: systemctl status crowdwatch"
