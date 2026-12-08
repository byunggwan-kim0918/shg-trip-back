FROM python:3.12-slim-bookworm@sha256:44cf1793efa7c7a476bb0f2cff81443f4a072c90c1cb127e2924933daa3e8c64
WORKDIR /app
RUN pip install --no-cache-dir boto3==1.40.50
COPY scripts/routing/scheduled_direct.py scripts/routing/publish_direct.py scripts/routing/direct_index.py scripts/routing/tago_direct_index.py /app/routing/
COPY scripts/routing/compare/check_gtfs.py scripts/routing/compare/check_otp_pilot_inputs.py /app/routing/compare/
USER 10001
ENTRYPOINT ["python", "-B", "/app/routing/scheduled_direct.py"]
