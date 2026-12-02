package nav.blind.voice.volc

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

class VolcFrameCodecTest {

    @Test
    fun eventFrameRoundTrip() {
        val json = """{"req_params":{"text":"前方路口左转"}}""".toByteArray()
        val bytes = VolcFrameCodec.eventFrame(
            VolcProtocol.MsgType.FULL_CLIENT_REQUEST,
            VolcProtocol.Event.TASK_REQUEST,
            json
        )

        // 头 4 字节 + 事件号 4 字节 + 包长 4 字节，后面是 gzip 包体
        assertTrue(bytes.size > 12)
        val frame = VolcFrameCodec.decode(bytes)
        assertEquals(VolcProtocol.MsgType.FULL_CLIENT_REQUEST, frame.msgType)
        assertEquals(VolcProtocol.Event.TASK_REQUEST, frame.event)
        assertEquals(VolcProtocol.Compression.GZIP, frame.compression)
        assertArrayEquals(json, frame.payload)
    }

    @Test
    fun audioFrameCarriesRawPayloadWithoutSequence() {
        val pcm = ByteArray(320) { (it % 128).toByte() }
        val bytes = VolcFrameCodec.audioFrame(pcm)

        val frame = VolcFrameCodec.decode(bytes)
        assertEquals(VolcProtocol.MsgType.AUDIO_ONLY_REQUEST, frame.msgType)
        assertNull(frame.sequence)
        assertEquals(VolcProtocol.Flags.NO_SEQUENCE, frame.flags)
        assertEquals(VolcProtocol.Compression.NONE, frame.compression)
        assertArrayEquals(pcm, frame.payload)
    }

    @Test
    fun lastAudioFrameUsesLastFlagWithoutSequence() {
        val bytes = VolcFrameCodec.audioFrame(ByteArray(10), last = true)
        val frame = VolcFrameCodec.decode(bytes)

        assertEquals(VolcProtocol.Flags.LAST_NO_SEQUENCE, frame.flags)
        assertNull(frame.sequence)
    }

    @Test
    fun errorFrameExposesErrorCodeNotEvent() {
        val payload = """{"error":"quota exceeded"}""".toByteArray()
        val bytes = VolcFrameCodec.encode(
            VolcFrame(
                msgType = VolcProtocol.MsgType.ERROR,
                flags = VolcProtocol.Flags.WITH_EVENT,
                serialization = VolcProtocol.Serialization.JSON,
                compression = VolcProtocol.Compression.NONE,
                event = null,
                sequence = null,
                payload = payload,
                errorCode = 45000000
            )
        )

        val frame = VolcFrameCodec.decode(bytes)
        assertEquals(VolcProtocol.MsgType.ERROR, frame.msgType)
        assertEquals(45000000, frame.errorCode)
        assertNull(frame.event)
        assertArrayEquals(payload, frame.payload)
    }

    @Test
    fun decodesServerSessionFinishedFrame() {
        val payload = """{"result":{"text":""}}""".toByteArray()
        val gz = ByteArrayOutputStream().also { bos ->
            GZIPOutputStream(bos).use { it.write(payload) }
        }.toByteArray()

        val out = ByteArrayOutputStream()
        out.write(0x11) // version 1, header 4 bytes
        out.write((VolcProtocol.MsgType.FULL_SERVER_RESPONSE shl 4) or VolcProtocol.Flags.WITH_EVENT)
        out.write((VolcProtocol.Serialization.JSON shl 4) or VolcProtocol.Compression.GZIP)
        out.write(0)
        out.write(intBytes(VolcProtocol.Event.SESSION_FINISHED))
        out.write(intBytes(gz.size))
        out.write(gz)

        val frame = VolcFrameCodec.decode(out.toByteArray())
        assertEquals(VolcProtocol.MsgType.FULL_SERVER_RESPONSE, frame.msgType)
        assertEquals(VolcProtocol.Event.SESSION_FINISHED, frame.event)
        assertArrayEquals(payload, frame.payload)
    }

    @Test
    fun fullClientRequestHasNoEventAndNoSequence() {
        val json = """{"request":{"model_name":"bigmodel"}}""".toByteArray()
        val bytes = VolcFrameCodec.fullClientRequest(json)

        val frame = VolcFrameCodec.decode(bytes)
        assertEquals(VolcProtocol.MsgType.FULL_CLIENT_REQUEST, frame.msgType)
        assertEquals(VolcProtocol.Flags.NO_SEQUENCE, frame.flags)
        assertNull(frame.sequence)
        assertNull(frame.event)
        assertArrayEquals(json, frame.payload)
    }

    private fun intBytes(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(),
        (value ushr 16).toByte(),
        (value ushr 8).toByte(),
        value.toByte()
    )

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnknownProtocolVersion() {
        val bytes = ByteArray(16)
        bytes[0] = 0x21 // version 2
        VolcFrameCodec.decode(bytes)
    }
}
