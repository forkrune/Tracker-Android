# Tracker CI runners

Trusted pushes and same-repository pull requests use exactly
`[self-hosted, Linux, X64, azure, android, tracker-android]`. External-fork PRs
run the same jobs on hosted Ubuntu, including both CodeQL matrix entries.
Do not use `pull_request_target`, skip fork checks, or register fork runners on
the shared host. Job/check names, dependencies, test tasks, scan queries,
SARIF uploads and artifact policies are unchanged.

## Host prerequisites and rollout gate

- Linux x64; current Actions runner supporting the existing Node 24 actions on
  `dev/v10`; Bash, Python 3.9+, native util-linux `flock`, Git and network access
  to the existing action, Gradle, Maven, Android and GitHub Packages endpoints.
- Root-managed `/run/lock/github-actions-build/build.lock`, mode `0660`,
  owner/group `root:gha-build`; runner user belongs to `gha-build`. Every
  repository on this host must use that same inode for heavy work. Workflows
  never create, chmod, replace or delete it.
- Read-only `/opt/android-sdk`, preaccepted licenses, platform-tools,
  command-line tools **14742923 / 20.0**, platforms **36 and 37**, build-tools
  **35.0.0** plus the version selected by `dev/v10`'s AGP **9.3.1**, and NDK
  **28.2.13676358**. Provision all required AGP SDK packages before activation:
  Gradle cannot auto-install into this SDK. Self-hosted jobs validate SDK
  presence rather than invoking setup-android, which writes `repositories.cfg`
  even when tools already exist. Hosted jobs retain their existing setup.
  An integer API check means minor **0**: it accepts the legacy `android-37`
  directory or the canonical `android-37.0`, never `android-37.1`/`37.2`.
  Before exporting the SDK, the helper requires `android.jar` and matching
  `source.properties` / `package.xml` API, canonical package identity, extension
  and revision metadata. Absent, empty or `REL` codenames denote stable in both
  the optional source-properties fields and XML; any preview/unknown value in
  either source fails closed, even when the other claims stable. Dotted
  `AndroidVersion.ApiLevel` and XML
  `api-level` values are parsed as major/minor, not truncated. No alias, copy,
  SDK installation or metadata mutation is performed. This preflight is not
  an executed AGP platform-resolution or compile check; the actual canary is
  still required.
- `main`: JDK **17**, wrapper **8.14.2**, compile SDK **36**. `dev/v10`: JDK
  **21**, Java toolchain **17**, wrapper **9.6.1**, compile SDK **37**. Existing
  action pins, wrapper SHA validation and dependency verification stay intact.
- `dev/v10` needs its existing scoped `GITHUB_TOKEN` / `packages: read` access
  to the immutable package dependencies pinned by this repository; no Maven
  Local or candidate override.
  Do not install production signing credentials or copy workflow secrets to
  the runner host.

The host remains **16 GiB / shared 12 GiB / idle 45 minutes / Standard SSD**;
existing unrelated service allocations are unchanged.
Tracker's proposed **10 GiB** service limit is **not proven fit**:
the existing engine-test heap is **6 GiB**, deliberately retained, in addition
to the **2 GiB CI-trial** Gradle heap and native/runtime overhead. Each Gradle invocation
and final diagnostic prints host available memory plus the actual service and
ancestor cgroup limits, current/peak memory and OOM events. Cgroups use numbered
levels in logs, never service names or host-specific paths. Peaks cover the
service lifetime, not just one job. Require a real successful canary covering
engine tests, release validation and both CodeQL languages with measured
headroom before broad activation. No push, dispatch or merge is implied by
these prepared changes.

The previous 5 GiB Gradle CI setting reached about 8.28 GiB process RSS and
triggered the 10 GiB service's kernel OOM handling. This authorizes one measured
2 GiB CI-only heap trial, not a fit claim or a cap increase. Application Gradle
files and the 6 GiB engine-test heap stay unchanged. Require fresh continuous
Root-owned memory coverage and all mandatory gates before accepting the trial.

## Serialization and bounds

`.github/scripts/ci_resources.py gradle ...` preserves every task/argument and
appends `--no-daemon --no-parallel --max-workers=1
-Dorg.gradle.jvmargs=-Xmx2g -Pkotlin.compiler.execution.strategy=in-process`.
The trailing CI override applies to every custom Gradle command, including the
lease-held CodeQL manual build; CodeQL's own 5120 MB/one-thread limits are unchanged.
Self-hosted Gradle commands and the CodeQL lease use one shared
`LOCK_WAIT_SECONDS` admission default of **10800 s (3 hours)** so a healthy
70–90 minute fleet build does not exhaust a 20-minute wait. Hosted Gradle commands
use the same resource bounds without a host lock. Existing engine-test heap
configuration is untouched.

CodeQL's `uses:` actions cannot be wrapped in a shell command. A checkout-local
holder therefore acquires the same native flock **before init** and retains it
through extraction and analysis. Both existing CodeQL versions expose
`ram: 5120` and `threads: 1`; no action-internal paths or scripts are invoked.
Gradle verifies that live lease and does not take a nested lock. The holder
checks the real `Runner.Worker` ancestor's Linux PID **and process start time**,
retains `RUNNER_TRACKING_ID` for runner orphan cleanup, handles termination
signals and exits if the worker exits. An `always()` step releases it after
analysis. Missing lock/permissions, a stale lease or acquisition timeout fail
closed. Local lease metadata is removed on release; checkout cleanup removes
stale metadata after abrupt machine loss.

The 10800 s acquisition bound is inside the existing default job timeout, not a
replacement for that timeout or an extension of the work budget. Multiple
admissions still share that finite job budget. Explicit short lease timeouts
remain available for cancellation/contention tests; no test waits three hours.
Cancellation must stop the workload before
worker teardown; test both normal cancellation and worker-exit cleanup on
the actual runner during canary. Do not mask failures or increase memory based
only on the local helper tests.

During canary, record memory-limit events alongside anonymous/file memory from
`memory.stat`, PSI from `memory.pressure`, and OOM/kill events. A max-event
increment can reflect healthy file-cache reclaim and is not alone a failure:
interpret it with memory composition, PSI/stalls, OOMs and job results. Actual
OOMs, sustained stalls, failed gates or workload interference hold rollout.
Never automatically raise caps, reduce heaps or skip tasks to clear a hold.

## Explicit hosted exception

**Codacy remains hosted on both branches.** Its existing containerized scan
and SARIF upload are preserved. No shared rootful Docker socket is exposed;
rootless/suitably isolated container execution has not been proven. `main`
remains a non-advisory job; `dev/v10` remains explicitly advisory. Revisit
self-hosting only after container isolation and resource/lock enforcement
are demonstrated; never silently disable Docker tools to migrate it.

## Local checks and rollback

On Linux, run `python3 -m unittest discover -s .github/scripts -p 'test_*.py'`
and `actionlint .github/workflows/*.yml`. The helper tests cover contention,
release, cancellation signals, worker exit, PID reuse, missing host lock,
bounded Gradle commands and nested-lock avoidance, using project-local lock
fixtures only. They are also a normal CI step, not a replacement for existing
tests, architecture/workflow fitness tests, lint or release validation.
Discovery negatives use controlled proc data, not an assumption about the
ambient runner. Owned native `Runner.Worker` fixtures verify nearest-ancestor
binding and exit cleanup; short lock tests separate child startup/identity
from the unchanged five-second completion budget. Tests never signal the real
runner worker.
The no-worker proc fixture includes a live start time and asserts its identity
before rejection; an accept-any-live-parent mutation must fail. Native fixtures
record only their own created PID/start-time identities, propagate ownership to
controlled child programs, and drain descendants on interruption before removing
fixture directories. One 90-second outer case bound covers both 30-second
startup allowances, five-second completion and cleanup; no shorter nested
timeout truncates those allowances.

Rollback is a scoped revert of this CI commit. Do not alter app code, release
approval (`tag@exactSHA` on `dev/v10`), test heaps, old PR branches or host
limits to compensate for a failed canary.

Version evidence reviewed 2026-12-28:
- [CodeQL v4.36.0 init inputs](https://github.com/github/codeql-action/blob/7211b7c8077ea37d8641b6271f6a365a22a5fbfa/init/action.yml)
  and [v3 inputs](https://github.com/github/codeql-action/blob/v3/init/action.yml):
  supported extractor/analyzer memory and thread limits.
- [setup-android v4.0.1](https://github.com/android-actions/setup-android/blob/40fd30fb8d7440372e1316f5d1809ec01dcd3699/src/main.ts):
  command-line tools mapping and SDK write behavior.
- [Codacy v4.4.7](https://github.com/codacy/codacy-analysis-cli-action/blob/562ee3e92b8e92df8b67e0a5ff8aa8e261919c08/action.yml):
  CLI 7.9.25; `run-docker-tools` defaults to true.
- [SDK repository metadata](https://dl.google.com/android/repository/repository2-3.xml):
  stable canonical `platforms;android-37.0`, dotted API `37.0`, empty codename.
  [AGP 9.3 compatibility](https://developer.android.com/build/releases/agp-9-3-0-release-notes)
  documents API 37 and default build-tools 36.0.0, not proof of an executed
  platform mapping on this runner.
