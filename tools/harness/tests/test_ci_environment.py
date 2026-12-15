"""Exercise the suite under the environment inherited from GitHub Actions."""
import os
import re
import subprocess
import sys
from pathlib import Path

from harness import evidence, policy
from support import ROOT, SandboxCase


class TestCIEnvironment(SandboxCase):
    def run_case_under_ci(self, pattern):
        result = subprocess.run([sys.executable, "tools/harness/selftest.py", "-k", pattern],
                                cwd=self.cwd, env=dict(os.environ, CI="true"),
                                capture_output=True, text=True, timeout=30)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("Ran 1 test", result.stderr)

    def test_outer_ci_keeps_docs_plan_empty(self):
        self.run_case_under_ci("test_docs_are_free_but_ci_is_executable_policy")

    def test_outer_ci_keeps_docs_skill_plan_empty(self):
        self.run_case_under_ci("test_docs_only_change_has_no_automatic_ecc_work")

    def test_explicit_main_ci_still_selects_full_tree(self):
        self.run_case_under_ci("test_main_ci_does_not_skip_build_on_an_empty_diff")

    def test_dependency_graph_reports_preserve_sync_wire_stage_snapshot(self):
        workflow = (ROOT / ".github/workflows/ci.yml").read_text()
        jobs = dict(re.findall(r"(?ms)^  ([\w-]+):\n(.*?)(?=^  [\w-]+:|\Z)", workflow))

        def gradle_inputs(job):
            setup = jobs[job].split("uses: gradle/actions/setup-gradle@", 1)[1]
            setup = setup.split("\n      -", 1)[0]
            return dict(re.findall(r"(?m)^          ([\w-]+): (.+)$", setup))

        generate = gradle_inputs("build-test")
        submit = gradle_inputs("submit-dependencies")
        report_dir = generate.get("dependency-graph-report-dir", "dependency-graph-reports")
        self.assertIn(report_dir, ("dependency-graph-reports", "build/dependency-graph-reports"))
        self.change("sync-wire/src/test/kotlin/WireTest.kt")
        stage = next(s for s in policy.plan("final", self.cwd) if s.name == "tests:sync-wire")
        before = evidence.snapshot(stage, self.cwd)
        self.assertIn("sync-wire/src/test/kotlin/WireTest.kt", before["inputs"])

        # Each Gradle invocation creates or replaces the same report before the gate records its result.
        report = str(Path(report_dir, "ci-build-test.json"))
        for content in ('{"dependencies": []}\n', '{"dependencies": ["updated"]}\n'):
            with self.subTest(content=content):
                self.box.write(report, content)
                self.assertEqual(evidence.snapshot(stage, self.cwd), before,
                                 "dependency graph generation changed stage inputs")

        self.assertEqual(submit.get("dependency-graph-report-dir"), report_dir)
        self.assertEqual(generate["dependency-graph"],
                         "${{ github.event_name == 'push' && 'generate-and-upload' || 'disabled' }}")
        self.assertEqual(submit["dependency-graph"], "download-and-submit")
