#!/bin/sh
# Creates .env with random secrets. Leaves an existing .env alone.
set -eu
cd "$(dirname "$0")/.."
if [ -f .env ]; then echo ".env already exists, nothing to do"; exit 0; fi
umask 077
grep -v '^#' .env.example | while IFS= read -r line; do
  [ -n "$line" ] && echo "$line$(od -An -N20 -tx1 /dev/urandom | tr -d ' \n')"
done > .env
echo "Created .env. The dashboard will ask for ADMIN_API_KEY:"
grep '^ADMIN_API_KEY=' .env
