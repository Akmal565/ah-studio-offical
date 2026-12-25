#!/bin/bash
# Runs one unit-test chunk in the 3.9GB sandbox: compiles with a big launcher heap
# (in-process Kotlin compile), then swaps to a small launcher heap and runs the tests
# with every JVM capped via JAVA_TOOL_OPTIONS so the per-class fork JVMs cannot OOM
# the host. Usage: run_test_chunk.sh "<--tests pattern 1>" ["<pattern 2>" ...]
set -u
cd /home/z/my-project
export JAVA_HOME=/home/z/jdk21
export ANDROID_HOME=/home/z/android-sdk

cat > $HOME/.gradle/gradle.properties << 'EOF'
# Compile phase: the launcher hosts the in-process Kotlin compiler.
org.gradle.jvmargs=-Xmx2304m -XX:MaxMetaspaceSize=768m -Dfile.encoding=UTF-8 -Djava.awt.headless=true
org.gradle.workers.max=2
kotlin.daemon.jvmargs=-Xmx1536m
EOF

./gradlew :app:compileDebugUnitTestKotlin --no-daemon --no-configuration-cache --no-build-cache > /tmp/chunk-compile.log 2>&1
COMPILE=$?
if [ $COMPILE -ne 0 ]; then
  echo "COMPILE FAILED:"; rg -A8 "What went wrong" /tmp/chunk-compile.log | head -12
  exit 1
fi

cat > $HOME/.gradle/gradle.properties << 'EOF'
# Test phase: compilation is up-to-date; small launcher + capped forks.
org.gradle.jvmargs=-Xmx1024m -XX:MaxMetaspaceSize=512m -Dfile.encoding=UTF-8 -Djava.awt.headless=true
org.gradle.workers.max=2
EOF

FILTERS=()
for pat in "$@"; do FILTERS+=(--tests "$pat"); done

JAVA_TOOL_OPTIONS="-Xmx896m -XX:MaxMetaspaceSize=448m" \
  ./gradlew :app:testDebugUnitTest "${FILTERS[@]}" --no-daemon --no-configuration-cache --no-build-cache > /tmp/chunk-test.log 2>&1
TEST=$?
rg -n "BUILD (SUCCESSFUL|FAILED)" /tmp/chunk-test.log | tail -1
if [ $TEST -ne 0 ]; then rg -A10 "What went wrong" /tmp/chunk-test.log | head -14; fi

python3 - << 'PY'
import glob, re, os, hashlib
d='/home/z/my-project/app/build/test-results/testDebugUnitTest'
tot=f=s=0; fails=[]
for p in glob.glob(d+'/*.xml'):
    t=open(p).read()
    m=re.search(r'tests="(\d+)" skipped="(\d+)" failures="(\d+)" errors="(\d+)"', t)
    if m and int(m.group(3))+int(m.group(4))>0: fails.append(p.split('/')[-1])
    if m: tot+=int(m.group(1)); f+=int(m.group(3))+int(m.group(4)); s+=int(m.group(2))
print(f'CURRENT DIR STATE: tests={tot} failed={f} skipped={s} files={len(glob.glob(d+"/*.xml"))}')
for x in fails[:10]: print('FAILED CLASS:', x)
# snapshot this chunk's results for the grand total
snap=os.environ.get('CHUNK_NAME','chunk')
os.makedirs('/tmp/chunk-results', exist_ok=True)
dst=f'/tmp/chunk-results/{snap}'
os.system(f'rm -rf "{dst}" && cp -r "{d}" "{dst}"')
print('snapshot ->', dst)
PY
