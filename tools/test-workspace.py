"""Exercise the shared workspace tool against a disposable local origin."""
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


class WorkspaceTest(unittest.TestCase):
    name = "claude-263-engine"
    branch = "claude/263-engine"
    remove = ("remove", name, "--inactive")
    filename = "本地 配置.txt"

    def git(self, *args, cwd=None):
        return subprocess.check_output(["git", *args], cwd=cwd or self.main, encoding="utf-8").strip()

    def tool(self, *args, cwd=None, ok=True):
        script = Path(__file__).resolve().with_name("workspace.py")
        proc = subprocess.run([sys.executable, "-X", "utf8", script, *args], cwd=cwd or self.main,
                              capture_output=True, encoding="utf-8")
        self.assertEqual(proc.returncode == 0, ok, proc.stderr or proc.stdout)
        return proc.stdout if ok else proc.stderr

    def setUp(self):
        tmp = tempfile.TemporaryDirectory(prefix="工作区 test ")
        self.addCleanup(tmp.cleanup)
        self.main = Path(tmp.name) / "AutoVoice"
        self.main.mkdir()
        self.task = self.main.parent / "AutoVoice-worktrees" / self.name
        self.git("init", "-q", "-b", "dev")
        self.git("config", "user.name", "Workspace Test")
        self.git("config", "user.email", "workspace@example.invalid")
        self.git("config", "commit.gpgsign", "false")
        (self.main / ".gitignore").write_text("ignored.txt\n")
        (self.main / self.filename).write_text("base\n")
        self.git("add", ".gitignore", self.filename)
        self.git("commit", "-qm", "base")
        self.git("clone", "-q", "--bare", ".", "../origin.git")
        self.git("remote", "add", "origin", "../origin.git")
        self.tool("create", self.name, "--branch", self.branch)

    def assert_hidden_state_preserved(self, tag, *flags, edit=True):
        local = self.task / self.filename
        tip = self.git("rev-parse", self.branch)
        for flag in flags:
            self.git("update-index", flag, "--", self.filename, cwd=self.task)
        if edit:
            local.write_bytes(b"local edits\n")
        expected = local.read_bytes()
        self.assertEqual(self.git("status", "--porcelain", "--ignored", "-uall", cwd=self.task), "")
        index = self.git("ls-files", "-v", "-z", cwd=self.task)
        self.assertIn(f"{tag} {self.filename}", index.split("\0"))

        error = self.tool(*self.remove, ok=False)

        self.assertEqual(local.read_bytes(), expected)
        self.assertEqual(self.git("rev-parse", self.branch), tip)
        self.assertEqual(self.git("ls-files", "-v", "-z", cwd=self.task), index)
        self.assertIn("git ls-files -v", error)

    def test_remove_preserves_assume_unchanged_edit(self):
        self.assert_hidden_state_preserved("h", "--assume-unchanged")

    def test_remove_preserves_skip_worktree_edit(self):
        self.assert_hidden_state_preserved("S", "--skip-worktree")

    def test_remove_rejects_both_flags_even_without_edits(self):
        self.assert_hidden_state_preserved("s", "--assume-unchanged", "--skip-worktree", edit=False)

    def test_remove_preserves_visible_edit(self):
        local = self.task / self.filename
        local.write_bytes(b"visible edits\n")
        self.tool(*self.remove, ok=False)
        self.assertEqual(local.read_bytes(), b"visible edits\n")

    def test_lifecycle(self):
        self.tool("create", "../escape", "--branch", "escape", ok=False)
        self.assertIn(self.branch, self.tool("list", cwd=self.task))
        self.tool("create", self.name, "--branch", "other", ok=False)
        self.tool("remove", self.name, ok=False)
        self.tool(*self.remove, cwd=self.task, ok=False)
        for filename in ("ignored.txt", "untracked.txt"):
            local = self.task / filename
            local.write_text("local")
            self.tool(*self.remove, ok=False)
            self.assertEqual(local.read_text(), "local")
            local.unlink()
        self.git("worktree", "lock", str(self.task))
        self.tool(*self.remove, ok=False)
        self.git("worktree", "unlock", str(self.task))
        self.git("commit", "--allow-empty", "-qm", "feature", cwd=self.task)
        tip = self.git("rev-parse", self.branch)
        self.tool(*self.remove, ok=False)
        self.git("push", "-q", "origin", self.branch + ":dev")
        self.tool(*self.remove)
        self.assertFalse(self.task.exists())
        self.assertEqual(self.git("rev-parse", self.branch), tip)


if __name__ == "__main__":
    unittest.main()
