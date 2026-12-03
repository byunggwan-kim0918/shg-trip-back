#!/bin/bash
# 사용: place-pipeline/ops/install.sh [--force]
# 수집 스크립트를 ~/shg-collector/bin에 두고 launchd 작업을 맞춘다. 내용이 같은 작업은 다시 올리지 않는다(돌고 있는 수집을 끊지 않는다).
# 실행기(~/shg-collector/shg-collector)는 이미 있으면 다시 만들지 않는다. 다시 만들면 macOS가 준 Documents 접근 허용이 풀린다.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/../.." && pwd)
C="$HOME/shg-collector"
AGENTS="$HOME/Library/LaunchAgents"
RETIRED="com.shgtrip.collect.purge"
mkdir -p "$C/bin" "$C/jar" "$C/logs" "$C/backups"
chmod 700 "$C"
put() {  # 돌고 있는 bash가 읽던 파일을 덮어쓰지 않게 새 파일로 바꿔 넣는다.
  cp "$1" "$2.tmp" && chmod "$3" "$2.tmp" && mv "$2.tmp" "$2"
}
for f in "$HERE"/bin/*.sh; do put "$f" "$C/bin/$(basename "$f")" 700; done
sed "s#__REPO__#$REPO#" "$HERE/bin/env.sh" > "$C/bin/env.sh.src"
put "$C/bin/env.sh.src" "$C/bin/env.sh" 600 && rm -f "$C/bin/env.sh.src"
chmod 600 "$C/bin/infra.sh"
if [ ! -x "$C/shg-collector" ]; then
  clang -O2 -Wall -o "$C/shg-collector" "$HERE/launcher.c"
  codesign -s - -f -i com.shgtrip.collector "$C/shg-collector"
  echo "실행기를 새로 만들었다. 첫 실행 때 macOS가 묻는 Documents 접근을 허용해야 한다."
fi
for label in $RETIRED; do
  launchctl bootout "gui/$(id -u)/$label" 2>/dev/null || true
  rm -f "$AGENTS/$label.plist"
done
for template in "$HERE"/launchd/*.plist; do
  label=$(basename "$template" .plist)
  rendered=$(sed "s#__HOME__#$HOME#g" "$template")
  if [ -f "$AGENTS/$label.plist" ] && [ "$rendered" = "$(cat "$AGENTS/$label.plist")" ] \
     && launchctl print "gui/$(id -u)/$label" >/dev/null 2>&1; then
    echo "$label 그대로"
    continue
  fi
  # 다시 올리면 돌고 있는 프로세스가 끝난다(보강 결과를 기다리는 jar도). 돌고 있으면 --force 없이는 건너뛴다.
  # pipefail에서 grep -q가 먼저 끝나면 launchctl이 SIGPIPE로 실패해 실행 중인데도 아니라고 판정한다. 출력을 먼저 받는다.
  state=$(launchctl print "gui/$(id -u)/$label" 2>/dev/null || true)
  if [ "${1:-}" != "--force" ] && [ "$label" != "com.shgtrip.collect.awake" ] \
     && grep -qE "^[[:space:]]*state = running" <<<"$state"; then
    echo "$label 실행 중이라 다음 설치 때 반영(지금 끊으려면 --force)"
    continue
  fi
  printf '%s\n' "$rendered" > "$AGENTS/$label.plist"
  plutil -lint "$AGENTS/$label.plist" >/dev/null
  launchctl bootout "gui/$(id -u)/$label" 2>/dev/null || true
  launchctl bootstrap "gui/$(id -u)" "$AGENTS/$label.plist"
  echo "$label 올림"
done
