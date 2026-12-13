import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import Mock, patch

from open_dalkak import adb, find_adb, launch, main


class LauncherTest(unittest.TestCase):
    def test_targets_only_selected_package_and_device(self):
        for variant, package in [("play", "app.dalkak"), ("full", "app.dalkak.full")]:
            run = Mock(side_effect=["other\tdevice\nphone:1234\tdevice\n", "Status: ok\r\n"])
            launch("phone:1234", variant, run)
            run.assert_called_with("-s", "phone:1234", "shell", "am", "start", "-W",
                                   "-a", "android.intent.action.MAIN", "-c",
                                   "android.intent.category.LAUNCHER", "-n",
                                   package + "/app.dalkak.MainActivity")

    def test_rejects_unavailable_device(self):
        for listing in ["phone2 device", "phone offline", "phone unauthorized",
                        "phone device\nphone device"]:
            run = Mock(return_value=listing)
            with self.assertRaises(ValueError):
                launch("phone", "play", run)
            run.assert_called_once_with("devices")

    def test_invalid_serial(self):
        run = Mock()
        for serial in ["", "-d", "phone shell"]:
            with self.assertRaises(ValueError):
                launch(serial, "play", run)
        run.assert_not_called()

    def test_failure_even_with_zero_exit_code(self):
        for output in ["Error type 3", "Status: timeout", "", "Status: ok\nError: denied"]:
            with self.assertRaises(ValueError):
                launch("phone", "play", Mock(side_effect=["phone device", output]))

    def test_without_app(self):
        run = Mock(side_effect=["phone device", "level: 7\nscale: 20\nstatus: 2"])
        self.assertEqual("35% (charging)", launch("phone", "battery", run))
        run.assert_called_with("-s", "phone", "shell", "dumpsys", "battery")
        for invalid in ["", "level: 1\nscale: 0", "level: 4\nscale: 2", "level: 1\nlevel: 2\nscale: 3"]:
            with self.assertRaises(ValueError):
                launch("phone", "battery", Mock(side_effect=["phone device", invalid]))
        for action, intent in [("wifi", "WIFI_SETTINGS"), ("saver", "BATTERY_SAVER_SETTINGS")]:
            run = Mock(side_effect=["phone device", "Status: ok\n"])
            launch("phone", action, run)
            run.assert_called_with("-s", "phone", "shell", "am", "start", "-W",
                                   "-a", "android.settings." + intent)

    def test_cli_reports_action_result(self):
        for action, result in [("battery", "35% (charging)"), ("wifi", None)]:
            with patch("sys.argv", ["tool", "--serial", "phone", action]), \
                    patch("open_dalkak.launch", return_value=result), patch("builtins.print") as display:
                self.assertEqual(0, main())
                display.assert_called_once_with("phone", action, result or "requested. Check the phone.")

    def test_devices_lists_only_unambiguous_authorized_serials(self):
        listing = ("List of devices attached\nphone device\nother unauthorized\n"
                   "x device\nx offline\nwifi:2345 device\noff offline\n")
        with patch("sys.argv", ["tool", "devices"]), patch("open_dalkak.adb", return_value=listing) as run, \
                patch("builtins.print") as display:
            self.assertEqual(0, main())
            run.assert_called_once_with("devices")
            display.assert_called_once_with("phone\nwifi:2345")

    def test_must_choose_exactly_one_target_for_actions(self):
        for args in [["battery"], ["wifi"], ["play"], ["devices", "--serial", "phone"]]:
            with patch("sys.argv", ["tool", *args]), patch("open_dalkak.launch") as run, \
                    patch("sys.stderr"), self.assertRaises(SystemExit) as error:
                main()
            self.assertEqual(error.exception.code, 2)
            run.assert_not_called()

    def test_resolves_absolute_sdk_and_path_in_order(self):
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, clear=True):
            base = Path(directory)
            name = "adb.exe" if os.name == "nt" else "adb"
            home = base / "home"
            os.environ.update(ANDROID_HOME=str(home), LOCALAPPDATA=directory, PATH=directory)
            candidates = [home / "platform-tools" / name, base / "Android" / "Sdk" / "platform-tools" / name,
                          base / name]
            for candidate in candidates:
                candidate.parent.mkdir(parents=True, exist_ok=True)
                candidate.touch(mode=0o755)
            for candidate in candidates:
                self.assertEqual(find_adb(), str(candidate))
                candidate.unlink()

    def test_rejects_relative_directories(self):
        with patch.dict(os.environ, {"ANDROID_HOME": "sdk", "LOCALAPPDATA": "local",
                                     "PATH": os.pathsep.join(["", ".", "rel"])}, clear=True), \
                patch.object(Path, "is_file", return_value=True), patch("os.access", return_value=True):
            with self.assertRaises(FileNotFoundError):
                find_adb()

    def test_list_never_parses_diagnostics_as_devices(self):
        result = subprocess.CompletedProcess(["adb", "devices"], 0, "[::1]:4567\tdevice\n",
                                             "adb: device\n")
        with patch("open_dalkak.find_adb", return_value="adb"), patch("subprocess.run", return_value=result):
            self.assertEqual(adb("devices"), result.stdout)
            with self.assertRaises(ValueError):
                launch("adb:", "battery")
        run = Mock(side_effect=[result.stdout, "level: 1\nscale: 4"])
        self.assertEqual("25% (unknown)", launch("[::1]:4567", "battery", run))
        run.assert_called_with("-s", "[::1]:4567", "shell", "dumpsys", "battery")

    def test_missing_battery_and_failed_adb(self):
        with self.assertRaisesRegex(ValueError, "No battery"):
            launch("phone", "battery", Mock(side_effect=["phone device", "present: false\nlevel: 1\nscale: 4"]))
        error = subprocess.CalledProcessError(1, ["adb", "devices"], stderr=" no permissions\n")
        with patch("sys.argv", ["tool", "devices"]), patch("open_dalkak.adb", side_effect=error), \
                patch("sys.stderr") as stderr, patch("builtins.print") as display:
            self.assertEqual(1, main())
            display.assert_called_once_with("no permissions", file=stderr)
