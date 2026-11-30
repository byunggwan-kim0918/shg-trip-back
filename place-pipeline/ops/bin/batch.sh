#!/bin/bash
# 수집 주기의 배치 jar 실행(sources·apply). 단계 스위치와 유료 모델 예산(보강·임베딩 상한)은 pipeline.cycle이 환경변수로 넘긴다.
# env.sh(.env)를 다시 읽지 않는다. .env에 BATCH_* 값이 있으면 cycle이 정한 단계 격리와 예산을 덮어쓴다. 나머지 환경은 cycle.sh에서 물려받는다.
COUNTRY=${1:?나라 코드}
COLLECTOR="$HOME/shg-collector"
case "$COUNTRY" in
  KR) exec java -jar "$COLLECTOR/jar/current.jar" --spring.profiles.active=local,batch \
        --spring.datasource.url=jdbc:postgresql://localhost:5432/trip_enrich_kr ;;
  JP) SPRING_DATASOURCE_PASSWORD="$JP_DB_PASSWORD" exec java -jar "$COLLECTOR/jar/current.jar" \
        --spring.profiles.active=local,batch --spring.datasource.url=jdbc:postgresql://localhost:5544/trip_jp_enrich ;;
  *) echo "모르는 나라 $COUNTRY"; exit 2 ;;
esac
