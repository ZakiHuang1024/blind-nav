# 中文开放 TTS 验收说明

问路优先通过安卓设备的中文引擎合成。以下桥接用于需要云端播报的场景，例如体验问答音色，或为没有可用中文引擎的问路设备配置后备服务。协议为

```text
POST /v1/audio/speech
```

正式 APK 默认不启用公共演示服务。当前流程只用于低频人工验收。

## 一、默认启动：不缓存

先确认当前终端没有设置 `OPEN_TTS_CACHE_DIR`。新开终端即可，也可以执行：

```powershell
Remove-Item Env:OPEN_TTS_CACHE_DIR -ErrorAction SilentlyContinue
```

在仓库根目录启动本机桥接：

```powershell
python tools/tts_bridge.py
```

桥接只监听：

```text
http://127.0.0.1:8765
```

不会默认生成 WAV 或记录播报文字。

## 二、连接模拟器

另开终端执行：

```powershell
adb reverse tcp:8765 tcp:8765
```

在 `local.properties` 中填写 debug 验收配置：

```properties
open.tts.url=http://127.0.0.1:8765/v1/audio/speech
open.tts.voice=0
open.tts.model=kokoro
```

这些值对应：

```text
BuildConfig.OPEN_TTS_URL
BuildConfig.OPEN_TTS_VOICE
BuildConfig.OPEN_TTS_MODEL
```

本地桥不需要 API Key。`speech.api.key` 保持为空。它属于原火山商业语音通道，
不得复用于开放 TTS。

Release 构建中的 `OPEN_TTS_URL`、`OPEN_TTS_VOICE`、`OPEN_TTS_MODEL`
保持为空。公共 Space 地址不得进入正式 APK。

## 三、桥接健康检查

浏览器或 PowerShell 打开：

```powershell
Invoke-RestMethod http://127.0.0.1:8765/health
```

正常时应返回 `ok: true`。

桥接会自动完成以下两步，并复用同一个 `session_hash`：

1. 调用官方 `update_model_dropdown`，等待动态普通话模型列表完成。
2. 调用官方 `process` 合成短句。

如果仍看到 `event:error`，先确认已经重启最新版 `tools/tts_bridge.py`。

## 四、可选：保存公开样片

只有需要给其他同事重听公开样片时，才设置缓存目录。不要用真实用户的行程或地址做样片。

```powershell
$env:OPEN_TTS_CACHE_DIR = 'D:\Dev\BlindNav\demo\open-services'
python tools/tts_bridge.py
```

每次成功合成会生成：

- 一个 `.wav` 文件
- 一个同名 `.json` 元数据文件

JSON 记录 UTC 成功时间、Space、模型、许可证、事件 ID、来源音频 URL、
语音长度和原文 SHA-256。JSON 不记录原始句子。

WAV 本身会包含实际播报内容，可能说出地名、道路名或路线信息。缓存目录仅限本机验收，
不要提交仓库，不要设置到生产环境，也不要用包含个人行程的句子生成样片。

验收结束后可清除当前终端设置：

```powershell
Remove-Item Env:OPEN_TTS_CACHE_DIR
```

## 五、模型与许可证

- 官方 Space：`k2-fsa/text-to-speech`
- Space 代码和 Space 卡：Apache-2.0
- 上游模型：`csukuangfj/kokoro-multi-lang-v1_1`
- 权重来源：`hexgrad/Kokoro-82M-v1.1-zh`
- 权重许可证：Apache-2.0
- k2-fsa / sherpa-onnx 代码许可证：Apache-2.0

官方 Space 是公开演示服务，没有可用性保证。仅用于极低频人工验收，不用于团队常驻后端。

## 六、自托管

自托管服务只要实现标准 `POST /v1/audio/speech`，即可直接替换
`open.tts.url`。客户端支持：

- WAV PCM16
- OpenAI 标准 24 kHz 单声道 PCM16
- 可选 `Authorization: Bearer`，但该 Key 必须来自自托管服务本身，不能复用其他商业服务

Android 对开放 TTS 的读取超时为 48 秒，连接超时为 8 秒。
