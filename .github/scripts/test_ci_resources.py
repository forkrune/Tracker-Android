import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import signal
import subprocess
import sys
import time
import unittest
from unittest.mock import patch
import uuid


SCRIPT = Path(__file__).with_name("ci_resources.py")
SPEC = importlib.util.spec_from_file_location("ci_resources", SCRIPT)
resources = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(resources)


@unittest.skipUnless(sys.platform == "linux", "Linux /proc and native flock contract")
class LockLifecycleTest(unittest.TestCase):
    def setUp(self):
        self.directory = Path.cwd() / (".ci-lock-test-" + uuid.uuid4().hex)
        self.directory.mkdir()
        self.lock = self.directory / "build.lock"
        self.lock.touch()
        self.state = self.directory / "state.json"
        self.processes = []
        self.owner = self.spawn(["sleep", "120"])
        self.owner_identity = resources.identity(self.owner.pid)

    def spawn(self, command):
        process = subprocess.Popen(command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self.processes.append(process)
        return process

    def tearDown(self):
        for process in reversed(self.processes):
            if process.poll() is None:
                process.terminate()
            process.wait(timeout=5)
        shutil.rmtree(self.directory)

    def holder(self, owner=None, state=None, timeout="45"):
        owner = owner or self.owner_identity
        return self.spawn([
            sys.executable, str(SCRIPT), "_hold", str(state or self.state), str(self.lock),
            str(owner["pid"]), owner["start"], uuid.uuid4().hex, timeout,
        ])

    def wait_ready(self, state=None):
        state = state or self.state
        deadline = time.monotonic() + 30
        while time.monotonic() < deadline:
            value = resources.read_state(state)
            if value and value.get("ready"):
                return value
            time.sleep(0.02)
        self.fail("Lock holder did not become ready")

    def assert_lock_free(self, expected=True):
        result = subprocess.run(
            ["flock", "--nonblock", str(self.lock), "true"], check=False
        )
        self.assertEqual(result.returncode == 0, expected)

    def test_contention_release_and_second_holder(self):
        first = self.holder()
        self.wait_ready()
        self.assert_lock_free(False)
        second_state = self.directory / "second.json"
        second = self.holder(state=second_state)
        deadline = time.monotonic() + 30
        while not second_state.exists() and time.monotonic() < deadline:
            time.sleep(0.02)
        self.assertFalse(resources.read_state(second_state)["ready"])
        resources.release(self.state)
        first.wait(timeout=5)
        self.wait_ready(second_state)
        self.assert_lock_free(False)
        resources.release(second_state)
        second.wait(timeout=5)
        self.assert_lock_free()

    def test_worker_exit_releases_acquired_lock(self):
        holder = self.holder()
        self.wait_ready()
        self.owner.terminate()
        self.owner.wait(timeout=5)
        holder.wait(timeout=5)
        self.assert_lock_free()
        self.assertFalse(self.state.exists())

    def test_worker_exit_while_waiting_does_not_acquire(self):
        blocker = self.spawn(["flock", "--no-fork", str(self.lock), "sleep", "60"])
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            result = subprocess.run(["flock", "-n", str(self.lock), "true"], check=False)
            if result.returncode == 1:
                break
            time.sleep(0.02)
        holder = self.holder()
        self.owner.terminate()
        self.owner.wait(timeout=5)
        self.assertNotEqual(holder.wait(timeout=5), 0)
        self.assertIsNone(blocker.poll())
        self.assertFalse(self.state.exists())

    def test_cancellation_signal_releases_lock(self):
        holder = self.holder()
        self.wait_ready()
        holder.send_signal(signal.SIGTERM)
        holder.wait(timeout=5)
        self.assert_lock_free()

    def test_abrupt_holder_exit_releases_native_lock_and_stale_state_can_be_cleaned(self):
        holder = self.holder()
        self.wait_ready()
        holder.kill()
        holder.wait(timeout=5)
        self.assert_lock_free()
        self.assertTrue(self.state.exists())
        resources.release(self.state)
        self.assertFalse(self.state.exists())

    def test_acquisition_returns_with_lease_held_across_step_boundary(self):
        try:
            with patch.object(resources, "worker", return_value=self.owner_identity), \
                    patch.object(resources, "memory"):
                self.processes.append(resources.acquire(self.state, self.lock, timeout=30))
            self.assertTrue(resources.read_state(self.state)["ready"])
            self.assert_lock_free(False)
        finally:
            resources.release(self.state)
        self.assert_lock_free()

    def acquire_command(self, **options):
        nonce = uuid.UUID(int=0)
        state = {"ready": True, "nonce": nonce.hex, "holder": self.owner_identity}
        with patch.object(resources, "worker", return_value=self.owner_identity), \
                patch.object(resources.uuid, "uuid4", return_value=nonce), \
                patch.object(resources, "read_state", return_value=state), \
                patch.object(resources, "memory"), \
                patch.object(resources.subprocess, "Popen") as spawn:
            resources.acquire(self.state, self.lock, **options)
        return spawn.call_args.args[0]

    def test_default_codeql_acquisition_uses_fleet_wait_allowance(self):
        self.assertEqual(self.acquire_command()[-1], "10800")

    def test_explicit_short_codeql_wait_is_not_replaced_by_fleet_default(self):
        self.assertEqual(self.acquire_command(timeout=0.1)[-1], "0.1")

    def test_lock_wait_timeout_fails_closed(self):
        first = self.holder()
        self.wait_ready()
        second_state = self.directory / "second.json"
        second = self.holder(state=second_state, timeout="0.1")
        self.assertNotEqual(second.wait(timeout=5), 0)
        self.assertIsNone(first.poll())
        self.assert_lock_free(False)
        self.assertFalse(second_state.exists())

    def test_recycled_worker_pid_cannot_hold_lock(self):
        holder = self.holder(owner={**self.owner_identity, "start": "0"})
        self.assertNotEqual(holder.wait(timeout=5), 0)
        self.assert_lock_free()

    def test_release_does_not_signal_unrelated_process(self):
        self.state.write_text(json.dumps({
            "holder": self.owner_identity, "nonce": "not-the-worker-command",
        }))
        with self.assertRaisesRegex(RuntimeError, "identity mismatch"):
            resources.release(self.state)
        self.assertIsNone(self.owner.poll())

    def test_missing_root_managed_lock_is_not_created(self):
        self.lock.unlink()
        holder = self.holder()
        self.assertNotEqual(holder.wait(timeout=5), 0)
        self.assertFalse(self.lock.exists())

    def test_worker_discovery_refuses_non_runner_ancestry(self):
        with self.assertRaisesRegex(RuntimeError, "Runner.Worker ancestor"):
            resources.worker()


class SdkProvisioningTest(unittest.TestCase):
    def setUp(self):
        self.directory = Path.cwd() / (".ci-sdk-test-" + uuid.uuid4().hex)
        self.directory.mkdir()
        self.environment = self.directory / "environment"
        self.path = self.directory / "path"

    def tearDown(self):
        shutil.rmtree(self.directory)

    def platform(self, directory="37.0", property_api=None, xml_api=None, package_api=None):
        platform = self.directory / "platforms" / f"android-{directory}"
        if platform.exists():
            shutil.rmtree(platform)
        self.environment.unlink(missing_ok=True)
        self.path.unlink(missing_ok=True)
        platform.mkdir(parents=True)
        revision = "1" if directory == "37.1" else "2"
        extension = {"36": "17", "37.1": "23"}.get(directory, "22")
        (platform / "android.jar").write_text("fixture")
        (platform / "source.properties").write_text(
            f"Pkg.Revision={revision}\nAndroidVersion.ApiLevel={property_api or directory}\n"
            f"AndroidVersion.ExtensionLevel={extension}\n"
        )
        (platform / "package.xml").write_text(
            '<sdk-repository xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">'
            f'<localPackage path="platforms;android-{package_api or directory}">'
            '<type-details xsi:type="sdk:platformDetailsType">'
            f"<api-level>{xml_api or directory}</api-level><codename/>"
            f"<extension-level>{extension}</extension-level><base-extension>true</base-extension>"
            f"</type-details><revision><major>{revision}</major></revision>"
            "</localPackage></sdk-repository>"
        )
        return platform

    def tools(self):
        for path in [
            "platform-tools/adb", "cmdline-tools/20.0/bin/sdkmanager",
            "licenses/android-sdk-license", "ndk/28.2.13676358/source.properties",
        ]:
            fixture = self.directory / path
            fixture.parent.mkdir(parents=True, exist_ok=True)
            fixture.write_text("fixture")

    def sdk(self, api="37"):
        with patch.dict(os.environ, {
            "GITHUB_ENV": str(self.environment), "GITHUB_PATH": str(self.path),
        }), patch("sys.stdout", new_callable=io.StringIO):
            resources.android_sdk(api, ndk="28.2.13676358", root=self.directory)

    def test_missing_sdk_fails_without_installing_or_exporting(self):
        with self.assertRaisesRegex(RuntimeError, "provision the read-only SDK"):
            resources.android_sdk("36", "35.0.0", root=self.directory)
        self.assertFalse(self.environment.exists())
        self.assertEqual(list(self.directory.iterdir()), [])

    def test_preinstalled_sdk_exports_paths_without_modifying_packages(self):
        self.platform("37")
        for path in [
            "platform-tools/adb",
            "cmdline-tools/20.0/bin/sdkmanager",
            "licenses/android-sdk-license",
            "ndk/28.2.13676358/source.properties",
        ]:
            fixture = self.directory / path
            fixture.parent.mkdir(parents=True, exist_ok=True)
            fixture.write_text("fixture")
        with patch.dict(os.environ, {
            "GITHUB_ENV": str(self.environment), "GITHUB_PATH": str(self.path),
        }), patch("sys.stdout", new_callable=io.StringIO) as output:
            resources.android_sdk("37", ndk="28.2.13676358", root=self.directory)
        self.assertNotIn(str(self.directory), output.getvalue())
        self.assertIn(f"ANDROID_HOME={self.directory}", self.environment.read_text())
        self.assertIn("cmdline-tools/20.0/bin", self.path.read_text())
        self.assertEqual((self.directory / "platforms/android-37/android.jar").read_text(), "fixture")

    def test_canonical_stable_minor_zero_is_accepted_without_sdk_writes(self):
        self.tools()
        self.platform()
        files = {path: path.read_bytes() for path in self.directory.rglob("*") if path.is_file()}
        modes = {path: path.stat().st_mode for path in files}
        try:
            for path in files:
                path.chmod(0o444)
            self.sdk()
            self.assertIn(f"ANDROID_HOME={self.directory}", self.environment.read_text())
            self.assertEqual(files, {path: path.read_bytes() for path in files})
            self.assertFalse((self.directory / "platforms/android-37").exists())
            self.assertEqual(
                set(files),
                {path for path in self.directory.rglob("*")
                 if path.is_file() and path not in (self.environment, self.path)},
            )
        finally:
            for path, mode in modes.items():
                path.chmod(mode)

    def test_legacy_bare_platform_requires_matching_stable_metadata(self):
        self.tools()
        for api in ("36", "37"):
            platform = self.platform(api)
            self.sdk(api)
            (platform / "source.properties").write_text(
                "Pkg.Revision=2\nAndroidVersion.ApiLevel=38\nAndroidVersion.ExtensionLevel=22\n"
            )
            self.environment.unlink()
            self.path.unlink()
            with self.assertRaises(RuntimeError):
                self.sdk(api)
            self.assertFalse(self.environment.exists())

    def test_canonical_platform_rejects_wrong_api_minor_or_package_identity(self):
        self.tools()
        for properties, xml, package in (
            ("38.0", "37.0", "37.0"),
            ("37.0", "38.0", "37.0"),
            ("37.1", "37.1", "37.0"),
            ("37.0", "37.1", "37.0"),
            ("37.0", "37.0", "37.1"),
        ):
            with self.subTest(properties=properties, xml=xml, package=package):
                platform = self.platform(property_api=properties, xml_api=xml, package_api=package)
                with self.assertRaises(RuntimeError):
                    self.sdk()
                self.assertFalse(self.environment.exists())
                shutil.rmtree(platform)
        self.platform("37.1")
        with self.assertRaises(RuntimeError):
            self.sdk()
        self.assertFalse(self.environment.exists())

    def test_missing_inconsistent_or_preview_metadata_is_rejected(self):
        self.tools()
        for tamper in (
            "missing-jar", "missing-properties", "missing-xml", "malformed-xml", "duplicate-properties",
            "duplicate-api", "revision", "preview", "codename", "extension", "base-extension",
            "package-type",
        ):
            with self.subTest(tamper=tamper):
                platform = self.platform("37")
                properties = platform / "source.properties"
                package = platform / "package.xml"
                text = package.read_text()
                if tamper == "missing-jar":
                    (platform / "android.jar").unlink()
                elif tamper == "missing-properties":
                    properties.unlink()
                elif tamper == "missing-xml":
                    package.unlink()
                elif tamper == "malformed-xml":
                    package.write_text("<not-xml")
                elif tamper == "duplicate-properties":
                    properties.write_text(properties.read_text() + "AndroidVersion.ApiLevel=37\n")
                else:
                    changes = {
                        "duplicate-api": ("<api-level>37</api-level>", "<api-level>37</api-level>" * 2),
                        "revision": ("<major>2</major>", "<major>3</major>"),
                        "preview": ("</revision>", "<preview>1</preview></revision>"),
                        "codename": ("<codename/>", "<codename>Preview</codename>"),
                        "extension": ("<extension-level>22", "<extension-level>23"),
                        "base-extension": ("<base-extension>true", "<base-extension>false"),
                        "package-type": ("sdk:platformDetailsType", "sdk:otherDetailsType"),
                    }
                    before, after = changes[tamper]
                    package.write_text(text.replace(before, after))
                with self.assertRaises(RuntimeError):
                    self.sdk()
                self.assertFalse(self.environment.exists())
                shutil.rmtree(platform)

    def test_invalid_legacy_platform_cannot_hide_behind_valid_canonical_platform(self):
        self.tools()
        self.platform("37", property_api="37.1")
        self.platform()
        with self.assertRaises(RuntimeError):
            self.sdk()
        self.assertFalse(self.environment.exists())

    def test_source_and_xml_codenames_must_both_describe_stable_platform(self):
        self.tools()
        for key in ("AndroidVersion.CodeName", "AndroidVersion.Codename"):
            for value in ("Preview", "Unknown", "rel"):
                with self.subTest(source_key=key, source_value=value, xml_value=""):
                    platform = self.platform()
                    source = platform / "source.properties"
                    source.write_text(source.read_text() + f"{key}={value}\n")
                    with self.assertRaises(RuntimeError):
                        self.sdk()
                    self.assertFalse(self.environment.exists())
                    self.assertFalse(self.path.exists())
        for source_value in (None, "", "REL"):
            for xml_value in (None, "", "REL"):
                with self.subTest(source_value=source_value, xml_value=xml_value):
                    platform = self.platform()
                    source = platform / "source.properties"
                    if source_value is not None:
                        source.write_text(source.read_text() + f"AndroidVersion.CodeName={source_value}\n")
                    package = platform / "package.xml"
                    codename = "" if xml_value is None else f"<codename>{xml_value}</codename>"
                    package.write_text(package.read_text().replace("<codename/>", codename))
                    self.sdk()
                    self.assertIn(f"ANDROID_HOME={self.directory}", self.environment.read_text())


class MemoryPrivacyTest(unittest.TestCase):
    def test_metrics_keep_values_without_host_identifiers_even_on_read_error(self):
        directory = Path.cwd() / (".ci-memory-test-" + uuid.uuid4().hex)
        directory.mkdir()
        try:
            proc = directory / "proc"
            (proc / "self").mkdir(parents=True)
            (proc / "meminfo").write_text(
                "MemTotal: 16000 kB\nMemAvailable: 12000 kB\nHardware: synthetic-host-identity\n"
            )
            (proc / "self" / "cgroup").write_text("0::/sensitive-pool/sensitive-service\n")
            cgroups = directory / "cgroups"
            service = cgroups / "sensitive-pool" / "sensitive-service"
            service.mkdir(parents=True)
            (service / "memory.max").write_text("10737418240\n")
            (service / "memory.events").write_text("oom 0\noom_kill 0\n")
            (service / "memory.peak").mkdir()
            (service.parent / "memory.max").write_text("12884901888\n")
            with patch("sys.stdout", new_callable=io.StringIO) as output:
                resources.memory(proc, cgroups)
            text = output.getvalue()
            self.assertIn("cgroup[0].memory.max: 10737418240", text)
            self.assertIn("cgroup[1].memory.max: 12884901888", text)
            self.assertIn("cgroup[0].memory.events: oom 0; oom_kill 0", text)
            self.assertIn("cgroup[0].memory.peak: unavailable", text)
            self.assertIn("MemAvailable: 12000 kB", text)
            for private_value in ("sensitive-", "synthetic-host-identity", str(directory)):
                self.assertNotIn(private_value, text)
        finally:
            shutil.rmtree(directory)


class GradleRoutingTest(unittest.TestCase):
    def test_hosted_build_keeps_tasks_and_bounds_without_host_lock(self):
        with patch.dict(os.environ, {"RUNNER_ENVIRONMENT": "github-hosted"}), \
                patch.object(resources, "memory"), patch.object(resources.subprocess, "run") as run:
            run.return_value.returncode = 9
            self.assertEqual(resources.gradle(["ciCheck", "--continue"]), 9)
        command = run.call_args.args[0]
        self.assertEqual(command[:4], ["bash", "./gradlew", "ciCheck", "--continue"])
        self.assertIn("--no-parallel", command)
        self.assertIn("-Dorg.gradle.jvmargs=-Xmx5g", command)
        self.assertIn("--max-workers=1", command)
        self.assertIn("-Pkotlin.compiler.execution.strategy=in-process", command)

    def test_self_hosted_build_uses_shared_lock(self):
        with patch.dict(os.environ, {"RUNNER_ENVIRONMENT": "self-hosted"}), \
                patch.object(resources, "read_state", return_value=None), \
                patch.object(resources, "memory"), patch.object(resources.subprocess, "run") as run:
            resources.gradle(["releaseValidation"])
        self.assertEqual(run.call_args.args[0][:5], [
            "flock", "--exclusive", "--timeout", "10800", resources.LOCK,
        ])

    def test_codeql_build_uses_existing_live_lease_without_nested_lock(self):
        owner = {"pid": 42, "start": "123"}
        state = {"ready": True, "holder": owner, "worker": owner}
        with patch.dict(os.environ, {"RUNNER_ENVIRONMENT": "self-hosted"}), \
                patch.object(resources, "read_state", return_value=state), \
                patch.object(resources, "alive", return_value=True), \
                patch.object(resources, "worker", return_value=owner), \
                patch.object(resources, "memory"), patch.object(resources.subprocess, "run") as run:
            resources.gradle([":app:assembleDebug"])
        self.assertEqual(run.call_args.args[0][:2], ["bash", "./gradlew"])

    def test_stale_codeql_lease_fails_instead_of_building_unlocked(self):
        with patch.dict(os.environ, {"RUNNER_ENVIRONMENT": "self-hosted"}), \
                patch.object(resources, "read_state", return_value={"ready": False}), \
                patch.object(resources.subprocess, "run") as run:
            with self.assertRaisesRegex(RuntimeError, "not live"):
                resources.gradle([":app:assembleDebug"])
        run.assert_not_called()


if __name__ == "__main__":
    unittest.main()
