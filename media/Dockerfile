FROM python:3.12-slim
WORKDIR /app
RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg && rm -rf /var/lib/apt/lists/*
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt && useradd --uid 10001 --create-home media && mkdir /data && chown media:media /data
COPY app.py recorder.py transport.py continuous_recorder.py audio_mux.py capture_clock.py timestamp_packets.py audio_timeline.py audio_buffer.py documents_routes.py documents_worker.py parts_routes.py ./
USER media
ENV MEDIA_DIRECTORY=/data
CMD ["uvicorn","app:app","--host","0.0.0.0","--port","8080","--limit-concurrency","8","--ws-max-size","2097152","--ws-max-queue","2"]
