#!/bin/sh
# Checks job-session.sh without running Wine.
#   sh job-session-test.sh [path to job-session.sh [image prefix]]
set -eu

script=${1:-$(dirname "$0")/job-session.sh}
work=$(mktemp -d)
trap 'chmod -R u+rwx "$work"; rm -rf "$work"' EXIT
failed=0

check() {
    name=$1
    shift
    if "$@"; then
        echo "ok   $name"
    else
        echo "FAIL $name"
        failed=1
    fi
}

is_link_to() { [ -L "$1" ] && [ "$(readlink "$1")" = "$2" ]; }
content() { [ ! -L "$1" ] && [ "$(cat "$1")" = "$2" ]; }
fails() { ! "$@" 2>/dev/null; }
# shellcheck disable=SC2012
owner_writable() { [ "$(ls -ld "$1" | cut -c3)" = w ]; }

# The image build also exercises the real drive mappings as the worker user.
if [ -n "${2:-}" ]; then
    WINEPREFIX=$work/prefix sh "$script" setup "$2"
    check "the job inherits the platform SDK drive" is_link_to "$work/prefix/dosdevices/s:" "$PLATFORMSDK_DIR"
fi

template=$work/image/.wine
mkdir -p "$template/drive_c/windows/system32" "$template/drive_c/users/extender/Temp" "$template/dosdevices"
echo registry > "$template/system.reg"
echo registry > "$template/user.reg"
echo stamp > "$template/.update-timestamp"
echo dll > "$template/drive_c/windows/system32/kernel32.dll"
echo profile > "$template/drive_c/users/extender/ntuser.ini"
ln -s ../drive_c "$template/dosdevices/c:"
ln -s / "$template/dosdevices/z:"
chmod a-w "$template/user.reg" "$template/drive_c/windows/system32"

WINEPREFIX=$work/job/session/wineprefix
export WINEPREFIX
mkdir -p "$work/job/session"

sh "$script" setup "$template"
check "the registry is copied" content "$WINEPREFIX/system.reg" registry
check "hidden files are copied" content "$WINEPREFIX/.update-timestamp" stamp
check "links are recreated as they are" is_link_to "$WINEPREFIX/dosdevices/z:" /
check "relative links stay relative" is_link_to "$WINEPREFIX/dosdevices/c:" ../drive_c
check "the Windows directory is linked to the image's" is_link_to "$WINEPREFIX/drive_c/windows" "$template/drive_c/windows"
check "the user profile is copied" content "$WINEPREFIX/drive_c/users/extender/ntuser.ini" profile
check "empty directories are copied" test -d "$WINEPREFIX/drive_c/users/extender/Temp"
check "a read-only file of the image is writable in the prefix" owner_writable "$WINEPREFIX/user.reg"
check "what is linked keeps its mode" fails owner_writable "$template/drive_c/windows/system32"
echo changed > "$WINEPREFIX/system.reg"
echo changed > "$WINEPREFIX/drive_c/users/extender/ntuser.ini"
check "the image's registry is not written through" content "$template/system.reg" registry
check "the image's profile is not written through" content "$template/drive_c/users/extender/ntuser.ini" profile

check "an existing prefix is refused" fails sh "$script" setup "$template"
mkdir "$work/elsewhere"
WINEPREFIX=$work/job/session/planted
ln -s "$work/elsewhere" "$WINEPREFIX"
check "a link at the prefix's name is refused" fails sh "$script" setup "$template"
check "nothing is written through that link" test -z "$(ls -A "$work/elsewhere")"
WINEPREFIX=$work/job/session/relative
check "a relative template is refused" fails sh "$script" setup image/.wine
check "a missing template is refused" fails sh "$script" setup "$work/image/no-such-prefix"
mkdir "$work/image/empty"
check "an empty template is refused" fails sh "$script" setup "$work/image/empty"
check "and no prefix is left for wine to fill" test ! -e "$WINEPREFIX"
check "an unknown verb is refused" fails sh "$script" provision "$template"
mkdir -p "$work/image/hollow/drive_c"
echo registry > "$work/image/hollow/system.reg"
check "a template with an empty drive_c is refused" fails sh "$script" setup "$work/image/hollow"
check "and no prefix is left for wine to fill" test ! -e "$WINEPREFIX"
check "the same with --copy" fails sh "$script" setup --copy "$work/image/hollow"
check "and no prefix is left for wine to fill" test ! -e "$WINEPREFIX"
mkdir "$work/image/bare"
echo registry > "$work/image/bare/system.reg"
check "a template without a drive_c is refused" fails sh "$script" setup "$work/image/bare"
check "and no prefix is left for wine to fill" test ! -e "$WINEPREFIX"
mkdir "$work/image/linked"
echo registry > "$work/image/linked/system.reg"
ln -s "$template/drive_c" "$work/image/linked/drive_c"
check "a template whose drive_c is a link is refused" fails sh "$script" setup "$work/image/linked"
check "and no prefix is left for wine to fill" test ! -e "$WINEPREFIX"
if [ "$(id -u)" != 0 ]; then
    mkdir -p "$work/image/closed/drive_c/windows"
    echo registry > "$work/image/closed/system.reg"
    chmod 311 "$work/image/closed/drive_c"
    check "a drive_c that cannot be listed is refused" fails sh "$script" setup "$work/image/closed"
    check "and no prefix is left for wine to fill" test ! -e "$WINEPREFIX"
    check "the same with --copy" fails sh "$script" setup --copy "$work/image/closed"
    check "and no prefix is left for wine to fill" test ! -e "$WINEPREFIX"
    mkdir -p "$work/image/part/drive_c/windows" "$work/image/part/drive_c/users/extender"
    echo registry > "$work/image/part/system.reg"
    echo profile > "$work/image/part/drive_c/users/extender/ntuser.ini"
    chmod 000 "$work/image/part/drive_c/users/extender/ntuser.ini"
    WINEPREFIX=$work/job/session/part1
    check "a template with a profile that cannot be read is refused" fails sh "$script" setup "$work/image/part"
    chmod 644 "$work/image/part/drive_c/users/extender/ntuser.ini"
    chmod 000 "$work/image/part/system.reg"
    WINEPREFIX=$work/job/session/part2
    check "a template with a registry that cannot be read is refused" fails sh "$script" setup "$work/image/part"
    chmod 644 "$work/image/part/system.reg"
    chmod 000 "$work/image/part/drive_c/windows"
    WINEPREFIX=$work/job/session/part3
    check "a template with a Windows directory that cannot be read is refused" fails sh "$script" setup "$work/image/part"
    WINEPREFIX=$work/job/session/relative
else
    echo "skip the unreadable template: root reads everything"
fi
mkdir -p "$work/job2" "$work/only-this-session"
ln -s "$work/only-this-session" "$work/job2/session"
WINEPREFIX=$work/job2/session/wineprefix
check "a session directory replaced by a link is refused" fails sh "$script" setup "$template"
check "nothing is made where that link points" test -z "$(ls -A "$work/only-this-session")"

WINEPREFIX=$work/job/session/copied
sh "$script" setup --copy "$template"
check "--copy copies the Windows directory" content "$WINEPREFIX/drive_c/windows/system32/kernel32.dll" dll
check "--copy keeps the links of the prefix" is_link_to "$WINEPREFIX/dosdevices/z:" /

if stat -c '%d %i' "$work" >/dev/null 2>&1; then
    root=/tmp/.wine-$(id -u)
    created_root=false
    if [ ! -d "$root" ]; then
        mkdir -m 700 "$root"
        created_root=true
    fi
    server_of() {
        # shellcheck disable=SC2046
        set -- $(stat -c '%d %i' "$1")
        printf '%s/server-%x-%x\n' "$root" "$1" "$2"
    }

    WINEPREFIX=$work/job/session/wineprefix
    server=$(server_of "$WINEPREFIX")
    mkdir "$server"
    touch "$server/socket" "$server/lock"
    other=$(server_of "$work/job/session/copied")
    mkdir "$other"
    sh "$script" cleanup
    check "the server directory of the prefix is removed" test ! -e "$server"
    check "the one of another prefix stays" test -d "$other"
    check "a missing server directory is not an error" sh "$script" cleanup

    mkdir "$work/kept"
    touch "$work/kept/file"
    ln -s "$work/kept" "$server"
    sh "$script" cleanup
    check "a link in its place is removed" test ! -L "$server"
    check "what the link named is not" test -e "$work/kept/file"

    mkdir "$server"
    WINEPREFIX=$work/job/session/swapped
    ln -s "$work/job/session/wineprefix" "$WINEPREFIX"
    sh "$script" cleanup
    check "a prefix replaced by a link is left alone" test -d "$server"
    WINEPREFIX=$work/job/session/missing
    check "a missing prefix is not an error" sh "$script" cleanup

    rm "$work/job2/session"
    ln -s "$work/job/session" "$work/job2/session"
    WINEPREFIX=$work/job2/session/wineprefix
    sh "$script" cleanup
    check "a session directory replaced by a link to another session's is left alone" test -d "$server"

    rm -rf "$server" "$other"
    if $created_root; then
        rmdir "$root" 2>/dev/null || true
    fi
else
    echo "skip cleanup checks: no GNU stat"
fi

exit $failed
