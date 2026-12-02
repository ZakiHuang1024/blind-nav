package nav.blind.voice.volc

/**
 * 火山语音 WebSocket 二进制帧常量和事件号。
 *
 * 来源：豆包流式语音识别 / 双向流式语音合成 WebSocket 文档
 * - ASR 双流：wss://openspeech.bytedance.com/api/v3/sauc/bigmodel_async
 * - TTS 双流：wss://openspeech.bytedance.com/api/v3/tts/bidirection
 * （`/api/v3/plan/...` 是方舟 Agent Plan 的专用入口，控制台 Key 走不通）
 *
 * 帧结构（v1，4 字节头 + 可选事件号/序号 + 4 字节包长 + 包体）：
 * ```
 * +0  version(4bit) | headerSize(4bit，单位 4 字节)
 * +1  msgType(4bit) | flags(4bit)
 * +2  serialization(4bit) | compression(4bit)
 * +3  reserved
 * +4  可选：event / errorCode（4 字节，大端）
 * +8  可选：sequence（4 字节，大端）
 * +N  4 字节 payload 长度（大端）
 * +N+4 payload（gzip 或裸数据）
 * ```
 */
object VolcProtocol {

    const val VERSION = 0b0001

    /** header 长度，单位是 4 字节；1 表示 4 字节。 */
    const val HEADER_SIZE_WORDS = 0b0001

    object MsgType {
        const val FULL_CLIENT_REQUEST = 0b0001
        const val AUDIO_ONLY_REQUEST = 0b0010
        const val FULL_SERVER_RESPONSE = 0b1001
        const val AUDIO_ONLY_RESPONSE = 0b1011
        const val ERROR = 0b1111
    }

    object Flags {
        const val NO_SEQUENCE = 0b0000
        const val POSITIVE_SEQUENCE = 0b0001
        const val LAST_NO_SEQUENCE = 0b0010
        const val NEGATIVE_SEQUENCE = 0b0011
        const val WITH_EVENT = 0b0100
    }

    object Serialization {
        const val RAW = 0b0000
        const val JSON = 0b0001
    }

    object Compression {
        const val NONE = 0b0000
        const val GZIP = 0b0001
    }

    /** 事件号。客户端发送与服务器回包共用这套编号。 */
    object Event {
        // 连接
        const val START_CONNECTION = 1
        const val FINISH_CONNECTION = 2
        const val CONNECTION_STARTED = 50
        const val CONNECTION_FAILED = 51
        const val CONNECTION_FINISHED = 52

        // 会话
        const val START_SESSION = 100
        const val FINISH_SESSION = 102
        const val SESSION_STARTED = 150
        const val SESSION_FINISHED = 152
        const val SESSION_FAILED = 153

        // 音频/文本请求
        const val TASK_REQUEST = 200
        const val USAGE_RESPONSE = 154
    }
}

/** 一帧已经解出来的数据。[errorCode] 只在 [VolcProtocol.MsgType.ERROR] 时有值。 */
data class VolcFrame(
    val msgType: Int,
    val flags: Int,
    val serialization: Int,
    val compression: Int,
    val event: Int?,
    val sequence: Int?,
    val payload: ByteArray,
    val errorCode: Int? = null
) {
    // data class + ByteArray 需要手写 equals/hashCode 才有意义；测试只比字段，这里给个可读串
    override fun toString(): String =
        "VolcFrame(type=$msgType, flags=$flags, event=$event, seq=$sequence, " +
            "err=$errorCode, bytes=${payload.size})"
}
