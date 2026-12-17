#!/bin/sh
# What a sandbox job session needs to run wine (EXTENDER_SANDBOX_JOBSESSION* in
# Dockerfile.wine-env). Wine runs one wineserver per prefix and that server opens files for its
# clients, so sessions sharing a prefix would share a server confined to whichever started it.
# Every session gets a prefix of its own instead, named by WINEPREFIX.
#
#   setup [--copy] TEMPLATE   make the prefix from the image's
#   cleanup                   remove what the prefix's wineserver left outside the job
set -eu

entries() {
    for entry in "$1"/* "$1"/.[!.]* "$1"/..?*; do
        if [ -e "$entry" ] || [ -L "$entry" ]; then
            printf '%s\n' "${entry##*/}"
        fi
    done
}

# The registry and the user profile are copied, since wine writes both; the rest of drive_c
# (the Windows directory, a few hundred megabytes of DLLs) is linked to the image's prefix,
# which a job can only read. --copy copies all of it.
setup() {
    link=true
    if [ "${1:-}" = --copy ]; then
        link=false
        shift
    fi
    template=${1:?template prefix}
    case $template in
        /*) ;;
        *) echo "template prefix must be an absolute path: $template" >&2; exit 64 ;;
    esac
    # wine would build a prefix from scratch in an empty one
    if [ ! -d "$template" ] || [ -z "$(entries "$template")" ]; then
        echo "no template prefix at $template" >&2
        exit 66
    fi

    # fails when it exists: nothing a build left at that name is written through
    mkdir "$WINEPREFIX"
    entries "$template" | while IFS= read -r name; do
        if $link && [ "$name" = drive_c ] && [ -d "$template/$name" ] && [ ! -L "$template/$name" ]; then
            mkdir "$WINEPREFIX/drive_c"
            entries "$template/drive_c" | while IFS= read -r sub; do
                if [ "$sub" = users ]; then
                    cp -R -P "$template/drive_c/$sub" "$WINEPREFIX/drive_c/$sub"
                else
                    ln -s "$template/drive_c/$sub" "$WINEPREFIX/drive_c/$sub"
                fi
            done
        else
            cp -R -P "$template/$name" "$WINEPREFIX/$name"
        fi
    done
    chmod -R u+w "$WINEPREFIX"
}

# The server keeps its socket and lock in /tmp/.wine-<uid>/server-<device>-<inode of the prefix>.
# It is killed with the session, so it never removes them itself, and there is one per session.
cleanup() {
    if [ -L "$WINEPREFIX" ] || [ ! -d "$WINEPREFIX" ]; then
        return 0
    fi
    # shellcheck disable=SC2046
    set -- $(stat -c '%d %i' "$WINEPREFIX")
    rm -rf -- "/tmp/.wine-$(id -u)/$(printf 'server-%x-%x' "$1" "$2")"
}

: "${WINEPREFIX:?}"
case ${1:-} in
    setup) shift; setup "$@" ;;
    cleanup) cleanup ;;
    *) echo "usage: $0 setup [--copy] TEMPLATE | cleanup" >&2; exit 64 ;;
esac
