#!/system/bin/sh
# Adaptive NEMESIS preuninstall for Comfort & Startup (comfort.gen5w).
# Preserves state/settings.json across in-place NEMESIS updates; cleans up on uninstall.
umask 022
H=${ROOT:-}/system/bin/hmgapid
ID=$(cat mod/id)
PKG=comfort.gen5w
if [ "$HMGAPI_NEMESIS_SYNC" = 1 ]; then echo "HMG-API NEMESIS sync: list only, $ID stays in HMG-API"; exit 0; fi
STAGE=${ROOT:-}/data/local/tmp/nemesis/stage/$PKG
BAK=${ROOT:-}/data/local/tmp/comfort-settings.bak

stop_welcome_daemon() {
    [ -z "$ROOT" ] || return 0
    for _pf in /proc/[0-9]*/cmdline; do
        [ -f "$_pf" ] || continue
        _cmd=$(cat "$_pf" 2>/dev/null)
        case "$_cmd" in
            *comfort.welcome*)
                _pid=${_pf#/proc/}
                _pid=${_pid%/cmdline}
                kill "$_pid" >/dev/null 2>&1 || true ;;
        esac
    done
}

caller=$(cat /proc/$PPID/cmdline 2>/dev/null)
case "$NEMESIS_JOB|$caller" in
    wipe\|*|*\|nemesiswipe*|*\|*/nemesiswipe*|*\|nemesis-dwipe*|*\|*/nemesis-dwipe*)
        if [ -d "${ROOT:-}/data/hmgapi/mods/$ID" ]; then
            echo "NEMESIS wipe: $ID stays installed in HMG-API, only its NEMESIS listing goes"
            exit 0
        fi ;;
esac
case $caller in
    *uninstall*) ;;
    *)
        if grep -q "^id=$PKG\$" "$STAGE/NEMESIS.data" 2>/dev/null; then
            if [ -f "$PWD/state/settings.json" ]; then
                mkdir -p "${ROOT:-}/data/local/tmp"
                cp "$PWD/state/settings.json" "$BAK"
            fi
            rm -f "$PWD/standalone/enabled"
            stop_welcome_daemon
            echo "update: $ID stays installed, the new package updates it"
            exit 0
        fi ;;
esac

rm -f "$BAK" "${ROOT:-}/data/local/tmp/comfort-standalone-settings.json"
MODE=$(cat "$PWD/mode" 2>/dev/null)
if [ "$MODE" = standalone ] || [ -d "$PWD/standalone" ]; then
    rm -f "$PWD/standalone/enabled"
    stop_welcome_daemon
    if [ ! -d "${ROOT:-}/data/hmgapi/mods/$ID" ] && [ -z "$ROOT" ] && [ "$(getprop sys.boot_completed)" = 1 ]; then
        pm uninstall dev.lemoyne.comfort >/dev/null 2>&1 || true
    fi
fi

# If HMG-API's own synced entry (hmgapi.$ID) is installed, this is a stale duplicate listing; keep the mod.
if [ -f "${ROOT:-}/data/nemesis/apps/hmgapi.$ID/NEMESIS.data" ] && [ -d "${ROOT:-}/data/hmgapi/mods/$ID" ]; then
    echo "removed duplicate $PKG listing ($ID remains managed by hmgapi.$ID)"
    exit 0
fi

M=${ROOT:-}/data/hmgapi/mods/$ID
if [ -d "$M" ]; then
    if [ ! -x "$H" ]; then
        rm -rf "$M"
        echo "HMG-API isn't installed: removed $ID from /data/hmgapi/mods"
        exit 0
    fi
    "$H" ping >/dev/null 2>&1 || "$H" daemon >/dev/null 2>&1
    "$H" engine remove "$ID" --from-nemesis || {
        echo "HMG-API didn't remove $ID (see above): nothing changed, the package stays"
        exit 1
    }
    if ! "$H" engine apply --gear-unknown-ok; then
        echo "WARNING: $ID is removed from HMG-API, but its files aren't back to stock yet: open the HMG-API app and tap Apply changes"
        exit 0
    fi
    "$H" engine apps >/dev/null 2>&1 || true
    echo "removed $ID; restart the head unit if HMG-API says so above"
    exit 0
fi

echo "removed $ID"
exit 0
