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


def record_fixture_process(process, registries):
    identity = resources.identity(process.pid)
    if identity is not None:
        for registry in registries:
            with Path(registry).open("a") as stream:
                stream.write(json.dumps(identity) + "\n")


def owned_program(program, registries):
    prefix = f'''
import importlib.util as _fixture_import, subprocess as _fixture_subprocess
_fixture_spec = _fixture_import.spec_from_file_location("owned_fixture", {str(Path(__file__).resolve())!r})
_fixture_module = _fixture_import.module_from_spec(_fixture_spec)
_fixture_spec.loader.exec_module(_fixture_module)
_fixture_real_popen = _fixture_subprocess.Popen
def _fixture_popen(*args, **kwargs):
    process = _fixture_real_popen(*args, **kwargs)
    _fixture_module.record_fixture_process(process, {list(map(str, registries))!r})
    return process
_fixture_subprocess.Popen = _fixture_popen
'''
    return prefix + program


@unittest.skipUnless(sys.platform == "linux", "Linux /proc and native flock contract")
class LockLifecycleTest(unittest.TestCase):
    def setUp(self):
        self.directory = Path.cwd() / (".ci-lock-test-" + uuid.uuid4().hex)
        self.directory.mkdir(mode=0o700)
        self.lock = self.directory / "build.lock"
        self.lock.touch()
        self.state = self.directory / "state.json"
        self.processes = []
        self.process_identities = {}
        self.owned_registries = set()
        self.owner = self.spawn(["sleep", "120"])
        self.owner_identity = resources.identity(self.owner.pid)

    def spawn(self, command, **options):
        process = subprocess.Popen(command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                   **options)
        self.processes.append(process)
        identity = resources.identity(process.pid)
        if identity is not None:
            self.process_identities[process.pid] = identity
        return process

    def cleanup_processes(self):
        owned = dict(self.process_identities)
        for registry in self.owned_registries:
            if registry.exists():
                for line in registry.read_text().splitlines():
                    identity = json.loads(line)
                    current = owned.get(identity["pid"])
                    if current is None or int(identity["start"]) >= int(current["start"]):
                        owned[identity["pid"]] = identity
        pending = list(owned.values())
        while pending:
            identity = pending.pop()
            if not resources.alive(identity):
                continue
            pid = identity["pid"]
            try:
                children = Path(f"/proc/{pid}/task/{pid}/children").read_text().split()
                for child in children:
                    proof = resources.identity(int(child))
                    stat = Path(f"/proc/{child}/stat").read_text().rsplit(")", 1)[1].split()
                    if (proof is not None and int(stat[1]) == pid and
                            resources.alive(identity) and proof["pid"] not in owned):
                        owned[proof["pid"]] = proof
                        pending.append(proof)
            except (FileNotFoundError, ProcessLookupError):
                pass
        for signum, grace in ((signal.SIGTERM, 0.2), (signal.SIGKILL, 5)):
            for identity in reversed(list(owned.values())):
                if resources.alive(identity):
                    try:
                        os.kill(identity["pid"], signum)
                    except ProcessLookupError:
                        pass
            deadline = time.monotonic() + grace
            while any(resources.alive(value) for value in owned.values()) and time.monotonic() < deadline:
                time.sleep(0.02)
        self.assertFalse([value for value in owned.values() if resources.alive(value)],
                         "Owned descendants must exit before fixture directory removal")
        for process in reversed(self.processes):
            if process.poll() is None:
                process.terminate()
            process.wait(timeout=5)

    def tearDown(self):
        self.cleanup_processes()
        shutil.rmtree(self.directory)

    def holder(self, owner=None, state=None, timeout="45", startup_record=None):
        owner = owner or self.owner_identity
        command = [
            sys.executable, str(SCRIPT), "_hold", str(state or self.state), str(self.lock),
            str(owner["pid"]), owner["start"], uuid.uuid4().hex, timeout,
        ]
        if startup_record is not None:
            recorder = r'''
import importlib.util, pathlib, sys
spec = importlib.util.spec_from_file_location("resources", sys.argv[1])
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
startup = pathlib.Path(sys.argv[2])
write = module.write_state
def record(path, state):
    if not state.get("ready"):
        write(startup, state)
    write(path, state)
module.write_state = record
sys.argv = [sys.argv[1], *sys.argv[3:]]
sys.exit(module.main())
'''
            command = [sys.executable, "-B", "-c", recorder, str(SCRIPT), str(startup_record),
                       *command[2:]]
        return self.spawn(command)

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
        startup_record = self.directory / "second.started.json"
        second = self.holder(state=second_state, timeout="0.1", startup_record=startup_record)
        expected_holder = resources.identity(second.pid)
        startup_deadline = time.monotonic() + 30
        while not startup_record.exists() and time.monotonic() < startup_deadline:
            self.assertIsNone(second.poll(), "Holder exited before its startup identity was observed")
            time.sleep(0.02)
        binding = resources.read_state(startup_record)
        self.assertIsNotNone(binding, "Holder did not publish its startup identity")
        self.assertEqual(binding["worker"], self.owner_identity)
        self.assertEqual(binding["holder"], expected_holder)
        # The short work deadline excludes interpreter startup and remains five seconds.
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
        proc = self.directory / "proc"
        pid = 424242
        (proc / str(pid)).mkdir(parents=True)
        fields = ["S", "1", *["0"] * 17, "123456", *["0"] * 30]
        (proc / str(pid) / "stat").write_text(f"{pid} (python3) {' '.join(fields)}\n")
        (proc / str(pid) / "exe").write_text("/fixture/bin/python3")

        def controlled_path(value):
            value = str(value)
            return Path(proc / value[6:]) if value.startswith("/proc/") else Path(value)

        with patch.object(resources, "Path", side_effect=controlled_path), \
                patch.object(resources.os, "getppid", return_value=pid), \
                patch.object(resources.os, "readlink",
                             side_effect=lambda value: controlled_path(value).read_text()):
            self.assertEqual(resources.identity(pid), {"pid": pid, "start": "123456"})
            with self.assertRaisesRegex(RuntimeError, "Runner.Worker ancestor"):
                resources.worker()

    def test_no_worker_fixture_detects_accept_any_live_parent_mutation(self):
        case = type(self)("test_worker_discovery_refuses_non_runner_ancestry")
        case.setUp()

        def accept_live_parent():
            parent = resources.identity(resources.os.getppid())
            if parent is not None:
                return parent
            raise RuntimeError("No live Runner.Worker ancestor")

        try:
            with patch.object(resources, "worker", side_effect=accept_live_parent), \
                    self.assertRaisesRegex(AssertionError, "RuntimeError not raised"):
                case.test_worker_discovery_refuses_non_runner_ancestry()
        finally:
            case.tearDown()

    def test_interrupted_native_worker_drains_owned_descendants_before_cleanup(self):
        identities = self.directory / "interrupted-children.json"
        child = r'''
import importlib.util, os, pathlib, subprocess, sys, time
spec = importlib.util.spec_from_file_location("resources", sys.argv[1])
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
sleeper = subprocess.Popen(["sleep", "120"])
module.write_state(pathlib.Path(sys.argv[2]), {
    "child": module.identity(os.getpid()), "sleep": module.identity(sleeper.pid),
})
while True:
    time.sleep(1)
'''
        parent = r'''
import subprocess, sys, time
subprocess.Popen([sys.argv[1], "-B", "-c", sys.argv[2], *sys.argv[3:]])
while True:
    time.sleep(1)
'''
        worker = self.native_worker(parent, sys.executable, child, SCRIPT, identities)
        deadline = time.monotonic() + 30
        while not identities.exists() and time.monotonic() < deadline:
            self.assertIsNone(worker.poll())
            time.sleep(0.02)
        owned = json.loads(identities.read_text())
        try:
            for identity in owned.values():
                self.assertTrue(resources.alive(identity))
            worker.terminate()
            worker.wait(timeout=5)
            self.cleanup_processes()
            self.assertTrue(self.directory.exists())
            for identity in owned.values():
                self.assertFalse(resources.alive(identity), identity)
        finally:
            for identity in owned.values():
                if resources.alive(identity):
                    os.kill(identity["pid"], signal.SIGTERM)

    def native_worker(self, program, interpreter, child, *arguments):
        executable = self.directory / "Runner.Worker"
        shutil.copyfile(Path(sys.executable).resolve(), executable)
        executable.chmod(0o755)
        registry = self.directory / "native-owned.jsonl"
        registry.touch(mode=0o600)
        self.owned_registries.add(registry)
        inherited = [Path(value) for value in json.loads(
            os.environ.get("TRACKER_CI_FIXTURE_REGISTRIES", "[]"))]
        self.assertTrue(all(value.name == "native-owned.jsonl" and
                            value.resolve().is_relative_to(Path.cwd()) for value in inherited))
        registries = [*inherited, registry]
        environment = {**os.environ, "PYTHONHOME": sys.base_prefix,
                       "PYTHONDONTWRITEBYTECODE": "1",
                       "TRACKER_CI_FIXTURE_REGISTRIES": json.dumps(list(map(str, registries)))}
        process = self.spawn([str(executable), "-B", "-c", owned_program(program, registries),
                              str(interpreter), owned_program(child, registries),
                              *map(str, arguments)], env=environment)
        record_fixture_process(process, [registry])
        return process

    def test_portable_cases_under_native_worker_ancestor_and_delayed_child_start(self):
        result = self.directory / "worker-cases.json"
        child = r'''
import importlib.util, json, subprocess, sys, time, unittest
from unittest.mock import patch
spec = importlib.util.spec_from_file_location("worker_tests", sys.argv[1])
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
binding = module.resources.worker()
print("OWNED_WORKER=" + json.dumps(binding), flush=True)
real_popen = subprocess.Popen
def delayed_popen(command, *args, **kwargs):
    if "_hold" in command and command[-1] == "0.1":
        command = [sys.executable, "-B", "-c",
                   "import os,sys,time;time.sleep(5.2);os.execv(sys.argv[1],sys.argv[1:])",
                   *command]
    return real_popen(command, *args, **kwargs)
suite = unittest.TestLoader().loadTestsFromNames([
    "LockLifecycleTest.test_worker_discovery_refuses_non_runner_ancestry",
    "LockLifecycleTest.test_lock_wait_timeout_fails_closed",
], module)
with patch.object(subprocess, "Popen", side_effect=delayed_popen):
    outcome = unittest.TextTestRunner(verbosity=2).run(suite)
sys.exit(0 if outcome.wasSuccessful() else 1)
'''
        parent = r'''
import json, pathlib, subprocess, sys
completed = subprocess.run([sys.argv[1], "-B", "-c", sys.argv[2], sys.argv[3]],
                           capture_output=True, text=True)
pathlib.Path(sys.argv[4]).write_text(json.dumps({
    "returncode": completed.returncode, "stdout": completed.stdout, "stderr": completed.stderr,
}))
sys.exit(completed.returncode)
'''
        worker = self.native_worker(parent, sys.executable, child, Path(__file__).resolve(), result)
        # Two 30-second startup allowances, five-second work completion and cleanup margin.
        outcome = worker.wait(timeout=90)
        evidence = json.loads(result.read_text())
        binding_line = next(line for line in evidence["stdout"].splitlines()
                            if line.startswith("OWNED_WORKER="))
        self.assertEqual(json.loads(binding_line.split("=", 1)[1])["pid"], worker.pid)
        self.assertEqual(outcome, 0, evidence["stderr"])

    def acquiring_worker(self, before_acquire=""):
        acquired = self.directory / "acquired.json"
        child = r'''
import importlib.util, pathlib, sys
spec = importlib.util.spec_from_file_location("resources", sys.argv[1])
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
''' + before_acquire + r'''
module.acquire(pathlib.Path(sys.argv[2]), sys.argv[3], timeout=5)
module.write_state(pathlib.Path(sys.argv[4]), {"acquired": True})
'''
        parent = r'''
import subprocess, sys, time
subprocess.run([sys.argv[1], "-B", "-c", sys.argv[2], *sys.argv[3:]], check=True)
while True:
    time.sleep(1)
'''
        worker = self.native_worker(parent, sys.executable, child, SCRIPT, self.state, self.lock,
                                    acquired)
        return worker, acquired

    def wait_acquired(self, worker, acquired):
        deadline = time.monotonic() + 30
        while time.monotonic() < deadline:
            completion = resources.read_state(acquired)
            if completion is not None:
                self.assertEqual(completion, {"acquired": True})
                return resources.read_state(self.state)
            self.assertIsNone(worker.poll(), "Worker exited before acquisition completed")
            time.sleep(0.02)
        self.fail("Worker did not complete acquisition")

    def test_native_worker_waits_for_acquisition_before_reading_reservation(self):
        reserved = self.state.with_suffix(".reserved")
        publish = self.state.with_suffix(".publish")
        barrier = r'''
import time
dump = module.json.dump
def paused_dump(value, stream, *args, **kwargs):
    reservation = pathlib.Path(sys.argv[2])
    reservation.with_suffix(".reserved").touch()
    deadline = time.monotonic() + 30
    while not reservation.with_suffix(".publish").exists():
        if time.monotonic() >= deadline:
            raise RuntimeError("Initial reservation publication barrier timed out")
        time.sleep(0.02)
    return dump(value, stream, *args, **kwargs)
module.json.dump = paused_dump
'''
        worker, acquired = self.acquiring_worker(barrier)
        read_state = resources.read_state
        reads = []

        def observe_read(path):
            reads.append(path)
            if path == acquired:
                publish.touch()
            elif path == self.state:
                self.assertTrue(acquired.exists(), "Lease read before acquisition completed")
            return read_state(path)

        try:
            deadline = time.monotonic() + 30
            while not reserved.exists() and time.monotonic() < deadline:
                self.assertIsNone(worker.poll(), "Worker exited before reserving lease state")
                time.sleep(0.02)
            self.assertTrue(reserved.exists(), "Initial reservation barrier was not reached")
            self.assertEqual(self.state.read_bytes(), b"")
            self.assertFalse(acquired.exists())
            with patch.object(resources, "read_state", side_effect=observe_read):
                state = self.wait_acquired(worker, acquired)
            self.assertEqual(reads[0], acquired)
            self.assertTrue(state["ready"])
            self.assertEqual(state["worker"], resources.identity(worker.pid))
            self.assertTrue(resources.alive(state["holder"]))
            self.assert_lock_free(False)
        finally:
            publish.touch()
            self.cleanup_processes()

    def test_native_worker_lease_binds_owned_ancestor_and_releases_on_exit(self):
        try:
            ambient_worker = resources.worker()
        except RuntimeError:
            ambient_worker = None
        worker, acquired = self.acquiring_worker()
        try:
            state = self.wait_acquired(worker, acquired)
            self.assertTrue(state["ready"])
            self.assertEqual(state["worker"], resources.identity(worker.pid))
            self.assertEqual(state["worker"]["pid"], worker.pid)
            self.assertTrue(resources.alive(state["holder"]))
            if ambient_worker is not None:
                self.assertNotEqual(state["worker"], ambient_worker)
            self.assert_lock_free(False)
            worker.terminate()
            worker.wait(timeout=5)
            deadline = time.monotonic() + 5
            while self.state.exists() and time.monotonic() < deadline:
                time.sleep(0.02)
            self.assertFalse(self.state.exists())
            self.assert_lock_free()
        finally:
            resources.release(self.state)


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
            self.assertEqual(resources.gradle(["ciCheck", "--continue", "-Dorg.gradle.jvmargs=-Xmx5g"]), 9)
        command = run.call_args.args[0]
        self.assertEqual(command[:4], ["bash", "./gradlew", "ciCheck", "--continue"])
        self.assertIn("--no-parallel", command)
        heaps = [value for value in command if value.startswith("-Dorg.gradle.jvmargs=")]
        self.assertEqual(heaps[-1], "-Dorg.gradle.jvmargs=-Xmx2g")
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
        self.assertEqual(
            [value for value in run.call_args.args[0] if value.startswith("-Dorg.gradle.jvmargs=")][-1],
            "-Dorg.gradle.jvmargs=-Xmx2g",
        )

    def test_codeql_build_uses_existing_live_lease_without_nested_lock(self):
        owner = {"pid": 42, "start": "123"}
        state = {"ready": True, "holder": owner, "worker": owner}
        with patch.dict(os.environ, {"RUNNER_ENVIRONMENT": "self-hosted"}), \
                patch.object(resources, "read_state", return_value=state), \
                patch.object(resources, "alive", return_value=True), \
                patch.object(resources, "worker", return_value=owner), \
                patch.object(resources, "memory"), patch.object(resources.subprocess, "run") as run:
            resources.gradle([":app:assembleDebug", "-Dorg.gradle.jvmargs=-Xmx5g"])
        self.assertEqual(run.call_args.args[0][:2], ["bash", "./gradlew"])
        self.assertEqual(
            [value for value in run.call_args.args[0] if value.startswith("-Dorg.gradle.jvmargs=")][-1],
            "-Dorg.gradle.jvmargs=-Xmx2g",
        )

    def test_stale_codeql_lease_fails_instead_of_building_unlocked(self):
        with patch.dict(os.environ, {"RUNNER_ENVIRONMENT": "self-hosted"}), \
                patch.object(resources, "read_state", return_value={"ready": False}), \
                patch.object(resources.subprocess, "run") as run:
            with self.assertRaisesRegex(RuntimeError, "not live"):
                resources.gradle([":app:assembleDebug"])
        run.assert_not_called()


if __name__ == "__main__":
    unittest.main()
