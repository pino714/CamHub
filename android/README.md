# CamHub Android 客户端

CamHub 是一款自建的局域网摄像头集中管理系统（[服务端](../server)），本目录是其原生 Android 客户端，使用 Java 编写，基于 ExoPlayer 播放录像。

## 功能

- **登录与账号安全**
  - 填写 CamHub 服务地址（如 `http://192.168.1.100:5050`）、用户名和密码登录；地址可省略 `http://`。
  - 支持「保持登录状态」、指纹/面容登录（Android Keystore 加密保存凭据，72 小时后需重新输入密码）。
  - 支持应用锁（指纹/面容），从后台切回前台会重新验证。
  - 按服务端账户权限自动隐藏无权限的页面和功能。
- **实时预览**
  - 自动九宫格预览墙：根据摄像头数量自动决定列数，支持网格 / 列表切换与「自动 / 高清 / 流畅」清晰度切换。
  - 点击摄像头进入竖屏「单路实况页」，默认非全屏；视频下方保留播放/暂停、声音、清晰度与全屏入口，并支持音量与画面拖动云台。
  - 实况页功能入口：云台控制（九方向、中心停止、复位、保存/恢复位置、1–5 档转速）、截图（保存至相册 `Pictures/CamHub`）、本地录制（保存至相册 `Movies/CamHub`）、画面翻转（APP 端 180°，同步作用于截图与本地录制）、镜头遮蔽（通过服务端 ONVIF 云台把镜头物理转向底部，开启前保存视角、关闭后恢复原视角）。
  - 全屏实时收听摄像头声音（复用服务端 fMP4 实时流，断流自动重连）。
- **录像回放**
  - 默认需要回放密码，支持指纹/面容解锁回放。
  - 摄像头和日期选择、按时间升序自动连播、24 小时时间轴（缩放 / 拖动 / 点击跳转）、指定时刻跳转。
  - 竖屏与全屏回放、0.5×–2.0× 倍速、进度条拖动、声音开关、全屏控制层自动隐藏。
  - 单段录像下载、连续下载队列、当天片段导出（MP4 保存到「下载/CamHub」）。
- **通知与设置**
  - 接收服务端「移动侦测 / 摄像头离线 / 恢复在线 / 存储空间不足」通知；点击移动侦测通知可打开对应摄像头画面。
  - App 内提供设置页：回放密码、修改登录密码、通知开关与类型/敏感度、免打扰时段、存储与录像（容量上限、保存完整录像或仅保存移动侦测视频、单段时长 1–30 分钟、事件前后保留时长可按秒或分钟设置）、账户管理等（取决于服务端权限）。

## 工程信息

| 项 | 值 |
| --- | --- |
| 包名 | `com.camhub.app` |
| 语言 | Java 11 |
| minSdk / targetSdk / compileSdk | 24 / 33 / 33 |
| 构建工具 | Gradle 8.5、Android Gradle Plugin 8.2.2 |
| 主要依赖 | AppCompat 1.6.1、Material 1.9.0、RecyclerView 1.3.1、ConstraintLayout 2.1.4、ExoPlayer 2.18.7 |
| 网络 | `HttpURLConnection` + `org.json`（无 OkHttp / Retrofit） |
| 明文 HTTP | 已开启 `usesCleartextTraffic`，用于局域网 `http://` 访问 |

## 目录结构

```
app/src/main/java/com/camhub/app/
├── ApiClient.java                  登录 / 会话 Cookie / JSON 请求 / 抓帧
├── Camera.java                     摄像头模型
├── Recording.java                  录像片段模型
├── LoginActivity.java              登录页
├── MainActivity.java               主界面（底部导航、应用锁、退出/刷新）
├── SettingsActivity.java           App 内设置页
├── AppNotifyService.java           通知轮询前台服务
├── NotifyBootReceiver.java         开机恢复通知服务
├── AppLock.java / BiometricGate.java  应用锁与指纹/面容验证
├── SecureTokenStore.java           Android Keystore 加密保存令牌/凭据
├── LiveFragment.java               实时预览墙
├── LiveAdapter.java / LiveTileView.java  预览墙适配器与瓦片
├── LiveFullscreenActivity.java     实时全屏（云台、声音）
├── CameraLiveActivity.java         竖屏单路实况页（云台、截图、录制、翻转、遮蔽）
├── LiveRecorder.java               本地 H.264 录制（MediaCodec + MediaMuxer）
├── LiveAudioPlayer.java            实时音频播放
├── PlaybackFragment.java           录像回放
├── PlaybackFullscreenActivity.java 全屏回放
├── PlaybackSpeed.java              回放倍速档位
├── TimelineView.java               24 小时回放时间轴
├── TimeJumpDialog.java             回放时间跳转弹窗
├── ClipExportDialog.java           片段导出弹窗
├── VideoDownloadManager.java       录像下载与保存
└── RecordingAdapter.java           回放列表适配器
```

## 构建

环境：JDK 17、Android SDK（platform 33、build-tools 34.0.0）、Gradle 8.5。

### Android Studio

使用 Android Studio 打开本目录，等待 Gradle 同步完成后运行或构建 APK。首次打开会自动生成 `local.properties`。

### 命令行

```bash
# 按本机实际路径修改 local.properties 中的 sdk.dir
echo "sdk.dir=/path/to/android-sdk" > local.properties

export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk

./gradlew :app:assembleDebug
# 或：gradle :app:assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`。

> Debug 包使用本机默认调试签名；正式发布请配置自己的签名与 release 构建。  
> 如果依赖下载缓慢，`settings.gradle` 已附带阿里云 Maven 镜像作为备用。

## 安装与使用

1. 将构建出的 APK 安装到 Android 手机（允许安装未知来源应用，或使用 `adb install`）。
2. 手机与 CamHub 服务端处于同一局域网，或通过 VPN / 反向代理访问服务端地址。
3. 首次打开先在服务端 Web 页面完成管理员初始密码设置，然后在 App 中填写服务地址（默认示例 `http://192.168.1.100:5050`）、用户名 `admin` 和密码登录。
4. 在「实时预览」查看画面；点击摄像头进入竖屏单路实况页，可使用云台、截图、录制、画面翻转和镜头遮蔽，或点全屏进入全屏预览与收听声音。
5. 在「录像回放」选择摄像头与日期，即可播放、拖动、倍速、下载或导出录像。

## 常见问题

| 现象 | 说明 / 处理 |
| --- | --- |
| 提示「尚未设置登录密码」 | 先在服务端 Web 页面完成首次设密（仅允许内网设置）。 |
| 无法连接服务器 | 确认手机与服务端网络互通、地址端口正确（默认 `5050`）、服务端正在运行。 |
| 登录后很快退回登录页 | 会话失效或服务端重启后重新登录即可。 |
| 预览显示暂无画面 | 摄像头未启用、离线或暂无新帧，可查看 Web 端日志。 |
| 回放无法拖动 | 旧版录像需先在服务端用 `python -m app.remux` 重封装；新版录像已为 faststart MP4。 |
