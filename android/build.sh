#!/bin/sh
# 出正式签名的 APK：app/build/outputs/apk/release/app-release.apk。JDK 17、SDK、Gradle 8.9 都在 ~/.local（开发机）
export JAVA_HOME=${JAVA_HOME:-$HOME/.local/opt/jdk17} ANDROID_HOME=${ANDROID_HOME:-$HOME/.local/opt/android-sdk}
cd "$(dirname "$0")" && exec nice -n 10 ~/.local/share/android-build/gradle-8.9/bin/gradle assembleRelease "$@"
