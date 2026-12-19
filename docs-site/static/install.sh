#!/bin/sh
# Installs the marlin CLI from GitHub Releases and checks its SHA-256 checksum.
#
#   curl -fsSL https://blackmarlin.dev/install.sh | sh
#
#   MARLIN_VERSION=0.1.0     a version instead of the latest release
#   MARLIN_INSTALL_DIR=DIR   where marlin goes (default: ~/.local/bin)
set -eu

repo="blackmarlin-dev/black-marlin"
dir="${MARLIN_INSTALL_DIR:-$HOME/.local/bin}"

fail() { echo "error: $*" >&2; exit 1; }

case "$(uname -s)" in
  Linux) os=unknown-linux-musl ;;
  Darwin) os=apple-darwin ;;
  *) fail "this script supports Linux and macOS. On Windows, download marlin-x86_64-pc-windows-msvc.zip from https://github.com/$repo/releases" ;;
esac
case "$(uname -m)" in
  x86_64 | amd64) arch=x86_64 ;;
  arm64 | aarch64) arch=aarch64 ;;
  *) fail "no release for $(uname -m). Build from source: cargo install marlin-cli" ;;
esac
target="$arch-$os"
file="marlin-$target.tar.gz"
if [ -n "${MARLIN_VERSION:-}" ]; then
  url="https://github.com/$repo/releases/download/v${MARLIN_VERSION#v}"
else
  url="https://github.com/$repo/releases/latest/download"
fi

command -v curl >/dev/null || fail "curl is needed"
if command -v sha256sum >/dev/null; then sha() { sha256sum "$1" | cut -d' ' -f1; }
elif command -v shasum >/dev/null; then sha() { shasum -a 256 "$1" | cut -d' ' -f1; }
else fail "sha256sum or shasum is needed to check the download"
fi

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
echo "Downloading $file"
curl -fsSL "$url/$file" -o "$tmp/$file" || fail "couldn't download $url/$file"
curl -fsSL "$url/$file.sha256" -o "$tmp/$file.sha256" || fail "couldn't download the checksum $url/$file.sha256"
expected="$(cut -d' ' -f1 < "$tmp/$file.sha256")"
actual="$(sha "$tmp/$file")"
[ "$expected" = "$actual" ] || fail "checksum mismatch for $file (expected $expected, got $actual). Nothing was installed."

tar -xzf "$tmp/$file" -C "$tmp"
mkdir -p "$dir"
mv "$tmp/marlin" "$dir/marlin"
chmod +x "$dir/marlin"
echo "Installed $("$dir/marlin" --version) to $dir/marlin"
case ":$PATH:" in
  *":$dir:"*) ;;
  *) echo "Add $dir to your PATH, for example: echo 'export PATH=\"$dir:\$PATH\"' >> ~/.profile" ;;
esac
