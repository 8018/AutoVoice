"""Run protected-revision tests against candidate guards, ignoring candidate test files."""

import html
import os
from pathlib import Path
import subprocess
import sys
import tempfile


# Only the pinned, pre-runner revisions may use the original suite.
DEV = "d77e5c5c35bc4c2e51a294874acd61320ab2865c"
REVIEW_BASE = "691b00a16a78f2d0b7c1b6c44288aeb39274bd99"
MAIN = "87987096efa6db62af672a649bbbfb5968e50c0b"
CORE = ("tools/source-size", "tools/architecture-ratchet", "shared/verify-navigation-replay")
ADDED = ("tools/ci-architecture-gate", "tools/run-navigation-replay", "shared/verify-jacoco-coverage")


def git(*args):
    return subprocess.check_output(["git", *args])


def run(ref):
    base = git("rev-parse", "--verify", "--end-of-options", ref + "^{commit}").decode().strip()
    bootstrap = base in (DEV, REVIEW_BASE, MAIN)
    source = DEV if base == MAIN else base
    guards = CORE if bootstrap else CORE + ADDED
    extended = not bootstrap and base != "a0165bb62573674a4ecd8d63f626e8a15e1ff02d"
    if extended:
        guards += ("tools/android-package-graph",)
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        changes = git("diff", "--name-status", base, "HEAD", "--", ".github", ".githooks", "tools",
                      "shared", "**/*.gradle*", "**/*Test.*", "**/*Bytecode*.kt", "**/ContractCollections.java")
        rules = git("diff", "--no-ext-diff", base, "HEAD", "--", "shared/architecture/*.json")
        with open(summary, "a", encoding="utf8") as out:
            print("### Guard changes against", base, file=out)
            for diff in (changes, rules):
                print("<pre>" + html.escape(diff.decode("utf8", "replace")) + "</pre>", file=out)

    # Keep candidate code out of the protected tests and their input fixtures.
    with tempfile.TemporaryDirectory(prefix="av-protected-") as tmp:
        root = Path(tmp)
        for name in ("tools", "shared/architecture"):
            (root / name).mkdir(parents=True)
        for name in ("shared/architecture/module-graph.json", "shared/navigation-replay-cases.json"):
            (root / name).write_bytes(git("show", source + ":" + name))
        tests = []
        for guard in guards:
            path = guard + ".test.mjs"
            test = git("show", source + ":" + path)
            if bootstrap and guard == "tools/architecture-ratchet":
                # The old fixture predates R15. Supply its newly required input, preserving all assertions.
                anchor = b'  write("size-ratchet", size);'
                assert test.count(anchor) == 1
                test = test.replace(anchor, b'  write("module-graph", JSON.parse(fs.readFileSync('
                                    b'new URL("../shared/architecture/module-graph.json", import.meta.url))));\n' + anchor)
            (root / path).write_bytes(test)
            tests.append(str(root / path))
            for ext in (".mjs", ".py") if guard.endswith("jacoco-coverage") else (".mjs",):
                name = guard + ext
                (root / name).write_bytes(Path(name).read_bytes())
        if extended:
            # Read tests and fixtures from the parent, implementations from the candidate.
            for name in ("shared/architecture/shared-usage.json", "shared/architecture/android-package-cycles.json",
                         "tools/test-guard-evidence.py"):
                (root / name).write_bytes(git("show", source + ":" + name))
            (root / "tools/guard_evidence.py").write_bytes(Path("tools/guard_evidence.py").read_bytes())
            subprocess.run([sys.executable, "-E", "-s", "-B", "tools/test-guard-evidence.py", "-v"],
                           cwd=root, check=True)
        print("Protected self-tests from", source, *guards, flush=True)
        subprocess.run(["node", "--test", *tests], check=True)


if __name__ == "__main__":
    run(sys.argv[1])
