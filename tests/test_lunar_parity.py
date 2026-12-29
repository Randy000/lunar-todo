"""前端 lunar.js 和后端 lunar_python 必须算得一模一样：页面上显示的农历日、节气、休 / 班，
跟服务端排重复、发提醒用的是同一套数。换任何一边的版本，先跑这个。

要 node：环境变量 NODE，或者 PATH 里的 node，或者 ~/.nvm 里最新的那个；都没有就跳过（会印出原因）。
"""

import glob
import json
import os
import shutil
import subprocess
import unittest
from pathlib import Path

from lunar_python.util import HolidayUtil

import lunarcal

ROOT = Path(__file__).resolve().parent.parent


def find_node():
    if os.environ.get("NODE"):
        return os.environ["NODE"]
    if shutil.which("node"):
        return shutil.which("node")
    found = sorted(glob.glob(os.path.expanduser("~/.nvm/versions/node/v*/bin/node")),
                   key=lambda p: [int(x) for x in p.split("/v")[-1].split("/")[0].split(".")])
    return found[-1] if found else None


class LunarParityTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        node = find_node()
        if not node:
            raise unittest.SkipTest("找不到 node，前后端农历一致性没比")
        out = subprocess.run([node, str(ROOT / "tests" / "lunar_dump.js")], capture_output=True, check=True,
                             timeout=300)
        cls.js = json.loads(out.stdout)

    def test_months_1900_2100(self):
        py = []
        for y in range(1900, 2101):
            for first, lm, leap, days in lunarcal.year_months(y):
                py.append([y, -lm if leap else lm, first.isoformat(), days])
        self.assertEqual(len(py), len(self.js["months"]))
        for a, b in zip(py, self.js["months"]):
            self.assertEqual(a, b)

    def test_terms_1901_2099(self):
        for y in range(1901, 2100):
            py = {k: v.isoformat() for k, v in lunarcal.terms_of_year(y).items()}
            self.assertEqual(py, self.js["terms"][str(y)], y)

    def test_holidays_2001_2030(self):
        py = [[h.getDay(), h.getName(), h.isWork(), h.getTarget()]
              for y in range(2001, 2031) for h in HolidayUtil.getHolidays(y)]
        self.assertEqual(py, self.js["holidays"])
        self.assertTrue(any(h[0].startswith("2027-") for h in py), "节假日数据没有 2027 年")


if __name__ == "__main__":
    unittest.main()
