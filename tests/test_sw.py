"""static/sw.js（网页推送的 service worker）：在 node 里用假的浏览器环境跑 tests/sw_test.js。没有 node 就跳过。"""

import subprocess
import unittest
from pathlib import Path

from tests.test_lunar_parity import find_node

ROOT = Path(__file__).resolve().parents[1]


class ServiceWorkerTest(unittest.TestCase):
    def test_sw(self):
        node = find_node()
        if not node:
            raise unittest.SkipTest("找不到 node，sw.js 没测")
        r = subprocess.run([node, str(ROOT / "tests" / "sw_test.js")], capture_output=True, text=True, timeout=60)
        self.assertEqual((r.returncode, r.stdout.strip()), (0, "ok"), r.stderr[-2000:])


if __name__ == "__main__":
    unittest.main()
