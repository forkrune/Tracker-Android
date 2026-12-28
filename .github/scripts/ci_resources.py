#!/usr/bin/env python3
"""Bound Gradle and serialize builds/CodeQL on the shared Linux runner."""

import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import time
import uuid


LOCK = "/run/lock/github-actions-build/build.lock"
STATE = Path(".github/.ci-build-lock.json")
LIMITS = [
    "--no-daemon",
    "--no-parallel",
    "--max-workers=1",
    "-Dorg.gradle.jvmargs=-Xmx5g",
    "-Pkotlin.compiler.execution.strategy=in-process",
]


def identity(pid):
    try:
        fields = Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()
        if fields[0] == "Z":
            return None
        return {"pid": int(pid), "start": fields[19]}
    except (OSError, IndexError):
        return None


def alive(process):
    return process is not None and identity(process["pid"]) == process


def worker():
    pid = os.getppid()
    while pid > 1:
        try:
            stat = Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()
            if Path(os.readlink(f"/proc/{pid}/exe")).name == "Runner.Worker":
                owner = identity(pid)
                if owner:
                    return owner
                break
            pid = int(stat[1])
        except OSError:
            break
    raise RuntimeError("No live Runner.Worker ancestor; refusing a detached lock")


def read_state(path=STATE):
    try:
        return json.loads(path.read_text())
    except FileNotFoundError:
        return None


def write_state(path, state):
    pending = path.with_suffix(".pending")
    pending.write_text(json.dumps(state))
    pending.replace(path)


def memory(proc=Path("/proc"), cgroup_root=Path("/sys/fs/cgroup")):
    print("CI memory evidence (cgroup peak is service-lifetime, not job-only):", flush=True)
    paths = [("host.meminfo", proc / "meminfo")]
    try:
        membership = (proc / "self" / "cgroup").read_text().splitlines()
    except OSError:
        membership = []
        print("cgroup membership: unavailable", flush=True)
    for line in membership:
        if line.startswith("0::"):
            group = cgroup_root / line[3:].lstrip("/")
            level = 0
            while group.is_relative_to(cgroup_root):
                paths.extend((f"cgroup[{level}].{name}", group / name) for name in
                             ("memory.max", "memory.current", "memory.peak", "memory.events"))
                if group == cgroup_root:
                    break
                group = group.parent
                level += 1
    for label, path in paths:
        try:
            lines = path.read_text().splitlines()
        except FileNotFoundError:
            continue
        except OSError:
            print(f"{label}: unavailable", flush=True)
            continue
        if path.name == "meminfo":
            lines = [line for line in lines if line.startswith(("MemTotal:", "MemAvailable:"))]
        print(f"{label}: {'; '.join(lines)}", flush=True)


def android_sdk(api, build_tools="", ndk="", root=Path("/opt/android-sdk")):
    required = [
        root / "platforms" / f"android-{api}" / "android.jar",
        root / "platform-tools" / "adb",
        root / "cmdline-tools" / "20.0" / "bin" / "sdkmanager",
        root / "licenses" / "android-sdk-license",
    ]
    if build_tools:
        required.extend(root / "build-tools" / build_tools / tool for tool in ("aapt2", "zipalign"))
    if ndk:
        required.append(root / "ndk" / ndk / "source.properties")
    missing = [str(path) for path in required if not path.is_file()]
    if missing:
        raise RuntimeError("Host must provision the read-only SDK first: " + ", ".join(missing))
    for variable in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        with Path(os.environ["GITHUB_ENV"]).open("a") as stream:
            stream.write(f"{variable}={root}\n")
    with Path(os.environ["GITHUB_PATH"]).open("a") as stream:
        stream.write(f"{root}/cmdline-tools/20.0/bin\n{root}/platform-tools\n")
    print("Using pre-provisioned Android SDK; no SDK installation or license writes.")


def hold(path, lock, owner, nonce, timeout):
    stopping = False

    def stop(_signum, _frame):
        nonlocal stopping
        stopping = True

    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    state = {"worker": owner, "holder": identity(os.getpid()), "nonce": nonce, "ready": False}
    write_state(path, state)
    fd = None
    try:
        # Never create or chmod the root-managed lock. All repositories share this inode.
        fd = os.open(lock, os.O_RDWR | os.O_NOFOLLOW)
        deadline = time.monotonic() + timeout
        while alive(owner) and not stopping and time.monotonic() < deadline:
            result = subprocess.run(
                ["flock", "--exclusive", "--timeout", "1", str(fd)], pass_fds=(fd,), check=False
            )
            if result.returncode == 0:
                # flock(1) and this process share the same open-file description.
                state["ready"] = True
                write_state(path, state)
                while alive(owner) and not stopping:
                    time.sleep(0.1)
                return
            if result.returncode != 1:
                raise RuntimeError(f"flock failed: {result.returncode}")
        raise RuntimeError("Lock wait expired or runner worker exited")
    finally:
        if fd is not None:
            os.close(fd)
        current = read_state(path)
        if current and current["nonce"] == nonce:
            path.unlink(missing_ok=True)


def release(path=STATE):
    state = read_state(path)
    if not state:
        return
    holder = state.get("holder")
    if holder and alive(holder):
        # PID plus Linux start time prevents signalling a recycled/unrelated PID.
        try:
            command = Path(f"/proc/{holder['pid']}/cmdline").read_bytes().split(b"\0")
            if state["nonce"].encode() not in command:
                raise RuntimeError("Lock holder identity mismatch; refusing to signal")
            if alive(holder):
                os.kill(holder["pid"], signal.SIGTERM)
        except ProcessLookupError:
            pass
        deadline = time.monotonic() + 5
        while alive(holder) and time.monotonic() < deadline:
            time.sleep(0.05)
        if alive(holder):
            raise RuntimeError("Lock holder did not stop; refusing to continue")
    path.unlink(missing_ok=True)


def acquire(path=STATE, lock=LOCK, timeout=1200):
    owner = worker()
    nonce = uuid.uuid4().hex
    # Fail closed on leftover state instead of accidentally sharing another job's lease.
    with path.open("x") as stream:
        json.dump({"nonce": nonce}, stream)
    process = subprocess.Popen(
        [sys.executable, str(Path(__file__).resolve()), "_hold", str(path),
         str(lock), str(owner["pid"]), owner["start"], nonce, str(timeout)],
        stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        start_new_session=True,
        # Keep RUNNER_TRACKING_ID: the runner's orphan cleanup must see this process.
    )
    try:
        deadline = time.monotonic() + timeout + 5
        while time.monotonic() < deadline:
            state = read_state(path)
            if state and state.get("ready") and state["nonce"] == nonce and alive(state["holder"]):
                print("Shared build lock acquired for CodeQL initialization/build/analysis.", flush=True)
                memory()
                return process
            if process.poll() is not None:
                raise RuntimeError("Lock holder failed; check root-managed lock permissions and flock")
            time.sleep(0.1)
        raise RuntimeError("Lock acquisition timed out")
    except BaseException:
        release(path)
        raise


def gradle(arguments):
    command = ["bash", "./gradlew", *arguments, *LIMITS]
    if os.environ.get("RUNNER_ENVIRONMENT") == "self-hosted":
        state = read_state()
        if state:
            if not (state.get("ready") and alive(state.get("holder")) and state["worker"] == worker()):
                raise RuntimeError("CodeQL job lock is not live; refusing an unlocked build")
        else:
            command = ["flock", "--exclusive", "--timeout", "1200", LOCK, *command]
    memory()
    try:
        return subprocess.run(command, check=False).returncode
    finally:
        memory()


def main():
    command, *arguments = sys.argv[1:]
    if command == "_hold":
        path, lock, pid, start, nonce, timeout = arguments
        hold(Path(path), lock, {"pid": int(pid), "start": start}, nonce, float(timeout))
    elif command == "acquire":
        acquire()
    elif command == "release":
        release()
    elif command == "memory":
        memory()
    elif command == "sdk":
        android_sdk(*arguments)
    elif command == "gradle":
        return gradle(arguments)
    else:
        raise RuntimeError(f"Unknown command: {command}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
