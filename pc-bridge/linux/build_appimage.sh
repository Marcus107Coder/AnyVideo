#!/usr/bin/env bash
set -euo pipefail

# Builds a portable Linux AppImage for AnyVideo PC Bridge (Python + PySide6).
# Must be executed on an x86_64 Linux machine with python3, pip, and appimagetool installed.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BRIDGE_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
WORK_DIR="$BRIDGE_DIR/build-linux"
APPDIR="$WORK_DIR/AnyVideoPCBridge.AppDir"

rm -rf "$WORK_DIR"
mkdir -p "$APPDIR/usr/bin" "$APPDIR/usr/share/icons/hicolor/256x256/apps" "$APPDIR/usr/share/applications"

python3 -m venv "$WORK_DIR/venv"
source "$WORK_DIR/venv/bin/activate"
pip install --upgrade pip
pip install -r "$BRIDGE_DIR/requirements.txt" pyinstaller

pyinstaller \
  --noconfirm \
  --onefile \
  --windowed \
  --name anyvideo-pc-bridge \
  --icon "$BRIDGE_DIR/pc_bridge_icon.png" \
  --add-data "$BRIDGE_DIR/ic_launcher_fg.png:." \
  --paths "$BRIDGE_DIR" \
  "$BRIDGE_DIR/pc_bridge_app.py"

cp "dist/anyvideo-pc-bridge" "$APPDIR/usr/bin/anyvideo-pc-bridge"
chmod +x "$APPDIR/usr/bin/anyvideo-pc-bridge"

ICON_SRC="$BRIDGE_DIR/pc_bridge_icon.png"
if [[ ! -f "$ICON_SRC" ]]; then
  "$WORK_DIR/venv/bin/python" -c "import sys; sys.path.insert(0, '$BRIDGE_DIR'); import pc_bridge_app; pc_bridge_app.export_static_icons()"
fi
if [[ -f "$ICON_SRC" ]]; then
  cp "$ICON_SRC" "$APPDIR/anyvideo-pc-bridge.png"
  cp "$ICON_SRC" "$APPDIR/.DirIcon"
  cp "$ICON_SRC" "$APPDIR/usr/share/icons/hicolor/256x256/apps/anyvideo-pc-bridge.png"
fi

cat > "$APPDIR/anyvideo-pc-bridge.desktop" <<'EOF'
[Desktop Entry]
Type=Application
Name=AnyVideo PC Bridge
Comment=Stream & manage PC media folders with AnyVideo on Android
Exec=anyvideo-pc-bridge
Icon=anyvideo-pc-bridge
StartupWMClass=anyvideo-pc-bridge
Categories=AudioVideo;Utility;Network;
Terminal=false
EOF
cp "$APPDIR/anyvideo-pc-bridge.desktop" "$APPDIR/usr/share/applications/anyvideo-pc-bridge.desktop"

cat > "$APPDIR/AppRun" <<'EOF'
#!/usr/bin/env bash
HERE="$(dirname "$(readlink -f "${0}")")"
exec "$HERE/usr/bin/anyvideo-pc-bridge" "$@"
EOF
chmod +x "$APPDIR/AppRun"

APP_VER="$(python3 -c "import re, pathlib; s = pathlib.Path('$BRIDGE_DIR/pc_bridge.py').read_text(); m = re.search(r'VERSION\\s*=\\s*\"([^\"]+)\"', s); print(m.group(1) if m else '1.3')")"
OUT_APPIMAGE="$BRIDGE_DIR/AnyVideo-PC-Bridge-v${APP_VER}-x86_64.AppImage"
if command -v appimagetool >/dev/null 2>&1; then
  ARCH=x86_64 appimagetool "$APPDIR" "$OUT_APPIMAGE"
  echo "Built: $OUT_APPIMAGE"
else
  echo "appimagetool not found; AppDir prepared at: $APPDIR"
  echo "Install appimagetool and run: ARCH=x86_64 appimagetool \"$APPDIR\" \"$OUT_APPIMAGE\""
fi
