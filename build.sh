#!/bin/sh
# Build, test, and sign installable HMG-API and NEMESIS packages into dist/:
#   dist/hmgapi-comfort-v<ver>.hmgapi.zip          Signed HMG-API mod archive (for HMG-API catalogue / CLI / ADB)
#   dist/hmgapi-comfort-v<ver>-hmgapi-usb.zip      FAT32 USB stick for HMG-API -> Updates
#   dist/hmgapi-comfort-v<ver>-nemesis-package.zip NEMESIS Package Store archive (portal.xwtk.cloud/nemesis)
#   dist/hmgapi-comfort-v<ver>-nemesis-usb.zip     FAT32 USB stick for NEMESIS auto-prompt install
#   dist/SHA256SUMS
#
# Signing keys (kept private outside the repo; reuse the same keys for updates):
#   HMGAPI_KEY      mod author ECDSA key (default: ~/.hmgapi/author.key, or ~/.gemini/hmgapi/author.key)
#   HMGAPI_APP_KEY  APK PKCS#12 keystore, password "example" (default alongside author.key)
#   HMGAPI_SDK      unpacked HMG-API Mod SDK (auto-downloaded and sha256-verified from hmgapi-sdk.json)
#   ANDROID_HOME    Android SDK with platforms/android-19 and build-tools
set -e
cd "$(dirname "$0")"
MOD=hmgapi-comfort
VER=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["version"])' "$MOD/mod.json")

# Locate Android SDK (Linux or macOS Homebrew commandlinetools)
if [ -z "${ANDROID_HOME:-}" ]; then
    if [ -d "$HOME/Android" ]; then ANDROID_HOME="$HOME/Android"
    elif [ -d /opt/android-sdk ]; then ANDROID_HOME=/opt/android-sdk
    elif [ -d /opt/homebrew/share/android-commandlinetools ]; then ANDROID_HOME=/opt/homebrew/share/android-commandlinetools
    elif [ -d "$HOME/Library/Android/sdk" ]; then ANDROID_HOME="$HOME/Library/Android/sdk"
    fi
fi
export ANDROID_HOME

# Locate or fetch official HMG-API Mod SDK pinned in hmgapi-sdk.json
if [ -z "${HMGAPI_SDK:-}" ]; then
    SDK_VER=$(python3 -c 'import json; print(json.load(open("hmgapi-sdk.json"))["version"])')
    SDK_SHA=$(python3 -c 'import json; print(json.load(open("hmgapi-sdk.json"))["sha256"])')
    SDK_CACHE=".cache/sdk/hmgapi-mod-sdk-${SDK_VER}"
    if [ ! -f "$SDK_CACHE/VERSION" ]; then
        mkdir -p .cache/sdk
        SDK_ZIP=".cache/sdk/hmgapi-mod-sdk-${SDK_VER}.zip"
        if [ ! -f "$SDK_ZIP" ]; then
            if [ -f "../gen5w-suite/.cache/releases/sdk/hmgapi-mod-sdk-${SDK_VER}.zip" ]; then
                cp "../gen5w-suite/.cache/releases/sdk/hmgapi-mod-sdk-${SDK_VER}.zip" "$SDK_ZIP"
            elif command -v curl >/dev/null 2>&1 && curl -fsSL -o "$SDK_ZIP" "https://github.com/Open-HMG/HMG-API/releases/download/v${SDK_VER}/hmgapi-mod-sdk-${SDK_VER}.zip" 2>/dev/null; then
                :
            elif command -v gh >/dev/null 2>&1; then
                gh release download "v${SDK_VER}" -R Open-HMG/HMG-API --pattern "hmgapi-mod-sdk-${SDK_VER}.zip" --dir .cache/sdk --clobber
            else
                echo "build.sh: set HMGAPI_SDK or install curl/gh to download hmgapi-mod-sdk-${SDK_VER}.zip" >&2
                exit 1
            fi
        fi
        echo "${SDK_SHA}  ${SDK_ZIP}" | sha256sum -c - >/dev/null
        rm -rf "$SDK_CACHE" && mkdir -p "$SDK_CACHE"
        unzip -q "$SDK_ZIP" -d "$SDK_CACHE"
    fi
    HMGAPI_SDK=$(cd "$SDK_CACHE" && pwd)
fi
export HMGAPI_SDK

# Locate or create persistent private signing keys
if [ -n "${HMGAPI_KEY:-}" ]; then
    KEY_DIR=$(dirname "$HMGAPI_KEY")
elif [ -f "$HOME/.hmgapi/author.key" ]; then
    KEY_DIR="$HOME/.hmgapi"
    HMGAPI_KEY="$KEY_DIR/author.key"
elif [ -d "$HOME/.gemini" ]; then
    KEY_DIR="$HOME/.gemini/hmgapi"
    HMGAPI_KEY="$KEY_DIR/author.key"
else
    KEY_DIR="$HOME/.hmgapi"
    HMGAPI_KEY="$KEY_DIR/author.key"
fi

umask 077
mkdir -p "$KEY_DIR"
if [ ! -f "$HMGAPI_KEY" ]; then
    java -cp "$HMGAPI_SDK/lib/hmgapi-engine.jar" hmgapi.engine.Signing keygen "$HMGAPI_KEY"
fi
export HMGAPI_APP_KEY=${HMGAPI_APP_KEY:-$KEY_DIR/hmgapi-comfort-app.p12}
if [ ! -f "$HMGAPI_APP_KEY" ]; then
    keytool -genkeypair -keystore "$HMGAPI_APP_KEY" -storetype pkcs12 \
        -storepass example -keypass example -alias app \
        -keyalg RSA -keysize 2048 -validity 15000 \
        -dname "CN=Comfort and Startup Gen5W" >/dev/null 2>&1
fi
umask 022

echo "== 1. Build APK & stage mod =="
rm -rf out/build out/work out/packages out/dist dist
python3 "$HMGAPI_SDK/bin/check-points.py" "$MOD" --repo Open-HMG/HMG-API
sh "$HMGAPI_SDK/bin/build-mod.sh" "$MOD" "out/build/$MOD" "out/work/$MOD"

echo "== 2. Run tests & head-unit script check =="
sh "$MOD/tools/unit/test.sh"
HMGAPI_MOD_BUILD="$PWD/out/build/$MOD" sh "$MOD/test.sh"
sh "$HMGAPI_SDK/bin/check-scripts.sh" "$MOD" nemesis

echo "== 3. Sign HMG-API & adaptive NEMESIS installable packages =="
PKG_OUT=$(HMGAPI_MOD_BUILD="$PWD/out/build/$MOD" sh "$HMGAPI_SDK/bin/mkmodpkg.sh" "$MOD" "$HMGAPI_KEY")
echo "$PKG_OUT"
SIGNED_ZIP=$(echo "$PKG_OUT" | tail -1)

mkdir -p dist
HMGAPI_ZIP="dist/${MOD}-v${VER}.hmgapi.zip"
HMGAPI_USB="dist/${MOD}-v${VER}-hmgapi-usb.zip"
NEM_PKG="dist/${MOD}-v${VER}-nemesis-package.zip"
NEM_USB="dist/${MOD}-v${VER}-nemesis-usb.zip"

cp "$SIGNED_ZIP" "$HMGAPI_ZIP"
UUID=$(java -cp "$HMGAPI_SDK/lib/hmgapi-engine.jar" hmgapi.engine.Signing uuid "${HMGAPI_KEY}.pub")

python3 - "$MOD" "$VER" "out/build/$MOD" "$HMGAPI_ZIP" "$HMGAPI_USB" "$NEM_PKG" "$NEM_USB" "$UUID" <<'PY'
import json, os, re, sys, zipfile

mod_id, ver, build_dir, hmg_zip, hmg_usb, nem_pkg, nem_usb, uuid = sys.argv[1:9]
pkg_id = "comfort.gen5w"
tpl_dir = "nemesis"

def nemesis_package_version(v):
    if re.fullmatch(r"[0-9]+(\.[0-9]+)*", v):
        return v
    m = re.fullmatch(r"([0-9]+)\.([0-9]+)\.([0-9]+)-(alpha|beta|rc)\.(0|[1-9][0-9]*)", v)
    if not m:
        sys.exit(f"Unsupported version format: {v}")
    x, y, z = int(m.group(1)), int(m.group(2)), int(m.group(3))
    tag = {"alpha": "97", "beta": "98", "rc": "99"}[m.group(4)]
    n = m.group(5)
    if z > 0:
        return f"{x}.{y}.{z - 1}.{tag}.{n}"
    if y > 0:
        return f"{x}.{y - 1}.{tag}.{n}"
    return f"{x - 1}.{tag}.{n}"

def clean_text(s, max_len):
    c = " ".join(str(s).replace('"', "'").split())
    return c if len(c) <= max_len else c[:max_len - 3].rstrip() + "..."

def add_entry(z, arcname, data, exec_bit=False, stored=False):
    zi = zipfile.ZipInfo(arcname, (2026, 1, 1, 0, 0, 0))
    zi.create_system = 3
    zi.compress_type = zipfile.ZIP_STORED if stored else zipfile.ZIP_DEFLATED
    zi.external_attr = (0o100755 if exec_bit else 0o100644) << 16
    z.writestr(zi, data)

def read_lf(path):
    with open(path, "rb") as f:
        return f.read().replace(b"\r\n", b"\n")

mod_meta = json.load(open(os.path.join(mod_id, "mod.json"), encoding="utf-8"))
name = clean_text(mod_meta.get("name") or mod_id, 64)
short_desc = clean_text("Startup notice dismiss & 3-tier climate (NEMESIS or HMG-API)", 64)
detail_desc = clean_text(
    f"{name} {ver}: automatic Park startup notice dismissal, 3-tier cold/warm seat & wheel "
    f"climate, passenger detection, and M3 UI. Works standalone on NEMESIS or with HMG-API.",
    256,
)
repl = {
    "ID": mod_id,
    "VERSION": ver,
    "PACKAGE_ID": pkg_id,
    "PACKAGE_VERSION": nemesis_package_version(ver),
    "NAME": name,
    "SHORT_DESC": short_desc,
    "DETAILED_DESC": detail_desc,
    "AUTHOR_UUID": uuid,
}

def fill_tpl(rel):
    txt = open(os.path.join(tpl_dir, rel), "r", encoding="utf-8").read()
    for k, v in repl.items():
        txt = txt.replace(f"@{k}@", v)
    return txt.replace("\r\n", "\n").encode("utf-8")

apk_path = os.path.join(build_dir, "app", "Comfort.apk")
icon_path = os.path.join(mod_id, "icons", "icon.png")
open_sh_path = os.path.join(mod_id, "open.sh")
assert os.path.isfile(apk_path), f"missing {apk_path}"
assert os.path.isfile(icon_path), f"missing {icon_path}"

signed_bytes = open(hmg_zip, "rb").read()
post_bytes = fill_tpl("scripts/postinstall.sh")

os.makedirs("out/work", exist_ok=True)
with open("out/work/postinstall-check.sh", "wb") as f:
    f.write(post_bytes)

pkg_entries = [
    ("NEMESIS.data", fill_tpl("NEMESIS.data.in"), False, False),
    ("app/Comfort.apk", open(apk_path, "rb").read(), False, True),
    ("bin/open.sh", read_lf(open_sh_path), True, False),
    ("bin/service.sh", read_lf(os.path.join(tpl_dir, "bin", "service.sh")), True, False),
    ("icons/icon.png", open(icon_path, "rb").read(), False, True),
    ("mod/id", (mod_id + "\n").encode("utf-8"), False, False),
    ("mod/package.zip", signed_bytes, False, True),
    ("scripts/postinstall.sh", post_bytes, True, False),
    ("scripts/preinstall.sh", read_lf(os.path.join(tpl_dir, "scripts", "preinstall.sh")), True, False),
    ("scripts/preuninstall.sh", read_lf(os.path.join(tpl_dir, "scripts", "preuninstall.sh")), True, False),
]

with zipfile.ZipFile(nem_pkg, "w", zipfile.ZIP_DEFLATED) as z:
    for arcname, data, exec_bit, stored in sorted(pkg_entries, key=lambda x: x[0]):
        add_entry(z, arcname, data, exec_bit=exec_bit, stored=stored)

nem_pkg_bytes = open(nem_pkg, "rb").read()
usb_desc = f"[nemesis]\nversion=1.1\ntype=install\npath=packages/{pkg_id}.zip\n".encode("utf-8")
usb_entries = [
    (f"HMGAPI/updates/{mod_id}-v{ver}.zip", signed_bytes, False, True),
    ("NEMESIS.data", usb_desc, False, False),
    ("README.txt", fill_tpl("README.txt.in"), False, False),
    (f"packages/{pkg_id}.zip", nem_pkg_bytes, False, True),
]
with zipfile.ZipFile(nem_usb, "w", zipfile.ZIP_DEFLATED) as z:
    for arcname, data, exec_bit, stored in usb_entries:
        add_entry(z, arcname, data, exec_bit=exec_bit, stored=stored)

with zipfile.ZipFile(hmg_usb, "w", zipfile.ZIP_STORED) as z:
    add_entry(z, f"HMGAPI/updates/{mod_id}-v{ver}.zip", signed_bytes, exec_bit=False, stored=True)
PY
sh "$HMGAPI_SDK/bin/check-scripts.sh" out/work/postinstall-check.sh
if [ -f "${HMGAPI_VERIFY_SCRIPT:-../gen5w-suite/tools/verify-mod-release.py}" ]; then
    python3 "${HMGAPI_VERIFY_SCRIPT:-../gen5w-suite/tools/verify-mod-release.py}" \
        "$HMGAPI_ZIP" --expected-id "$MOD" --expected-uuid "$UUID" \
        --engine-jar "$HMGAPI_SDK/lib/hmgapi-engine.jar" --dual-mode-nemesis "$NEM_PKG"
fi

(cd dist && sha256sum *.zip > SHA256SUMS)
echo "== Built installable packages (author key UUID: $UUID) =="
cat dist/SHA256SUMS
