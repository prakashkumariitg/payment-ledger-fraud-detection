# Risk service image: docker build -t risk-service . && docker run -p 8090:8090 risk-service
FROM python:3.12-slim

# LightGBM needs the OpenMP runtime, which slim images don't include.
RUN apt-get update && apt-get install -y --no-install-recommends libgomp1 && rm -rf /var/lib/apt/lists/*

WORKDIR /app
COPY pyproject.toml ./
COPY src ./src
RUN pip install --no-cache-dir .
COPY model ./model

ENV RISK_MODEL_DIR=/app/model \
    RISK_REDIS_URL=redis://redis:6379/0
EXPOSE 8090
USER nobody
CMD ["uvicorn", "risk_service.app:app", "--host", "0.0.0.0", "--port", "8090"]
