# 수집 전용 환경. 비밀값은 저장소 .env에서만 읽는다(이 파일과 로그에 값을 적지 않는다). REPO는 install.sh가 채운다.
REPO=__REPO__
COLLECTOR="$HOME/shg-collector"
export PATH="$HOME/.sdkman/candidates/java/current/bin:/usr/local/bin:/opt/homebrew/bin:/usr/bin:/bin:/usr/sbin:/sbin"
export JAVA_HOME="$HOME/.sdkman/candidates/java/current"
set -a; . "$REPO/.env"; set +a
export KAKAO_REST_API_KEY="${KAKAO_REST_API_KEY:-$KAKAO_CLIENT_ID}"
# 평가 DB 두 곳. 비밀번호(DB_PASSWORD·JP_DB_PASSWORD)는 .env에만 둔다.
: "${JP_DB_PASSWORD:?.env에 JP_DB_PASSWORD가 없다}"
export PLACE_DSN_KR="postgresql://weShg:${DB_PASSWORD}@localhost:5432/trip_enrich_kr"
export PLACE_DSN_JP="postgresql://weShg:${JP_DB_PASSWORD}@localhost:5544/trip_jp_enrich"
export PLACE_BATCH_JAVA_KR="$COLLECTOR/bin/batch.sh KR"
export PLACE_BATCH_JAVA_JP="$COLLECTOR/bin/batch.sh JP"
