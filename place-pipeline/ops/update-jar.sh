#!/bin/bash
# 사용: place-pipeline/ops/update-jar.sh  (수집 워크트리를 main 기준으로 맞춘 뒤)
# 이 워크트리의 배치 jar를 빌드해 ~/shg-collector/jar에 커밋 이름으로 두고 current.jar 링크를 바꾼다. 돌고 있는 jar는 열어 둔 파일을 계속 쓴다.
# 평가 DB는 Flyway 이력이 main과 같아 새 마이그레이션은 다음 배치 jar 실행이 적용한다.
set -euo pipefail
REPO=$(cd "$(dirname "$0")/../.." && pwd)
cd "$REPO"
./gradlew bootJar -x test -q
# 커밋 안 된 변경으로 빌드한 jar는 이름에 -dirty와 시각을 붙여 커밋 jar와 섞이지 않게 한다.
SHA=$(git rev-parse --short HEAD)
git diff --quiet HEAD -- src build.gradle || SHA="$SHA-dirty-$(date +%Y%m%d%H%M)"
# 돌고 있는 jar가 연 파일을 덮지 않게 새 파일로 바꿔 넣는다.
cp build/libs/shg-trip-0.0.1-SNAPSHOT.jar "$HOME/shg-collector/jar/.shg-trip-$SHA.jar.tmp"
mv "$HOME/shg-collector/jar/.shg-trip-$SHA.jar.tmp" "$HOME/shg-collector/jar/shg-trip-$SHA.jar"
ln -sfn "shg-trip-$SHA.jar" "$HOME/shg-collector/jar/current.jar"
ls -t "$HOME/shg-collector/jar"/shg-trip-*.jar | tail -n +4 | xargs rm -f
echo "current.jar → shg-trip-$SHA.jar"
