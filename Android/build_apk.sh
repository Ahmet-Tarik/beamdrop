#!/bin/bash
# Builds the BeamDrop Android app and copies the APK to the project root.
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export ANDROID_HOME="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"
./gradlew --no-daemon -q assembleRelease
apk_output="${BEAM_APK_OUTPUT:-$(cd .. && pwd)/BeamDrop-Android.apk}"
cp app/build/outputs/apk/release/app-release.apk "$apk_output"
echo "APK: $apk_output"
