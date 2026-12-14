FROM python:3.12-slim
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY app.py dublin.osm.gz ./
CMD ["sh", "-c", "exec uvicorn app:app --host ${BIND_HOST:-0.0.0.0} --port ${PORT:-8000}"]
