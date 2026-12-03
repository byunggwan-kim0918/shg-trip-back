# Docker와 수집에 쓰는 컨테이너를 띄우고 DB가 받을 때까지 기다린다. 재부팅·Docker 종료 뒤 첫 실행이 여기서 복구한다.
ensure_infra() {
  if ! docker info >/dev/null 2>&1; then
    echo "$(date '+%F %T') Docker 시작"
    open -ga Docker
    for _ in $(seq 1 60); do docker info >/dev/null 2>&1 && break; sleep 5; done
  fi
  docker info >/dev/null 2>&1 || { echo "$(date '+%F %T') Docker 응답 없음"; return 1; }
  for name in shg-trip-postgres shg-budget-replay shg-trip-valkey; do
    [ "$(docker inspect -f '{{.State.Running}}' $name 2>/dev/null)" = "true" ] || docker start $name >/dev/null
  done
  for _ in $(seq 1 30); do
    docker exec shg-trip-postgres pg_isready -q && docker exec shg-budget-replay pg_isready -q \
      && docker exec shg-trip-valkey valkey-cli ping >/dev/null 2>&1 && return 0
    sleep 3
  done
  echo "$(date '+%F %T') DB·Valkey 준비 안 됨"; return 1
}
