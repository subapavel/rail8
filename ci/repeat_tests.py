"""The test classes of an area that ci/check runs again and again in one JVM: those the change adds or modifies and that
start threads.

    python3 ci/repeat_tests.py <area> [<base>]

The change is the working tree, uncommitted and untracked files included, against the merge base of <base>
(origin/main by default) and HEAD. A class qualifies when its file is under <area>/<module>/src/test/java, its name is
one surefire runs by default (Test*, *Test, *Tests, *TestCase) and its text starts a thread: a Thread made or built, an
executor, a fork-join pool, a CompletableFuture, a parallel stream, a Timer or a StructuredTaskScope.

Prints one line for each module that has such classes: the module's folder, a tab, and the classes' names separated by
spaces, the modules and the classes in sorted order. Prints nothing when no class qualifies. Exit 0, or 2 on a usage or
git error.
"""
import re
import subprocess
import sys
from pathlib import Path

STARTS_THREADS = re.compile(
    r"\bnew Thread\b|\bThread\.(?:ofPlatform|ofVirtual|startVirtualThread|Builder)\b|\bExecutors?\b|\bExecutorService\b"
    r"|\bForkJoin|\bCompletableFuture\b|\bThreadFactory\b|\bStructuredTaskScope\b|\.parallelStream\(|\.parallel\(\)"
    r"|\bnew Timer\b")
TEST_NAME = re.compile(r"^(?:Test\w*|\w+Test|\w+Tests|\w+TestCase)\.java$")
TESTS = "/src/test/java/"


def git(*args: str) -> str:
    done = subprocess.run(["git", *args], capture_output=True, text=True)
    if done.returncode != 0:
        raise RuntimeError(f"git {' '.join(args)}: {done.stderr.strip()}")
    return done.stdout


def changed(base: str) -> set[str]:
    """The files the working tree adds or modifies against the merge base of `base` and HEAD, renamed ones by their new
    path."""
    since = git("merge-base", base, "HEAD").strip()
    files = git("diff", "--name-only", "-z", "--no-renames", "--diff-filter=AM", since).split("\0")
    files += git("ls-files", "-z", "--others", "--exclude-standard").split("\0")
    return {f for f in files if f}


def select(area: str, files: set[str]) -> dict[str, list[str]]:
    """The qualifying classes among `files`, by module folder."""
    out: dict[str, list[str]] = {}
    for path in sorted(files):
        if not path.startswith(area + "/") or TESTS not in path or not TEST_NAME.match(Path(path).name):
            continue
        if not STARTS_THREADS.search(Path(path).read_text(encoding="utf-8", errors="replace")):
            continue
        module, source = path.split(TESTS, 1)
        out.setdefault(module, []).append(source.removesuffix(".java").replace("/", "."))
    return out


def main(argv: list[str]) -> int:
    if len(argv) not in (1, 2):
        print(__doc__.strip().splitlines()[3].strip(), file=sys.stderr)
        return 2
    try:
        files = changed(argv[1] if len(argv) == 2 else "origin/main")
    except RuntimeError as e:
        print(f"repeat_tests: {e}", file=sys.stderr)
        return 2
    for module, classes in sorted(select(argv[0].rstrip("/"), files).items()):
        print(f"{module}\t{' '.join(classes)}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
