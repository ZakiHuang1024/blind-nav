package nav.blind.voice.volc

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * 火山语音帧编解码。纯 Kotlin，不碰网络，JVM 单测覆盖。
 *
 * 为什么先做这一层：协议错一个 bit 就是连不上/解不出字，而这层能离线验证；
 * 网络客户端等真 Key 到位再接，避免把没验证过的东西塞进主流程。
 */
object VolcFrameCodec {

    fun encode(frame: VolcFrame): ByteArray {
        val payload = when (frame.compression) {
            VolcProtocol.Compression.GZIP -> gzip(frame.payload)
            else -> frame.payload
        }
        val out = ByteArrayOutputStream(payload.size + 16)
        out.write(VolcProtocol.VERSION shl 4 or VolcProtocol.HEADER_SIZE_WORDS)
        out.write(frame.msgType shl 4 or frame.flags)
        out.write(frame.serialization shl 4 or frame.compression)
        out.write(0)
        val eventValue = frame.errorCode ?: frame.event
        if (eventValue != null) out.write(intBytes(eventValue))
        frame.sequence?.let { out.write(intBytes(it)) }
        out.write(intBytes(payload.size))
        out.write(payload)
        return out.toByteArray()
    }

    fun decode(bytes: ByteArray): VolcFrame {
        require(bytes.size >= 8) { "帧太短：${bytes.size}" }

        val b0 = bytes[0].toInt() and 0xFF
        val version = b0 shr 4
        require(version == VolcProtocol.VERSION) { "不认识的协议版本：$version" }
        val headerWords = (b0 and 0x0F).coerceAtLeast(1)

        val b1 = bytes[1].toInt() and 0xFF
        val msgType = b1 shr 4
        val flags = b1 and 0x0F

        val b2 = bytes[2].toInt() and 0xFF
        val serialization = b2 shr 4
        val compression = b2 and 0x0F

        // 错误帧固定带 4 字节错误码，不看 flags
        val isError = msgType == VolcProtocol.MsgType.ERROR
        var pos = headerWords * 4
        var errorCode: Int? = null
        if (isError) {
            require(bytes.size >= 8) { "缺错误码" }
            errorCode = readInt(bytes, 4)
            pos = 8
        }

        var event: Int? = null
        var sequence: Int? = null

        if (!isError && (flags and VolcProtocol.Flags.WITH_EVENT) != 0) {
            require(bytes.size >= pos + 4) { "缺事件号" }
            event = readInt(bytes, pos)
            pos += 4
        }
        // 序号只在 flags 的最低位为 1 时才有（0b0001 正序号 / 0b0011 负序号）；
        // 0b0010 只是“最后一包”标记，后面直接跟包长，不能按序号读
        if (!isError && (flags and 0b0001) != 0) {
            require(bytes.size >= pos + 4) { "缺序号" }
            sequence = readInt(bytes, pos)
            pos += 4
        }

        require(bytes.size >= pos + 4) { "缺包长" }
        val size = readInt(bytes, pos)
        pos += 4
        require(size >= 0 && bytes.size >= pos + size) { "包体长度不对：$size" }

        var payload = bytes.copyOfRange(pos, pos + size)
        if (compression == VolcProtocol.Compression.GZIP) payload = gunzip(payload)

        return VolcFrame(
            msgType = msgType,
            flags = flags,
            serialization = serialization,
            compression = compression,
            event = if (isError) null else event,
            sequence = sequence,
            payload = payload,
            errorCode = errorCode
        )
    }

    /** 客户端一帧：带事件号 + JSON 包体，gzip 压缩。 */
    fun eventFrame(
        msgType: Int,
        event: Int,
        json: ByteArray,
        sequence: Int? = null,
        compress: Boolean = true
    ): ByteArray = encode(
        VolcFrame(
            msgType = msgType,
            flags = VolcProtocol.Flags.WITH_EVENT,
            serialization = VolcProtocol.Serialization.JSON,
            compression = if (compress) VolcProtocol.Compression.GZIP else VolcProtocol.Compression.NONE,
            event = event,
            sequence = sequence,
            payload = json
        )
    )

    /**
     * 大模型流式识别（`/api/v3/sauc/`）的第一帧：full client request，没有事件号也没有序号。
     * 这一帧的 JSON 里带采样率、模型名、是否返回分句等会话参数。
     */
    fun fullClientRequest(json: ByteArray, compress: Boolean = true): ByteArray = encode(
        VolcFrame(
            msgType = VolcProtocol.MsgType.FULL_CLIENT_REQUEST,
            flags = VolcProtocol.Flags.NO_SEQUENCE,
            serialization = VolcProtocol.Serialization.JSON,
            compression = if (compress) VolcProtocol.Compression.GZIP else VolcProtocol.Compression.NONE,
            event = null,
            sequence = null,
            payload = json
        )
    )

    /**
     * 音频帧：裸 PCM，不带序号（官方示例就是 flags=0b0000）。
     * 最后一包用 0b0010 标记，同样不带序号——带序号会被服务端判成协议错误。
     */
    fun audioFrame(pcm: ByteArray, last: Boolean = false): ByteArray = encode(
        VolcFrame(
            msgType = VolcProtocol.MsgType.AUDIO_ONLY_REQUEST,
            flags = if (last) {
                VolcProtocol.Flags.LAST_NO_SEQUENCE
            } else {
                VolcProtocol.Flags.NO_SEQUENCE
            },
            serialization = VolcProtocol.Serialization.RAW,
            compression = VolcProtocol.Compression.NONE,
            event = null,
            sequence = null,
            payload = pcm
        )
    )

    private fun intBytes(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(value).array()

    private fun readInt(bytes: ByteArray, offset: Int): Int =
        ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.BIG_ENDIAN).int

    private fun gzip(raw: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream(raw.size / 2 + 16)
        GZIPOutputStream(bos).use { it.write(raw) }
        return bos.toByteArray()
    }

    private fun gunzip(raw: ByteArray): ByteArray =
        GZIPInputStream(raw.inputStream()).use { it.readBytes() }
}
