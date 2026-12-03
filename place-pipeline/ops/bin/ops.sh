#!/bin/bash
# launchd가 매시간 부른다. Hot Pepper 원문 기한 정리 → 상태 문서(~/shg-collector/status.md) → 이상 알림.
. "$HOME/shg-collector/bin/env.sh"
. "$COLLECTOR/bin/infra.sh"
{
  echo "=== $(date '+%F %T')"
  ensure_infra || exit 1
  cd "$REPO/place-pipeline"
  /usr/sbin/taskpolicy -b .venv/bin/python -m pipeline.ops purge-hotpepper
  /usr/sbin/taskpolicy -b .venv/bin/python -m pipeline.ops check --write "$COLLECTOR/status.md"
} >>"$COLLECTOR/logs/ops.log" 2>&1
