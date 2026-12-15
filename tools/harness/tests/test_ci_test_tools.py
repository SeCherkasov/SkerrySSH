"""CI should not need third-party package indexes to install Ubuntu test tools."""
import subprocess
import textwrap
import unittest

from support import ROOT


class TestCITestTools(unittest.TestCase):
    def test_only_ubuntu_sources_for_test_tools(self):
        workflow = (ROOT / ".github/workflows/ci.yml").read_text()
        step = workflow.split("      - name: Install test tools\n", 1)[1].split("\n      - ", 1)[0]
        script = textwrap.dedent(step.split("        run:", 1)[1].strip().removeprefix("|\n"))

        # Capture the expanded arguments without invoking sudo or reaching the network.
        result = subprocess.run(
            ["/bin/bash", "-ec", 'sudo() { echo "$*"; }\n' + script],
            env={"PATH": ""}, capture_output=True, text=True, timeout=5,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        commands = result.stdout.splitlines()
        self.assertEqual(len(commands), 2)
        for command, args in zip(commands, ("update", "install -y ffmpeg binutils")):
            self.assertTrue(command.startswith("apt-get ") and command.endswith(" " + args), command)
            self.assertIn("-o Dir::Etc::sourcelist=/etc/apt/sources.list.d/ubuntu.sources", command)
            self.assertIn("-o Dir::Etc::sourceparts=-", command)
