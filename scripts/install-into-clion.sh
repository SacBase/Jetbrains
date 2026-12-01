#!/bin/sh
# Installs the built plugin (build/distributions/*.zip) into the local CLion and restarts CLion.
#
# CLion is quit normally first (it saves open files and asks about anything it can't save), the
# plugin folder is replaced while CLion is closed, and CLion is reopened with its last projects.
#
# Override the locations with CLION_APP and CLION_PLUGINS_DIR if needed.
set -eu

cd "$(dirname "$0")/.."
APP="${CLION_APP:-$HOME/Applications/CLion.app}"
PLUGINS_DIR="${CLION_PLUGINS_DIR:-$HOME/Library/Application Support/JetBrains/CLion2026.3/plugins}"
ZIP="$(ls -t build/distributions/sac-jetbrains-*.zip 2>/dev/null | head -n 1)"

if [ -z "$ZIP" ]; then
  echo "No plugin zip found; run ./gradlew buildPlugin first." >&2
  exit 1
fi

running() { pgrep -f "$APP/Contents/MacOS/" >/dev/null 2>&1; }

if running; then
  echo "Quitting CLion..."
  osascript -e 'tell application "CLion" to quit' >/dev/null 2>&1 || true
  waited=0
  while running; do
    if [ "$waited" -ge 120 ]; then
      echo "CLion is still open after 2 minutes (a dialog may be waiting for you). Nothing was changed." >&2
      exit 1
    fi
    sleep 1
    waited=$((waited + 1))
  done
fi

echo "Installing $ZIP into $PLUGINS_DIR"
rm -rf "$PLUGINS_DIR/sac-jetbrains"
unzip -q "$ZIP" -d "$PLUGINS_DIR"

echo "Starting CLion..."
# Right after quitting, Launch Services sometimes refuses the first launch (error -600); retry.
for attempt in 1 2 3; do
  if open -a "$APP"; then
    break
  fi
  sleep 3
done
