#!/usr/bin/env bash
# Run as an ordinary Linux user in an expendable desktop session or CI VM.
set -euo pipefail
candidate=$(realpath -- "$1")
digest=$2
case "$(uname -m)" in
  x86_64) arch=x64 ;;
  aarch64) arch=arm64 ;;
  *) exit 2 ;;
esac
test "$(id -u)" != 0
[[ "$digest" =~ ^[0-9a-f]{64}$ ]]
printf '%s  %s\n' "$digest" "$candidate" | sha256sum --check
# Use the verified package's version, including when testing a standalone DEB.
version=$(dpkg-deb --field "$candidate" Version)
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
[[ "${candidate##*/}" == "ASIS-$version-Linux-$arch.deb" ]]
root=$(mktemp -d)
export HOME="$root/home" XDG_DATA_HOME="$root/data" XDG_CONFIG_HOME="$root/config"
export XDG_STATE_HOME="$root/state" XDG_CACHE_HOME="$root/cache"
export XDG_RUNTIME_DIR="$root/run"
mkdir -p "$HOME" "$XDG_RUNTIME_DIR"
chmod 0700 "$XDG_RUNTIME_DIR"
dpkg-deb --extract "$candidate" "$root/package"
binary="$root/package/usr/bin/asis-music"
if [[ -f linux/inspect_elf.py && -f Cargo.toml ]]; then
  python3 -B linux/inspect_elf.py "$binary" "$arch"
else
  readelf --file-header "$binary" | grep -q ELF64
fi
ldd "$binary" > "$root/libraries"
if grep 'not found' "$root/libraries"; then exit 1; fi
"$binary" --version | grep -Fx "ASIS $version Linux $(uname -m)"
dbus-run-session -- xvfb-run -a bash linux/test-window.sh "$binary"
printf 'Window test passed (%s, Xvfb).\n' "$arch"
