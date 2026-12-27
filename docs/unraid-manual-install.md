# Unraid 手动安装 CamHub

本文介绍在 **Unraid** 上不使用 Docker Compose、完全通过 Unraid 网页手动创建容器安装 CamHub 服务端的步骤。适合 Unraid 6.12 / 7.x，已启用 Docker 服务。

> 数据安全提醒：`/config` 里的 `camhub.db` 和 `recording.key` 必须一起备份。`recording.key` 丢失后，旧录像将无法解密。

## 1. 准备数据目录

打开 Unraid 网页 → **工具（Tools）→ 终端（Terminal）**，执行：

```bash
mkdir -p /mnt/user/appdata/camhub/config
mkdir -p /mnt/user/appdata/camhub/recordings
```

## 2. 在 Unraid 网页创建容器

进入 Unraid 网页 → **Docker** → 点击 **Add Container（添加容器）**。

在 **存储库（Repository）** 一栏直接填写：

```text
ghcr.io/pino714/camhub:latest
```

**不需要在终端单独执行 `docker pull`**：点击页面底部 **Apply** 时，Unraid 会自动拉取 GitHub 上发布的镜像。镜像同时支持 amd64 / arm64，通用运行参数（数据目录、预览参数等）已内建在镜像中；录像保存策略（完整录像 / 仅移动侦测、分段时长、事件前后保留时长）可在启动后于 Web 或 App 设置页调整。

按下表填写其余项目：

进入 Unraid 网页 → **Docker** → 点击 **Add Container（添加容器）**，按下表填写：

| 项目 | 填写内容 |
| --- | --- |
| Name | `CamHub` |
| Repository | `ghcr.io/pino714/camhub:latest` |
| Network Type | `Host`（推荐；便于 ONVIF 扫描与组播） |
| Restart Policy | `unless-stopped` |
| Auto Start | 开启（或按需） |
| Extra Parameters | `--init`（可选，推荐） |

### 添加路径（Path）

点击 **Add Path** 两次：

| Name | Container Path | Host Path | Access Mode |
| --- | --- | --- | --- |
| Config | `/config` | `/mnt/user/appdata/camhub/config` | Read/Write |
| Recordings | `/recordings` | `/mnt/user/appdata/camhub/recordings` | Read/Write |

### 添加环境变量（Variable）

点击 **Add Variable**：

| Name | Key | Value |
| --- | --- | --- |
| TZ | `TZ` | `Asia/Shanghai` |
| Record Limit | `RECORDINGS_LIMIT_GB` | 录像容量上限（GB），一般填 `200` 或按硬盘空间调整；填 `0` 表示不限制 |

可选（只有需要通过额外密码保护 Web 时才加）：

| Key | Value |
| --- | --- |
| `WEB_USER` | 自定义用户名，例如 `admin` |
| `WEB_PASS` | 自定义强密码 |

> `CONFIG_DIR`、`RECORDINGS_DIR`、`SEGMENT_SECONDS`、`LIVE_*` 等变量已内建在镜像中，不需要添加；只有 `RECORDINGS_LIMIT_GB` 建议在 Unraid 中单独明确设置。`SEGMENT_SECONDS` 仅作为首次启动的默认分段值，日常请在 Web / App「设置 → 存储与录像」中调整录像保存策略。
>
> 如果 **Network Type** 选择 `Bridge` 而不是 `Host`，需要额外添加端口映射：Host Port `5050` → Container Port `5050`，Protocol `TCP`，并建议手动填写摄像头 IP。

### 添加端口（仅 Bridge 网络需要）

Network Type 为 `Bridge` 时点击 **Add Port**：

| Name | Host Port | Container Port | Protocol |
| --- | --- | --- | --- |
| Web | `5050` | `5050` | TCP |

填写完成后点击页面底部 **Apply（应用）**，Unraid 会创建并启动 `CamHub` 容器。

## 3. 验证安装

1. 在 Unraid → **Docker** 页面确认 `CamHub` 状态为运行中。
2. 点击 `CamHub` → **Logs**，应看到类似：

   ```text
   Uvicorn running on http://0.0.0.0:5050
   ```

3. 浏览器访问：

   ```text
   http://<Unraid的IP地址>:5050/api/health
   ```

   返回 `{"ok":true,"version":"1.10.0"}` 即服务端正常。

4. 打开 `http://<Unraid的IP地址>:5050`，在局域网内首次设置管理员密码。
5. 登录后进入「摄像头管理」，扫描或手动添加摄像头，填写 RTSP（以及可选子码流、ONVIF）地址。

## 4. 备份配置

建议定期备份 `/config`（包含数据库、录像密钥、日志、快照）：

```bash
mkdir -p /mnt/user/backups
tar czf /mnt/user/backups/camhub-config-$(date +%F).tar.gz -C /mnt/user/appdata/camhub config
```

录像文件在 `/mnt/user/appdata/camhub/recordings`，可按需使用备份工具同步。**恢复时必须同时恢复 `config/camhub.db` 和 `config/recording.key`**，否则无法查看历史加密录像。

## 5. 更新版本

更新前先备份 `/config`（见上一步）。到 Unraid **Docker** 页面：

1. 如果 `CamHub` 旁边出现 **Update（更新）** 提示，直接点击更新，Unraid 会自动拉取新镜像并重建容器。
2. 如果没有更新提示、但想强制拉取最新镜像，可在 Unraid 终端执行：

   ```bash
   docker pull ghcr.io/pino714/camhub:latest
   ```

   然后点击 `CamHub` → **Edit（编辑）** → **Apply** 重新创建容器。
3. 查看 Logs，并访问 `/api/health` 确认版本号。

## 6. 常见问题

| 现象 | 处理 |
| --- | --- |
| 页面打不开 | 确认容器已运行、Unraid IP 正确、防火墙未拦截 5050 端口 |
| 拉取镜像失败 | 检查 Unraid 能否访问 `ghcr.io`；确认镜像地址为 `ghcr.io/pino714/camhub:latest` |
| 扫描不到 ONVIF 设备 | 使用 Network Type `Host`；Bridge 模式下手动填写摄像头 IP 与 ONVIF 端口 |
| 日志提示端口占用 | 停止占用 5050 的容器，或在 Compose/Unraid 中修改端口映射 |
| 录像无法回放/拖动 | 检查录像目录是否可写；旧录像需按 README 使用 `python -m app.remux` 重封装 |
| 更换存储后旧录像打不开 | 确认 `config/recording.key` 与 `config/camhub.db` 已一并迁移 |

## 可选：本地构建镜像

仅在修改了源码或无法拉取 GHCR 镜像时需要：

```bash
mkdir -p /mnt/user/appdata/camhub-src
cd /mnt/user/appdata/camhub-src
git clone https://github.com/pino714/CamHub.git
cd CamHub/server
docker build -t camhub:local .
```

然后在上面的 Add Container 步骤中把 Repository 改为 `camhub:local`，其余配置不变。
