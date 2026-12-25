#!/bin/sh
# Bitferry installer: downloads and installs (or updates) the latest release for the
# current platform, meant for the one-liner invocation
#
#   curl -fsSL https://bitferry.org/install.sh | sh
#
# The canonical copy of this script lives in the bitferry-dev/bitferry repository; the
# bitferry.org site serves it from its docs/install.sh, refreshed on every site deploy.
#
# Behavior per platform (the released installers bundle their own Java(FX) runtime and
# the Rclone and Restic executables, so nothing else is installed):
#   * Linux - the AppImage is downloaded, checksum-verified and installed per user by
#     delegating to the AppImage's own non-interactive --install (managed copy under
#     ~/.local/share/bitferry, ~/.local/bin/bitferry on PATH, menu entry, icons);
#     re-running it over an existing installation upgrades in place
#   * macOS (Apple Silicon) - the DMG is downloaded, verified and mounted, and the
#     application is copied into /Applications; the CLI is additionally symlinked
#     into ~/.local/bin. The build is ad-hoc signed and not notarized - macOS may
#     still require an explicit permission on the first graphical launch
#   * Windows - the MSI is downloaded into ~/Downloads; run it to install or upgrade
#     (the MSI manages the per-user installation and the PATH itself)
#
# Options (when piping: `curl -fsSL https://bitferry.org/install.sh | sh -s -- <options>`):
#   --version X.Y.Z   install this release instead of the latest one
#   --dir DIR         Linux only: place the plain AppImage into DIR without the
#                     desktop/PATH integration (skipped by the regular installation)
#   --force           reinstall even when the requested version is already installed
#   -h, --help        this help
#
# Environment overrides: BITFERRY_VERSION (same as --version). The release is
# discovered through the releases/latest redirect (no API quota involved), falling
# back to the GitHub API; only curl or wget must be present.

set -eu

REPO=bitferry-dev/bitferry
DOWNLOAD_URL="https://github.com/${REPO}/releases/download"
LATEST_URL="https://github.com/${REPO}/releases/latest"
API_URL="https://api.github.com/repos/${REPO}/releases/latest"

version_arg=''
dest_dir=''
force=0
tmp=''
mounted=''

# ---------------------------------------------------------------- helpers

die() {
    printf 'install.sh: %s\n' "$1" >&2
    exit 1
}

# fetch URL FILE - download URL into FILE with curl or wget (quietly, but with the
# errors surfaced)
fetch() {
    if [ -n "$curl" ]; then
        curl -fsSL --retry 3 --connect-timeout 15 -o "$2" "$1"
    else
        wget -q --tries=3 --timeout=15 -O "$2" "$1"
    fi
}

# Drop the mounted image (macOS) and wipe the temporary directory; idempotent, as
# the EXIT handler runs after (and despite) the signal handlers below
cleanup() {
    if [ -n "$mounted" ] && [ -d "$mounted" ]; then
        hdiutil detach "$mounted" -quiet >/dev/null 2>&1 || true
        mounted=''
    fi
    if [ -n "$tmp" ] && [ -d "$tmp" ]; then
        rm -rf "$tmp"
        tmp=''
    fi
}

# Help text embedded directly so piped invocations (`curl ... | sh -s -- --help`)
# work without needing to read $0
usage() {
    cat <<'EOF'
Bitferry installer: downloads and installs (or updates) the latest release for the
current platform, meant for the one-liner invocation

  curl -fsSL https://bitferry.org/install.sh | sh

The canonical copy of this script lives in the bitferry-dev/bitferry repository; the
bitferry.org site serves it from its docs/install.sh, refreshed on every site deploy.

Behavior per platform (the released installers bundle their own Java(FX) runtime and
the Rclone and Restic executables, so nothing else is installed):
  * Linux - the AppImage is downloaded, checksum-verified and installed per user by
    delegating to the AppImage's own non-interactive --install (managed copy under
    ~/.local/share/bitferry, ~/.local/bin/bitferry on PATH, menu entry, icons);
    re-running it over an existing installation upgrades in place
  * macOS (Apple Silicon) - the DMG is downloaded, verified and mounted, and the
    application is copied into /Applications; the CLI is additionally symlinked
    into ~/.local/bin. The build is ad-hoc signed and not notarized - macOS may
    still require an explicit permission on the first graphical launch
  * Windows - the MSI is downloaded into ~/Downloads; run it to install or upgrade
    (the MSI manages the per-user installation and the PATH itself)

Options (when piping: `curl -fsSL https://bitferry.org/install.sh | sh -s -- <options>`):
  --version X.Y.Z   install this release instead of the latest one
  --dir DIR         Linux only: place the plain AppImage into DIR without the
                    desktop/PATH integration (skipped by the regular installation)
  --force           reinstall even when the requested version is already installed
  -h, --help        this help

Environment overrides: BITFERRY_VERSION (same as --version). The release is
discovered through the releases/latest redirect (no API quota involved), falling
back to the GitHub API; only curl or wget must be present.
EOF
}

# ---------------------------------------------------------------- arguments

while [ $# -gt 0 ]; do
    case "$1" in
        --version)
            [ $# -ge 2 ] || die "option $1 requires an argument"
            version_arg=$2
            shift 2
            ;;
        --version=*)
            version_arg=${1#*=}
            shift
            ;;
        --dir)
            [ $# -ge 2 ] || die "option $1 requires an argument"
            dest_dir=$2
            shift 2
            ;;
        --dir=*)
            dest_dir=${1#*=}
            shift
            ;;
        --force|-f)
            force=1
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            die "unknown option '$1' (try --help)"
            ;;
    esac
done

# ---------------------------------------------------------------- platform

curl=''
wget=''
if command -v curl >/dev/null 2>&1; then
    curl=$(command -v curl)
elif command -v wget >/dev/null 2>&1; then
    wget=$(command -v wget)
else
    die 'neither curl nor wget is available, one of them is required'
fi

os=$(uname -s)
arch=$(uname -m)
case "$os" in
    Linux)
        os=linux
        ;;
    Darwin)
        os=macos
        ;;
    MINGW*|MSYS*|CYGWIN*|Windows*)
        os=windows
        ;;
    *)
        die "unsupported operating system '$os', see https://github.com/${REPO}/releases/latest"
        ;;
esac

case "$arch" in
    x86_64|amd64)  arch=x64 ;;
    aarch64|arm64) arch=arm64 ;;
    *) die "unsupported architecture '$arch', see https://github.com/${REPO}/releases/latest" ;;
esac

# One released installer per target (see the release workflow); fail early on the
# combinations that are simply not built (macOS on x64, Windows on ARM64 etc.)
case "${os}-${arch}" in
    linux-x64|linux-arm64) ext=AppImage ;;
    macos-arm64)           ext=dmg ;;
    windows-x64)           ext=msi ;;
    *) die "no release for ${os}-${arch}, see https://github.com/${REPO}/releases/latest" ;;
esac

# ---------------------------------------------------------------- release version

is_valid_version() {
    printf '%s\n' "$1" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+$'
}

# latest_release_version - print the most recent released version, X.Y.Z, resolved
# through the releases/latest redirect; when it cannot be followed fall back to the
# GitHub API and parse the tag out of the JSON payload
latest_release_version() {
    ver=''
    if [ -n "$curl" ]; then
        url=$(curl -fsSL --connect-timeout 15 -o /dev/null -w '%{url_effective}' "$LATEST_URL") && ver=${url##*/}
    else
        payload=$(wget -q --timeout=15 -O - "$API_URL") && \
            ver=$(printf '%s' "$payload" | sed -n 's/.*"tag_name"[[:space:]]*:[[:space:]]*"v\([0-9][0-9.]*\)".*/\1/p' | head -n 1)
    fi
    ver=${ver#v}
    if is_valid_version "$ver"; then
        printf '%s\n' "$ver"
    else
        return 1
    fi
}

if [ -n "$version_arg" ]; then
    ver=${version_arg#v}
else
    ver=${BITFERRY_VERSION-}
fi
if [ -z "$ver" ]; then
    echo 'Looking up the latest release ...'
    ver=$(latest_release_version) || die "cannot determine the latest release (GitHub unreachable?), pass it explicitly with --version X.Y.Z"
fi
is_valid_version "$ver" || die "invalid version '$ver', expected X.Y.Z"

asset="bitferry-${ver}-${os}-${arch}.${ext}"
asset_url="${DOWNLOAD_URL}/v${ver}/${asset}"
sums_url="${DOWNLOAD_URL}/v${ver}/SHA256SUMS"

# ---------------------------------------------------------------- installed version

# installed_version - print the version of the currently installed bitferry, empty
# when it cannot be determined (not installed yet, or not runnable on this host)
installed_version() {
    ver_installed=''
    if [ "$os" = linux ]; then
        managed="${XDG_DATA_HOME:-$HOME/.local/share}/bitferry/bitferry.AppImage"
        if [ -x "$managed" ]; then
            ver_installed=$("$managed" --version 2>/dev/null | sed -n 's/^bitferry[[:space:]]\{1,\}//p' | head -n 1) || ver_installed=''
        fi
        if [ -z "$ver_installed" ] && command -v bitferry >/dev/null 2>&1; then
            ver_installed=$(bitferry --version 2>/dev/null | sed -n 's/^bitferry[[:space:]]\{1,\}//p' | head -n 1) || ver_installed=''
        fi
    elif [ "$os" = macos ]; then
        if [ -d /Applications/bitferry.app ]; then
            if command -v defaults >/dev/null 2>&1; then
                ver_installed=$(defaults read /Applications/bitferry.app/Contents/Info CFBundleShortVersionString 2>/dev/null) || ver_installed=''
            fi
            if [ -z "$ver_installed" ] && [ -x /usr/libexec/PlistBuddy ]; then
                ver_installed=$(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' \
                    /Applications/bitferry.app/Contents/Info.plist 2>/dev/null) || ver_installed=''
            fi
        fi
    fi
    printf '%s' "$ver_installed" | tr -d '[:space:]'
}

# The up-to-date check applies to the managed installation only: --dir places a
# standalone copy which has no version relation to it (and Windows manages its own
# upgrades through the MSI)
if [ "$os" != windows ] && [ -z "$dest_dir" ]; then
    installed=$(installed_version)
    if [ -n "$installed" ] && [ "$installed" = "$ver" ] && [ "$force" -eq 0 ]; then
        echo "bitferry $ver is already installed, nothing to do (use --force to reinstall)"
        exit 0
    fi
fi

# ---------------------------------------------------------------- download & verify

tmp=$(mktemp -d "${TMPDIR:-/tmp}/bitferry-install.XXXXXXXX")
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

echo "Downloading ${asset} ..."
fetch "$asset_url" "$tmp/$asset" || die "cannot download ${asset} (is release v${ver} published for this platform?)"
fetch "$sums_url" "$tmp/SHA256SUMS" || die "cannot download SHA256SUMS for release v${ver}"

# The sums file follows the sha256sum format "<digest>  <filename>"; extract the
# digest by the exact asset name and compare with the locally computed one
expected=$(awk -v name="$asset" '$2 == name { print $1; exit }' "$tmp/SHA256SUMS")
[ -n "$expected" ] || die "no checksum for ${asset} in SHA256SUMS"
if command -v sha256sum >/dev/null 2>&1; then
    actual=$(sha256sum "$tmp/$asset" | awk '{ print $1 }')
elif command -v shasum >/dev/null 2>&1; then
    actual=$(shasum -a 256 "$tmp/$asset" | awk '{ print $1 }')
else
    die 'no sha256sum or shasum available for checksum verification'
fi
if [ "$actual" != "$expected" ]; then
    die "checksum mismatch for ${asset} (expected ${expected}, got ${actual})"
fi
echo 'Checksum verified.'

# ---------------------------------------------------------------- install

case "$os" in
    linux)
        chmod 755 "$tmp/$asset"
        if [ -n "$dest_dir" ]; then
            # Plain AppImage placement without the desktop/PATH integration; staged
            # through a sibling temporary file so a running installation can be replaced
            mkdir -p "$dest_dir"
            stage="$dest_dir/.bitferry.$$.AppImage"
            cp -f "$tmp/$asset" "$stage"
            chmod 755 "$stage"
            mv -f "$stage" "$dest_dir/bitferry.AppImage"
            echo "installed:   $dest_dir/bitferry.AppImage"
            echo "Done. Try '$dest_dir/bitferry.AppImage --version'."
        else
            # The AppImage integrates itself: managed copy, PATH symlink, menu entry,
            # icons (see its AppRun); re-running over an existing installation upgrades
            if ! "$tmp/$asset" --install; then
                echo '' >&2
                if command -v ldconfig >/dev/null 2>&1 && ! ldconfig -p 2>/dev/null | grep -q 'libfuse\.so\.2'; then
                    die "installation failed: the AppImage requires the FUSE-2 library (libfuse.so.2); install it with the package manager (e.g. 'apt install libfuse2', 'dnf install fuse', 'pacman -S fuse2') and re-run, or run the downloaded AppImage directly"
                fi
                die 'installation failed (see the output above); if Bitferry is running, close it and re-run this script'
            fi
        fi
        ;;
    macos)
        mnt="$tmp/mnt"
        mkdir -p "$mnt"
        hdiutil attach "$tmp/$asset" -nobrowse -noautoopen -quiet -mountpoint "$mnt" \
            || die "cannot mount ${asset}"
        mounted=$mnt
        app=$(ls -d "$mnt"/*.app 2>/dev/null | head -n 1)
        [ -n "$app" ] || die "no application bundle found inside ${asset}"
        app_name=$(basename "$app")
        # Replace the previous bundle entirely (the update path); /Applications is
        # writable by administrators without root, otherwise fall back to sudo
        if [ -e "/Applications/$app_name" ]; then
            rm -rf "/Applications/$app_name"
        fi
        if [ -w /Applications ]; then
            cp -R "$app" /Applications/ || die "cannot copy $app_name into /Applications"
        elif ! sudo cp -R "$app" /Applications/; then
            keep="$HOME/Downloads/$asset"
            mkdir -p "$HOME/Downloads"
            cp -f "$tmp/$asset" "$keep"
            mounted=''
            die "cannot write into /Applications (elevated copy declined), the image is kept at $keep - open it and drag the application manually"
        fi
        mounted=''
        hdiutil detach "$mnt" -quiet >/dev/null 2>&1 || true
        echo "installed:   /Applications/$app_name"
        # The CLI lives inside the bundle; expose it through the conventional user
        # bin directory (note: ~/.local/bin must be on PATH for bare 'bitferry')
        cli="/Applications/$app_name/Contents/MacOS/bitferry"
        if [ -x "$cli" ]; then
            mkdir -p "$HOME/.local/bin"
            ln -sfn "$cli" "$HOME/.local/bin/bitferry"
            echo "PATH entry:  $HOME/.local/bin/bitferry -> $cli"
        fi
        echo 'Done. The build is ad-hoc signed and not notarized - macOS may ask for an explicit permission on the first graphical launch.'
        ;;
    windows)
        keep="$HOME/Downloads/$asset"
        mkdir -p "$HOME/Downloads"
        cp -f "$tmp/$asset" "$keep"
        if command -v cygpath >/dev/null 2>&1; then
            keep_win=$(cygpath -w "$keep")
        else
            keep_win=$keep
        fi
        echo "downloaded:  $keep_win"
        echo "Done. Run the MSI (double-click or 'msiexec /i \"$keep_win\"') to install or upgrade - it manages the per-user installation and the PATH itself."
        ;;
esac
