#!/bin/sh
# 跑 app 的 JVM 测试 + lint：农历 / 视图跟网页真代码比、同步引擎对着真后端跑（要 node 和仓库的 .venv）。不用模拟器。
# 结果：app/build/reports/tests/testDebugUnitTest/index.html
export JAVA_HOME=${JAVA_HOME:-$HOME/.local/opt/jdk17} ANDROID_HOME=${ANDROID_HOME:-$HOME/.local/opt/android-sdk}
cd "$(dirname "$0")" && exec nice -n 10 ~/.local/share/android-build/gradle-8.9/bin/gradle testDebugUnitTest lintDebug "$@"
