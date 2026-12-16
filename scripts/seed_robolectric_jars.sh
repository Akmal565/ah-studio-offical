#!/bin/bash
# Seeds the Robolectric android-all-instrumented jars the test suite needs into ~/.m2/repository
# (Robolectric fetches these itself at test runtime; Central 429s on this sandbox IP, so all
# mirrors are tried in turn - same source list as seed-local-m2.sh).
set -u
M2=$HOME/.m2/repository/org/robolectric/android-all-instrumented
SOURCES=(
  "https://repo.maven.apache.org/maven2"
  "https://repo.huaweicloud.com/repository/maven"
  "https://mirrors.cloud.tencent.com/nexus/repository/maven-public"
  "https://maven.aliyun.com/repository/public"
)
VERSIONS=(
  "9-robolectric-4913185-2-i7"
  "13-robolectric-9030017-i7"
  "14-robolectric-10818077-i7"
  "16-robolectric-13921718-i7"
)
for v in "${VERSIONS[@]}"; do
  dir="$M2/$v"
  mkdir -p "$dir"
  for ext in jar pom; do
    dest="$dir/android-all-instrumented-$v.$ext"
    if [ -s "$dest" ] && [ "$ext" = "jar" ] && [ $(stat -c%s "$dest") -gt 1000000 ]; then
      echo "have  $v.$ext"; continue
    fi
    ok=0
    for src in "${SOURCES[@]}"; do
      url="$src/org/robolectric/android-all-instrumented/$v/android-all-instrumented-$v.$ext"
      if curl -sfSL --max-time 600 -o "$dest.part" "$url"; then
        size=$(stat -c%s "$dest.part" 2>/dev/null || echo 0)
        if [ "$size" -gt 1000 ]; then mv "$dest.part" "$dest"; ok=1; echo "got   $v.$ext <- $src ($size bytes)"; break; fi
        rm -f "$dest.part"
      fi
    done
    [ $ok -eq 0 ] && echo "MISS  $v.$ext"
  done
done
echo done
