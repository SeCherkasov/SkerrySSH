"""Keep native Windows release builds on the compatible Visual Studio runner."""
import re
import unittest
from pathlib import Path


class TestWindowsRelease(unittest.TestCase):
    def test_windows_packaging_uses_visual_studio_2022_runner(self):
        workflow = Path(__file__).resolve().parents[3] / ".github/workflows/release.yml"
        job = workflow.read_text().split("  windows-desktop:\n", 1)[1]
        runner = re.search(r"^    runs-on: (.+)$", job, re.MULTILINE)
        self.assertEqual(runner.group(1), "windows-2022")
