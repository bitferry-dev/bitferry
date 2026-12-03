#!/usr/bin/env bash
set -euo pipefail

if [ "$#" -lt 1 ] || [ "$#" -gt 2 ]; then
  echo "Usage: $0 <path-to-jpackage-image> [path-to-appimage]" >&2
  exit 2
fi

image="$(cd "$1" && pwd)"
appimage="${2:-}"

for rel in \
  "bin/bitferry" \
  "bin/bitferry-gui" \
  "lib/bitferry-cli.aot" \
  "lib/bitferry-gui.aot" \
  "lib/libjnidispatch.so" \
  "lib/runtime/lib/libjansi.so" \
  "bin/rclone" \
  "bin/restic"; do
  if [ ! -f "$image/$rel" ]; then
    echo "Missing packaged file: $rel" >&2
    exit 1
  fi
done

for dup in \
  "lib/runtime/lib/bitferry-cli.aot" \
  "lib/runtime/lib/bitferry-gui.aot"; do
  if [ -e "$image/$dup" ]; then
    echo "Unexpected duplicate file in packaged runtime: $dup" >&2
    exit 1
  fi
done

check_cfg() {
  local cfg_name="$1"
  local aot_name="$2"
  local cfg_path="$image/lib/app/$cfg_name"
  if [ ! -f "$cfg_path" ]; then
    echo "Missing launcher config: $cfg_path" >&2
    exit 1
  fi
  for opt in \
    "java-options=-XX:AOTCache=\$APPDIR/../../lib/$aot_name" \
    "java-options=-Djna.boot.library.path=\$APPDIR/../../lib" \
    "java-options=-Dbitferry.rclone=\$APPDIR/../../bin/rclone" \
    "java-options=-Dbitferry.restic=\$APPDIR/../../bin/restic"; do
    if ! grep -Fqx "$opt" "$cfg_path"; then
      echo "Missing or invalid option in $cfg_name: $opt" >&2
      exit 1
    fi
  done
}

check_cfg "bitferry.cfg" "bitferry-cli.aot"
check_cfg "bitferry-gui.cfg" "bitferry-gui.aot"

"$image/bin/rclone" version
"$image/bin/restic" version

verify_aot() {
  local label="$1"
  shift
  local out
  out="$(JAVA_TOOL_OPTIONS='-Xlog:aot' "$@" 2>&1)"
  printf '%s\n' "$out"
  if printf '%s\n' "$out" | grep -Eq 'Failed to open AOT cache|Loading static archive failed|Unable to map shared spaces'; then
    echo "$label could not load its AOT cache" >&2
    exit 1
  fi
  if ! printf '%s\n' "$out" | grep -Fq 'Opened AOT cache'; then
    echo "$label did not report successful AOT-cache loading" >&2
    exit 1
  fi
}

verify_aot "bitferry" "$image/bin/bitferry" -V
verify_aot "bitferry-gui" "$image/bin/bitferry-gui" --train

plain_help="$("$image/bin/bitferry" --help)"
if printf '%s\n' "$plain_help" | grep -Eq -- '--(un)?install'; then
  echo "Unexpected AppImage integration options in non-AppImage CLI help" >&2
  exit 1
fi

if [ -n "$appimage" ]; then
  if [ ! -x "$appimage" ]; then
    echo "AppImage not found or not executable: $appimage" >&2
    exit 1
  fi
  appimage_abs="$(cd "$(dirname "$appimage")" && pwd)/$(basename "$appimage")"
  verify_aot "AppImage CLI" "$appimage_abs" --appimage-extract-and-run -V
  verify_aot "AppImage GUI" "$appimage_abs" --appimage-extract-and-run --gui --train

  appimage_help="$("$appimage_abs" --appimage-extract-and-run --help)"
  for opt in "--install" "--uninstall"; do
    if ! printf '%s\n' "$appimage_help" | grep -Fq -- "$opt"; then
      echo "Missing $opt in AppImage CLI help" >&2
      exit 1
    fi
  done
  "$appimage_abs" --appimage-extract-and-run --install --help | grep -Fq -- "--install"
  "$appimage_abs" --appimage-extract-and-run --uninstall --help | grep -Fq -- "--uninstall"
fi

echo "Linux app-image smoke test passed: $image"
