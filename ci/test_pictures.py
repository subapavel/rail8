"""Tests for ci/pictures: publishing the UI's pictures to the branch `pictures`, deleting a pull request's branch
`pictures-<its branch>`, and the sweep that deletes those of closed pull requests.

Run: python3 -m unittest ci.test_pictures  (from the repository root; ci/check guard runs it)

Each case runs ci/pictures against a bare repository in a temporary directory, which stands in for the repository on
GitHub, with git's system and user settings left out. The sweep's cases put a stand-in for `gh` on the PATH, which
answers the one REST call the sweep makes from a table of pull requests by head branch and refuses any other call.
"""
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
SCRIPT = REPO / "ci" / "pictures"
TIMEOUT = 60
FRAME = "docs/ui/frame"
REPOSITORY = "acme/rail8"

# The stand-in for gh. pulls.json holds {"pulls": {head: [pull request, ...]}, "fail": [head, ...], "vanish": [head, ...]}:
# the pull requests GitHub lists for a head; the heads whose lookup fails; the heads whose branch pictures-<head> someone
# else deletes from the remote while the lookup runs. Every call is appended to gh.log, one JSON array per line.
FAKE_GH = r"""#!/usr/bin/env python3
import json, os, subprocess, sys
state = os.environ["FAKE_GH_DIR"]
with open(os.path.join(state, "gh.log"), "a") as log:
    log.write(json.dumps(sys.argv[1:]) + "\n")
table = json.load(open(os.path.join(state, "pulls.json")))
repository = os.environ["FAKE_GH_REPOSITORY"]
owner = repository.split("/")[0]
args = sys.argv[1:]
head = args[7][len("head=" + owner + ":"):] if len(args) == 10 else None
expected = ["api", "-X", "GET", f"repos/{repository}/pulls", "-f", "state=all", "-f", f"head={owner}:{head}", "-f", "per_page=100"]
if args != expected:
    sys.exit("fake gh: unexpected call " + json.dumps(args))
if head in table.get("fail", []):
    sys.exit("fake gh: HTTP 502")
if head in table.get("vanish", []):
    subprocess.run(["git", "--git-dir", os.environ["FAKE_GH_REMOTE"], "update-ref", "-d", "refs/heads/pictures-" + head], check=True)
print(json.dumps(table["pulls"].get(head, [])))
"""


class PicturesTest(unittest.TestCase):

    def setUp(self):
        self.dir = Path(tempfile.mkdtemp())
        self.env = {"PATH": os.environ.get("PATH", "/usr/bin:/bin"), "HOME": str(self.dir), "GIT_CONFIG_NOSYSTEM": "1"}
        self.remote = self.dir / "remote.git"
        self.git("init", "-q", "--bare", "-b", "main", str(self.remote))
        # main, and the branches a pull request and the owner may have, all on one commit
        seed = self.dir / "seed"
        self.git("init", "-q", "-b", "main", str(seed))
        (seed / "a.txt").write_text("a\n")
        self.git("-C", str(seed), "add", "a.txt")
        self.git("-C", str(seed), "-c", "user.name=Someone", "-c", "user.email=someone@example.invalid", "commit", "-q", "-m", "a")
        for branch in ("main", "pictures-next", "pictures-foo-1", "other"):
            self.git("-C", str(seed), "push", "-q", str(self.remote), f"HEAD:refs/heads/{branch}")

    def git(self, *args: str) -> str:
        return subprocess.run(["git", *args], env=self.env, check=True, capture_output=True, text=True, timeout=TIMEOUT).stdout

    def remote_git(self, *args: str) -> str:
        return self.git("--git-dir", str(self.remote), *args)

    def run_script(self, *args: str) -> subprocess.CompletedProcess:
        return subprocess.run([str(SCRIPT), *args], env=self.env, capture_output=True, text=True, timeout=TIMEOUT)

    def branches(self) -> set[str]:
        return set(self.remote_git("for-each-ref", "--format=%(refname:short)", "refs/heads").split())

    def taken(self, name: str, files: dict[str, str]) -> Path:
        """A folder of taken pictures: each file name relative to it, with its content."""
        folder = self.dir / name
        for file, content in files.items():
            (folder / file).parent.mkdir(parents=True, exist_ok=True)
            (folder / file).write_text(content)
        return folder

    def files(self, ref: str) -> dict[str, str]:
        names = self.remote_git("ls-tree", "-r", "--name-only", ref).split()
        return {name: self.remote_git("show", f"{ref}:{name}") for name in names}

    def publish(self, folder: Path):
        result = self.run_script("publish", str(self.remote), str(folder))
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_publish_makes_one_commit_without_parent_holding_the_pictures_and_the_readme(self):
        self.publish(self.taken("first", {"home-light.png": "1", "pro/workplace-light.png": "p1"}))

        self.assertEqual(self.remote_git("rev-list", "--count", "pictures").strip(), "1")
        files = self.files("pictures")
        self.assertEqual(set(files), {"README.md", f"{FRAME}/home-light.png", f"{FRAME}/pro/workplace-light.png"})
        self.assertIn("pictures", files["README.md"])

    def test_publish_writes_the_branch_over_and_drops_pictures_no_longer_taken(self):
        self.publish(self.taken("first", {"home-light.png": "1", "gone-light.png": "x", "pro/workplace-light.png": "p1"}))
        first = self.remote_git("rev-parse", "pictures").strip()

        self.publish(self.taken("second", {"home-light.png": "2", "pro/workplace-light.png": "p2"}))

        self.assertNotEqual(self.remote_git("rev-parse", "pictures").strip(), first)
        self.assertEqual(self.remote_git("rev-list", "--count", "pictures").strip(), "1")
        files = self.files("pictures")
        self.assertEqual(set(files), {"README.md", f"{FRAME}/home-light.png", f"{FRAME}/pro/workplace-light.png"})
        self.assertEqual(files[f"{FRAME}/home-light.png"], "2")
        self.assertEqual(files[f"{FRAME}/pro/workplace-light.png"], "p2")

    def test_publish_without_pro_carries_the_last_pro_over(self):
        self.publish(self.taken("first", {"home-light.png": "1", "pro/workplace-light.png": "p1"}))

        self.publish(self.taken("second", {"home-light.png": "2"}))

        files = self.files("pictures")
        self.assertEqual(files[f"{FRAME}/home-light.png"], "2")
        self.assertEqual(files[f"{FRAME}/pro/workplace-light.png"], "p1")
        self.assertEqual(self.remote_git("rev-list", "--count", "pictures").strip(), "1")

    def test_first_publish_without_pro_and_without_a_branch_publishes_the_pictures_alone(self):
        self.publish(self.taken("first", {"home-light.png": "1"}))

        self.assertEqual(set(self.files("pictures")), {"README.md", f"{FRAME}/home-light.png"})

    def test_publish_of_a_folder_without_pictures_is_refused_and_leaves_the_branch(self):
        self.publish(self.taken("first", {"home-light.png": "1"}))
        before = self.remote_git("rev-parse", "pictures").strip()

        result = self.run_script("publish", str(self.remote), str(self.taken("empty", {"pro/workplace-light.png": "p"})))

        self.assertEqual(result.returncode, 1)
        self.assertEqual(self.remote_git("rev-parse", "pictures").strip(), before)

    def test_publish_without_pro_stops_when_the_branch_cannot_be_read(self):
        result = self.run_script("publish", str(self.dir / "unreachable.git"), str(self.taken("first", {"home-light.png": "1"})))

        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("could not read the branch pictures", result.stderr)

    def test_publish_leaves_every_other_branch(self):
        self.publish(self.taken("first", {"home-light.png": "1"}))

        self.assertEqual(self.branches(), {"main", "pictures", "pictures-next", "pictures-foo-1", "other"})

    def test_delete_removes_a_pull_requests_pictures_branch(self):
        result = self.run_script("delete", str(self.remote), "pictures-foo-1")

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn("pictures-foo-1", self.branches())
        self.assertIn("pictures-next", self.branches())

    def test_delete_of_a_missing_pictures_branch_passes_and_changes_nothing(self):
        before = self.branches()

        result = self.run_script("delete", str(self.remote), "pictures-never-pushed")

        self.assertEqual(result.returncode, 0, result.stderr)
        # a local remote takes a delete of a missing branch silently, GitHub refuses it: the script must not send one
        self.assertIn("nothing to delete", result.stdout)
        self.assertEqual(self.branches(), before)

    def test_delete_refuses_every_name_that_is_not_pictures_dash_a_branch(self):
        self.publish(self.taken("first", {"home-light.png": "1"}))
        before = self.branches()
        for name in ("pictures", "main", "other", "pictures-", "pictures/../main", "pictures-../main", "refs/heads/main",
                     "xpictures-foo", "pictures-foo bar", "pictures-a:refs/heads/main", "--delete", ""):
            with self.subTest(name=name):
                result = self.run_script("delete", str(self.remote), name)
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                self.assertIn("refused", result.stderr)
                self.assertEqual(self.branches(), before)



def pull(number: int, state: str, head: str, repository: str = REPOSITORY) -> dict:
    """A pull request as the REST API lists it, with the fields the sweep reads."""
    return {"number": number, "state": state, "head": {"ref": head, "repo": {"full_name": repository}}}


class SweepTest(unittest.TestCase):

    def setUp(self):
        self.dir = Path(tempfile.mkdtemp())
        self.remote = self.dir / "remote.git"
        bin_dir = self.dir / "bin"
        bin_dir.mkdir()
        (bin_dir / "gh").write_text(FAKE_GH)
        (bin_dir / "gh").chmod(0o755)
        self.env = {"PATH": f"{bin_dir}:{os.environ.get('PATH', '/usr/bin:/bin')}", "HOME": str(self.dir),
                    "GIT_CONFIG_NOSYSTEM": "1", "FAKE_GH_DIR": str(self.dir), "FAKE_GH_REPOSITORY": REPOSITORY,
                    "FAKE_GH_REMOTE": str(self.remote)}
        self.git("init", "-q", "--bare", "-b", "main", str(self.remote))
        # as GitHub does, the remote refuses to delete a branch it does not have
        hook = self.remote / "hooks" / "pre-receive"
        hook.write_text('#!/bin/sh\nz=0000000000000000000000000000000000000000\n'
                        'while read old new ref; do if [ "$old" = $z ] && [ "$new" = $z ]; then\n'
                        '  echo "remote ref does not exist: $ref" >&2; exit 1; fi; done\n')
        hook.chmod(0o755)
        self.seed = self.dir / "seed"
        self.git("init", "-q", "-b", "main", str(self.seed))
        self.git("-C", str(self.seed), "-c", "user.name=Someone", "-c", "user.email=someone@example.invalid",
                 "commit", "-q", "--allow-empty", "-m", "a")

    def git(self, *args: str) -> str:
        return subprocess.run(["git", *args], env=self.env, check=True, capture_output=True, text=True, timeout=TIMEOUT).stdout

    def given(self, branches: list[str], pulls: dict[str, list[dict]], fail=(), vanish=()):
        for branch in branches:
            self.git("-C", str(self.seed), "push", "-q", str(self.remote), f"HEAD:refs/heads/{branch}")
        (self.dir / "pulls.json").write_text(json.dumps({"pulls": pulls, "fail": list(fail), "vanish": list(vanish)}))

    def sweep(self, *extra: str) -> subprocess.CompletedProcess:
        """Runs the sweep in a git checkout, as the workflow does: git push needs one."""
        return subprocess.run([str(SCRIPT), "sweep", str(self.remote), REPOSITORY, *extra], env=self.env, cwd=self.seed,
                              capture_output=True, text=True, timeout=TIMEOUT)

    def branches(self) -> set[str]:
        return set(self.git("--git-dir", str(self.remote), "for-each-ref", "--format=%(refname:lstrip=2)", "refs/heads").splitlines())

    def asked(self) -> list[list[str]]:
        log = self.dir / "gh.log"
        return [json.loads(line) for line in log.read_text().splitlines()] if log.exists() else []

    def test_the_branch_of_a_closed_pull_request_goes(self):
        self.given(["main", "pictures-claude/foo-1", "pictures-bar"],
                   {"claude/foo-1": [pull(7, "closed", "claude/foo-1")], "bar": [pull(8, "closed", "bar")]})

        result = self.sweep()

        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(self.branches(), {"main"})
        self.assertIn("deleted pictures-claude/foo-1", result.stdout)
        self.assertIn(["api", "-X", "GET", "repos/acme/rail8/pulls", "-f", "state=all", "-f", "head=acme:claude/foo-1",
                       "-f", "per_page=100"], self.asked())

    def test_the_branch_of_an_open_pull_request_stays_even_beside_a_closed_one(self):
        self.given(["pictures-open", "pictures-reused"],
                   {"open": [pull(9, "open", "open")],
                    "reused": [pull(12, "open", "reused"), pull(3, "closed", "reused")]})

        result = self.sweep()

        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(self.branches(), {"pictures-open", "pictures-reused"})
        self.assertIn("left pictures-open: pull request open #9", result.stdout)

    def test_pictures_and_every_branch_outside_the_shape_stay_and_are_never_looked_up(self):
        self.given(["main", "pictures", "other", "xpictures-foo", "pictures-foo"],
                   {head: [pull(1, "closed", head)] for head in ("main", "", "other", "xpictures-foo", "foo")})

        result = self.sweep()

        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(self.branches(), {"main", "pictures", "other", "xpictures-foo"})
        self.assertEqual([call[7] for call in self.asked()], ["head=acme:foo"])

    def test_a_branch_without_a_pull_request_stays(self):
        self.given(["pictures-foo-2"], {})

        result = self.sweep()

        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(self.branches(), {"pictures-foo-2"})
        self.assertIn("left pictures-foo-2: no pull request", result.stdout)

    def test_a_pull_request_from_another_head_or_a_fork_does_not_count(self):
        # GitHub ignores a head filter it cannot read and lists other pull requests: only an exact head counts
        self.given(["pictures-foo"], {"foo": [pull(4, "closed", "foo-2"), pull(5, "closed", "foo", "fork/rail8")]})

        result = self.sweep()

        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(self.branches(), {"pictures-foo"})

    def test_a_full_page_is_not_trusted_and_fails_the_run(self):
        # a hundred pull requests for one head means the filter was not applied: the answer may lie on a later page
        self.given(["pictures-foo"], {"foo": [pull(n, "closed", "foo") for n in range(1, 101)]})

        result = self.sweep()

        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertEqual(self.branches(), {"pictures-foo"})

    def test_a_failed_lookup_leaves_its_branch_sweeps_the_others_and_fails_the_run(self):
        self.given(["pictures-a", "pictures-b", "pictures-c"],
                   {"a": [pull(1, "closed", "a")], "b": [pull(2, "closed", "b")], "c": [pull(3, "closed", "c")]}, fail=["b"])

        result = self.sweep()

        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertEqual(self.branches(), {"pictures-b"})
        self.assertIn("pictures-b", result.stderr)

    def test_a_branch_that_disappears_between_the_listing_and_the_delete_does_not_fail_the_run(self):
        self.given(["pictures-a", "pictures-gone", "pictures-z"],
                   {"a": [pull(1, "closed", "a")], "gone": [pull(2, "closed", "gone")], "z": [pull(3, "closed", "z")]},
                   vanish=["gone"])

        result = self.sweep()

        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(self.branches(), set())
        self.assertIn("no branch pictures-gone, nothing to delete", result.stdout)

    def test_a_branch_name_never_reaches_a_shell(self):
        head = "a$(touch${IFS}pwned)`touch${IFS}pwned`;touch${IFS}pwned"
        self.given([f"pictures-{head}"], {head: [pull(1, "closed", head)]})

        result = self.sweep()

        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(self.branches(), set())
        self.assertEqual(list(self.dir.rglob("pwned")), [])

    def test_a_dry_run_lists_what_it_would_delete_and_deletes_nothing(self):
        self.given(["pictures-a", "pictures-b"], {"a": [pull(1, "closed", "a")], "b": [pull(2, "open", "b")]})

        result = self.sweep("--dry-run")

        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(self.branches(), {"pictures-a", "pictures-b"})
        self.assertIn("would delete pictures-a: pull request closed #1", result.stdout)
        self.assertIn("left pictures-b: pull request open #2", result.stdout)


if __name__ == "__main__":
    unittest.main()
