"""Checks the working tree Maven receives inside the Linux container."""
import subprocess
import tarfile
import tempfile
import unittest
from pathlib import Path

from ci.maven_docker import container_access, snapshot


class MavenDockerTest(unittest.TestCase):
    def test_only_the_explicit_testcontainers_run_connects_to_the_desktop_engine(self):
        self.assertEqual([], container_access(None))
        flags = container_access(987)
        self.assertIn("--group-add=987", flags)
        self.assertIn("--env=TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal", flags)
        self.assertIn("--mount=type=bind,source=/var/run/docker.sock,target=/var/run/docker.sock", flags)

    def test_snapshot_preserves_edits_and_git_modes_without_staging_them(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            repo = root / "repo"
            repo.mkdir()

            def git(*args):
                return subprocess.check_output(["git", *args], cwd=repo)

            git("init", "--quiet")
            (repo / ".gitignore").write_text("private/\n")
            (repo / ".gitattributes").write_text("* text=auto eol=lf\n")
            (repo / "mvnw").write_bytes(b"old\n")
            git("add", ".")
            git("update-index", "--chmod=+x", "mvnw")
            (repo / "mvnw").write_bytes(b"edited\r\n")
            (repo / "New.java").write_text("class New {}\n")
            (repo / "private").mkdir()
            (repo / "private" / "settings.xml").write_text("local settings")
            before = git("ls-files", "--stage")

            archive = snapshot(repo, root)
            with tarfile.open(archive) as files:
                self.assertEqual(b"edited\n", files.extractfile("mvnw").read())
                self.assertEqual(0o111, files.getmember("mvnw").mode & 0o111)
                self.assertIn("New.java", files.getnames())
                self.assertNotIn("private/settings.xml", files.getnames())
                self.assertNotIn(".git/config", files.getnames())
            self.assertEqual(before, git("ls-files", "--stage"))


if __name__ == "__main__":
    unittest.main()
