#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"

function report_good { printf "\x1b[32m%s\x1b[0m\n" "$1"; }
function report_action { printf "\x1b[34m%s\x1b[0m\n" "$1"; }
function abort { printf "Error: \x1b[31m%s\x1b[0m\n" "$1"; exit 1; }

CLEAN=0
DEPS_DIR="deps"
BUILD_DIR="build"
BUILD_TYPE="debug"

# HELP: ARGS
while [[ $# -gt 0 ]]; do case "$1" in
  --clean | -c) # HELP: delete everything that can be re-downloaded/rebuilt
    CLEAN=1
    ;;

  --release | -r) # HELP: build in release mode instead of debug mode
    BUILD_TYPE="release"
    ;;

  help | --help | -h) # HELP: show this help text and exit
    # Parse HELP comments to build help text
    cat "$( basename "${BASH_SOURCE[0]}")" \
      | grep '#'' HELP:' \
      | sed '
        s/ *\(.*\)).*HELP: \(.*\)/  \1                         :PAD \2/g;
        s/.*HELP: \?//g;
        s/\(.\{25\}\).*:PAD/\1/g'
    echo; exit 0;;
  --* | -?) abort "Invalid flag '$1'";;
  -*) SHORTFLAGS="${1:1}"; shift; # pop $1 and trim the leading -
    for (( i=${#SHORTFLAGS}-1; i>=0; i-- )); do set -- "-${SHORTFLAGS:i:1}" "$@"; done
    set -- _ "$@";; # Put back dummy argument to be shifted
  *)  abort "Invalid flag '$1'";;
esac; shift; done

function setup_repo {
  local NAME="$1"
  local TAG="$2"
  local URL="$3"
  local DIR="$DEPS_DIR/$NAME"
  mkdir -p "$DEPS_DIR"
  if [[ ! -e "$DIR" ]]; then
    report_action "Cloning $NAME..."
    git clone --recursive "$URL" "$DIR"
    git -C "$DIR" checkout --recurse-submodules "$TAG"
  elif [[ "$(git -C "$DIR" rev-parse HEAD)" != "$(git -C "$DIR" rev-parse "$TAG")" ]]; then
    report_action "Checking out $NAME $TAG..."
    if ! git -C "$DIR" checkout --recurse-submodules "$TAG" 2>/dev/null; then
      report_action "$TAG not found, fetching..."
      git -C "$DIR" fetch --recurse-submodules "$URL"
      git -C "$DIR" checkout --recurse-submodules "$TAG"
      report_good "$TAG checked out"
    fi
  else
    report_good "$NAME up to date"
  fi
}

function meson_setup {
  local EXISTING_BUILD_TYPE="none"

  if [[ -e "$BUILD_DIR" ]]; then
    EXISTING_BUILD_TYPE="$( \
      meson introspect --buildoptions build/ | \
      grep -oP '(?<="name": "buildtype", "value": ")[^"]*' || true \
    )"
  fi

  if [[ "$EXISTING_BUILD_TYPE" != "$BUILD_TYPE" ]]; then
    report_action "Meson setup..."
    rm -rf "$BUILD_DIR"
    meson setup "$BUILD_DIR" --buildtype "$BUILD_TYPE"
  else
    report_good "Meson already set up"
  fi
}

function ninja_build {
  report_action "Building..."
  ninja -C "$BUILD_DIR"
}

if [[ $CLEAN == 1 ]]; then
  rm -rf "$DEPS_DIR" "$BUILD_DIR"
fi

# CLEAT_VERSION=""
# setup_repo cleat "$CLEAT_VERSION" "https://codeberg.org/sphi/cleat.git"

meson_setup
ninja_build

report_good "Done"
