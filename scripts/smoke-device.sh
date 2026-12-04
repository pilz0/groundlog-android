#!/usr/bin/env bash
# Requires a disposable booted Android emulator, the Android platform tools, and Python 3.
set -euo pipefail
if [[ $# != 1 || ! -f $1 ]]; then
    echo "Usage: $0 path/to/app-debug.apk" >&2
    exit 2
fi
python3 - "$1" <<'PY'
import os
import re
import shlex
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

PACKAGE = "org.groundlog.android"
APK = sys.argv[1]
ADB = os.environ.get("ADB", "adb")
XML_PATH = "/data/local/tmp/groundlog-test-window.xml"
cached_tree = None
timeout_scale = max(1.0, min(5.0, float(os.environ.get("SMOKE_TIMEOUT_SCALE", "1"))))


def adb(*args, check=True, timeout=180):
    proc = subprocess.run([ADB, *args], capture_output=True, timeout=timeout * timeout_scale)
    if check and proc.returncode:
        raise RuntimeError(f"adb {args[0]} failed: {proc.stderr.decode(errors='replace')[:180]}")
    return proc.stdout


def shell(*args, **kwargs):
    return adb("shell", *args, **kwargs).decode(errors="replace").strip()


def snapshot():
    shell("rm", "-f", XML_PATH)
    shell("uiautomator", "dump", XML_PATH, check=False, timeout=120)
    data = adb("exec-out", "cat", XML_PATH, check=False)
    try:
        return ET.fromstring(data)
    except ET.ParseError:
        return ET.Element("hierarchy")


def bounds(node):
    coords = list(map(int, re.findall(r"-?\d+", node.get("bounds", ""))))
    if len(coords) != 4 or coords[2] <= coords[0] or coords[3] <= coords[1]:
        return None
    return coords


def match(tree, selector):
    for node in tree.iter("node"):
        if node.get("package") != PACKAGE or not bounds(node):
            continue
        if selector.startswith("#"):
            rid = node.get("resource-id", "").rsplit("/", 1)[-1]
            if rid == selector[1:]:
                return node
        elif any(selector == node.get(key, "").strip("＋ +") for key in ("text", "content-desc")):
            return node
    return None


def scroll(tree):
    scrollables = [bounds(n) for n in tree.iter("node")
                   if n.get("package") == PACKAGE and n.get("scrollable") == "true" and bounds(n)]
    if not scrollables:
        return
    x1, y1, x2, y2 = max(scrollables, key=lambda b: (b[2] - b[0]) * (b[3] - b[1]))
    x = (x1 + x2) // 2
    shell("input", "swipe", str(x), str(y1 + 3*(y2-y1)//4),
          str(x), str(y1 + (y2-y1)//4), "400")


def wait_for_system_ui(tree):
    # Very slow emulators can display an OS-process ANR while completing first boot.
    # A Groundlog ANR fails the test and must never be treated as an OS overlay.
    system = [n for n in tree.iter("node") if n.get("package") == "android"]
    labels = [n.get("text", "").replace("’", "'") for n in system]
    if "Groundlog isn't responding" in labels:
        raise AssertionError("Android reported a Groundlog ANR")
    if "System UI isn't responding" not in labels:
        return False
    wait = next((n for n in system if n.get("resource-id") == "android:id/aerr_wait"), None)
    if wait is None or not bounds(wait):
        return False
    x1, y1, x2, y2 = bounds(wait)
    shell("input", "tap", str((x1+x2)//2), str((y1+y2)//2))
    return True


def locate(selector, *, below=False):
    global cached_tree
    if cached_tree is not None:
        found = match(cached_tree, selector)
        if found is not None:
            return found
    deadline = time.monotonic() + 160 * timeout_scale
    while time.monotonic() < deadline:
        tree = snapshot()
        cached_tree = tree
        if wait_for_system_ui(tree):
            continue
        found = match(tree, selector)
        if found is not None:
            print(f"Reached {selector}", flush=True)
            return found
        if below:
            scroll(tree)
        time.sleep(0.35)
    visible_ids = sorted({n.get("resource-id") for n in cached_tree.iter("node")
                          if n.get("package") == PACKAGE and n.get("resource-id")})
    raise AssertionError(f"Could not reach {selector!r}; visible fields: {visible_ids}")


def tap(selector, *, below=False):
    global cached_tree
    x1, y1, x2, y2 = bounds(locate(selector, below=below))
    shell("input", "tap", str((x1+x2)//2), str((y1+y2)//2))
    cached_tree = None


def type_field(selector, value):
    """Pace synthetic keystrokes and verify the editor's value before navigating away."""
    global cached_tree
    tap(selector, below=True)
    for attempt in range(5):
        cached_tree = None
        field = locate(selector, below=True)
        actual = field.get("text", "")
        password = field.get("password") == "true"
        committed = len(actual) == len(value) if password else actual == value
        if committed:
            break
        # The IME on an unaccelerated emulator can lose key events during recomposition.
        # Move to the end and complete the observed prefix. A mismatched string is cleared.
        shell("input", "keyevent", "KEYCODE_MOVE_END")
        if len(actual) > len(value) or (not password and not value.startswith(actual)):
            shell("input", "keyevent", *(["KEYCODE_DEL"] * (len(actual) + 2)))
            continue
        remaining = value[len(actual):]
        chunk_size = max(1, 4 - attempt)
        commands = ["input text " + shlex.quote(remaining[i:i+chunk_size])
                    for i in range(0, len(remaining), chunk_size)]
        shell("; sleep 0.18; ".join(commands))
    else:
        raise AssertionError(f"Android did not commit the complete value for {selector}")
    ime = shell("dumpsys", "input_method")
    if "mInputShown=true" in ime or "mIsInputViewShown=true" in ime:
        shell("input", "keyevent", "KEYCODE_BACK")
    cached_tree = None


# Never modify an existing user's Groundlog installation or send requests to public services.
if shell("getprop", "ro.kernel.qemu") != "1" and shell("getprop", "ro.boot.qemu") != "1":
    raise RuntimeError("Run on a disposable Android emulator")
if shell("pm", "path", PACKAGE, check=False).startswith("package:"):
    raise RuntimeError("Use an emulator with no existing Groundlog installation")
installed = False
try:
    result = adb("install", "-t", APK, timeout=360).decode(errors="replace")
    if "Success" not in result:
        raise RuntimeError(f"Test APK installation failed: {result[:160]}")
    installed = True
    print("Installed debug APK", flush=True)
    shell("input", "keyevent", "KEYCODE_WAKEUP")
    shell("wm", "dismiss-keyguard", check=False)
    shell("am", "start", "-W", "-n", PACKAGE + "/.MainActivity")
    locate("#field_finds_api_base_url")
    locate("Explore")
    locate("My finds")
    locate("Settings")
    tap("Explore")
    locate("Field finds")
    tap("My finds")
    locate("Set your server in Settings")
    tap("Log a find")
    locate("#field_finds_api_base_url")
    print("First launch, tabs and unconfigured New Find gate passed", flush=True)

    # A closed loopback port and fictitious data exercise the offline draft form.
    # No public server, working credential, AI inference, or published write is needed.
    type_field("#field_finds_api_base_url", "https://127.0.0.1:9")
    locate("#field_anodyne_base_url")
    type_field("#field_local_username", "smoke_user")
    type_field("#field_device_api_token", "x" * 43)
    locate("#field_provider_api_base_url", below=True)
    locate("#field_provider_api_key", below=True)
    tap("Save settings", below=True)
    locate("Field finds")
    tap("Log a find")
    locate("Posting as @smoke_user")
    tap("Use Unknown", below=True)
    locate("#field_dose_on_label_optional", below=True)
    locate("#field_brand_optional", below=True)
    locate("#field_approximate_location_optional", below=True)
    locate("Publish find", below=True)
    print("Connection settings, AI key field and offline New Find form passed", flush=True)
finally:
    shell("rm", "-f", XML_PATH, check=False)
    if installed:
        adb("uninstall", PACKAGE, check=False)
PY
