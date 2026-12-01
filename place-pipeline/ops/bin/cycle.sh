#!/bin/bash
# 사용: cycle.sh <KR|JP>. launchd가 30분마다 부른다. 주기가 된 작업만 돌고, 같은 나라가 돌고 있으면 잠금으로 건너뛴다.
set -u
COUNTRY=${1:?나라 코드}
. "$HOME/shg-collector/bin/env.sh"
. "$COLLECTOR/bin/infra.sh"
LOG="$COLLECTOR/logs/cycle-$COUNTRY-$(date +%F).log"
find "$COLLECTOR/logs" -name 'cycle-*.log' -mtime +30 -delete 2>/dev/null
{
  echo "=== $(date '+%F %T') $COUNTRY 시작"
  ensure_infra || exit 1
  cd "$REPO/place-pipeline"
  # 실행 중에는 잠자기를 막는다(전원 연결 중이면 시스템 잠자기도 막는다).
  # 백그라운드 QoS(효율 코어·낮은 I/O 우선순위)로 돌려 노트북 팬을 돌리지 않는다. 배치 jar·브라우저도 이 정책을 물려받는다.
  caffeinate -i -s /usr/sbin/taskpolicy -b .venv/bin/python -u -m pipeline.cycle --country "$COUNTRY" --report-dir build/cycles
  echo "=== $(date '+%F %T') $COUNTRY 끝 exit=$?"
} >>"$LOG" 2>&1
