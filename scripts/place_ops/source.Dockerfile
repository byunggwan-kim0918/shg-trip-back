FROM python:3.12-slim-bookworm
WORKDIR /app
RUN apt-get update && apt-get install -y --no-install-recommends osmium-tool && rm -rf /var/lib/apt/lists/*
RUN pip install --no-cache-dir --only-binary=:all: duckdb==1.4.4 numpy==2.5.5 'psycopg[binary]==3.3.9' boto3==1.40.50
COPY place-pipeline/pipeline place-pipeline/pipeline
COPY place-pipeline/countries place-pipeline/countries
COPY src/main/resources/destinations.json src/main/resources/destinations.json
COPY scripts/pilot/report_job.py scripts/pilot/
COPY scripts/place_ops/source_job.py scripts/place_ops/report_worker.py scripts/place_ops/transition.py scripts/place_ops/
RUN mkdir -p place-pipeline/build/locks && chown 10001 place-pipeline/build/locks
USER 10001
RUN PYTHONPATH=place-pipeline:scripts/place_ops python -B -c "import source_job,pipeline.core_rebuild"
ENTRYPOINT ["python","-B","scripts/place_ops/source_job.py"]
