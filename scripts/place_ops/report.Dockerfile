FROM python:3.12-slim-bookworm
WORKDIR /app
RUN pip install --no-cache-dir --only-binary=:all: duckdb==1.4.4 numpy==2.5.5 'psycopg[binary]==3.3.9' boto3==1.40.50
COPY place-pipeline/pipeline place-pipeline/pipeline
COPY place-pipeline/countries place-pipeline/countries
COPY scripts/pilot/report_job.py scripts/pilot/
COPY scripts/place_ops/report_worker.py scripts/place_ops/
RUN mkdir -p place-pipeline/build/locks && chown 10001 place-pipeline/build/locks
USER 10001
RUN PYTHONPATH=scripts/place_ops python -B -c "import report_worker,boto3,duckdb,psycopg"
ENTRYPOINT ["python","-B","scripts/place_ops/report_worker.py"]
