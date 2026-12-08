"""Tests for ci/pictures: publishing the UI's pictures to the branch `pictures` and deleting a pull request's branch
`pictures-<its branch>`.

Run: python3 -m unittest ci.test_pictures  (from the repository root; ci/check guard runs it)

Each case runs ci/pictures against a bare repository in a temporary directory, which stands in for the repository on
GitHub, with git's system and user settings left out.
"""
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
SCRIPT = REPO / "ci" / "pictures"
TIMEOUT = 60
FRAME = "docs/ui/frame"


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


if __name__ == "__main__":
    unittest.main()
