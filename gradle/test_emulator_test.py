import subprocess
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

from emulator_test import (
    APP_PACKAGE,
    Emulator,
    InfrastructureFailure,
    NATIVE_LIBRARIES,
    TEST_PACKAGE,
    TestFailure,
    TransientFailure,
    apk_version,
    app_crash_log,
    app_events,
    instrumentation_count,
    is_dead_system_only,
    redacted,
    system_crash_log,
)


def result(output, return_code=0):
    return subprocess.CompletedProcess(["adb"], return_code, stdout=output.encode())


class ApkMetadataTest(unittest.TestCase):
    def test_only_instrumentation_may_omit_the_version_code(self):
        with tempfile.TemporaryDirectory() as directory:
            apk = Path(directory) / "qa.apk"
            apk.touch()
            for package in (TEST_PACKAGE, APP_PACKAGE):
                with patch("emulator_test.run", return_value=result(f"package: name='{package}' versionCode=''")):
                    if package == TEST_PACKAGE:
                        self.assertEqual(apk_version("aapt2", apk, package), 0)
                    else:
                        with self.assertRaisesRegex(InfrastructureFailure, "must declare a version code"):
                            apk_version("aapt2", apk, package)

    def test_wrong_package_is_rejected_before_any_install(self):
        with tempfile.TemporaryDirectory() as directory:
            apk = Path(directory) / "qa.apk"
            apk.touch()
            with patch("emulator_test.run", return_value=result("package: name='unrelated.app' versionCode='2'")):
                with self.assertRaisesRegex(InfrastructureFailure, "must have package"):
                    apk_version("aapt2", apk, APP_PACKAGE)

    def test_both_native_libraries_are_required_on_x86_64(self):
        with tempfile.TemporaryDirectory() as directory:
            apk = Path(directory) / "qa.apk"
            with ZipFile(apk, "w") as archive:
                archive.writestr("lib/arm64-v8a/libplayercore.so", "wrong ABI")
            with patch("emulator_test.run", return_value=result(f"package: name='{APP_PACKAGE}' versionCode='2'")):
                with self.assertRaisesRegex(InfrastructureFailure, "missing native libraries"):
                    apk_version("aapt2", apk, APP_PACKAGE, require_native=True)
                with ZipFile(apk, "a") as archive:
                    for library in NATIVE_LIBRARIES:
                        archive.writestr(library, "fixture")
                self.assertEqual(apk_version("aapt2", apk, APP_PACKAGE, require_native=True), 2)


class InstrumentationResultTest(unittest.TestCase):
    def test_verify_uses_getconf_page_size_for_emulated_16k_and_falls_back_to_smaps(self):
        props = {
            "ro.build.version.sdk": "37",
            "ro.build.version.release": "17",
            "ro.build.version.security_patch": "2026-08-05",
            "ro.product.cpu.abi": "x86_64",
            "ro.product.cpu.abilist": "x86_64,arm64-v8a",
            "ro.kernel.qemu": "1",
            "ro.boot.qemu": "1",
            "ro.build.version.extensions.s": "",
            "ro.build.version.extensions.t": "",
            "sys.boot_completed": "1",
        }
        emulator = Emulator("adb", "emulator-5554")

        def fake_read(*args):
            if args[0] == "getprop":
                return props[args[1]]
            if args[0] == "date":
                return "11-27 20:00:00.000"
            if args[0] == "grep":
                return "KernelPageSize:        4 kB"
            raise AssertionError(f"Unexpected read: {args}")

        with patch.object(emulator, "read", side_effect=fake_read), \
                patch("emulator_test.time.sleep"), \
                patch.object(emulator, "adb", return_value=result("")), \
                patch.object(emulator, "shell", side_effect=[result("error: closed", return_code=1), result("16384\n")]):
            emulator.verify(37, 16384)
            self.assertEqual(emulator.configuration["device_page_size"], "16384")

        props["ro.build.version.sdk"] = "26"
        with patch.object(emulator, "read", side_effect=fake_read), \
                patch.object(emulator, "shell", return_value=result("getconf: not found", return_code=127)):
            emulator.verify(26, 4096)
            self.assertEqual(emulator.configuration["device_page_size"], "4096")

    def test_go_offline_retries_transient_adb_root_failure(self):
        from contextlib import ExitStack
        emulator = Emulator("adb", "emulator-5554")
        uids = iter(["2000", "0"])

        def fake_read(*args):
            if args == ("id", "-u"):
                return next(uids)
            if args[:2] == ("settings", "get"):
                return "1"
            return ""

        adb_calls = []

        def fake_adb(*args, timeout=30):
            adb_calls.append(args)
            if args == ("root",) and adb_calls.count(("root",)) == 1:
                return result("adb: unable to connect for root: closed", return_code=1)
            return result("restarting adbd as root")

        with ExitStack() as cleanup, \
                patch("emulator_test.time.sleep"), \
                patch.object(emulator, "read", side_effect=fake_read), \
                patch.object(emulator, "adb", side_effect=fake_adb), \
                patch.object(emulator, "shell", return_value=result("")) as shell:
            emulator.go_offline(cleanup)
        self.assertEqual(adb_calls.count(("root",)), 2)
        shell.assert_any_call("settings", "put", "secure", "immersive_mode_confirmations", "confirmed")

    def test_read_retries_transient_adb_disconnects_and_fails_fast_on_shell_errors(self):
        emulator = Emulator("adb", "emulator-5554")
        shell_responses = [
            result("", return_code=255),
            result("adb: device 'emulator-5554' not found", return_code=1),
            result("0\n"),
        ]
        with patch("emulator_test.time.sleep"), \
                patch.object(emulator, "shell", side_effect=shell_responses) as shell_mock, \
                patch.object(emulator, "adb", side_effect=[subprocess.TimeoutExpired(["adb"], 30), result("")]) as adb_mock:
            self.assertEqual(emulator.read("id", "-u"), "0")
        self.assertEqual(shell_mock.call_count, 3)
        self.assertEqual(adb_mock.call_args_list, [
            (("wait-for-device",), {"timeout": 30}),
            (("wait-for-device",), {"timeout": 30}),
        ])

        for failure in (result("Permission denied", return_code=1), result("", return_code=1)):
            with patch("emulator_test.time.sleep"), \
                    patch.object(emulator, "shell", return_value=failure) as shell_mock, \
                    patch.object(emulator, "adb") as adb_mock:
                with self.assertRaises(InfrastructureFailure):
                    emulator.read("id", "-u")
            self.assertEqual(shell_mock.call_count, 1)
            adb_mock.assert_not_called()

    def test_ensure_clean_rejects_persistent_adb_errors_and_allows_uninstalled_empty_output(self):
        emulator = Emulator("adb", "emulator-5554")
        with patch.object(emulator, "shell", return_value=result("", return_code=1)):
            emulator.ensure_clean(APP_PACKAGE)

        with patch("emulator_test.time.sleep"), \
                patch.object(emulator, "adb", return_value=result("")), \
                patch.object(emulator, "shell", return_value=result("error: closed", return_code=1)):
            with self.assertRaisesRegex(InfrastructureFailure, "error: closed"):
                emulator.ensure_clean(APP_PACKAGE)

    def test_read_does_not_repeat_firewall_mutations_after_transport_failure_or_timeout(self):
        emulator = Emulator("adb", "emulator-5554")
        for failure in (result("error: closed", return_code=1), subprocess.TimeoutExpired(["adb"], 30)):
            with patch.object(emulator, "shell", side_effect=[failure]) as shell_mock, \
                    patch.object(emulator, "wait_for_device") as wait_mock:
                with self.assertRaises((InfrastructureFailure, subprocess.TimeoutExpired)):
                    emulator.read("iptables", "-w", "10", "-A", "XTRAKICK_QA", "-j", "REJECT")
            self.assertEqual(shell_mock.call_count, 1)
            wait_mock.assert_not_called()

    def test_go_offline_retries_when_wait_for_device_or_uid_check_fails_on_first_attempt(self):
        from contextlib import ExitStack
        emulator = Emulator("adb", "emulator-5554")
        uids = iter(["2000", InfrastructureFailure("closed"), "0"])

        def fake_read(*args):
            if args == ("id", "-u"):
                value = next(uids)
                if isinstance(value, Exception):
                    raise value
                return value
            return "1"

        adb_calls = []

        def fake_adb(*args, timeout=30):
            adb_calls.append(args)
            if args == ("wait-for-device",) and timeout == 45 and adb_calls.count(("wait-for-device",)) == 1:
                raise subprocess.TimeoutExpired(args, timeout)
            return result("restarting adbd as root")

        with ExitStack() as cleanup, \
                patch("emulator_test.time.sleep"), \
                patch.object(emulator, "read", side_effect=fake_read), \
                patch.object(emulator, "adb", side_effect=fake_adb), \
                patch.object(emulator, "shell", return_value=result("")):
            emulator.go_offline(cleanup)
        self.assertEqual(adb_calls.count(("root",)), 3)

    def test_go_offline_retries_until_adbd_restarts_as_root_and_rejects_unrootable_image(self):
        from contextlib import ExitStack
        emulator = Emulator("adb", "emulator-5554")
        uids = iter(["2000", "2000", "0"])

        def fake_read(*args):
            if args == ("id", "-u"):
                return next(uids)
            if args[:2] == ("settings", "get"):
                return "1"
            return ""

        with ExitStack() as cleanup, \
                patch("emulator_test.time.sleep"), \
                patch.object(emulator, "read", side_effect=fake_read), \
                patch.object(emulator, "adb", return_value=result("restarting adbd as root")) as adb_mock, \
                patch.object(emulator, "shell", return_value=result("")):
            emulator.go_offline(cleanup)
        self.assertEqual([call.args for call in adb_mock.call_args_list].count(("root",)), 2)

        with ExitStack() as cleanup, \
                patch("emulator_test.time.sleep"), \
                patch.object(emulator, "read", return_value="2000"), \
                patch.object(emulator, "adb", return_value=result("adbd cannot run as root in production builds")) as adb_mock:
            with self.assertRaisesRegex(InfrastructureFailure, "rootable AOSP or Google APIs image"):
                emulator.go_offline(cleanup)
        self.assertEqual([call.args for call in adb_mock.call_args_list].count(("root",)), 3)

    def test_network_isolation_waits_for_firewall_lock_during_setup_and_cleanup(self):
        from contextlib import ExitStack
        emulator = Emulator("adb", "emulator-5554")
        commands = []

        def fake_shell(*args, timeout=30):
            if args[0] in ("iptables", "ip6tables"):
                commands.append(args)
                if args[1:3] != ("-w", "10"):
                    return result("Another app is currently holding the xtables lock", return_code=4)
            return result("0" if args == ("id", "-u") else "1")

        with patch.object(emulator, "shell", side_effect=fake_shell), ExitStack() as cleanup:
            emulator.go_offline(cleanup)
            self.assertEqual(len(commands), 8)
        self.assertEqual(len(commands), 14)
        for command in ("iptables", "ip6tables"):
            operations = [args[3] for args in commands if args[0] == command]
            self.assertEqual(operations, ["-N", "-A", "-A", "-I", "-D", "-F", "-X"])

    def test_airplane_mode_restored_after_failure(self):
        from contextlib import ExitStack
        for sdk, initial, expected in (("35", "0", ["enable", "disable"]), ("36", "0", ["enable", "disable"]),
                                       ("37", "0", ["enable", "disable"]), ("37", "1", []), ("34", "0", [])):
            emulator = Emulator("adb", "emulator-5554")
            emulator.configuration["ro.build.version.sdk"] = sdk
            commands = []

            def shell(*args, timeout=30):
                if args[:3] == ("cmd", "connectivity", "airplane-mode"):
                    commands.append(args[3])
                return result("0" if args == ("id", "-u") else initial)

            with patch.object(emulator, "shell", side_effect=shell), self.assertRaises(RuntimeError), ExitStack() as cleanup:
                emulator.go_offline(cleanup)
                raise RuntimeError("interrupted test")
            self.assertEqual(commands, expected)

    def test_pidof_can_include_a_zombie_after_force_stop(self):
        emulator = Emulator("adb", "emulator-5554")
        with patch.object(emulator, "shell", side_effect=[
            result("10 11"), result("10 (app) Z 1"), result("11 (app) S 1"),
        ]):
            self.assertEqual(emulator.pid(), "11")

    def test_force_stop_can_immediately_resume_activity_in_new_process(self):
        emulator = Emulator("adb", "emulator-5554")
        with patch.object(emulator, "pid", side_effect=["10", "11"]), patch.object(emulator, "read") as read:
            with patch.object(emulator, "launch") as launch:
                emulator.relaunch()
            launch.assert_not_called()
        read.assert_called_once_with("am", "force-stop", "--user", "0", APP_PACKAGE)

    def test_force_stop_without_a_new_process_is_retryable(self):
        for launch_result in (TestFailure("Launcher Activity did not start"), None, "10"):
            emulator = Emulator("adb", "emulator-5554")
            with self.subTest(launch_result=launch_result), \
                    patch.object(emulator, "pid", side_effect=["10", None]), patch.object(emulator, "read"):
                with patch.object(emulator, "launch", return_value=launch_result) as launch:
                    if isinstance(launch_result, Exception):
                        launch.side_effect = launch_result
                    with self.assertRaises(TransientFailure) as failure:
                        emulator.relaunch()
            self.assertIn("not recreated after force-stop", str(failure.exception))

    def test_raw_runner_success_requires_positive_matching_test_count(self):
        output = (
            "INSTRUMENTATION_STATUS_CODE: 1\r\n"
            "INSTRUMENTATION_STATUS_CODE: 0\r\n"
            "INSTRUMENTATION_RESULT: stream=\r\n"
            "OK (1 test)\r\n"
            "INSTRUMENTATION_CODE: -1\r\n"
        )
        self.assertEqual(instrumentation_count(result(output)), 1)
        for damaged in (
            output.replace("1 test", "0 tests"),
            output.replace("1 test", "2 tests"),
            output.replace("STATUS_CODE: 0", "STATUS_CODE: 1"),
            output.rsplit("INSTRUMENTATION_CODE:", 1)[0],
            "INSTRUMENTATION_RESULT: stream=\nOK (0 tests)\nINSTRUMENTATION_CODE: -1\n",
        ):
            with self.subTest(damaged=damaged), self.assertRaises(InfrastructureFailure):
                instrumentation_count(result(damaged))
        with self.assertRaises(InfrastructureFailure):
            instrumentation_count(result(output, return_code=1))

    def test_test_failures_and_skips_fail_even_if_adb_exits_zero(self):
        for code in (-1, -2, -3, -4):
            with self.subTest(code=code), self.assertRaises(TestFailure):
                instrumentation_count(result(f"INSTRUMENTATION_STATUS_CODE: {code}\nINSTRUMENTATION_CODE: -1\n"))

    def test_failure_summary_identifies_only_failing_test_in_multitest_run_and_redacts_secrets(self):
        output = (
            "INSTRUMENTATION_STATUS: class=com.xtrakick.app.qa.AppSmokeTest\n"
            "INSTRUMENTATION_STATUS: test=coldLaunchSupportsContinuingAsGuest\n"
            "INSTRUMENTATION_STATUS: stream=.\n"
            "INSTRUMENTATION_STATUS_CODE: 0\n"
            "INSTRUMENTATION_STATUS: class=com.xtrakick.app.qa.AppFunctionalTest\n"
            "INSTRUMENTATION_STATUS: test=importedVideoPlaysOffline\n"
            "INSTRUMENTATION_STATUS: stack=\n"
            "java.lang.AssertionError: https://secret.example/x?token=abc failed\n"
            "\tat com.xtrakick.app.qa.AppFunctionalTest.test(AppFunctionalTest.kt:50)\n"
            "INSTRUMENTATION_STATUS_CODE: -2\n"
            "INSTRUMENTATION_STATUS: class=com.xtrakick.app.qa.AppSmokeTest\n"
            "INSTRUMENTATION_STATUS: test=searchQueryCanBeEnteredAndCleared\n"
            "INSTRUMENTATION_STATUS: stream=.\n"
            "INSTRUMENTATION_STATUS_CODE: 0\n"
            "FAILURES!!!\n"
            "INSTRUMENTATION_CODE: -1\n"
        )
        with self.assertRaises(TestFailure) as ctx:
            instrumentation_count(result(output))
        message = str(ctx.exception)
        self.assertIn("com.xtrakick.app.qa.AppFunctionalTest.importedVideoPlaysOffline", message)
        self.assertIn("java.lang.AssertionError", message)
        self.assertNotIn("coldLaunchSupportsContinuingAsGuest", message)
        self.assertNotIn("searchQueryCanBeEnteredAndCleared", message)
        self.assertNotIn("secret.example", message)
        self.assertNotIn("abc", message)

    def test_failure_summary_reports_skipped_tests_without_stack(self):
        for code in (-3, -4):
            output = (
                "INSTRUMENTATION_STATUS: class=com.xtrakick.app.qa.AppSmokeTest\n"
                "INSTRUMENTATION_STATUS: test=notificationDenialKeepsSettingsResponsive\n"
                f"INSTRUMENTATION_STATUS_CODE: {code}\n"
                "INSTRUMENTATION_CODE: -1\n"
            )
            with self.subTest(code=code), self.assertRaises(TestFailure) as ctx:
                instrumentation_count(result(output))
            message = str(ctx.exception)
            self.assertIn("AppSmokeTest.notificationDenialKeepsSettingsResponsive", message)
            self.assertIn("skipped", message)

    def test_install_retries_transient_adb_failures_three_times_and_aborts_on_install_failed(self):
        from contextlib import ExitStack
        emulator = Emulator("adb", "emulator-5554")
        adb_calls = []

        def fake_adb(*args, timeout=30):
            adb_calls.append(args)
            if args[0] == "install":
                install_attempt = len([c for c in adb_calls if c[0] == "install"])
                if install_attempt == 1:
                    raise subprocess.TimeoutExpired(args, timeout)
                if install_attempt == 2:
                    return result("adb: device offline", return_code=1)
            return result("Success\n")

        with ExitStack() as cleanup, \
                patch("emulator_test.time.sleep"), \
                patch.object(emulator, "adb", side_effect=fake_adb), \
                patch.object(emulator, "read", return_value="versionCode=123"):
            emulator.install(Path("app.apk"), APP_PACKAGE, 123, cleanup)
        self.assertEqual(len([c for c in adb_calls if c[0] == "install"]), 3)

        # Timeout after commit on attempt 0 + wait-for-device timeout -> attempt 1 gets ALREADY_EXISTS
        # and accepts the already-installed matching versionCode.
        adb_calls.clear()

        def fake_timeout_then_exists(*args, timeout=30):
            adb_calls.append(args)
            if args[0] == "install":
                if len([c for c in adb_calls if c[0] == "install"]) == 1:
                    raise subprocess.TimeoutExpired(args, timeout)
                return result("Failure [INSTALL_FAILED_ALREADY_EXISTS]", return_code=1)
            if args == ("wait-for-device",):
                raise subprocess.TimeoutExpired(args, timeout)
            return result("")

        with ExitStack() as cleanup, \
                patch("emulator_test.time.sleep"), \
                patch.object(emulator, "adb", side_effect=fake_timeout_then_exists), \
                patch.object(emulator, "read", return_value="versionCode=123"):
            emulator.install(Path("app.apk"), APP_PACKAGE, 123, cleanup)
        self.assertEqual(len([c for c in adb_calls if c[0] == "install"]), 2)

        adb_calls.clear()
        with ExitStack() as cleanup, \
                patch.object(emulator, "adb", return_value=result("Failure [INSTALL_FAILED_VERSION_DOWNGRADE]", return_code=1)) as adb_mock:
            with self.assertRaises(TestFailure):
                emulator.install(Path("app.apk"), APP_PACKAGE, 123, cleanup)
        self.assertEqual(len([c for c in adb_mock.call_args_list if c.args[0] == "install"]), 1)

        with ExitStack() as cleanup, \
                patch.object(emulator, "adb", return_value=result("Failure [INSTALL_FAILED_ALREADY_EXISTS]", return_code=1)):
            with self.assertRaises(TestFailure):
                emulator.install(Path("app.apk"), APP_PACKAGE, 123, cleanup)

    def test_process_crash_and_missing_runner_have_distinct_outcomes(self):
        with self.assertRaises(TestFailure):
            instrumentation_count(result("INSTRUMENTATION_RESULT: shortMsg=Process crashed."))
        with self.assertRaises(InfrastructureFailure):
            instrumentation_count(result("INSTRUMENTATION_FAILED: runner missing"))


class RetryPolicyTest(unittest.TestCase):
    def test_disconnect_never_overrides_an_assertion_crash_or_skip(self):
        for prefix in ("INSTRUMENTATION_STATUS_CODE: -3", "FAILURES!!!", "Process crashed.",
                       "INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: missing view",
                       "INSTRUMENTATION_STATUS: stack=\njava.lang.AssertionError"):
            with self.subTest(prefix=prefix), self.assertRaises(TestFailure):
                instrumentation_count(result(prefix + "\nadb: device offline", 1))
        with self.assertRaises(TransientFailure):
            instrumentation_count(result("adb: device offline", 1))
        with self.assertRaises(TransientFailure):
            instrumentation_count(result("onError: commandError=false message=INSTRUMENTATION_ABORTED: System has crashed.\n", 0))
        with self.assertRaises(TestFailure):
            instrumentation_count(result("FAILURES!!!\nINSTRUMENTATION_ABORTED: System has crashed.\n", 0))

    def test_incomplete_output_alone_does_not_authorize_a_retry(self):
        for output in ("", "java.net.SocketException: Connection reset", "INSTRUMENTATION_FAILED: runner"):
            with self.subTest(output=output), self.assertRaises(InfrastructureFailure) as error:
                instrumentation_count(result(output, 255))
            self.assertNotIsInstance(error.exception, TransientFailure)

    def test_connected_timeout_is_a_test_failure(self):
        emulator = Emulator("adb", "emulator-5554")
        with patch.object(emulator, "shell", side_effect=subprocess.TimeoutExpired("instrument", 30)), \
                patch.object(emulator, "adb", return_value=result("device")), self.assertRaises(TestFailure):
            emulator.instrument("Test", 30)

    def test_retry_marker_requires_positive_evidence(self):
        for error, events, stack, retry in (
            (TransientFailure("device offline"), "", "", True),
            (TransientFailure("device offline"), "am_anr", "", False),
            (TransientFailure("device offline"), "", "fatal", False),
            (TransientFailure("device offline"), InfrastructureFailure("no logcat"), "", False),
            (TransientFailure("device offline"), "", InfrastructureFailure("no crash log"), False),
            (InfrastructureFailure("missing runner"), "", "", False),
            (TestFailure("assertion failed"), "", "", False),
        ):
            with self.subTest(error=error, events=events, stack=stack), tempfile.TemporaryDirectory() as tmp:
                emulator = Emulator("adb", "emulator-5554")
                emulator.started_tests = True
                emulator.configuration["ro.build.version.sdk"] = "28"
                crash = patch.object(emulator, "crash_log",
                                     **({"side_effect": stack} if isinstance(stack, Exception) else {"return_value": stack}))
                with patch.object(emulator, "failure_events", side_effect=[events]), crash, \
                        patch.object(emulator, "system_crash_log", return_value=""), \
                        patch.object(emulator, "read", return_value=""), \
                        patch.object(emulator, "adb", return_value=result("unavailable", 1)):
                    emulator.record_failure(Path(tmp), error, "repro", include_device=True)
                self.assertEqual((Path(tmp) / "retryable").exists(), retry)
                self.assertTrue((Path(tmp) / "reproduce.txt").is_file())

        for sdk, failing in (("28", "system"), ("30", "exit")):
            with self.subTest(sdk=sdk, failing=failing), tempfile.TemporaryDirectory() as tmp:
                emulator = Emulator("adb", "emulator-5554")
                emulator.started_tests = True
                emulator.configuration["ro.build.version.sdk"] = sdk
                system = patch.object(emulator, "system_crash_log",
                                      side_effect=InfrastructureFailure("no system log") if failing == "system"
                                      else None, return_value="")
                dumpsys = patch.object(emulator, "read",
                                       side_effect=InfrastructureFailure("no exit info") if failing == "exit"
                                       else None, return_value="")
                with patch.object(emulator, "failure_events", return_value=""), \
                        patch.object(emulator, "crash_log", return_value=""), system, dumpsys, \
                        patch.object(emulator, "adb", return_value=result("unavailable", 1)):
                    emulator.record_failure(Path(tmp), TransientFailure("device offline"), "repro", include_device=True)
                self.assertFalse((Path(tmp) / "retryable").exists())

        with tempfile.TemporaryDirectory() as tmp:
            emulator = Emulator("adb", "emulator-5554")
            emulator.started_tests = False
            emulator.configuration["ro.build.version.sdk"] = "28"
            with patch.object(emulator, "failure_events", side_effect=InfrastructureFailure("no logcat")), \
                    patch.object(emulator, "crash_log", return_value=""), \
                    patch.object(emulator, "system_crash_log", return_value=""), \
                    patch.object(emulator, "adb", return_value=result("unavailable", 1)):
                emulator.record_failure(Path(tmp), TransientFailure("device offline"), "repro", include_device=True)
            self.assertTrue((Path(tmp) / "retryable").exists())

    def test_system_server_crash_allows_retry_with_collateral_dead_system_exception(self):
        dead_system = "\n".join([
            f"E/AndroidRuntime( 2426): FATAL EXCEPTION: pool-12-thread-1",
            f"E/AndroidRuntime( 2426): Process: {APP_PACKAGE}, PID: 2426",
            "E/AndroidRuntime( 2426): DeadSystemException: The system died; earlier logs will point to the root cause",
        ])
        real_crash = "\n".join([
            f"E/AndroidRuntime( 2426): FATAL EXCEPTION: main",
            f"E/AndroidRuntime( 2426): Process: {APP_PACKAGE}, PID: 2426",
            "E/AndroidRuntime( 2426): java.lang.NullPointerException: boom",
        ])
        self.assertTrue(is_dead_system_only(dead_system))
        self.assertFalse(is_dead_system_only(real_crash))
        self.assertFalse(is_dead_system_only(dead_system + "\n" + real_crash.replace("2426", "2500")))

        for stack, expected_retry in ((dead_system, True), (real_crash, False)):
            with self.subTest(expected_retry=expected_retry), tempfile.TemporaryDirectory() as tmp:
                emulator = Emulator("adb", "emulator-5554")
                emulator.started_tests = True
                emulator.configuration["ro.build.version.sdk"] = "37"
                with patch.object(emulator, "failure_events", return_value=""), \
                        patch.object(emulator, "crash_log", return_value=stack), \
                        patch.object(emulator, "system_crash_log", return_value="E/AndroidRuntime(500): Process: system_server"), \
                        patch.object(emulator, "read", return_value=""), \
                        patch.object(emulator, "adb", return_value=result("unavailable", 1)):
                    emulator.record_failure(
                        Path(tmp),
                        TransientFailure("Android system_server crashed during instrumentation.", system_crashed=True),
                        "repro",
                        include_device=True,
                    )
                self.assertEqual((Path(tmp) / "retryable").exists(), expected_retry)
                self.assertIn("system_server", (Path(tmp) / "system-crash.txt").read_text(encoding="utf-8"))


class DiagnosticsTest(unittest.TestCase):
    def test_app_events_only_include_the_qa_process_and_its_children(self):
        actual = f"I/am_anr  (  812): [0,415,{APP_PACKAGE}:player,1,reason]"
        unrelated = f"I/am_crash(  812): [0,416,{APP_PACKAGE}.other,1,reason]"
        other_subject = f"I/am_anr  (  812): [0,415,other.app,1,mentions {APP_PACKAGE}]"
        self.assertEqual(app_events(f"{unrelated}\n{actual}\n{other_subject}\n"), actual)

    def test_crash_log_keeps_java_and_native_stacks_for_the_qa_process(self):
        java_header = f"E/AndroidRuntime(110): Process: {APP_PACKAGE}, PID: 110"
        native_header = f"F/DEBUG(140): pid: 115, tid: 120, name: example >>> {APP_PACKAGE} <<<"
        java_stack = "E/AndroidRuntime(110): at example.method(Example.java:1)"
        native_stack = "F/DEBUG(140): #00 pc 00000000 libplayercore.so"
        unrelated = "E/AndroidRuntime(300): Process: example.unrelated.app, PID: 300"
        self.assertEqual(
            app_crash_log("\n".join([java_header, unrelated, java_stack, native_header, native_stack])),
            "\n".join([java_header, java_stack, native_header, native_stack]),
        )

    def test_system_crash_log_keeps_system_server_and_graphics_crashes(self):
        sys_header = "E/AndroidRuntime(500): Process: system_server, PID: 500"
        sys_stack = "E/AndroidRuntime(500): java.lang.IllegalStateException: crash"
        sf_header = "F/DEBUG(600): pid: 600, tid: 601, name: surfaceflinger >>> /system/bin/surfaceflinger <<<"
        sf_stack = "F/DEBUG(600): #00 pc 00000000 libsurfaceflinger.so"
        unrelated = f"E/AndroidRuntime(300): Process: {APP_PACKAGE}, PID: 300"
        self.assertEqual(
            system_crash_log("\n".join([sys_header, unrelated, sys_stack, sf_header, sf_stack])),
            "\n".join([sys_header, sys_stack, sf_header, sf_stack]),
        )

    def test_sensitive_values_and_url_queries_are_redacted(self):
        raw = "test failed for https://example.test/token?key=foo\nAuthorization: Bearer bar\ntoken=baz"
        safe = redacted(raw)
        for value in ("foo", "bar", "baz"):
            self.assertNotIn(value, safe)
