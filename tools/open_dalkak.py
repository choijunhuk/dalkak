"""Inspect a phone without an APK, or explicitly open Dalkak. No macro execution."""
import argparse
import os
from pathlib import Path
import re
import subprocess
import sys

SERIAL = re.compile(r"(?:[A-Za-z0-9_][A-Za-z0-9_.:-]*|\[[A-Fa-f0-9:.]+\]:[0-9]{1,5})")
PACKAGES = {"play": "app.dalkak", "full": "app.dalkak.full"}


def find_adb():
    exe = "adb.exe" if os.name == "nt" else "adb"
    # Never implicitly search the working directory, even on Windows.
    directories = [
        Path(os.environ.get("ANDROID_HOME", "").strip('"')) / "platform-tools",
        Path(os.environ.get("ANDROID_SDK_ROOT", "").strip('"')) / "platform-tools",
        Path(os.environ.get("LOCALAPPDATA", "").strip('"')) / "Android" / "Sdk" / "platform-tools",
    ]
    directories.extend(Path(part.strip('"')) for part in os.get_exec_path())
    for directory in directories:
        if directory.is_absolute():
            candidate = directory / exe
            if candidate.is_file() and os.access(candidate, os.X_OK):
                return str(candidate)
    raise FileNotFoundError("adb not found. Check ANDROID_HOME, ANDROID_SDK_ROOT, LOCALAPPDATA/Android/Sdk "
                            "or add platform-tools to PATH.")


def adb(*args):
    result = subprocess.run([find_adb(), *args], capture_output=True, timeout=15,
                            encoding="utf-8", errors="replace", check=True)
    if args == ("devices",):
        return result.stdout
    return result.stdout + "\n" + result.stderr


def authorized_devices(output):
    states = {}
    for line in output.splitlines():
        fields = line.split()
        if len(fields) == 2 and SERIAL.fullmatch(fields[0]):
            states.setdefault(fields[0], []).append(fields[1])
    return [serial for serial, values in states.items() if values == ["device"]]


def battery_summary(output):
    def field(key):
        values = re.findall(r"(?m)^[ \t]*" + key + r":[ \t]*(\d+)[ \t]*\r?$", output)
        return int(values[0]) if len(values) == 1 else -1

    level, scale = field("level"), field("scale")
    if re.search(r"(?m)^[ \t]*present:[ \t]*false[ \t]*\r?$", output):
        raise ValueError("No battery present.")
    if not 0 <= level <= scale or scale == 0:
        raise ValueError("Invalid battery data.")
    status = {2: "charging", 3: "discharging", 4: "not charging", 5: "full"}
    return f"{100 * level // scale}% ({status.get(field('status'), 'unknown')})"


def launch(serial, action, run=adb):
    if not SERIAL.fullmatch(serial):
        raise ValueError("Invalid device serial. Check adb devices.")
    if serial not in authorized_devices(run("devices")):
        raise ValueError("Select one online, authorized device from adb devices.")
    prefix = ["-s", serial, "shell"]
    if action == "battery":
        return battery_summary(run(*prefix, "dumpsys", "battery"))
    settings = {"wifi": "WIFI_SETTINGS", "saver": "BATTERY_SAVER_SETTINGS"}
    if action in settings:
        args = ["-a", "android.settings." + settings[action]]
    else:
        component = PACKAGES[action] + "/app.dalkak.MainActivity"
        args = ["-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER",
                "-n", component]
    output = run(*prefix, "am", "start", "-W", *args)
    if not re.search(r"(?m)^Status:[ \t]*ok[ \t]*\r?$", output) or "Error" in output:
        raise ValueError("Launch failed. Check support and unlock the phone.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial")
    parser.add_argument("action", choices=["devices", "battery", "wifi", "saver", *PACKAGES])
    args = parser.parse_args()
    if args.action != "devices" and not args.serial:
        parser.error("--serial is required. Run the devices command first.")
    if args.action == "devices" and args.serial is not None:
        parser.error("devices lists all authorized devices. Omit --serial.")
    try:
        if args.action == "devices":
            serials = authorized_devices(adb("devices"))
            print("\n".join(serials) or "No authorized devices. Check USB or wireless debugging.")
            return 0
        result = launch(args.serial, args.action)
    except subprocess.CalledProcessError as exc:
        print((exc.stderr or "").strip() or "adb failed. Check the connection.", file=sys.stderr)
        return 1
    except (ValueError, OSError, subprocess.SubprocessError) as exc:
        print(exc, file=sys.stderr)
        return 1
    print(args.serial, args.action, result or "requested. Check the phone.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
