plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val localSettings = rootProject.file("local.properties").takeIf { it.isFile }?.readLines().orEmpty()

fun localValue(key: String): String {
    val line = localSettings.firstOrNull { it.startsWith("$key=") } ?: return ""
    return line.substringAfter("=").trim()
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
}

val gitSha = providers.gradleProperty("buildRevision").orElse(providers.provider {
    try {
        providers.exec {
            workingDir(rootProject.projectDir)
            commandLine("git", "rev-parse", "--short", "HEAD")
        }.standardOutput.asText.get().trim()
    } catch (_: Exception) {
        "unknown"
    }
}).get().takeIf { it.matches(Regex("[0-9a-f]{7,40}")) } ?: "unknown"

android {
    namespace = "nav.blind"
    compileSdk = 34

    defaultConfig {
        manifestPlaceholders["launcherLabel"] = "@string/app_name"
        applicationId = "nav.blind"
        minSdk = 24
        targetSdk = 34
        versionCode = 4
        versionName = "0.2.3"
        buildConfigField("String", "BAIDU_MAP_AK", "\"${localValue("baidu.map.ak")}\"")
        buildConfigField("String", "LLM_PROVIDER", "\"${localValue("llm.provider")}\"")
        buildConfigField("String", "LLM_API_KEY", "\"${localValue("llm.api.key")}\"")
        buildConfigField("String", "LLM_MODEL", "\"${localValue("llm.model")}\"")
        buildConfigField("String", "LLM_BASE_URL", "\"${localValue("llm.base.url")}\"")
        // 豆包语音（火山引擎控制台 Key，非 Agent Plan）。只填 local.properties，不进 git。
        // 实测：plan 入口对该 Key 返回 401，标准入口才是可用端点。
        buildConfigField("String", "SPEECH_API_KEY", "\"${localValue("speech.api.key")}\"")
        buildConfigField("String", "SPEECH_ASR_URL", "\"wss://openspeech.bytedance.com/api/v3/sauc/bigmodel_async\"")
        buildConfigField("String", "SPEECH_TTS_URL", "\"wss://openspeech.bytedance.com/api/v3/tts/bidirection\"")
        // 云端 TTS 实际走 HTTP 单向流（返回 PCM，直接喂 AudioTrack）
        buildConfigField("String", "SPEECH_TTS_HTTP_URL", "\"${localValue("speech.tts.http.url").ifBlank { "https://openspeech.bytedance.com/api/v3/tts/unidirectional" }}\"")
        buildConfigField("String", "SPEECH_ASR_RESOURCE_ID", "\"${localValue("speech.asr.resource").ifBlank { "volc.seedasr.sauc.duration" }}\"")
        buildConfigField("String", "SPEECH_TTS_RESOURCE_ID", "\"${localValue("speech.tts.resource").ifBlank { "seed-tts-2.0" }}\"")
        buildConfigField("String", "SPEECH_TTS_VOICE", "\"${localValue("speech.tts.voice")}\"")
        buildConfigField("String", "GIT_SHA", "\"$gitSha\"")
    }

    buildTypes {
        debug {
            buildConfigField("String", "OPEN_GEOCODER_URL", "\"${localValue("open.geocoder.url")}\"")
            buildConfigField("String", "OPEN_ROUTER_URL", "\"${localValue("open.router.url")}\"")
            buildConfigField("String", "OPEN_TTS_URL", "\"${localValue("open.tts.url")}\"")
            buildConfigField("String", "OPEN_TTS_VOICE", "\"${localValue("open.tts.voice")}\"")
            buildConfigField("String", "OPEN_TTS_MODEL", "\"${localValue("open.tts.model")}\"")
            applicationIdSuffix = ".preview"
            versionNameSuffix = "-preview"
            resValue("string", "preview_app_name", "视障辅助·测试版")
            manifestPlaceholders["launcherLabel"] = "@string/preview_app_name"
        }
        release {
            buildConfigField("String", "OPEN_GEOCODER_URL", "\"\"")
            buildConfigField("String", "OPEN_ROUTER_URL", "\"\"")
            buildConfigField("String", "OPEN_TTS_URL", "\"\"")
            buildConfigField("String", "OPEN_TTS_VOICE", "\"\"")
            buildConfigField("String", "OPEN_TTS_MODEL", "\"\"")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 正式包不把密钥编进 APK：语音 / 大模型 Key 只进 debug 包，release 留空。
            // 客户端拿不到 Key 会自动走本地语音与离线降级；正式上线前应改成后端代理取 Key。
            buildConfigField("String", "SPEECH_API_KEY", "\"\"")
            buildConfigField("String", "LLM_API_KEY", "\"\"")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    androidResources {
        // tflite 模型不压缩，否则需要额外拷贝才能用 memory-map
        noCompress += "tflite"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.lifecycle:lifecycle-service:2.8.6")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")

    // CameraX
    val camerax = "1.3.4"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")

    // TensorFlow Lite（YOLO11n 推理）
    implementation("org.tensorflow:tensorflow-lite:2.16.1")

    // 火山流式 ASR 走 WebSocket，用 okhttp 而不是自己手搓握手
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // 决策层纯 Kotlin 单元测试
    testImplementation("junit:junit:4.13.2")
    // 单测里要真的解析 JSON；安卓的 org.json 在 JVM 测试里只是桩
    testImplementation("org.json:json:20240303")
}
