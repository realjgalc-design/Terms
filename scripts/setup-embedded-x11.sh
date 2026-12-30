#!/usr/bin/env bash
# Fetch Termux:X11 with its submodules into external/termux-x11, so the next build embeds
# X11 into the Termux app. Remove that folder to go back to the separate Termux:X11 app.
#
# Usage: scripts/setup-embedded-x11.sh [git-ref]     (default: the tested release, v1.03.06)
set -euo pipefail
ref="${1:-v1.03.06}"
root="$(cd "$(dirname "$0")/.." && pwd)"
dest="$root/external/termux-x11"
if [ -d "$dest/.git" ]; then
	git -C "$dest" fetch --depth 1 origin "$ref"
	git -C "$dest" checkout -q FETCH_HEAD
else
	mkdir -p "$root/external"
	git clone --depth 1 --branch "$ref" https://github.com/termux/termux-x11 "$dest"
fi
git -C "$dest" submodule update --init --recursive --depth 1
# lorie compiles in $rootDir/shell-loader/src/main/c/loader.cpp, and $rootDir is this repository.
if [ -d "$dest/shell-loader/src/main/c" ]; then
	ln -sfn external/termux-x11/shell-loader "$root/shell-loader"
fi
echo "Termux:X11 $(git -C "$dest" rev-parse --short HEAD) is ready in external/termux-x11."
echo "The next ./gradlew assembleDebug builds X11 into the app (minSdk becomes 24)."
