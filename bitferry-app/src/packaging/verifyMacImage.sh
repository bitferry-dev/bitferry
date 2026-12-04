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
  echo "Usage: $0 [--native-cli] <path-to-bitferry.app> [expected-version]" >&2
  exit 2
fi

image="$(cd "$1" && pwd)"
expected_version="${2:-}"

required_files=(
  "Contents/MacOS/bitferry"
  "Contents/MacOS/bitferry-gui"
  "Contents/Info.plist"
  "Contents/lib/bitferry-gui.aot"
  "Contents/lib/libjnidispatch.jnilib"
  "Contents/runtime/Contents/Home/lib/libjansi.jnilib"
  "Contents/bin/rclone"
  "Contents/bin/restic"
)
if [ "$native_cli" -eq 0 ]; then
  required_files+=("Contents/lib/bitferry-cli.aot")
fi

for rel in "${required_files[@]}"; do
  if [ ! -f "$image/$rel" ]; then
    echo "Missing packaged file: $rel" >&2
    exit 1
  fi
done

if [ "$native_cli" -eq 1 ]; then
  for forbidden in "Contents/lib/bitferry-cli.aot" "Contents/app/bitferry.cfg" "Contents/runtime/Contents/Home/bin/bitferry"; do
    if [ -e "$image/$forbidden" ]; then
      echo "Unexpected JVM CLI artifact in native-cli image: $forbidden" >&2
      exit 1
    fi
  done
fi

for dup in \
  "Contents/runtime/Contents/Home/lib/bitferry-cli.aot" \
  "Contents/runtime/Contents/Home/lib/bitferry-gui.aot"; do
  if [ -e "$image/$dup" ]; then
    echo "Unexpected duplicate file in packaged runtime: $dup" >&2
    exit 1
  fi
done

check_cfg() {
  local cfg_name="$1"
  local aot_name="$2"
  local cfg_path="$image/Contents/app/$cfg_name"
  if [ ! -f "$cfg_path" ]; then
    echo "Missing launcher config: $cfg_path" >&2
    exit 1
  fi
  for opt in \
    "java-options=-XX:AOTCache=\$APPDIR/../lib/$aot_name" \
    "java-options=-Djna.boot.library.path=\$APPDIR/../lib" \
    "java-options=-Dbitferry.rclone=\$APPDIR/../bin/rclone" \
    "java-options=-Dbitferry.restic=\$APPDIR/../bin/restic"; do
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

plist="$image/Contents/Info.plist"
bundle_exec="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleExecutable' "$plist")"
if [ "$bundle_exec" != "bitferry-gui" ]; then
  echo "Unexpected CFBundleExecutable in Info.plist: '$bundle_exec' (expected 'bitferry-gui')" >&2
  exit 1
fi
if [ -n "$expected_version" ]; then
  bundle_ver="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$plist")"
  if [ "$bundle_ver" != "$expected_version" ]; then
    echo "Unexpected CFBundleShortVersionString in Info.plist: '$bundle_ver' (expected '$expected_version')" >&2
    exit 1
  fi
fi

codesign --verify --deep --strict "$image"

"$image/Contents/bin/rclone" version
"$image/Contents/bin/restic" version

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
  "$image/Contents/MacOS/bitferry" -V
  "$image/Contents/MacOS/bitferry" info >/dev/null
  smoke_root="$(mktemp -d)"
  trap 'rm -rf "$smoke_root"' EXIT
  mkdir -p "$smoke_root/vol/src" "$smoke_root/vol/dst"
  vol_out="$("$image/Contents/MacOS/bitferry" create volume "$smoke_root/vol")"
  vol_tag="$(printf '%s\n' "$vol_out" | sed -nE 's/^Volume ([0-9a-f]{8}) created.*/\1/p' | head -n1)"
  [ -n "$vol_tag" ]
  BITFERRY_PATH="$smoke_root/vol" "$image/Contents/MacOS/bitferry" create task copy "$smoke_root/vol/src" "$smoke_root/vol/dst" >/dev/null
  task_tag="$(BITFERRY_PATH="$smoke_root/vol" "$image/Contents/MacOS/bitferry" info | sed -nE "s/^[[:space:]]*([0-9a-f]{8})[[:space:]]+copy :$vol_tag:.*/\\1/p" | head -n1)"
  [ -n "$task_tag" ]
  BITFERRY_PATH="$smoke_root/vol" "$image/Contents/MacOS/bitferry" delete task --force "$task_tag" >/dev/null
  BITFERRY_PATH="$smoke_root/vol" "$image/Contents/MacOS/bitferry" delete volume --force "$vol_tag" >/dev/null
  rm -rf "$smoke_root"
  trap - EXIT
else
  verify_aot "bitferry" "$image/Contents/MacOS/bitferry" -V
fi
verify_aot "bitferry-gui" "$image/Contents/MacOS/bitferry-gui" --train

echo "macOS app-image smoke test passed: $image"
