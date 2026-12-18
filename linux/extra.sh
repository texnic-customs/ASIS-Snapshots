#!/usr/bin/env bash
set -euo pipefail
case "$2" in
  x64) cpu=x86_64; digest=617aa77314d57c8b8e4fae9c3f0b35af7b30d5529cb69e98f64f92510ed98a46 ;;
  arm64) cpu=aarch64; digest=9a72a744d221576c9347ec074243acc5c3c7568896b12714e0e82e9f0bf47900 ;;
  *) exit 2 ;;
esac
runtime=$(mktemp)
curl -fLsS --proto '=https' --proto-redir '=https' "https://github.com/AppImage/type2-runtime/releases/download/continuous/runtime-$cpu" -o "$runtime"
printf '%s  %s\n' "$digest" "$runtime" | sha256sum --check
version=$(python3 -c 'import tomllib; print(tomllib.load(open("Cargo.toml","rb"))["package"]["version"])')
cargo run --manifest-path linux/tools/Cargo.toml --locked -- "$1" "$version" "$2" "$runtime" "$3"
chmod +x "$3/ASIS-$version-Linux-$2.AppImage"
"$3/ASIS-$version-Linux-$2.AppImage" --appimage-extract-and-run --version
