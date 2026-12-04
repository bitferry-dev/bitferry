#!/usr/bin/env bash
set -euo pipefail

native_cli=0
positional=()
while [ "$#" -gt 0 ]; do
  case "$1" in
    --native-cli) native_cli=1; shift ;;
    *) positional+=("$1"); shift ;;
  esac
done
if [ "${BITFERRY_NATIVE_CLI:-0}" = "1" ]; then
  native_cli=1
fi
set -- "${positional[@]}"

if [ "$#" -lt 1 ] || [ "$#" -gt 2 ]; then
  echo "Usage: $0 [--native-cli] <path-to-jpackage-image> [path-to-appimage]" >&2
  exit 2
fi

image="$(cd "$1" && pwd)"
appimage="${2:-}"

required_files=(
  "bin/bitferry"
  "bin/bitferry-gui"
  "lib/bitferry-gui.aot"
  "lib/libjnidispatch.so"
  "lib/runtime/lib/libjansi.so"
  "bin/rclone"
  "bin/restic"
)
if [ "$native_cli" -eq 0 ]; then
  required_files+=("lib/bitferry-cli.aot")
fi

for rel in "${required_files[@]}"; do
  if [ ! -f "$image/$rel" ]; then
    echo "Missing packaged file: $rel" >&2
    exit 1
  fi
done

if [ "$native_cli" -eq 1 ]; then
  for forbidden in "lib/bitferry-cli.aot" "lib/app/bitferry.cfg" "lib/runtime/bin/bitferry"; do
    if [ -e "$image/$forbidden" ]; then
      echo "Unexpected JVM CLI artifact in native-cli image: $forbidden" >&2
      exit 1
    fi
  done
fi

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

if [ "$native_cli" -eq 0 ]; then
  check_cfg "bitferry.cfg" "bitferry-cli.aot"
fi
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

if [ "$native_cli" -eq 1 ]; then
  "$image/bin/bitferry" -V
  "$image/bin/bitferry" info >/dev/null
  smoke_root="$(mktemp -d)"
  trap 'rm -rf "$smoke_root"' EXIT
  mkdir -p "$smoke_root/vol/src" "$smoke_root/vol/dst"
  vol_out="$("$image/bin/bitferry" create volume "$smoke_root/vol")"
  vol_tag="$(printf '%s\n' "$vol_out" | sed -n 's/^Volume \([0-9a-f]\{8\}\) created.*/\1/p' | head -n1)"
  [ -n "$vol_tag" ]
  BITFERRY_PATH="$smoke_root/vol" "$image/bin/bitferry" create task copy "$smoke_root/vol/src" "$smoke_root/vol/dst" >/dev/null
  task_tag="$(BITFERRY_PATH="$smoke_root/vol" "$image/bin/bitferry" info | sed -n "s/^[[:space:]]*\\([0-9a-f]\\{8\\}\\)[[:space:]]\\+copy :$vol_tag:.*/\\1/p" | head -n1)"
  [ -n "$task_tag" ]
  BITFERRY_PATH="$smoke_root/vol" "$image/bin/bitferry" delete task --force "$task_tag" >/dev/null
  BITFERRY_PATH="$smoke_root/vol" "$image/bin/bitferry" delete volume --force "$vol_tag" >/dev/null
  rm -rf "$smoke_root"
  trap - EXIT
else
  verify_aot "bitferry" "$image/bin/bitferry" -V
fi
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
  if [ "$native_cli" -eq 1 ]; then
    "$appimage_abs" --appimage-extract-and-run -V
    "$appimage_abs" --appimage-extract-and-run info >/dev/null
  else
    verify_aot "AppImage CLI" "$appimage_abs" --appimage-extract-and-run -V
  fi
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
