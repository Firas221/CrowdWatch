#!/bin/sh
# usage: ./restore.sh <venue>          list the daily backups
#        ./restore.sh <venue> <date>   bring back that day's database and users (stop the server first)
cd "$(dirname "$0")"
java -jar CrowdWatch.jar --restore "$@"
