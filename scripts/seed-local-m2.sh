#!/bin/bash
# Seeds missing Maven artifacts into /home/z/local-m2 (a local file:// repository) by trying
# every reachable source in turn. Maven Central rate-limits this sandbox IP (429), Aliyun
# intermittently 502s on fresh artifacts, and mirrors lag behind new releases — a local repo
# sidesteps all of that once the files are fetched once.
set -u
M2=/home/z/local-m2
SOURCES=(
  "https://repo.maven.apache.org/maven2"
  "https://repo.huaweicloud.com/repository/maven"
  "https://mirrors.cloud.tencent.com/nexus/repository/maven-public"
  "https://maven.aliyun.com/repository/public"
  "https://maven-central.storage-download.googleapis.com/maven2"
)
# Each entry: group/path artifact version extension
ARTIFACTS=(
  "com/google/devtools/ksp/com.google.devtools.ksp.gradle.plugin com.google.devtools.ksp.gradle.plugin 2.3.10 pom"
  "com/google/devtools/ksp/symbol-processing-gradle-plugin symbol-processing-gradle-plugin 2.3.10 pom"
  "com/google/devtools/ksp/symbol-processing-gradle-plugin symbol-processing-gradle-plugin 2.3.10 jar"
  "com/google/devtools/ksp/symbol-processing-api symbol-processing-api 2.3.10 pom"
  "com/google/devtools/ksp/symbol-processing-api symbol-processing-api 2.3.10 jar"
  "com/google/devtools/ksp/symbol-processing-common-deps symbol-processing-common-deps 2.3.10 pom"
  "com/google/devtools/ksp/symbol-processing-common-deps symbol-processing-common-deps 2.3.10 jar"
)
for entry in "${ARTIFACTS[@]}"; do
  read -r dir name ver ext <<< "$entry"
  dest="$M2/$dir/$ver/$name-$ver.$ext"
  if [ -s "$dest" ]; then echo "have  $name-$ver.$ext"; continue; fi
  mkdir -p "$M2/$dir/$ver"
  ok=0
  for round in 1 2 3 4 5 6 7 8; do
    for src in "${SOURCES[@]}"; do
      code=$(curl -s --max-time 60 -w "%{http_code}" -o "$dest.part" "$src/$dir/$ver/$name-$ver.$ext")
      if [ "$code" = "200" ] && [ -s "$dest.part" ]; then
        mv "$dest.part" "$dest"
        # also fetch the sha1 for Gradle's verification (best effort)
        curl -s --max-time 30 -o "$dest.sha1" "$src/$dir/$ver/$name-$ver.$ext.sha1" || true
        echo "got   $name-$ver.$ext <- $src"
        ok=1; break
      fi
    done
    [ "$ok" = "1" ] && break
    echo "retry $round for $name-$ver.$ext (all sources failed)"; sleep 30
  done
  [ "$ok" = "0" ] && echo "MISS  $name-$ver.$ext"
done
echo "done"
