#!/bin/bash
set -e
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am force-stop com.scribblej.hides
echo "Deployed."
