"""ECC routing is explicit, bounded and independent of plugin installation."""
import json
import subprocess
import sys
from pathlib import Path
from unittest.mock import patch

from harness import capabilities
from support import SandboxCase


class TestCapabilities(SandboxCase):
    def selection(self, **kwargs):
        return capabilities.plan(self.cwd, **kwargs)

    def gate(self, command, *args):
        result = subprocess.run([sys.executable, "tools/harness/gate.py", command, *args, "--json"],
                                cwd=self.cwd, capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        return json.loads(result.stdout)

    def names(self, plan):
        return {item["name"] for item in plan["skills"]}

    def test_harness_task_selects_harness_skill_without_kotlin_fanout(self):
        self.change("tools/harness/policy.py", "# change\n")
        self.assertEqual(self.names(self.selection()), {"ecc:agent-harness-construction"})
        self.assertEqual(self.selection()["specialists"], [])

    def test_kotlin_ui_selects_stack_and_accessibility(self):
        self.change("composeApp/src/commonMain/kotlin/ui/Form.kt")
        names = self.names(self.selection())
        self.assertTrue({"ecc:kotlin-patterns", "ecc:kotlin-testing",
                         "ecc:compose-multiplatform-patterns", "ecc:accessibility"} <= names)
        self.assertNotIn("ecc:kotlin-coroutines-flows", names)

    def test_semantic_focus_adds_coroutines_and_architecture_explicitly(self):
        self.change("shared/src/commonMain/kotlin/Controller.kt")
        selected = self.selection(focus=("coroutines", "architecture"))
        self.assertIn("ecc:kotlin-coroutines-flows", self.names(selected))
        self.assertEqual({s["name"] for s in selected["specialists"]},
                         {"ecc:code-explorer", "ecc:code-architect"})

    def test_sql_and_trust_boundaries_select_specialists(self):
        self.change("server/src/main/resources/db/migration/V2.sql")
        selected = self.selection()
        self.assertIn("ecc:security-review", self.names(selected))
        self.assertIn("ecc:database-migrations", self.names(selected))
        self.assertIn("ecc:database-reviewer", {s["name"] for s in selected["specialists"]})

    def test_plugin_absence_is_explicit_and_does_not_change_gate_reviewers(self):
        from harness import policy
        self.change("tools/harness/policy.py", "# change\n")
        with patch("harness.capabilities.plugin_root", return_value=None):
            selected = self.selection()
        self.assertEqual(selected["skills"][0]["status"], "unresolved")
        self.assertIsNone(selected["skills"][0]["path"])
        self.assertEqual(policy.reviewers(self.cwd), ["skerry-reviewer"])

    def test_resolved_sources_and_missing_files_are_distinguished(self):
        self.change("shared/src/commonMain/kotlin/A.kt")
        root = Path(self.cwd, ".git/ecc")
        source = root / "skills/kotlin-testing/SKILL.md"
        source.parent.mkdir(parents=True)
        source.write_text("# Installed test guidance\n")
        items = {i["name"]: i for i in self.selection(ecc_root=root)["skills"]}
        self.assertEqual(items["ecc:kotlin-testing"]["path"], str(source))
        self.assertEqual(items["ecc:kotlin-testing"]["status"], "available")
        self.assertEqual(items["ecc:kotlin-patterns"]["status"], "missing")

    def test_kotlin_reviewer_receives_only_stack_skills_and_load_instruction(self):
        self.change("composeApp/src/commonMain/kotlin/ui/Form.kt")
        selected = self.gate("review-start", "skerry-kotlin-reviewer", "--focus", "coroutines",
                             "--focus", "security")["data"]["capabilities"]
        self.assertIn("ecc:kotlin-coroutines-flows", self.names(selected))
        self.assertNotIn("ecc:security-review", self.names(selected))
        self.assertIn("Read", selected["instruction"])

    def test_build_resolver_is_bounded_and_keeps_builds_in_parent(self):
        self.change("build.gradle.kts")
        selected = self.selection(focus=("build",))
        resolver = next(s for s in selected["specialists"] if s["name"] == "ecc:kotlin-build-resolver")
        self.assertEqual(set(resolver), {"name", "source", "path", "status", "constraints"})
        self.assertEqual(resolver["source"], "agents/kotlin-build-resolver.md")
        self.assertIn("parent", resolver["constraints"])
        self.assertIn("read-only", resolver["constraints"])

    def test_review_request_contains_evidence_prompt_and_guidance(self):
        self.change("tools/harness/fixture.py", "# change\n")
        request = self.gate("review-start", "skerry-reviewer", "--focus", "architecture",
                            "--ecc-root", str(Path(self.cwd, ".git/ecc")))["data"]
        self.assertEqual(set(request), {"token", "reviewer", "snapshot", "at", "extra_reason",
                                        "prompt", "capabilities", "delta", "report_template"})
        self.assertEqual(request["prompt"], ".agents/reviewers/skerry-reviewer.md")
        self.assertTrue(Path(self.cwd, request["prompt"]).is_file())
        self.assertEqual(request["token"], request["report_template"]["token"])
        self.assertIn("tools/harness/fixture.py", request["snapshot"]["files"])
        self.assertIn("tools/harness/fixture.py", request["delta"])
        selected = request["capabilities"]
        self.assertIn("architecture", selected["focus"])
        self.assertTrue(all(i["status"] == "missing" for i in selected["skills"]))
        self.assertEqual(selected["specialists"], [])

    def test_plan_and_reviewers_expose_portable_guidance_and_review_debt(self):
        self.change("tools/harness/fixture.py", "# change\n")
        args = ("--focus", "architecture", "--ecc-root", str(Path(self.cwd, ".git/ecc")))
        guidance = self.gate("skill-plan", *args)["data"]
        plan = self.gate("plan", *args)["data"]
        self.assertEqual(set(plan), {"task", "stages", "capabilities"})
        self.assertEqual(plan["capabilities"], guidance)
        result = self.gate("reviewers", *args)
        reviewers = result["data"]
        self.assertEqual(set(reviewers), {"reviewers", "delta", "capabilities"})
        self.assertEqual(reviewers["reviewers"], [
            {"reviewer": "skerry-reviewer", "prompt": ".agents/reviewers/skerry-reviewer.md"},
        ])
        self.assertEqual(reviewers["delta"], {
            "skerry-reviewer": [".agents/reviewers/skerry-reviewer.md", "tools/harness/fixture.py"],
        })
        self.assertEqual(reviewers["capabilities"], guidance)
        self.assertIn("review:skerry-reviewer", result["next_actions"])

    def test_docs_only_change_has_no_automatic_ecc_work(self):
        self.change("docs/notes.md", "prose\n")
        self.assertEqual(self.selection()["skills"], [])
        self.assertEqual(self.selection()["specialists"], [])

    def test_invalid_focus_is_refused(self):
        self.change("README.md")
        with self.assertRaises(ValueError):
            self.selection(focus=("everything-at-max",))

    def test_terminal_recommends_read_only_performance_review(self):
        self.change("shared/src/commonMain/kotlin/terminal/Terminal.kt")
        selected = self.selection()
        self.assertIn("ecc:performance-optimizer", {s["name"] for s in selected["specialists"]})
        self.assertIn("ecc:security-review", self.names(selected))

    def test_multiple_cached_versions_require_explicit_selection(self):
        root = Path(self.cwd, ".git/codex")
        for version in ("1.0", "2.0"):
            (root / "plugins/cache/ecc/ecc" / version / "skills").mkdir(parents=True)
        with patch.dict("os.environ", {"CODEX_HOME": str(root), "ECC_PLUGIN_ROOT": ""}):
            self.assertIsNone(capabilities.plugin_root())
            selected = root / "plugins/cache/ecc/ecc/2.0"
            self.assertEqual(capabilities.plugin_root(selected), selected)
