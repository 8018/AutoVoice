"""Manage AutoVoice task worktrees with Git and the Python standard library."""
import argparse
from pathlib import Path
import re
import subprocess


def git(*args, cwd=None):
    return subprocess.check_output(
        ["git", "--no-optional-locks", *args], cwd=cwd, encoding="utf-8"
    ).rstrip("\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="action", required=True)
    sub.add_parser("list")
    for action in ("create", "remove"):
        cmd = sub.add_parser(action)
        cmd.add_argument("name", help="agent-task-purpose, e.g. claude-263-engine")
        if action == "create":
            cmd.add_argument("--branch", required=True)
        else:
            cmd.add_argument("--inactive", action="store_true", required=True,
                             help="Owner confirmed task finished and directory unused")
    args = parser.parse_args()
    if args.action == "list":
        print(git("worktree", "list"))
        return

    if not re.fullmatch(r"[a-z0-9]+(?:-[a-z0-9]+){2,}", args.name):
        parser.error("Expected agent-task-purpose in lowercase ASCII")
    common = Path(git("rev-parse", "--path-format=absolute", "--git-common-dir")).resolve()
    if common.name != ".git":
        parser.error("Expected a regular main checkout")
    root = common.parent.parent / "AutoVoice-worktrees"
    path = root / args.name
    if root.resolve() != root or path.resolve() != path or path == common.parent:
        parser.error("Unexpected workspace path or link")
    if args.action == "create":
        if path.exists():
            parser.error("Existing task directory. Check worktree list and reuse it.")
        git("check-ref-format", "--branch", args.branch)
        git("fetch", "origin", "refs/heads/dev:refs/remotes/origin/dev")
        git("worktree", "add", "--no-track", "-b", args.branch, str(path), "origin/dev")
        print(path)
        return

    if not (path / ".git").is_file() or Path.cwd().resolve().is_relative_to(path):
        parser.error("Run from another checkout and specify a linked worktree")
    if Path(git("rev-parse", "--path-format=absolute", "--git-common-dir", cwd=path)).resolve() != common:
        parser.error("Different repository")
    admin = Path(git("rev-parse", "--absolute-git-dir", cwd=path))
    if admin.resolve().parent != common / "worktrees" or any(
        (admin / item).exists() for item in (
            "locked", "index.lock", "MERGE_HEAD", "CHERRY_PICK_HEAD", "REVERT_HEAD",
            "rebase-merge", "rebase-apply", "sequencer", "BISECT_START",
        )
    ):
        parser.error("Unexpected worktree, locked or operation in progress")
    git("fetch", "origin", "refs/heads/dev:refs/remotes/origin/dev")
    git("merge-base", "--is-ancestor", "HEAD", "origin/dev", cwd=path)
    # Include previous tips from resets and rebases, even after reflog expiry of a branch.
    log = admin / "logs" / "HEAD"
    if log.exists():
        tips = {tip for line in log.read_bytes().splitlines()
                for tip in line.split()[:2] if tip.strip(b"0")}
        for tip in tips:
            if git("rev-list", "-1", tip.decode("ascii"), "--not", "--branches",
                   "--tags", "--remotes", "--glob=refs/archive/*"):
                parser.error("Preserve unreferenced worktree history before removal")
    # Status can be clean despite local edits. With -v, both flags together give 's'.
    for entry in git("ls-files", "-v", "-z", cwd=path).split("\0"):
        tag = entry[:1]
        if tag == "S" or tag.islower():
            parser.error(
                f"Index flag {tag} on {entry[2:]!r} may hide edits (assume-unchanged or skip-worktree). "
                f"Run git ls-files -v in {path} and review flagged files with the owner before removal."
            )
    if git("status", "--porcelain", "--ignored", "-uall", cwd=path):
        parser.error("Modified, untracked or ignored files present. Review and archive first.")
    git("worktree", "remove", str(path))
    print("Removed", path)


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as error:
        raise SystemExit(f"Git check or operation failed: {error}") from None
