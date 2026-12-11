FROM python:3.12-slim
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt && useradd --uid 10001 --create-home media && mkdir /data && chown media:media /data
COPY app.py .
USER media
ENV MEDIA_DIRECTORY=/data
CMD ["uvicorn","app:app","--host","0.0.0.0","--port","8080","--limit-concurrency","8"]
