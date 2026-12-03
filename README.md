# 视障辅助 · Android 团队测试版

帮助视障用户在熟悉路线上留意近处障碍。打开「看看周围」后，手机在本地识别画面中的人、车、椅子等物体，用中文提示镜头相对方位。点击「听听眼前有什么」可获取当前画面摘要。

| 首页入口 | 试用条件 |
| --- | --- |
| 看看周围（离线） | 后置摄像头、相机权限，中文播报需要可用的系统 TTS 引擎及中文语音数据 |
| 开始导航 | 开放地图或百度路线均需要网络与定位权限，配置方式见下文 |
| 问问阿珍 | 联网问答依赖大模型服务，云端语音按需配置 |

当前交付平台为 Android。iOS 和原生 HarmonyOS 仍处于规划阶段。单目框高只用于粗分远近。台阶、坑洞和盲道不在当前模型的类别中。没有播报时仍可能有障碍，灯色提示也不能判断是否可以过街。

## 0.2.3-preview 本地体验

- 首页可直接输入目的地，再点输入框旁的发送按钮或键盘上的前往。首次授权和服务启动时会保留输入。
- 试问「能带我去市图书馆吗？」。出现两个地点时可说「第二个」，确认时可改口说「不是那家，我想去市博物馆」。使用真实地点搜索和步行路线需要配置地图服务。
- 在「看看周围」中，可用公交车样片对比简短的近障提示与按下「听听眼前有什么」后的场景摘要。系统中文语音引擎和已安装音色会影响听感。

### 免密钥试听在线问路

本地预览采用 Photon 查找地点、Valhalla 规划步行路线，两者使用 OpenStreetMap 数据。将下面两行写入项目根目录的 `local.properties`，重新构建调试包。搜索会向地名服务发送地名和附近坐标，规划路线会向路线服务发送起终点。

```properties
open.geocoder.url=https://photon.komoot.io
open.router.url=https://valhalla1.openstreetmap.de
```

问路、改目的地和路线确认优先用设备上的中文语音，可以直接试听。模拟器预装 sherpa-onnx 的 Matcha 中文引擎。团队安卓手机可从 [sherpa-onnx 官方引擎列表](https://k2-fsa.github.io/sherpa/onnx/tts/apk-engine.html)选择匹配 CPU 的中文 APK，安装后在系统「文字转语音」设置为首选引擎，并点系统的试听按钮确认。新输入的地名也能在设备上合成，无需密钥或语音桥接。地图查询仍需联网。

如果配置了云端语音，本地问路无法播报时可使用它补播。场景问答仍可使用云端音色。公共 Kokoro 试听、桥接配置和语音数据流见[云端中文试听说明](tools/README-open-tts.md)。紧急障碍提醒始终使用设备语音。

1. 将模拟器定位到厦门大学西侧（经度 118.0885，纬度 24.4416），在首页输入「能带我去南普陀寺吗」。
2. 选中南普陀寺，听到步行距离和时间后点「去这里」。
3. 导航中点「改目的地」，输入「白城沙滩」。听完新路线后点「改用新路线」。放弃修改可返回原路线。

应用显示可点击的地图署名。公开服务有各自的使用限制。扩展到多人持续使用时可部署自己的 Photon、Valhalla 和语音服务，服务器运行成本由部署方承担。[Photon](https://github.com/komoot/photon) · [Valhalla 公共演示](https://github.com/valhalla/valhalla#demo-server) · [OpenStreetMap 署名和许可](https://www.openstreetmap.org/copyright)

## 0.2.2-preview 团队试用

- 在「看看周围」中，公交车或卡车缺少直接测距数据、可见框高达到画面高度的 80% 时，会触发近处紧急提醒。请分别试画面左、中、右侧，记录中文方位和播报时机。这个阈值是画面占比，实际提醒距离随镜头和视角变化。
- 连续出现多种提示时，优先播报仍有效的紧急提醒。可留意路线播报与紧急提醒同时出现时的顺序。
- 导航末段涉及过街时，结合定位精度和对岸位置判断到达。偏航重算失败时会暂停旧路线指引，等待重新规划。
- 暂停麦克风后可继续听播报，恢复收音需主动操作。退出场景问答后，之前的回答会取消，不再朗读。

团队成员可从 [GitHub Releases](https://github.com/ZakiHuang1024/blind-nav/releases/tag/v0.2.2-preview) 下载预览 APK，覆盖安装上一版。实地体验请先由同行者陪同，记录手机型号、相机朝向和漏报或误报的情形。

## 从克隆到运行

准备 JDK 17 和 Android SDK。在 SDK Manager 安装 Android 14（API 34）、Build-Tools 34.0.0 和 Platform-Tools。使用仓库内的 Gradle 8.7 Wrapper。首次构建需要联网下载依赖。Windows 建议使用简短的英文工程路径。

~~~powershell
git clone https://github.com/ZakiHuang1024/blind-nav.git
cd blind-nav
.\gradlew.bat testDebugUnitTest assembleDebug
~~~

macOS 或 Linux 使用 `./gradlew testDebugUnitTest assembleDebug`。Android Studio 可直接打开仓库根目录，Gradle JDK 选择 17。如命令行未找到 SDK，设置 `ANDROID_HOME` 或在本地 `local.properties` 中配置 `sdk.dir`。仓库已包含测试权重，离线识别无需服务密钥。

产物位于 `app/build/outputs/apk/debug/app-debug.apk`。连接设备或启动模拟器后运行 `adb install -r app/build/outputs/apk/debug/app-debug.apk`。应用名为「视障辅助·测试版」，包名为 `nav.blind.preview`，可以与原样例并存。

## 在电脑上试近处提醒

1. 在 Android Studio 的 Device Manager 启动带后置摄像头的虚拟设备。使用电脑摄像头时，在该设备的相机设置中选择 Webcam，再启动设备。
2. 打开「视障辅助·测试版」→「看看周围」，允许相机。等待状态变为「正在识别周围物品」。
3. 坐在原地，让人或椅子分别出现在后摄画面的左侧、中央和右侧。比较画面、中文方位和提示时机。让目标在画面中变大，再观察是否出现「近处」提醒。
4. 点击「听听眼前有什么」。听不到声音时，先在模拟器的系统语音合成设置中试听中文，并检查媒体音量。使用固定图片时目标位置不会改变；震动触感需用真机体验。

## 代码导览

业务源码位于 `app/src/main/java/nav/blind/`，JVM 测试位于 `app/src/test/`。

| 目录或入口 | 职责 |
| --- | --- |
| `ExploreActivity`、`ui/` | 离线识别会话、相机选择和统一的 CameraX RGBA 分析流 |
| `ml/`、`pipeline/` | 模型加载、补边与坐标还原、结果解码、画面健康状态和帧处理 |
| `decision/` | 归一化检测框、类别名称、距离估计、风险分级和跨帧去重，支持纯 Kotlin 测试 |
| `audio/`、`feedback/` | 音频优先级、打断与过期处理、系统中文 TTS 和震动 |
| `service/`、`guide/`、`ajin/`、`voice/` | 导航前台服务、步行引导、问答和语音服务接入 |

## 配置可选的联网功能

以下键只写入本机根目录的 `local.properties`。只测试「看看周围」时可全部留空。

| 功能 | 配置项 |
| --- | --- |
| 百度路线 | `baidu.map.ak` |
| 问答服务 | `llm.provider`、`llm.api.key`，可选 `llm.model`、`llm.base.url` |
| 火山语音 | `speech.api.key`，可选 `speech.asr.resource`、`speech.tts.resource`、`speech.tts.voice`、`speech.tts.http.url` |

调试构建会将已填写的服务配置编入 APK，团队分享请使用空配置构建。Release 构建清空语音及大模型密钥，地图 AK 仍取本地配置。

## 协作与验证

从 `main` 创建任务分支。改动识别和播报时，在 PR 写明使用的画面、预期提示、实际结果，以及使用的是真机还是模拟器。Android 工作流在推送到 `main` 和提交 PR 时校验模型、运行 Android Lint 和 JVM 测试并构建调试包。真实云端 ASR 测试在缺少服务密钥时自动跳过。

- [产品调研与首批试用设计](docs/产品调研与试用设计.md)
- [开发规则、备份和恢复命令](docs/开发执行规则.md)
- [模型输入输出与替换注意事项](app/src/main/assets/README.md)
