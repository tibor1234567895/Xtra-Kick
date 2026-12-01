from pathlib import Path
import shlex
import subprocess
import tempfile
import unittest


WORKFLOW = Path(__file__).resolve().parents[1] / ".github/workflows/android.yml"
NOTES_STEP = WORKFLOW.read_text(encoding="utf-8").split("- name: Generate release notes\n", 1)[1].split(
    "- name: Publish release\n", 1,
)[0]
LOG_COMMANDS = [
    shlex.split(line.strip().split(" > notes.txt", 1)[0])
    for line in NOTES_STEP.splitlines() if line.strip().startswith("git log ")
]


class ReleaseNotesTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.repository = Path(temporary.name)
        self.git("init", "--quiet")
        self.commit("app/src/main/Playback.kt", "initial", "Improve playback")
        self.git("tag", "latest")

    def git(self, *arguments):
        return subprocess.check_output([
            "git", "-c", "user.name=Release notes test", "-c", "user.email=notes@example.invalid",
            *arguments,
        ], cwd=self.repository, text=True, encoding="utf-8").strip()

    def commit(self, name, contents, message):
        path = self.repository / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(contents, encoding="utf-8")
        self.git("add", "--", name)
        self.git("commit", "--quiet", "-m", message)

    def notes(self, command=0):
        return self.git(*LOG_COMMANDS[command][1:])

    def test_every_commit_query_filters_user_facing_paths(self):
        self.assertEqual(len(LOG_COMMANDS), 2)
        for command in LOG_COMMANDS:
            with self.subTest(command=command):
                self.assertIn("--", command)
                self.assertEqual(command[command.index("--") + 1:], [
                    "app/src/main/", "gradle/libs.versions.toml",
                ])

    def test_workflow_only_update_cannot_use_its_commit_message_as_a_fallback(self):
        self.commit(".github/workflows/ci.yml", "retry downloads", "Reduce CI download failures")
        self.assertEqual(self.notes(), "")
        self.assertIn('[ -s notes.txt ] || echo "Maintenance update." > notes.txt', NOTES_STEP)

    def test_tooling_and_test_commits_are_excluded(self):
        self.commit("gradle/test_retry.py", "test", "Test dependency retries")
        self.commit("app/src/test/java/PlaybackTest.kt", "test", "Check playback internals")
        self.assertEqual(self.notes(), "")

    def test_app_notes_keep_their_body_without_later_workflow_messages(self):
        message = "Save live watch progress\n\n- Resume recordings from where playback stopped."
        self.commit("app/src/main/Playback.kt", "updated", message)
        self.commit(".github/workflows/android.yml", "cache", "Refresh release caches")
        self.assertEqual(self.notes(), "Save live watch progress\n- Resume recordings from where playback stopped.")

    def test_dependency_changes_remain_in_release_notes(self):
        self.commit("gradle/libs.versions.toml", "updated", "Improve playback compatibility")
        self.commit(".github/workflows/ci.yml", "cache", "Refresh CI caches")
        self.assertEqual(self.notes(), "Improve playback compatibility")

    def test_initial_release_query_also_excludes_tooling(self):
        self.git("tag", "--delete", "latest")
        self.commit(".github/workflows/android.yml", "cache", "Refresh release caches")
        self.assertEqual(self.notes(command=1), "Improve playback")
