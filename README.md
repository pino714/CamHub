# CamHub

CamHub 是一套自托管的局域网摄像头集中管理系统：**服务端**负责接入 RTSP / ONVIF 摄像头、持续录像、移动侦测、加密存储与 Web 管理；**Android 客户端**负责随时查看实时画面、回放录像、接收通知。

> 适合家庭、工作室、小微场所等自建监控场景；不依赖第三方云服务，数据和录像都保存在你自己的服务器上。

## 下载 Android 客户端

最新 APK 与源码包请前往 [Releases](https://github.com/pino714/CamHub/releases) 下载。

- 当前服务端源码版本：**v1.13.0**；Android 客户端源码版本：**v1.7.2**（Android 7.0 及以上）。
- 安装后填写服务端地址（如 `http://192.168.1.100:5050`）即可登录。
- 也可以从 `android/` 目录按源码构建 APK，步骤见[下载与构建 Android 客户端](#下载与构建-android-客户端)。

## 功能概览

| 模块 | 能力 |
| --- | --- |
| 实时预览 | Web 与 App 实时画面，自动九宫格预览墙、清晰度切换、单画面遮罩、全屏预览；APP 单路实况页支持竖屏画框 + 播放/暂停、声音、清晰度、全屏，以及云台、截图、本地录制、画面翻转、镜头遮蔽（云台物理转向底部并保存/恢复视角） |
| 录像回放 | 按摄像头 / 日期查看，24 小时时间轴缩放与跳转、指定时刻跳转、自动连播、0.5×–2.0× 倍速、片段省略与导出、下载 |
| 云台控制 | ONVIF PTZ 方向、停止、变焦、预置位，全屏面板操作 |
| 移动侦测 | 基于子码流帧差检测，支持灵敏度、区域/时段、触发录像标记与事件记录 |
| 通知推送 | 通过 Android App 通知栏接收移动侦测、离线/恢复、空间不足等提醒；点击移动侦测通知直达对应画面 |
| 多账户与权限 | 管理员 / 普通用户、按摄像头分配权限（实时预览、录像回放、云台） |
| 安全 | 录像 AES 加密、录放密码、应用锁与指纹/面容解锁、会话管理、审计日志、异常告警 |
| 声音 | Web / App 实时收听；回放支持声音开关 |
| 设备接入 | 支持 TP-Link 及通用 RTSP / ONVIF 摄像头，支持主/子码流与自定义 ONVIF 地址 |
| 设置 | Web 设置页与 App 内置设置页：通知类型/敏感度、免打扰、账户与密码管理；存储与录像支持容量上限、保存完整录像或仅保存移动侦测视频、完整录像单段 1–30 分钟、事件前后保留时长（秒/分钟） |

## 项目结构

```
CamHub/
├── .github/workflows/
│   └── docker-image.yml    # 自动构建并发布 ghcr.io 镜像
├── server/                 # 服务端（Python / FastAPI）
│   ├── app/                # 后端代码与单页 Web 前端
│   ├── requirements.txt
│   ├── Dockerfile
│   ├── docker-compose.yml
│   └── .dockerignore
├── docs/
│   └── unraid-manual-install.md  # Unraid 手动安装步骤
├── android/                # Android 客户端（Java）
│   ├── app/src/main/java/com/camhub/app/
│   ├── app/src/main/res/
│   ├── build.gradle
│   ├── settings.gradle
│   └── gradlew
├── .gitignore
└── README.md
```

## 环境要求

- 服务端：Docker（推荐）或 Python 3.10+、ffmpeg / ffprobe
- 摄像头：RTSP 或 ONVIF（不同品牌兼容性见下文）
- Android 客户端：Android 7.0（API 24）及以上
- 手机与服务端需网络互通（同一局域网，或通过 VPN / 反向代理访问）

## 快速开始（服务端）

### 方式一：Docker Compose（直接拉取 GitHub 镜像，推荐）

`server/docker-compose.yml` 默认直接拉取 GitHub Actions 自动构建并发布的镜像 `ghcr.io/pino714/camhub:latest`，无需克隆源码、无需本地构建：

```bash
cd server
docker compose up -d
```

首次执行 `docker compose up -d` 时会自动拉取镜像，不需要额外执行 `docker compose pull`。访问 `http://<服务器IP>:5050`。升级时执行：

```bash
docker compose pull
docker compose up -d
```

> 如需基于本地源码修改后自行构建，请打开 `server/docker-compose.yml` 中的 `build` 注释，再执行 `docker compose up -d --build`。

默认数据目录：

| 容器路径 | 用途 | 宿主机挂载 |
| --- | --- | --- |
| `/config` | 数据库 `camhub.db`、录像密钥 `recording.key`、日志、预览与快照 | `./config` |
| `/recordings` | 加密录像文件 | `./recordings` |

> `network_mode: host` 便于 ONVIF 设备扫描与组播。如果不使用 host 网络，请删除 `network_mode` 并取消 `ports: "5050:5050"` 的注释，扫描时手动填写摄像头 IP。
> 首次启动后，请在 Web 页面内网设置管理员密码；`recording.key` 用于解密录像，**请与录像文件一起备份，丢失后旧录像将无法解密**。

### 方式二：Unraid 手动安装

不使用 Compose、通过 Unraid 网页创建容器的完整步骤见：

**[docs/unraid-manual-install.md](docs/unraid-manual-install.md)**

包含准备数据目录、Add Container 填写镜像地址（Apply 时自动拉取）、路径/环境变量/端口配置、验证、备份与更新步骤。

### 方式三：直接运行

```bash
cd server
python3 -m venv .venv && source .venv/bin/activate
pip install -r requirements.txt
# 需系统已安装 ffmpeg / ffprobe

export CONFIG_DIR=$PWD/config
export RECORDINGS_DIR=$PWD/recordings
uvicorn app.main:app --host 0.0.0.0 --port 5050
```

### 添加摄像头

1. 打开 Web 端，登录后进入「摄像头管理」，点击「扫描」或手动添加。
2. 填写名称、主码流 RTSP 地址（以及可选的子码流地址、ONVIF 地址）和摄像头账号密码。
3. 保存后服务端会为每路摄像头启动录像与移动侦测进程。

## 下载与构建 Android 客户端

**免编译安装：** 前往 [Releases](https://github.com/pino714/CamHub/releases) 下载最新 APK 安装即可（Android 7.0+）。

如需从源码构建，环境要求：JDK 17、Android SDK（platform 33、build-tools 34.0.0）、Android Studio 或 Gradle 8.5。

```bash
# 方式一：Android Studio 打开 android/ 目录，等待同步后运行
# 方式二：命令行
cd android
echo "sdk.dir=/path/to/Android/Sdk" > local.properties
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/Android/Sdk
./gradlew :app:assembleDebug
```

产物：`android/app/build/outputs/apk/debug/app-debug.apk`。`local.properties` 已被 `.gitignore` 排除，请勿提交。
更多客户端说明见 [`android/README.md`](android/README.md)。

## 配置说明（服务端）

通用参数已内建在 `server/Dockerfile` 的默认环境变量中，正常部署**不需要**在 Compose 或 Unraid 里逐项配置：

- 数据目录 `/config`、录像目录 `/recordings`
- 录像默认完整保存、每 5 分钟一段（可在 Web / App「设置 → 存储与录像」中调整保存策略）；容量上限默认 200 GB，可在 Compose 中通过 `RECORDINGS_LIMIT_GB` 调整
- 实时预览、移动侦测、低清预览帧等默认参数
- 默认时区 `Asia/Shanghai`

移动侦测、通知类型/敏感度、权限与账户、录像保存策略（完整录像 / 仅移动侦测视频、分段时长、事件前后保留时长）等日常设置直接在 Web 或 App「设置」中修改；录像容量上限也可在 Web 设置页临时调整，但推荐直接在 Compose 环境变量中固定。

通常只需要按需关注以下环境变量：

| 环境变量 | 默认值 | 什么时候需要改 |
| --- | --- | --- |
| `TZ` | `Asia/Shanghai` | 服务器不在中国时区时修改 |
| `RECORDINGS_LIMIT_GB` | `200` | 录像总容量上限（GB），超出后自动清理最旧录像；`0` 表示不限制 |
| `WEB_USER` / `WEB_PASS` | 未启用 | 可选：在登录页之外再加一层 HTTP Basic 认证（两项同时设置才生效） |
| `COOKIE_SECURE` | `0` | 通过 HTTPS 反向代理访问时设为 `1` |
| `TRUSTED_PROXIES` | 空 | 通过反向代理访问时填写代理 IP |

只有需要调整实时预览清晰度、移动侦测帧率等高级参数时，才修改 `server/Dockerfile` 中的 `ENV` 默认值；录像保存策略与分段时长请直接在 Web / App 设置页调整。修改镜像默认值后需重新构建镜像。

## 摄像头兼容性说明

- **TP-Link**：支持主码流（如 `stream1`）与子码流（`stream2`）；ONVIF 地址可填写 `IP:端口` 或完整 `http://.../onvif/device_service`。
- **通用 RTSP / ONVIF**：满足标准 RTSP 取流即可接入预览与录像；云台、事件等能力取决于摄像头 ONVIF 实现。ONVIF 云台优先使用自定义 ONVIF 地址，失败回退默认端口（80 / 2020）；Media1 取流失败时自动回退 Media2。
- **声音**：实时收听依赖摄像头 RTSP 包含音轨；不支持音频输出的摄像头无法对讲或收听。
- **双向对讲**：当前未实现（不同品牌摄像头音频回传协议差异较大，常见机型不开放标准 ONVIF 音频输出）。
- **其他品牌**：海康、大华、宇视等支持标准 RTSP / ONVIF 的机型通常可接入，具体以实测为准；私有协议或云端 SDK 才开放的功能不在支持范围内。

## 安全与隐私建议

- 部署在内网，不建议直接将 `5050` 端口暴露到公网；远程访问请使用 VPN、WireGuard / Tailscale 或带 HTTPS 的反向代理。
- 请勿使用演示地址、弱密码或默认密码；首次登录后立即为管理员设置强密码。
- 定期备份 `/config/camhub.db` 与 `/config/recording.key`（两者缺一不可恢复）。
- 公开仓库不包含任何真实摄像头地址、账号密码、数据库、录像、日志或密钥；提交前请检查 `git status`，避免把个人凭据与运行数据带入版本库。
- 移动侦测通过 App 轮询服务端通知接口实现，不依赖第三方推送服务；如需公网推送，请自行通过反向代理 / VPN 访问服务端。

## 故障排查

| 现象 | 可能原因与处理 |
| --- | --- |
| 页面打不开 | 检查容器是否运行（`docker compose ps`）、端口 5050 是否被占用、防火墙是否放行 |
| 扫描不到 ONVIF 设备 | 确认使用 `network_mode: host`；或手动填写摄像头 IP 与 ONVIF 端口 |
| 录像无法拖动 | 旧版录像需在服务端重封装：`python -m app.remux --help` |
| 实时预览黑屏 | 检查 RTSP 地址与账号密码、摄像头编码格式（建议 H.264）、ffmpeg 是否正常 |
| 移动端收不到通知 | 在 App 设置中开启通知权限与「APP 通知」，并确认系统未限制后台运行 |
| 更换服务器后旧录像打不开 | 确认已迁移 `recording.key` 与 `camhub.db` |
| 中文路径 / 时区异常 | 检查 `TZ` 与 `CAMHUB_TZ_OFFSET` 设置 |

## 参与贡献

欢迎提交 Issue 与 Pull Request。提交前请：

1. 不要提交任何真实 IP、账号密码、Token、摄像头名称、录像或数据库文件；
2. 服务端改动请通过 `python3 -m py_compile app/*.py` 与基本功能验证；
3. Android 改动请附构建说明与测试机型。

## 许可证

本项目基于 [MIT License](LICENSE) 开源。
