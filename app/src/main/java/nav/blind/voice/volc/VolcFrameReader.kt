package nav.blind.voice.volc

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 增量帧读取器：把 WebSocket 消息流拼成完整的火山帧。
 *
 * 为什么需要：服务端会把一帧拆到多条 WS 消息里发（实测首帧 80 字节 + 后续片段），
 * 直接对每条消息调 [VolcFrameCodec.decode] 会算错长度、把后面的数据全解成乱码。
 *
 * 纯 Kotlin，不碰网络，JVM 单测覆盖。
 */
class VolcFrameReader {

    private var buffer = ByteArray(0)

    /** 喂一段字节，返回这次能拼出的所有完整帧（可能 0 个）。 */
    fun feed(chunk: ByteArray): List<VolcFrame> {
        if (chunk.isNotEmpty()) buffer += chunk
        val out = ArrayList<VolcFrame>(2)
        while (true) {
            val frame = tryTake() ?: break
            out.add(frame)
        }
        return out
    }

    /** 清空未拼完的残留（重连时用）。 */
    fun reset() {
        buffer = ByteArray(0)
    }

    private fun tryTake(): VolcFrame? {
        if (buffer.size < 8) return null
        val b1 = buffer[1].toInt() and 0xFF
        val msgType = b1 shr 4
        val flags = b1 and 0x0F

        var pos = 4
        if (msgType == VolcProtocol.MsgType.ERROR) {
            pos = 8 // 错误帧固定带 4 字节错误码
        } else {
            if ((flags and VolcProtocol.Flags.WITH_EVENT) != 0) pos += 4
            // 序号只在最低位为 1 时存在；0b0010 只是“最后一包”标记
            if ((flags and 0b0001) != 0) pos += 4
        }
        if (buffer.size < pos + 4) return null

        val size = ByteBuffer.wrap(buffer, pos, 4).order(ByteOrder.BIG_ENDIAN).int
        if (size < 0) {
            // 头部坏了，丢掉一个字节重新对齐，避免一直卡住
            buffer = buffer.copyOfRange(1, buffer.size)
            return null
        }
        val total = pos + 4 + size
        if (buffer.size < total) return null

        val raw = buffer.copyOfRange(0, total)
        buffer = buffer.copyOfRange(total, buffer.size)
        return VolcFrameCodec.decode(raw)
    }
}
