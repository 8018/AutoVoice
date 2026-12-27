"""Exercise the shared workspace tool against a disposable local origin."""
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


class WorkspaceTest(unittest.TestCase):
    def test_lifecycle(self):
        with tempfile.TemporaryDirectory(prefix="av test ") as tmp:
            main = Path(tmp) / "AutoVoice"
            main.mkdir()
            name = "claude-263-engine"
            branch = "claude/263-engine"
            task = main.parent / "AutoVoice-worktrees" / name
            script = Path(__file__).resolve().with_name("workspace.py")

            def git(*args, cwd=main):
                return subprocess.check_output(["git", *args], cwd=cwd, text=True).strip()

            def tool(*args, cwd=main, ok=True):
                proc = subprocess.run([sys.executable, script, *args], cwd=cwd,
                                      capture_output=True, text=True)
                self.assertEqual(proc.returncode == 0, ok, proc.stderr)
                return proc.stdout

            git("init", "-q", "-b", "dev")
            git("config", "user.name", "Workspace Test")
            git("config", "user.email", "workspace@example.invalid")
            git("config", "commit.gpgsign", "false")
            (main / ".gitignore").write_text("ignored.txt\n")
            git("add", ".gitignore")
            git("commit", "-qm", "base")
            git("clone", "-q", "--bare", ".", "../origin.git")
            git("remote", "add", "origin", "../origin.git")
            tool("create", "../escape", "--branch", branch, ok=False)
            tool("create", name, "--branch", branch)
            self.assertIn(branch, tool("list", cwd=task))
            tool("create", name, "--branch", "other", ok=False)
            remove = ("remove", name, "--inactive")
            tool("remove", name, ok=False)
            tool(*remove, cwd=task, ok=False)
            for filename in ("ignored.txt", "untracked.txt"):
                local = task / filename
                local.write_text("local")
                tool(*remove, ok=False)
                self.assertEqual(local.read_text(), "local")
                local.unlink()
            git("worktree", "lock", str(task))
            tool(*remove, ok=False)
            git("worktree", "unlock", str(task))
            git("commit", "--allow-empty", "-qm", "feature", cwd=task)
            tip = git("rev-parse", branch)
            tool(*remove, ok=False)
            git("push", "-q", "origin", branch + ":dev")
            tool(*remove)
            self.assertFalse(task.exists())
            self.assertEqual(git("rev-parse", branch), tip)


if __name__ == "__main__":
    unittest.main()
