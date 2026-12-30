#!/bin/sh
set -eu
uri='mongodb://qa-mongo-rs:27017/admin?directConnection=true&serverSelectionTimeoutMS=1000&connectTimeoutMS=1000&socketTimeoutMS=5000'
attempt=0
until mongosh --quiet "$uri" --eval 'quit(db.adminCommand({ping: 1}).ok === 1 ? 0 : 1)' >/dev/null 2>&1; do
    attempt=$((attempt + 1))
    if [ "$attempt" -ge 30 ]; then
        echo "QA Mongo did not become reachable" >&2
        exit 1
    fi
    sleep 2
done
exec mongosh --quiet "$uri" --file /fixtures/init.js
