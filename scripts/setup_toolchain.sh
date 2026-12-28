#!/usr/bin/env bash
# Restores the full build toolchain after a sandbox recycle: JDK 21 + Android SDK.
set -euo pipefail
if [ ! -x /home/z/jdk21/bin/javac ]; then
  cd /tmp
  curl -fsSL -o jdk21.tar.gz "https://api.adoptium.net/v3/binary/latest/21/ga/linux/x64/jdk/hotspot/normal/eclipse"
  mkdir -p /home/z/jdk21
  tar xzf jdk21.tar.gz -C /home/z/jdk21 --strip-components=1
  rm -f jdk21.tar.gz
  /home/z/jdk21/bin/javac -version
fi
echo "JDK_READY"
/home/z/my-project/scripts/setup_sdk.sh
echo "TOOLCHAIN_READY"
