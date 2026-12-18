#!/usr/bin/env bash
set -euo pipefail
tmp=$(mktemp -d)
export XDG_DATA_HOME="$tmp/data" XDG_CONFIG_HOME="$tmp/config" XDG_CACHE_HOME="$tmp/cache" XDG_STATE_HOME="$tmp/state"
mkdir -p "$XDG_DATA_HOME/keyrings"
# A disposable login keyring, no real accounts or operator secrets.
printf 'runner-keyring' | gnome-keyring-daemon --unlock --components=secrets > /dev/null
printf 'test' | secret-tool store --label='ASIS CI' application asis-ci
test "$(secret-tool lookup application asis-ci)" = test
cargo test --locked --offline
