import importlib.util
from pathlib import Path
import shlex
import unittest
from unittest.mock import patch


SCRIPT = Path(__file__).with_name("ci_resources.py")
SPEC = importlib.util.spec_from_file_location("codeql_resources", SCRIPT)
resources = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(resources)


class CodeQLBuildTest(unittest.TestCase):
    def test_manual_build_forces_uncached_compilation_through_resource_helper(self):
        workflow = SCRIPT.parents[1] / "workflows" / "codeql.yml"
        manual = workflow.read_text().split(
            "      - name: Build with Gradle (manual for Android)\n", 1
        )[1].split("\n      - name:", 1)[0]
        commands = [
            shlex.split(line) for line in manual.splitlines()
            if line.strip().startswith("python3 .github/scripts/ci_resources.py gradle ")
        ]
        build = commands[-1]
        owner = {"pid": 42, "start": "123"}
        state = {"ready": True, "holder": owner, "worker": owner}
        for environment in ("self-hosted", "github-hosted"):
            with self.subTest(environment=environment), \
                    patch.dict(resources.os.environ, {"RUNNER_ENVIRONMENT": environment}), \
                    patch.object(resources.sys, "argv", build[1:]), \
                    patch.object(resources, "read_state", return_value=state), \
                    patch.object(resources, "alive", return_value=True), \
                    patch.object(resources, "worker", return_value=owner), \
                    patch.object(resources, "memory"), \
                    patch.object(resources.subprocess, "run") as run:
                run.return_value.returncode = 0
                self.assertEqual(resources.main(), 0)
                run.assert_called_once_with([
                    "bash", "./gradlew", "clean", ":app:assembleDebug", "-x", "test", "-x", "lint",
                    "--no-build-cache", "--no-configuration-cache",
                    "--no-daemon", "--stacktrace", "--console=plain", *resources.LIMITS,
                ], check=False)


if __name__ == "__main__":
    unittest.main()
