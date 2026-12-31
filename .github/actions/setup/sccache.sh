#!/usr/bin/env bash
set -euo pipefail

# $1=variant
# $2=install_dir
# $3=exe
install_from_gh() {
  local dest="$2/$3"
  gh release download -R mozilla/sccache -p "sccache-v*-$1.tar.gz" -O - \
    | tar xz -O --wildcards "*/$3" > "$dest"
  chmod +x "$dest"
}

if [ "$RUNNER_OS" = "macOS" ]; then
  brew install sccache
elif [ "$RUNNER_OS" = "Linux" ]; then
  sudo chown "$USER" /usr/local/bin
  install_from_gh "$(uname -m)-unknown-linux-musl" /usr/local/bin sccache
elif [ "$RUNNER_OS" = "Windows" ]; then
  install_from_gh x86_64-pc-windows-msvc "$USERPROFILE/.cargo/bin" sccache.exe
fi
