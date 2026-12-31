#!/bin/bash
# Compile engine + JVM tests and run the full suite. Usage: bash tests/run-tests.sh
set -e
cd "$(dirname "$0")/.."
JAVAC=${JAVAC:-$HOME/workspace/tools/jdk17/bin/javac}
JAVA=${JAVA:-$HOME/workspace/tools/jdk17/bin/java}
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT
"$JAVAC" -d "$OUT" src-tauri/gen/android/app/src/main/java/echo/celestine/app/engine/*.java tests/Test*.java
cd tests
"$JAVA" -cp "$OUT" TestAppFilter
"$JAVA" -cp "$OUT" TestClone sample-unsigned.apk "$OUT/clone.apk" test.p12
"$JAVA" -cp "$OUT" TestOptions sample-unsigned.apk "$OUT/options.apk" test.p12 "$OUT/options2.apk"
"$JAVA" -cp "$OUT" TestStage8 sample-unsigned.apk "$OUT/stage8.apk" test.p12
"$JAVA" -cp "$OUT" TestStage9 sample-unsigned.apk "$OUT/stage9.apk" test.p12 "$OUT/stage9-full.apk" "$OUT/stage9-disable.apk"
"$JAVA" -cp "$OUT" TestStage12 sample-adaptive-unsigned.apk "$OUT/adaptive.apk" sample-unsigned.apk sample-split-unsigned.apk "$OUT/base.apk" "$OUT/split.apk" test.p12
"$JAVA" -cp "$OUT" TestStage13 sample-unsigned.apk "$OUT/stage13.apk" test.p12
"$JAVA" -cp "$OUT" TestStage14 sample-unsigned.apk "$OUT/stage14.apk" sample-split-unsigned.apk "$OUT/stage14-split.apk" test.p12
"$JAVA" -cp "$OUT" TestStage15 sample-unsigned.apk "$OUT/merged.apk" sample-adaptive-unsigned.apk "$OUT/stage15-adaptive.apk" sample-split-unsigned.apk test.p12
"$JAVA" -cp "$OUT" TestStage16 sample-unsigned.apk sample-split-unsigned.apk test.p12 "$OUT/stage16"
"$JAVA" -cp "$OUT" TestStage17 sample-unsigned.apk sample-split-unsigned.apk test.p12 "$OUT/stage17"
"$JAVA" -cp "$OUT" TestStage20 sample-unsigned.apk "$OUT/stage20.apk"
"$JAVA" -cp "$OUT" echo.celestine.app.engine.TestStage21 sample-unsigned.apk "$OUT/stage21.apk"
"$JAVA" -cp "$OUT" TestStage22 sample-obfuscated-unsigned.apk "$OUT/stage22.apk" test.p12
cp "$OUT/stage22.apk" sample-stage22-clone.apk
"$JAVA" -cp "$OUT" echo.celestine.app.engine.TestStage23 sample-unsigned.apk sample-obfuscated-unsigned.apk "$OUT/stage23" test.p12
cp "$OUT/stage23/stage23-main.apk" sample-stage23-clone.apk
cp "$OUT/stage23/stage23-replace.apk" sample-stage23-replace.apk
"$JAVA" -cp "$OUT" echo.celestine.app.engine.TestLoop1 sample-unsigned.apk sample-split-unsigned.apk sample-obfuscated-unsigned.apk "$OUT/loop1" test.p12
"$JAVA" -cp "$OUT" echo.celestine.app.engine.TestLoop2 sample-unsigned.apk
"$JAVA" -cp "$OUT" echo.celestine.app.engine.TestStage24 "$OUT/stage24"
"$JAVA" -cp "$OUT" echo.celestine.app.engine.TestStage25 "$OUT/stage25"
"$JAVA" -cp "$OUT" echo.celestine.app.engine.TestStage26 "$OUT/stage26" sample-unsigned.apk sample-split-unsigned.apk test.p12
"$JAVA" -cp "$OUT" echo.celestine.app.engine.TestStage29 sample-icon-inset-unsigned.apk sample-icon-gradient-unsigned.apk sample-icon-alias-unsigned.apk "$OUT/stage29" test.p12
"$JAVA" -cp "$OUT" TestStage30
"$JAVA" -cp "$OUT" TestStage31
"$JAVA" -cp "$OUT" echo.celestine.app.engine.TestStage32 sample-identity-unsigned.apk sample-adaptive-unsigned.apk "$OUT/stage32" test.p12
"$JAVA" -cp "$OUT" echo.celestine.app.engine.TestStage33 sample-twitlike-unsigned.apk sample-twitlike-split-unsigned.apk "$OUT/stage33" test.p12
"$JAVA" -cp "$OUT" echo.celestine.app.engine.TestStage34 sample-twitlike-unsigned.apk sample-twitlike-split-unsigned.apk sample-split-unsigned.apk "$OUT/stage34" test.p12
"$JAVA" -cp "$OUT" echo.celestine.app.engine.TestStage35 sample-adaptive-unsigned.apk sample-twitlike-unsigned.apk "$OUT/stage35" test.p12
"$JAVA" -cp "$OUT" TestStage36 sample-unsigned.apk sample-split-unsigned.apk "$OUT/stage36"
"$JAVA" -cp "$OUT" TestStage37
"$JAVA" -cp "$OUT" TestStage38
"$JAVA" -cp "$OUT" echo.celestine.app.engine.TestStage39 sample-unsigned.apk sample-split-unsigned.apk "$OUT/stage39" test.p12
"$JAVA" -cp "$OUT" echo.celestine.app.engine.TestStage40 sample-unsigned.apk sample-split-unsigned.apk "$OUT/stage40" test.p12
"$JAVA" -cp "$OUT" echo.celestine.app.engine.TestStage41 sample-unsigned.apk "$OUT/stage41"
"$JAVA" -cp "$OUT" echo.celestine.app.engine.TestStage42 "$OUT/stage42"
node test-rules.js
node test-device-feedback.js
node test-update.js
node test-export-log.js
node test-toast-short.js
node test-create-sections.js
node test-auto-save-rule.js
node test-installed-clones.js
node test-clone-note.js
node test-shared-key.js
node test-icon-recovery.js
node test-stamp-rule-seed.js
node test-clone-risk.js
echo "ALL JVM TESTS PASSED"
