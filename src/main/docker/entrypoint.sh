#!/bin/sh
# PID 1 of the image for a moment: moves the API keys from the environment into files only the app
# user can read (the app reads them at startup and deletes them, com.cblolz.SecretFiles), then runs
# tini without them. So no process keeps the keys in /proc/<pid>/environ, where a worker sharing
# the app's user (Render takes CAP_SETUID away) could read them; tini and the app are
# non-dumpable on top of that (execute-only binaries, see the Dockerfile).
set -eu
umask 077
secrets=$(mktemp -d /tmp/cblolz-secrets.XXXXXXXX)
for name in EMPIRIOLABS_API_KEY LLM_API_KEY; do
  eval "value=\${$name:-}"
  if [ -n "$value" ]; then
    printf '%s' "$value" >"$secrets/$name"
  fi
  unset "$name"
done
unset value
export CBLOLZ_SECRETS_DIR="$secrets"
exec /usr/bin/tini -- java "$@"
