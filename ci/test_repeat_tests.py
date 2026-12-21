"""Tests for ci/repeat_tests.py: which test classes of an area a change makes ci/check run again and again.

Run: python3 -m unittest ci.test_repeat_tests  (from the repository root; ci/check guard runs it)

Every case builds a small git repository in a temporary directory with a base commit, changes it, and runs the script
there as a program (`python3 <script> <area> <base commit>`), the way ci/check runs it.
"""
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "repeat_tests.py"
TIMEOUT = 120
ENGINE = "xslt/engine/src/test/java/dev/rail8/xslt/"


def test_class(name: str, body: str = "") -> str:
    return f"package dev.rail8.xslt;\n\nclass {name} {{\n    void t() {{\n        {body}\n    }}\n}}\n"


THREADS = "Thread.ofPlatform().start(() -> {}).join();"


class RepeatTestsTest(unittest.TestCase):

    def setUp(self):
        self.root = Path(tempfile.mkdtemp())
        self.env = {"PATH": os.environ.get("PATH", "/usr/bin:/bin"), "HOME": str(self.root), "GIT_CONFIG_NOSYSTEM": "1",
                    "GIT_AUTHOR_NAME": "t", "GIT_AUTHOR_EMAIL": "t@example.com",
                    "GIT_COMMITTER_NAME": "t", "GIT_COMMITTER_EMAIL": "t@example.com"}
        self.git("init", "-q", "-b", "main")
        self.write({ENGINE + "OldTest.java": test_class("OldTest", THREADS), ENGINE + "QuietTest.java": test_class("QuietTest"),
                    "xslt/README.md": "xslt\n"})
        self.commit("base")
        self.base = self.git("rev-parse", "HEAD").strip()

    def git(self, *args: str) -> str:
        return subprocess.run(["git", *args], cwd=self.root, check=True, capture_output=True, text=True, env=self.env,
                              timeout=TIMEOUT).stdout

    def write(self, files: dict[str, str]):
        for path, content in files.items():
            p = self.root / path
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text(content)

    def commit(self, message: str):
        self.git("add", "-A")
        self.git("commit", "-q", "--allow-empty", "-m", message)

    def select(self, area: str = "xslt") -> str:
        done = subprocess.run([sys.executable, str(SCRIPT), area, self.base], cwd=self.root, capture_output=True, text=True,
                              env=self.env, timeout=TIMEOUT)
        self.assertEqual(0, done.returncode, done.stderr)
        return done.stdout

    def test_no_change_selects_nothing(self):
        self.assertEqual("", self.select())

    def test_an_added_or_modified_class_that_starts_threads_is_selected_and_an_unchanged_one_is_not(self):
        self.write({ENGINE + "NewTest.java": test_class("NewTest", THREADS),
                    ENGINE + "QuietTest.java": test_class("QuietTest", "// now with " + THREADS)})
        self.commit("change")
        self.assertEqual("xslt/engine\tdev.rail8.xslt.NewTest dev.rail8.xslt.QuietTest\n", self.select())

    def test_uncommitted_and_untracked_classes_count(self):
        self.write({ENGINE + "OldTest.java": test_class("OldTest", THREADS + " // changed"),
                    ENGINE + "UntrackedTest.java": test_class("UntrackedTest", THREADS)})
        self.assertEqual("xslt/engine\tdev.rail8.xslt.OldTest dev.rail8.xslt.UntrackedTest\n", self.select())

    def test_each_way_of_starting_threads_qualifies(self):
        ways = ["new Thread(() -> {}).start();", "Thread.ofPlatform().start(r);", "Thread.ofVirtual().start(r);",
                "Thread.startVirtualThread(r);", "Thread.Builder b = null;", "Executors.newFixedThreadPool(2);",
                "ExecutorService pool = null;", "ForkJoinPool.commonPool().submit(r);", "CompletableFuture.runAsync(r);",
                "ThreadFactory f = null;", "StructuredTaskScope.open();", "list.parallelStream().count();",
                "IntStream.range(0, 9).parallel().sum();", "new Timer();"]
        for way in ways:
            with self.subTest(way):
                self.write({ENGINE + "WayTest.java": test_class("WayTest", way)})
                self.assertEqual("xslt/engine\tdev.rail8.xslt.WayTest\n", self.select())

    def test_a_class_that_only_reads_its_own_thread_does_not_qualify(self):
        self.write({ENGINE + "SelfTest.java": test_class("SelfTest", "Thread.currentThread().interrupt(); Thread.onSpinWait(); "
                                                                     "Thread.State s = Thread.State.NEW;")})
        self.assertEqual("", self.select())

    def test_only_the_areas_test_classes_by_surefires_names(self):
        self.write({ENGINE + "Caches.java": test_class("Caches", THREADS),
                    ENGINE + "SuiteIT.java": test_class("SuiteIT", THREADS),
                    "xslt/engine/src/main/java/dev/rail8/xslt/PoolTest.java": test_class("PoolTest", THREADS),
                    "jq/jq-core/src/test/java/dev/rail8/jq/PoolTest.java": test_class("PoolTest", THREADS),
                    ENGINE + "TestPool.java": test_class("TestPool", THREADS),
                    ENGINE + "PoolTests.java": test_class("PoolTests", THREADS),
                    ENGINE + "PoolTestCase.java": test_class("PoolTestCase", THREADS)})
        self.commit("change")
        self.assertEqual("xslt/engine\tdev.rail8.xslt.PoolTestCase dev.rail8.xslt.PoolTests dev.rail8.xslt.TestPool\n",
                         self.select())
        self.assertEqual("jq/jq-core\tdev.rail8.jq.PoolTest\n", self.select("jq"))

    def test_classes_are_grouped_by_module_in_order(self):
        self.write({"xslt/oracle/src/test/java/dev/rail8/xslt/oracle/BTest.java": test_class("BTest", THREADS),
                    ENGINE + "regex/ATest.java": test_class("ATest", THREADS),
                    ENGINE + "ZTest.java": test_class("ZTest", THREADS)})
        self.assertEqual("xslt/engine\tdev.rail8.xslt.ZTest dev.rail8.xslt.regex.ATest\n"
                         "xslt/oracle\tdev.rail8.xslt.oracle.BTest\n", self.select())

    def test_a_deleted_class_is_not_selected_and_a_renamed_one_is_by_its_new_name(self):
        self.git("mv", ENGINE + "OldTest.java", ENGINE + "RenamedTest.java")
        self.write({ENGINE + "RenamedTest.java": test_class("RenamedTest", THREADS)})
        self.commit("rename")
        self.assertEqual("xslt/engine\tdev.rail8.xslt.RenamedTest\n", self.select())
        self.git("rm", "-q", ENGINE + "RenamedTest.java")
        self.commit("delete")
        self.assertEqual("", self.select())

    def test_what_the_base_changed_after_the_branch_left_it_is_not_selected(self):
        self.git("checkout", "-q", "-b", "work")
        self.write({ENGINE + "MineTest.java": test_class("MineTest", THREADS)})
        self.commit("mine")
        self.git("checkout", "-q", "main")
        self.write({ENGINE + "TheirsTest.java": test_class("TheirsTest", THREADS),
                    ENGINE + "OldTest.java": test_class("OldTest", THREADS + " // changed on main")})
        self.commit("theirs")
        self.base = self.git("rev-parse", "HEAD").strip()
        self.git("checkout", "-q", "work")
        self.assertEqual("xslt/engine\tdev.rail8.xslt.MineTest\n", self.select())

    def test_a_base_git_does_not_know_is_an_error(self):
        self.base = "no-such-ref"
        done = subprocess.run([sys.executable, str(SCRIPT), "xslt", self.base], cwd=self.root, capture_output=True,
                              text=True, env=self.env, timeout=TIMEOUT)
        self.assertEqual(2, done.returncode)
        self.assertIn("repeat_tests: git merge-base", done.stderr)


if __name__ == "__main__":
    unittest.main()
