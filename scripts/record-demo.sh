#!/usr/bin/env bash
# Records the Marketplace demo GIF: starts a sandbox CLion with the SaC plugin and the demo plugin
# (demo/), which types a scripted session and paints each frame to PNG, then joins them into a GIF.
#
#   scripts/record-demo.sh [out.gif]
#   SCENE=hover scripts/record-demo.sh hover.png    # a still screenshot instead (hover, errors, flags, phases)
#
# DEMO_WIDTH / DEMO_HEIGHT set the window size (default 1000 x 680), DEMO_FONT the editor font
# size (default 14), DEMO_PROPS extra settings as key=value,key=value (see demo/).
#
# Uses your CLion's theme, color scheme and license, a 14 pt editor font, and SAC2C (default
# ../sac2c/cmake-build-debug/sac2c_d). Stdlib's Array and StdIO must be built for that sac2c.
# A CLion window opens for about a minute; leave it alone while it records.
set -euo pipefail
cd "$(dirname "$0")/.."

out="${1:-docs/demo.gif}"
mkdir -p "$(dirname "$out")"
OUT_GIF="$(cd "$(dirname "$out")" && pwd)/$(basename "$out")"
CLION_APP="${CLION_APP:-$HOME/Applications/CLion.app}"
CLION_CONFIG="${CLION_CONFIG:-$HOME/Library/Application Support/JetBrains/CLion2026.3}"
SAC2C="${SAC2C:-$(cd .. && pwd)/sac2c/cmake-build-debug/sac2c_d}"
export JAVA_HOME="${JAVA_HOME:-$CLION_APP/Contents/jbr/Contents/Home}"
GRADLE=(./gradlew -q "-PplatformLocalPath=$CLION_APP" -PsacDemo)

work="$(mktemp -d)"
trap '[[ -n "${KEEP_FRAMES:-}" ]] || rm -rf "$work"' EXIT; echo "Frames in $work/frames"
mkdir -p "$work/project" "$work/frames"
: > "$work/project/hello.sac"

"${GRADLE[@]}" buildPlugin :demo:prepareSandbox

# runIde uses the sandbox's config_runIde folder.
config="$(ls -d .intellijPlatform/sandbox/demo/*/config_runIde 2>/dev/null | head -n 1)"
if [[ -z "$config" ]]; then
    config="$(ls -d .intellijPlatform/sandbox/demo/*/config | head -n 1)_runIde"
fi
mkdir -p "$config/options"
for f in laf.xml colors.scheme.xml; do
    [[ -f "$CLION_CONFIG/options/$f" ]] && cp "$CLION_CONFIG/options/$f" "$config/options/"
done
cat > "$config/options/editor-font.xml" <<XML
<application>
  <component name="DefaultFont">
    <option name="VERSION" value="1" />
    <option name="FONT_SIZE" value="${DEMO_FONT:-14}" />
    <option name="FONT_SIZE_2D" value="${DEMO_FONT:-14}.0" />
  </component>
</application>
XML
cat > "$config/options/sac.xml" <<XML
<application>
  <component name="SacSettings">
    <option name="compilerPath" value="$SAC2C" />
    <option name="diagnosticsMode" value="both" />
  </component>
</application>
XML
[[ -f "$CLION_CONFIG/clion.key" ]] && cp "$CLION_CONFIG/clion.key" "$config/"

"${GRADLE[@]}" :demo:runIde "-PdemoProject=$work/project" "-PdemoOut=$work/frames" "-PdemoCheck=${SAC_CHECK:-sp}" "-PdemoProps=sac.demo.width=${DEMO_WIDTH:-1000},sac.demo.height=${DEMO_HEIGHT:-680}${SCENE:+,sac.demo.scene=$SCENE}${DEMO_PROPS:+,$DEMO_PROPS}"

status="$(cat "$work/frames/done.txt" 2>/dev/null || echo "no result")"
if [[ "$status" != ok ]]; then
    echo "Recording failed: $status" >&2
    exit 1
fi
if [[ -n "${SCENE:-}" ]]; then
    cp "$work/frames/$SCENE/frame_00000.png" "$OUT_GIF"
    echo "$OUT_GIF"
else
    python3 scripts/frames-to-gif.py "$work/frames" "$OUT_GIF"
fi
