FROM python:3.11-slim

# 通用运行参数内建到镜像：正常部署无需在 Compose / 环境变量中重复设置。
ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    TZ=Asia/Shanghai \
    CONFIG_DIR=/config \
    RECORDINGS_DIR=/recordings \
    SEGMENT_SECONDS=300 \
    RECORDINGS_LIMIT_GB=200 \
    LIVE_SOURCE=main \
    LIVE_FMP4=1 \
    LIVE_FMP4_FPS=10 \
    LIVE_FMP4_HEIGHT=540 \
    LIVE_FMP4_CRF=27 \
    LIVE_FPS=8 \
    LIVE_WIDTH=1280 \
    LIVE_JPEG_QUALITY=80 \
    MOTION_CAPTURE_FPS=2 \
    LOW_FRAME_WIDTH=480 \
    LOW_FRAME_QUALITY=62 \
    CAMHUB_TZ_OFFSET=8

RUN apt-get update \
    && apt-get install -y --no-install-recommends ffmpeg tzdata ca-certificates \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app
COPY requirements.txt /app/requirements.txt
RUN pip install --no-cache-dir -r /app/requirements.txt

COPY app /app/app

EXPOSE 5050

CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "5050"]
