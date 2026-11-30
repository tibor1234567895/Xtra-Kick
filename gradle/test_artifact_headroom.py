import io
import subprocess
import unittest
from unittest.mock import patch

import check_artifact_headroom as headroom


class ArtifactHeadroomTest(unittest.TestCase):
    def check_usage(self, sizes):
        result = subprocess.CompletedProcess([], 0, stdout="\n".join(map(str, sizes)))
        with patch.dict(headroom.os.environ, {"GITHUB_REPOSITORY": "owner/repo"}), \
                patch.object(headroom.subprocess, "run", return_value=result), \
                patch("sys.stdout", new_callable=io.StringIO):
            headroom.main()

    def test_recent_failure_usage_now_has_headroom(self):
        self.check_usage([326_258_538])

    def test_limit_is_inclusive_and_summed_across_artifacts(self):
        self.check_usage([200_000_000, 200_000_000])
        with self.assertRaisesRegex(SystemExit, "headroom exhausted"):
            self.check_usage([200_000_000, 200_000_001])
