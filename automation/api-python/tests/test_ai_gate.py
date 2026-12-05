"""The edge-case proposer stays off unless AI_TEST_IDEAS=1. This test does not call a model."""

import os
import subprocess
import sys
from pathlib import Path


def test_ai_script_skips_unless_asked() -> None:
    script = Path(__file__).resolve().parents[2] / "ai" / "propose_edge_cases.py"
    env = os.environ.copy()
    env.pop("AI_TEST_IDEAS", None)

    result = subprocess.run(
        [sys.executable, str(script)],
        env=env,
        capture_output=True,
        text=True,
        check=False,
    )

    assert result.returncode == 0
    assert "skipped" in result.stdout.lower()
