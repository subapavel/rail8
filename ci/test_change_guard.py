"""Tests for ci/change_guard.py: references in comments, hard-coded colours and texts written in place on the lines a
change adds, and keys that English does not have.

Run: python3 -m unittest ci.test_change_guard  (from the repository root; also run by the CI build job)

Every case builds a small git repository in a temporary directory with a base commit and a change commit, and
runs the guard there as a program (`python3 <guard> --base <base commit>`), the way CI runs it.
"""
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

GUARD = Path(__file__).resolve().parent / "change_guard.py"
TIMEOUT = 120


class Repo:
    """A temporary git repository with a base commit; `change` writes files and commits them on top."""

    def __init__(self, root: Path, base_files: dict[str, str]):
        self.root = root
        self.env = {"PATH": os.environ.get("PATH", "/usr/bin:/bin"), "HOME": str(root), "GIT_CONFIG_NOSYSTEM": "1",
                    "GIT_AUTHOR_NAME": "t", "GIT_AUTHOR_EMAIL": "t@example.com",
                    "GIT_COMMITTER_NAME": "t", "GIT_COMMITTER_EMAIL": "t@example.com"}
        self.git("init", "-q")
        self.write(base_files)
        self.git("commit", "-q", "--allow-empty", "-m", "base")
        self.base = self.git("rev-parse", "HEAD").strip()

    def git(self, *args: str) -> str:
        return subprocess.run(["git", *args], cwd=self.root, check=True, capture_output=True, text=True,
                              env=self.env, timeout=TIMEOUT).stdout

    def write(self, files: dict[str, str]) -> None:
        for path, content in files.items():
            p = self.root / path
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text(content, encoding="utf-8")
            self.git("add", "--", path)

    def change(self, files: dict[str, str]) -> None:
        self.write(files)
        self.git("commit", "-q", "-m", "change")

    def run(self, *extra: str) -> tuple[int, list[str]]:
        done = subprocess.run([sys.executable, str(GUARD), "--base", self.base, *extra], cwd=self.root,
                              capture_output=True, text=True, env=self.env, timeout=TIMEOUT)
        out = done.stdout + done.stderr
        assert "Traceback" not in out, out
        return done.returncode, [line for line in out.splitlines() if line.strip()]


class ChangeGuardTest(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()

    def tearDown(self):
        self.tmp.cleanup()

    def repo(self, base_files: dict[str, str] | None = None) -> Repo:
        return Repo(Path(self.tmp.name), base_files or {})

    def findings(self, repo: Repo, count: int) -> list[str]:
        code, lines = repo.run()
        self.assertEqual(1, code, "\n".join(lines))
        self.assertEqual(count + 1, len(lines), "\n".join(lines))
        self.assertEqual(f"change guard: {count} finding(s)", lines[-1])
        return lines[:-1]

    def assertClean(self, repo: Repo) -> None:
        code, lines = repo.run()
        self.assertEqual(0, code, "\n".join(lines))
        self.assertEqual(1, len(lines), "\n".join(lines))
        self.assertTrue(lines[0].startswith("change guard: clean"), lines[0])

    # references in comments ------------------------------------------------------------------

    def test_every_reference_form_in_a_java_comment_is_a_finding_with_file_and_line(self):
        repo = self.repo()
        repo.change({"platform/core/A.java": "\n".join([
            "package a;",
            "/** Retries the call (D-164). */",
            "class A {",
            "  // see F-55 and FIX-268",
            "  /* MAP-12b, BRAND-3, OPS-2 */",
            "  int x; // P0-10 ISSUE-9",
            "  /**",
            "   * ADR-0019 and #123",
            "   */",
            "}",
        ]) + "\n"})
        self.assertEqual([
            "platform/core/A.java:2: a reference in a comment (D-164): say what the code does and why instead",
            "platform/core/A.java:4: a reference in a comment (F-55, FIX-268): say what the code does and why instead",
            "platform/core/A.java:5: a reference in a comment (MAP-12b, BRAND-3, OPS-2): "
            "say what the code does and why instead",
            "platform/core/A.java:6: a reference in a comment (P0-10, ISSUE-9): say what the code does and why instead",
            "platform/core/A.java:8: a reference in a comment (ADR-0019, #123): say what the code does and why instead",
        ], self.findings(repo, 5))

    def test_a_reference_ending_in_an_upper_case_letter_is_a_finding(self):
        repo = self.repo()
        repo.change({"platform/core/A.java": "package a;\n// splits the queue (P2-02D, MAP-7B)\nclass A {}\n"})
        self.assertEqual(["platform/core/A.java:2: a reference in a comment (P2-02D, MAP-7B): "
                          "say what the code does and why instead"], self.findings(repo, 1))

    def test_only_added_and_modified_lines_are_checked(self):
        old = "package a;\n// old D-1\nclass A {\n  // kept FIX-2\n  int y;\n}\n"
        repo = self.repo({"mapping/engine/A.java": old})
        repo.change({"mapping/engine/A.java": old.replace("int y;", "int y; // new D-3")})
        self.assertEqual(["mapping/engine/A.java:5: a reference in a comment (D-3): "
                          "say what the code does and why instead"], self.findings(repo, 1))

    def test_a_line_continuation_in_a_text_block_keeps_the_line_numbers(self):
        old = 'package a;\nclass A {\n  String t = """\n      a \\\n      b""";\n  // kept D-1\n  int y;\n}\n'
        repo = self.repo({"mapping/engine/A.java": old})
        repo.change({"mapping/engine/A.java": old.replace("int y;", "int y; // new D-3")})
        self.assertEqual(["mapping/engine/A.java:7: a reference in a comment (D-3): "
                          "say what the code does and why instead"], self.findings(repo, 1))

    def test_comments_in_java_of_the_jq_engine_are_checked(self):
        repo = self.repo()
        repo.change({"jq/jq-core/src/main/java/A.java": "package a;\n// a compiled filter (ADR-0016, #108)\nclass A {}\n"})
        self.assertEqual(["jq/jq-core/src/main/java/A.java:2: a reference in a comment (ADR-0016, #108): "
                          "say what the code does and why instead"], self.findings(repo, 1))

    def test_in_a_cleaned_folder_every_comment_of_every_file_is_checked(self):
        untouched = "package a;\n// kept D-1\nclass A {}\n"
        touched = "package b;\n/** old FIX-2 */\nclass B {\n  int y;\n}\n"
        other = "package c;\n// old D-4\nclass C {\n  int y;\n}\n"
        repo = self.repo({"platform/api/src/main/java/A.java": untouched,
                          "platform/core/src/main/java/B.java": touched,
                          "platform/core/src/test/java/C.java": other,
                          "mapping/engine/oracle/src/test/java/C.java": other})
        repo.change({"platform/core/src/main/java/B.java": touched.replace("int y;", "int y; // new D-3"),
                     "platform/core/src/test/java/C.java": other.replace("int y;", "int z;"),
                     "mapping/engine/oracle/src/test/java/C.java": other.replace("int y;", "int z;")})
        self.assertEqual([
            "platform/api/src/main/java/A.java:2: a reference in a comment (D-1): say what the code does and why instead",
            "platform/core/src/main/java/B.java:2: a reference in a comment (FIX-2): "
            "say what the code does and why instead",
            "platform/core/src/main/java/B.java:4: a reference in a comment (D-3): "
            "say what the code does and why instead",
        ], self.findings(repo, 3))

    def test_a_clean_cleaned_folder_is_reported_in_the_count(self):
        repo = self.repo({"platform/api/src/main/java/A.java": "package a;\n// the entry point\nclass A {}\n"})
        repo.change({"docs/a.md": "text\n"})
        code, lines = repo.run()
        self.assertEqual(0, code, "\n".join(lines))
        self.assertEqual(["change guard: clean, 1 changed files and 1 files of cleaned folders checked"], lines)

    def test_a_reference_outside_a_comment_or_a_standard_name_is_not_a_finding(self):
        repo = self.repo()
        repo.change({
            "platform/core/A.java": "\n".join([
                "class A {",
                '  String s = "D-164 // F-55 #12";',
                '  String t = """',
                "      /* FIX-268 */",
                '      """;',
                "  char c = '/'; // UTF-8, SHA-256, ISO-8859-1 and RFC-9110; issue tracker id PO-200001",
                "  // {@link B#run} and the entity &#123;",
                "}",
            ]) + "\n",
            "docs/notes.md": "D-164 in a document\n",
            "bench/B.java": "// D-164 outside platform/, mapping/ and jq/\n",
        })
        self.assertClean(repo)

    def test_comments_in_typescript_and_css_of_the_ui_are_checked(self):
        repo = self.repo()
        repo.change({
            "ui/src/a.tsx": "\n".join([
                "// the tree (D-12)",
                "const re = /#1/; const u = 'x // #2';",
                "export const A = () => <div>{/* MAP-7 */}</div>;",
                "const d = a / b; // #44",
            ]) + "\n",
            "ui/src/a.css": "/* spacing of the rows (#157) */\n.a { margin: 0; }\n",
        })
        self.assertEqual([
            "ui/src/a.css:1: a reference in a comment (#157): say what the code does and why instead",
            "ui/src/a.tsx:1: a reference in a comment (D-12): say what the code does and why instead",
            "ui/src/a.tsx:3: a reference in a comment (MAP-7): say what the code does and why instead",
            "ui/src/a.tsx:4: a reference in a comment (#44): say what the code does and why instead",
        ], self.findings(repo, 4))

    def test_hash_comments_in_shell_yaml_and_python_are_checked_anywhere(self):
        repo = self.repo()
        repo.change({
            "jq/scripts/check.sh": "\n".join([
                "#!/usr/bin/env bash",
                "# Fails when a test is not run by the workflow (#42).",
                'echo "$# args, ${#list[@]} items, # D-1 in a string"; x=a#B-2',
                "run  # MAP-7",
            ]) + "\n",
            ".github/workflows/ci.yml": "\n".join([
                "# the nightly reports (D-164)",
                "on: push",
                "env:",
                "  URL: https://example.com/a#12",
                "  NOTE: '# FIX-3 in a quoted value'",
            ]) + "\n",
            "ci/x.py": "\n".join([
                '"""The guard: a `#` followed by a number, such as #123, is a reference."""',
                "x = '#4'  # ADR-0019",
                "'''",
                "  # D-5 inside a text block",
                "'''",
            ]) + "\n",
        })
        self.assertEqual([
            ".github/workflows/ci.yml:1: a reference in a comment (D-164): say what the code does and why instead",
            "ci/x.py:2: a reference in a comment (ADR-0019): say what the code does and why instead",
            "jq/scripts/check.sh:2: a reference in a comment (#42): say what the code does and why instead",
            "jq/scripts/check.sh:4: a reference in a comment (MAP-7): say what the code does and why instead",
        ], self.findings(repo, 4))

    # hard-coded colours ----------------------------------------------------------------------

    def test_hard_coded_colours_in_css_are_findings(self):
        repo = self.repo()
        repo.change({"ui/src/a.css": "\n".join([
            ".a {",
            "  border: 1px solid #c2cbd4;",
            "  color: rgb(0 0 0);",
            "  background: hsla(0, 0%, 100%, 0.5);",
            "  outline-color: white;",
            "  color: var(--ant-color-text);",
            "  background: var(--ant-color-bg-container);",
            "  border-color: transparent currentColor;",
            "}",
            ".red:hover, #root { color: inherit; }",
            "/* #fff in a comment is not a colour */",
        ]) + "\n"})
        self.assertEqual([
            "ui/src/a.css:2: a hard-coded colour (#c2cbd4): use an Ant Design token, "
            "var(--ant-...)",
            "ui/src/a.css:3: a hard-coded colour (rgb()): use an Ant Design token, "
            "var(--ant-...)",
            "ui/src/a.css:4: a hard-coded colour (hsla()): use an Ant Design token, "
            "var(--ant-...)",
            "ui/src/a.css:5: a hard-coded colour (white): use an Ant Design token, "
            "var(--ant-...)",
        ], self.findings(repo, 4))

    def test_hard_coded_colours_in_tsx_strings_are_findings(self):
        repo = self.repo()
        repo.change({"ui/src/a.tsx": "\n".join([
            "const EDGE = '#567187';",
            "const s = { stroke: on ? 'rgba(0,0,0,.5)' : EDGE, color: 'red' };",
            "const t = <svg><path fill=\"white\" /></svg>;",
            "const l = <Label color=\"grey\">grey</Label>; // untranslated: the colour's name as data",
            "const v = { color: 'var(--ant-color-primary)' };",
            "const name = 'red';",
            "const ok = `${'#/definitions'}`;",
        ]) + "\n"})
        self.assertEqual([
            "ui/src/a.tsx:1: a hard-coded colour (#567187): use an Ant Design token, "
            "var(--ant-...)",
            "ui/src/a.tsx:2: a hard-coded colour (rgba(), red): use an Ant Design token, "
            "var(--ant-...)",
            "ui/src/a.tsx:3: a hard-coded colour (white): use an Ant Design token, "
            "var(--ant-...)",
        ], self.findings(repo, 3))

    def test_colours_in_the_site_tests_and_generated_code_are_not_findings(self):
        repo = self.repo()
        repo.change({
            "site/style.css": ":root { --bg: #ffffff; }\n",
            "ui/src/a.test.tsx": "expect(x).toHaveStyle('color: rgb(0, 0, 0)');\n",
            "ui/e2e/a.ts": "const c = '#000000';\n",
            "ui/src/mapping/generated/api.ts": "const c = '#000';\n",
            "platform/A.java": 'class A { String c = "#ffffff"; }\n',
        })
        self.assertClean(repo)

    def test_the_brand_seeds_are_written_in_their_own_file_only(self):
        repo = self.repo()
        repo.change({
            "ui/src/brand.ts": "export const BRAND_BLUE = '#0066cc';\n",
            "ui/src/theme.tsx": "const token = { colorPrimary: '#0066cc' };\n",
            "ui/src/brand.css": ".mark { color: #0066cc; }\n",
        })
        self.assertEqual([
            "ui/src/brand.css:1: a hard-coded colour (#0066cc): use an Ant Design token, var(--ant-...)",
            "ui/src/theme.tsx:1: a hard-coded colour (#0066cc): use an Ant Design token, var(--ant-...)",
        ], self.findings(repo, 2))

    # texts of the UI ---------------------------------------------------------------------------

    ENGLISH = {"ui/locales/en/a.json": '{\n  "a.ok": "OK",\n  "a.saved": "{name} is saved"\n}\n'}

    def test_a_text_written_in_place_on_a_changed_ui_line_is_a_finding(self):
        repo = self.repo({**self.ENGLISH, "ui/src/a.tsx": "const old = <p>Written before the change</p>;\n"})
        repo.change({"ui/src/a.tsx": "\n".join([
            "const old = <p>Written before the change</p>;",
            "const a = <Button>Save all</Button>;",
            "const b = <Alert title=\"The users could not be read\" />;",
            "notification.success({ title: 'Saved' });",
            "const c = <Button>{t('a.ok')}</Button>;",
            "notification.success({ title: t('a.saved', { name }) });",
            "const id = 'rail8-new-user-name';",
            "const d = { title: 'Administrator' }; // untranslated: a role's name is a term",
            "const e = <Typography.Text>{created.name} is a technical account: it has no password.</Typography.Text>;",
            "const f = <h1>{title} cannot open</h1>;",
            "const g = <Typography.Text type=\"secondary\">A role holds from the user's next request on.</Typography.Text>;",
            "const h = { Blocked: { text: 'Blocked' } };",
            "      Cancel",
            "    } else {",
            "  } satisfies Record<string, Tag>;",
            "<p>The file's settings are shown as they are; Edit needs the description.</p>",
            "const i = [{ label: `Delete ${target.label}`, danger: true, icon: <DeleteOutlined aria-hidden /> }];",
            "const j = <p>{count} files are new; the rest stay.</p>;",
        ]) + "\n"})
        self.assertEqual([
            "ui/src/a.tsx:2: a text written in place (\"Save all\"): give it a key in ui/locales/en/<module>.json "
            "and show it with t('<key>')",
            "ui/src/a.tsx:3: a text written in place (\"The users could not be read\"): give it a key in "
            "ui/locales/en/<module>.json and show it with t('<key>')",
            "ui/src/a.tsx:4: a text written in place (\"Saved\"): give it a key in ui/locales/en/<module>.json "
            "and show it with t('<key>')",
            "ui/src/a.tsx:9: a text written in place (\"is a technical account: it has no password.\"): give it a key "
            "in ui/locales/en/<module>.json and show it with t('<key>')",
            "ui/src/a.tsx:10: a text written in place (\"cannot open\"): give it a key in ui/locales/en/<module>.json "
            "and show it with t('<key>')",
            "ui/src/a.tsx:11: a text written in place (\"A role holds from the user's next request on.\"): give it a "
            "key in ui/locales/en/<module>.json and show it with t('<key>')",
            "ui/src/a.tsx:12: a text written in place (\"Blocked\"): give it a key in ui/locales/en/<module>.json "
            "and show it with t('<key>')",
            "ui/src/a.tsx:13: a text written in place (\"Cancel\"): give it a key in ui/locales/en/<module>.json "
            "and show it with t('<key>')",
            "ui/src/a.tsx:16: a text written in place (\"The file's settings are shown as they are; Edit needs the "
            "description.\"): give it a key in ui/locales/en/<module>.json and show it with t('<key>')",
            "ui/src/a.tsx:17: a text written in place (\"Delete ${target.label}\"): give it a key in "
            "ui/locales/en/<module>.json and show it with t('<key>')",
            "ui/src/a.tsx:18: a text written in place (\"files are new; the rest stay.\"): give it a key in "
            "ui/locales/en/<module>.json and show it with t('<key>')",
        ], self.findings(repo, 11))

    def test_a_template_inside_the_interpolation_of_a_template_keeps_the_code_after_it_code(self):
        repo = self.repo(self.ENGLISH)
        repo.change({"ui/src/a.ts": "\n".join([
            "const quoted = (word: string) => `'${word.replaceAll(\"'\", `'\\\\''`)}'`;",
            "/**",
            " * The quoted form of a word, as the shell reads it.",
            " */",
            "const plain = (word: string) => word;",
        ]) + "\n"})
        self.assertClean(repo)

    def test_a_key_that_english_does_not_have_is_a_finding(self):
        repo = self.repo(self.ENGLISH)
        repo.change({
            "ui/src/a.tsx": "const a = t('a.ok');\nconst b = msg('a.gone');\n",
            "ui/locales/de/a.json": '{\n  "a.ok": "OK",\n  "a.extra": "Mehr"\n}\n',
        })
        self.assertEqual([
            "ui/locales/de/a.json:3: the key a.extra is not a key of English: add it to ui/locales/en/",
            "ui/src/a.tsx:2: the key a.gone is not a key of English: add it to ui/locales/en/",
        ], sorted(self.findings(repo, 2)))

    def test_a_key_english_gains_in_the_same_change_is_known(self):
        repo = self.repo(self.ENGLISH)
        repo.change({
            "ui/locales/en/a.json": '{\n  "a.ok": "OK",\n  "a.new": "New"\n}\n',
            "ui/src/a.tsx": "const a = t('a.new');\n",
        })
        self.assertClean(repo)

    def test_texts_in_tests_the_development_server_and_outside_the_ui_are_not_findings(self):
        repo = self.repo(self.ENGLISH)
        repo.change({
            "ui/src/a.browser.test.tsx": "await page.getByText('Save all').click();\n",
            "ui/e2e/a.ts": "await page.getByRole('button', { name: 'Save all' }).click();\n",
            "ui/src/packages/server/git.ts": "throw new Error('the clone could not be read');\n",
            "ui/scripts/pictures.mjs": "const title = 'The users could not be read';\n",
        })
        self.assertClean(repo)

    # the run ---------------------------------------------------------------------------------

    def test_a_deleted_file_and_an_unchanged_repository_are_clean(self):
        repo = self.repo({"platform/A.java": "// D-1\n"})
        repo.git("rm", "-q", "platform/A.java")
        repo.git("commit", "-q", "-m", "delete")
        self.assertClean(repo)

    def test_the_working_tree_is_not_read(self):
        repo = self.repo()
        repo.change({"platform/A.java": "class A {}\n"})
        (repo.root / "platform/A.java").write_text("// D-1\n", encoding="utf-8")
        self.assertClean(repo)

    def test_an_unknown_base_is_a_usage_error(self):
        repo = self.repo()
        done = subprocess.run([sys.executable, str(GUARD), "--base", "no-such-commit"], cwd=repo.root,
                              capture_output=True, text=True, env=repo.env, timeout=TIMEOUT)
        self.assertEqual(2, done.returncode, done.stdout + done.stderr)
        self.assertIn("CHANGE GUARD: git diff", done.stderr)


if __name__ == "__main__":
    unittest.main()
