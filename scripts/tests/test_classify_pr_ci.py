from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


CLASSIFIER = Path(__file__).resolve().parents[1] / "classify-pr-ci.py"


class PrCiTierTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.repo = Path(directory.name) / "repo"
        self.repo.mkdir()
        self.git("init", "-q", "-b", "main")
        self.git("config", "user.name", "CI Tests")
        self.git("config", "user.email", "ci@example.invalid")
        self.git("config", "commit.gpgsign", "false")
        self.git("commit", "-qm", "base", "--allow-empty")

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.repo, text=True).strip()

    def write(self, name):
        path = self.repo / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("changed\n")

    def merge(self):
        base = self.git("rev-parse", "HEAD")
        self.git("switch", "-qc", "feature")
        self.git("add", "-A")
        self.git("commit", "-qm", "feature", "--allow-empty")
        head = self.git("rev-parse", "HEAD")
        self.git("switch", "-q", "main")
        self.git("merge", "-q", "--no-ff", "-m", "test merge", "feature")
        return base, head

    def tier(self, base, head, *, draft=True, checkout=None):
        return subprocess.check_output(
            [sys.executable, CLASSIFIER, base, head, str(draft).lower()],
            cwd=checkout or self.repo,
            text=True,
        ).strip()

    def test_docs_only_in_shallow_merge_checkout(self):
        self.write("README.md")
        self.write("docs/Notes on a device\nrevision.md")
        base, head = self.merge()
        checkout = self.repo.parent / "shallow"
        self.git("clone", "-q", "--depth=2", self.repo.as_uri(), str(checkout))
        self.assertEqual(self.tier(base, head, draft=False, checkout=checkout), "docs")

    def test_draft_sources_get_both_jvm_suites_until_ready(self):
        self.write("Common/src/mobile/java/Example.kt")
        self.write("Common/src/wear/res/values/strings.xml")
        self.write("docs/notes.md")
        base, head = self.merge()
        self.assertEqual(self.tier(base, head), "draft")
        self.assertEqual(self.tier(base, head, draft=False), "full")
        self.assertEqual(self.tier(head, base), "full")

    def test_workflow_changes_take_precedence_over_sources(self):
        self.write("Common/src/main/java/Example.java")
        self.write(".github/workflows/ci.yml")
        self.assertEqual(self.tier(*self.merge()), "full")

    def test_move_from_native_code_to_docs_uses_full_ci(self):
        source = "Common/src/main/cpp/example.cpp"
        self.write(source)
        self.git("add", source)
        self.git("commit", "-qm", "native source")
        (self.repo / source).rename(self.repo / "README.md")
        self.assertEqual(self.tier(*self.merge()), "full")

    def test_symlink_with_markdown_extension_uses_full_ci(self):
        (self.repo / "README.md").symlink_to("AGENTS.md")
        self.assertEqual(self.tier(*self.merge()), "full")

    def test_empty_diff_uses_full_ci(self):
        self.assertEqual(self.tier(*self.merge()), "full")


if __name__ == "__main__":
    unittest.main()
