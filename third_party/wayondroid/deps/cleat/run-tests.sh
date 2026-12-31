#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"

# Clean up any old Valgrind artifacts
rm -f vgcore.*

TEST_CMD=build/tests
VALGRIND=1
PASSTHROUGH_ARGS=()

# HELP: ARGS
while [[ $# -gt 0 ]]; do case "$1" in
    --json) # HELP: run JSONTestSuite tests
        TEST_CMD=build/json-tests
        ;;

    --no-valgrind | -V) # HELP: disable Valgrind
        VALGRIND=0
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
    --) # HELP: pass the rest of the args to the cleat test runner
        shift
        while [[ $# -gt 0 ]]; do
            PASSTHROUGH_ARGS+=("$1");
            shift
        done;;
    --* | -?) abort "Invalid flag '$1'";;
    -*) SHORTFLAGS="${1:1}"; shift; # pop $1 and trim the leading -
        for (( i=${#SHORTFLAGS}-1; i>=0; i-- )); do set -- "-${SHORTFLAGS:i:1}" "$@"; done
        set -- _ "$@";; # Put back dummy argument to be shifted
    *)  # HELP: other arguments are passed to the cleat test runner
        PASSTHROUGH_ARGS+=("$1");;
esac; shift || true; done

if [[ ! -d build ]]; then
    rm -f test/root-symlink
    ln -s "$PWD" test/root-symlink
    meson setup test build
fi

ninja -C build
if [[ $VALGRIND == 1 ]]; then
    valgrind \
        --leak-check=full \
        --show-leak-kinds=all \
        --exit-on-first-error=yes \
        --error-exitcode=1 \
        --child-silent-after-fork=yes \
        --quiet \
        "$TEST_CMD" "${PASSTHROUGH_ARGS[@]}"
else
    "$TEST_CMD" "${PASSTHROUGH_ARGS[@]}"
fi

rm -f vgcore.*
