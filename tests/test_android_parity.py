"""手机 app（android/）跟网页 / 服务端算得一样：农历表没过期，分组、排序、日期说法没落下。

app 自己的测试（android/test.sh，要 JDK 和 Android SDK，CI 上没有）拿网页的真代码逐条比；这里只守「网页 / 农历库改了、app 忘了跟」。
"""

import subprocess
import sys
import unittest
from pathlib import Path

from tests.test_lunar_parity import find_node

ROOT = Path(__file__).resolve().parent.parent
NODE = find_node()


class AndroidParityTest(unittest.TestCase):
    def run_tool(self, *cmd):
        r = subprocess.run(cmd, cwd=ROOT, capture_output=True, text=True, timeout=120)
        self.assertEqual(r.returncode, 0, "\n" + (r.stdout + r.stderr).strip())

    def test_lunar_table(self):
        self.run_tool(sys.executable, "android/tools/gen_lunar.py", "--check")

    @unittest.skipUnless(NODE, "没找到 node，app 跟网页的分组 / 排序没比")
    def test_web_logic(self):
        self.run_tool(NODE, "android/tools/web_expect.mjs", "--check")


if __name__ == "__main__":
    unittest.main()
