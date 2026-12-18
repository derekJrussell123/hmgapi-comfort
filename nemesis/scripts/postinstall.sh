#!/system/bin/sh
# Adaptive NEMESIS postinstall for Comfort & Startup (cwd: /data/nemesis/apps/comfort.gen5w).
#   - HMG-API present: installs & applies mod/package.zip through HMG-API's engine.
#   - HMG-API absent:  installs Comfort.apk and enables UID-1000 WelcomeDaemon standalone
#                      with zero /system modifications (safe on NEMESIS 1.16.x and 1.17.2+).
umask 022
H=${ROOT:-}/system/bin/hmgapid
ID=$(cat mod/id)
BAK=${ROOT:-}/data/local/tmp/comfort-settings.bak

say() { echo "Comfort ($ID): $1"; }
toast() {
    [ -z "$ROOT" ] || return 0
    [ "$(getprop sys.boot_completed)" = 1 ] || return 0
    am broadcast -a com.hkmc.intent.action.TOAST -e com.hkmc.intent.extra.TOAST_MESSAGE "$1" --ez com.hkmc.intent.extra.TOAST_POPUPSHOWING true >/dev/null 2>&1
}

install_apk() {
    _apk=$1
    setprop sys.boot_completed 0
    _out=$(pm install -r "$_apk" 2>&1)
    case "$_out" in
        *Success*) ;;
        *INCOMPATIBLE*|*INCONSISTENT*|*SIGNATURE*)
            pm uninstall dev.lemoyne.comfort >/dev/null 2>&1
            _out=$(pm install -r "$_apk" 2>&1) ;;
    esac
    setprop sys.boot_completed 1
    case "$_out" in
        *Success*) return 0 ;;
        *) echo "$_out"; return 1 ;;
    esac
}

if [ -x "$H" ] && [ -f "${ROOT:-}/data/hmgapi/uninstall.sh" ]; then
    say "HMG-API detected — installing via HMG-API engine"
    rm -rf "$PWD/standalone"

    # Migrate standalone settings to HMG-API if no HMG-API settings exist yet
    if [ ! -f "${ROOT:-}/data/hmgapi/settings/$ID.json" ]; then
        if [ -f "$BAK" ]; then
            mkdir -p "${ROOT:-}/data/hmgapi/settings"
            cp "$BAK" "${ROOT:-}/data/hmgapi/settings/$ID.json"
        elif [ -f "$PWD/state/settings.json" ]; then
            mkdir -p "${ROOT:-}/data/hmgapi/settings"
            cp "$PWD/state/settings.json" "${ROOT:-}/data/hmgapi/settings/$ID.json"
        fi
    fi
    rm -f "$BAK"

    "$H" ping >/dev/null 2>&1 || "$H" daemon >/dev/null 2>&1
    any=
    for d in ${HMGAPI_USB_DIRS:-/storage/usb0 /storage/usb1 /storage/usb2}; do
        [ -f "$d/HMGAPI/ANY-CAR" ] && any=--any-car
    done

    was_off=0
    if [ -d "${ROOT:-}/data/hmgapi/mods/$ID" ] && ! grep -q "@AUTHOR_UUID@" "${ROOT:-}/data/hmgapi/mods/$ID/META-HMGAPI/manifest.json" 2>/dev/null; then
        [ -f "${ROOT:-}/data/hmgapi/mods/$ID/.disabled" ] && was_off=1
        "$H" engine remove "$ID" --from-nemesis >/dev/null 2>&1
        if [ "$(getprop sys.boot_completed)" = 1 ]; then
            pm uninstall dev.lemoyne.comfort >/dev/null 2>&1
        fi
    fi

    new=yes
    [ -d "${ROOT:-}/data/hmgapi/mods/$ID" ] && new=no
    if ! "$H" engine install "$PWD/mod/package.zip" $any --from-nemesis; then
        say "HMG-API didn't install it (see above): nothing changed. Uninstall this package in NEMESIS Manager."
        toast "HMG-API didn't install Comfort: see NEMESIS log"
        exit 1
    fi
    [ "$was_off" = 1 ] && : > "${ROOT:-}/data/hmgapi/mods/$ID/.disabled"
    if ! r=$("$H" engine apply --gear-unknown-ok 2>&1); then
        echo "$r"
        if [ $new = yes ]; then
            "$H" engine remove "$ID" --from-nemesis >/dev/null 2>&1
            say "HMG-API couldn't apply it (see above), so it's not installed: nothing changed. Uninstall this package in NEMESIS Manager."
        else
            say "the update is in HMG-API, but it couldn't apply it (see above): open the HMG-API app to review and Apply changes."
        fi
        toast "HMG-API couldn't apply Comfort: see HMG-API app"
        exit 1
    fi
    echo "$r"
    "$H" engine apps >/dev/null 2>&1 || true
    echo hmgapi > "$PWD/mode"
    case $r in
        *"restart the head unit"*)
            say "installed via HMG-API: restart the head unit to use it"
            toast "Comfort installed: restart the head unit" ;;
        *)
            say "installed via HMG-API"
            toast "Comfort & Startup installed" ;;
    esac
    exit 0
fi

say "HMG-API not installed — installing in standalone NEMESIS mode"
mkdir -p "$PWD/standalone" "$PWD/state"
if [ -f "$BAK" ]; then
    cp "$BAK" "$PWD/state/settings.json"
    rm -f "$BAK"
fi
if [ -z "$ROOT" ]; then
    chown 1000:1000 "$PWD/state" >/dev/null 2>&1 || true
    [ -f "$PWD/state/settings.json" ] && chown 1000:1000 "$PWD/state/settings.json" >/dev/null 2>&1 || true
fi
chmod 0755 "$PWD/state"
[ -f "$PWD/state/settings.json" ] && chmod 0644 "$PWD/state/settings.json"
: > "$PWD/standalone/enabled"
echo standalone > "$PWD/mode"

if [ -z "$ROOT" ]; then
    if [ "$(getprop sys.boot_completed)" = 1 ]; then
        if ! install_apk "$PWD/app/Comfort.apk"; then
            say "Comfort.apk failed to install (see above)"
            toast "Comfort standalone install failed: see NEMESIS log"
            exit 1
        fi
    else
        (
            while [ "$(getprop sys.boot_completed)" != 1 ]; do
                sleep 2
            done
            setprop sys.boot_completed 0
            _r=$(pm install -r "$PWD/app/Comfort.apk" 2>&1)
            case "$_r" in
                *Success*) ;;
                *INCOMPATIBLE*|*INCONSISTENT*|*SIGNATURE*)
                    pm uninstall dev.lemoyne.comfort >/dev/null 2>&1
                    pm install -r "$PWD/app/Comfort.apk" >/dev/null 2>&1 ;;
            esac
            setprop sys.boot_completed 1
        ) </dev/null >/dev/null 2>&1 &
    fi
fi

say "standalone install complete"
toast "Comfort & Startup installed"
exit 0
