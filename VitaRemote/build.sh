#!/usr/bin/env bash
# Ubuntu üzerinde APK derleme betiği
set -euo pipefail
cd "$(dirname "$0")"

sudo apt-get update
sudo apt-get install -y openjdk-17-jdk unzip wget

export JAVA_HOME="/usr/lib/jvm/java-17-openjdk-amd64"
export PATH="$JAVA_HOME/bin:$PATH"
export ANDROID_HOME="$HOME/android-sdk"
if [ ! -d "$ANDROID_HOME/cmdline-tools/latest" ]; then
  mkdir -p "$ANDROID_HOME/cmdline-tools"
  wget -q https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip -O /tmp/cmdtools.zip
  unzip -q /tmp/cmdtools.zip -d "$ANDROID_HOME/cmdline-tools"
  mv "$ANDROID_HOME/cmdline-tools/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
fi
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
yes | sdkmanager --licenses >/dev/null || true
sdkmanager "platform-tools" "platforms;android-34" "build-tools;34.0.0"
echo "sdk.dir=$ANDROID_HOME" > local.properties

if [ ! -f gradlew ]; then
  wget -q https://services.gradle.org/distributions/gradle-8.4-bin.zip -O /tmp/gradle.zip
  unzip -q -o /tmp/gradle.zip -d "$HOME/gradle"
  "$HOME/gradle/gradle-8.4/bin/gradle" wrapper --gradle-version 8.4
fi

./gradlew --no-daemon assembleDebug
echo "APK: $(pwd)/app/build/outputs/apk/debug/app-debug.apk"
