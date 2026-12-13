FROM eclipse-temurin:21-jre-jammy AS runtime

FROM python:3.12-slim-bookworm AS release
WORKDIR /app
RUN pip install --no-cache-dir --only-binary=:all: duckdb==1.4.4 numpy==2.5.5 'psycopg[binary]==3.3.9' boto3==1.40.50 redis==6.4.0
COPY --from=runtime /opt/java/openjdk /opt/java/openjdk
COPY shg-app.jar /shg-app.jar
ENV PATH="/opt/java/openjdk/bin:${PATH}" PYTHONPATH="/app/place-pipeline:/app/scripts/place_ops"
COPY place-pipeline/pipeline place-pipeline/pipeline
COPY place-pipeline/countries place-pipeline/countries
COPY scripts/pilot/report_job.py scripts/pilot/
COPY scripts/place_ops/physical_release.py scripts/place_ops/physical_handoff.py scripts/place_ops/apply_release.py scripts/place_ops/release_job.py scripts/place_ops/image_delta.py scripts/place_ops/report_worker.py scripts/place_ops/transition.py scripts/place_ops/
# DuckDB는 메모리를 넘는 정렬을 작업 폴더의 .tmp에 쓴다.
RUN mkdir -p /app/place-pipeline/build /app/.tmp /logs && chown 10001 /app/place-pipeline/build /app/.tmp /logs
USER 10001
RUN java -version && python -B -c "import release_job,pipeline.core_rebuild"
ENTRYPOINT ["python","-B","scripts/place_ops/release_job.py"]
