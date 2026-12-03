package nav.blind.audio

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream

class OpenAiTtsResponseTest {

    @Test
    fun requestUsesOpenAiAudioSpeechFields() {
        val json = JSONObject(
            OpenAiTtsResponse.requestBody(
                text = "前方五米右转",
                model = "kokoro",
                voice = "zf_001"
            )
        )

        assertEquals("kokoro", json.getString("model"))
        assertEquals("前方五米右转", json.getString("input"))
        assertEquals("zf_001", json.getString("voice"))
        assertEquals("wav", json.getString("response_format"))
    }

    @Test
    fun rawPcmDefaultsToOpenAiPcmFormat() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        val audio = OpenAiTtsResponse.decode(pcm, "audio/pcm; rate=24000")

        assertEquals(24_000, audio.sampleRate)
        assertEquals(1, audio.channelCount)
        assertArrayEquals(pcm, audio.pcm16)
    }

    @Test
    fun wavePcm16IsParsedFromRiffChunks() {
        val pcm = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7)
        val wave = wave(sampleRate = 22_050, channels = 2, pcm = pcm)

        val audio = OpenAiTtsResponse.decode(wave, "audio/wav")

        assertEquals(22_050, audio.sampleRate)
        assertEquals(2, audio.channelCount)
        assertArrayEquals(pcm, audio.pcm16)
    }

    @Test
    fun unsupportedCompressedAudioIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            OpenAiTtsResponse.decode(byteArrayOf(1, 2), "audio/mpeg")
        }
    }

    private fun wave(sampleRate: Int, channels: Int, pcm: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        fun ascii(value: String) = out.write(value.toByteArray(Charsets.US_ASCII))
        fun le32(value: Int) {
            out.write(value and 0xff)
            out.write((value ushr 8) and 0xff)
            out.write((value ushr 16) and 0xff)
            out.write((value ushr 24) and 0xff)
        }
        fun le16(value: Int) {
            out.write(value and 0xff)
            out.write((value ushr 8) and 0xff)
        }

        ascii("RIFF")
        le32(36 + pcm.size)
        ascii("WAVE")
        ascii("fmt ")
        le32(16)
        le16(1)
        le16(channels)
        le32(sampleRate)
        le32(sampleRate * channels * 2)
        le16(channels * 2)
        le16(16)
        ascii("data")
        le32(pcm.size)
        out.write(pcm)
        return out.toByteArray()
    }
}
