package nav.blind.audio

import org.json.JSONObject

internal data class PcmAudioData(
    val sampleRate: Int,
    val channelCount: Int,
    val pcm16: ByteArray
)

/** OpenAI /v1/audio/speech 的请求体和 WAV/PCM16 响应解析。 */
internal object OpenAiTtsResponse {

    private const val DEFAULT_PCM_SAMPLE_RATE = 24_000
    private const val PCM_FORMAT = 1

    fun requestBody(text: String, model: String, voice: String): String = JSONObject().apply {
        put("model", model)
        put("input", text)
        put("voice", voice)
        put("response_format", "wav")
    }.toString()

    fun decode(body: ByteArray, contentType: String?): PcmAudioData {
        if (body.size < 2) throw IllegalArgumentException("音频响应为空")
        if (isWave(body)) return parseWave(body)

        val type = contentType.orEmpty().substringBefore(';').trim().lowercase()
        if (type.contains("wav")) return parseWave(body)
        if (
            type.isEmpty() ||
            type.contains("pcm") ||
            type.contains("l16") ||
            type.contains("octet-stream")
        ) {
            return rawPcm(body)
        }
        throw IllegalArgumentException("不支持的音频类型: $type")
    }

    private fun rawPcm(body: ByteArray): PcmAudioData {
        if (body.size % BYTES_PER_MONO_FRAME != 0) {
            throw IllegalArgumentException("PCM16 字节数不是完整采样帧")
        }
        return PcmAudioData(
            sampleRate = DEFAULT_PCM_SAMPLE_RATE,
            channelCount = 1,
            pcm16 = body
        )
    }

    private fun parseWave(body: ByteArray): PcmAudioData {
        require(body.size >= WAVE_HEADER_BYTES) { "WAV 文件过短" }
        require(ascii(body, 0, 4) == "RIFF" && ascii(body, 8, 4) == "WAVE") {
            "不是 RIFF/WAVE 文件"
        }

        var format: WaveFormat? = null
        var dataOffset = -1
        var dataSize = -1
        var offset = 12
        while (offset + 8 <= body.size) {
            val chunkId = ascii(body, offset, 4)
            val chunkSize = le32(body, offset + 4)
            require(chunkSize >= 0) { "WAV chunk 长度无效" }
            val payload = offset + 8
            val end = payload.toLong() + chunkSize
            require(end <= body.size.toLong()) { "WAV chunk 越界: $chunkId" }

            if (chunkId == "fmt " && chunkSize >= 16) {
                val formatTag = le16(body, payload)
                val channels = le16(body, payload + 2)
                val sampleRate = le32(body, payload + 4)
                val bitsPerSample = le16(body, payload + 14)
                format = WaveFormat(formatTag, channels, sampleRate, bitsPerSample)
            } else if (chunkId == "data") {
                dataOffset = payload
                dataSize = chunkSize
            }
            offset = payload + chunkSize + (chunkSize and 1)
        }

        val fmt = format ?: throw IllegalArgumentException("WAV 缺少 fmt chunk")
        require(fmt.formatTag == PCM_FORMAT) { "只支持整数 PCM WAV" }
        require(fmt.channels == 1 || fmt.channels == 2) { "只支持单声道或双声道 WAV" }
        require(fmt.sampleRate > 0) { "WAV 采样率无效" }
        require(fmt.bitsPerSample == 16) { "只支持 PCM16 WAV" }
        require(dataOffset >= 0 && dataSize > 0) { "WAV 缺少音频数据" }
        val frameBytes = fmt.channels * BYTES_PER_SAMPLE
        require(dataSize % frameBytes == 0) { "WAV 数据不是完整采样帧" }

        return PcmAudioData(
            sampleRate = fmt.sampleRate,
            channelCount = fmt.channels,
            pcm16 = body.copyOfRange(dataOffset, dataOffset + dataSize)
        )
    }

    private fun isWave(body: ByteArray): Boolean =
        body.size >= WAVE_HEADER_BYTES &&
            ascii(body, 0, 4) == "RIFF" &&
            ascii(body, 8, 4) == "WAVE"

    private fun ascii(bytes: ByteArray, offset: Int, length: Int): String =
        String(bytes, offset, length, Charsets.US_ASCII)

    private fun le16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or
            ((bytes[offset + 1].toInt() and 0xff) shl 8)

    private fun le32(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or
            ((bytes[offset + 1].toInt() and 0xff) shl 8) or
            ((bytes[offset + 2].toInt() and 0xff) shl 16) or
            ((bytes[offset + 3].toInt() and 0xff) shl 24)

    private data class WaveFormat(
        val formatTag: Int,
        val channels: Int,
        val sampleRate: Int,
        val bitsPerSample: Int
    )

    private const val WAVE_HEADER_BYTES = 12
    private const val BYTES_PER_SAMPLE = 2
    private const val BYTES_PER_MONO_FRAME = 2
}
