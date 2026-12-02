package nav.blind.voice.volc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VolcAsrReplyTest {

    @Test
    fun configCarriesModelAndAudioFormat() {
        val json = VolcAsrReply.buildConfig(sampleRate = 16000)
        assertTrue(json.contains("\"model_name\":\"bigmodel\""))
        assertTrue(json.contains("\"rate\":16000"))
        assertTrue(json.contains("\"format\":\"pcm\""))
        assertTrue(json.contains("\"show_utterances\":true"))
    }

    @Test
    fun parsesPartialReply() {
        val payload = """
            {"audio_info":{"duration":1200},
             "result":{"text":"前方五米",
                       "utterances":[{"definite":false,"start_time":0,"end_time":1200,"text":"前方五米"}]}}
        """.trimIndent()
        val reply = VolcAsrReply.parse(payload)!!
        assertEquals("前方五米", reply.text)
        assertEquals(1, reply.segments.size)
        assertEquals(false, reply.segments[0].definite)
    }

    @Test
    fun newDefiniteDropsRepeatedSentences() {
        val payload = """
            {"result":{"text":"前方五米有台阶。请停下。",
                       "utterances":[
                         {"definite":true,"start_time":0,"end_time":900,"text":"前方五米有台阶。"},
                         {"definite":false,"start_time":900,"end_time":1500,"text":"请停下。"}]}}
        """.trimIndent()
        val seen = HashSet<Int>()
        val first = VolcAsrReply.newDefinite(VolcAsrReply.parse(payload)!!, seen)
        assertEquals(listOf("前方五米有台阶。"), first)

        // result_type=full 时每包都带历史，不能重复交给会话
        val again = VolcAsrReply.newDefinite(VolcAsrReply.parse(payload)!!, seen)
        assertTrue(again.isEmpty())
    }

    @Test
    fun replyWithoutResultIsIgnored() {
        assertNull(VolcAsrReply.parse("""{"audio_info":{"duration":0}}"""))
    }

    @Test
    fun brokenJsonDoesNotThrow() {
        assertNull(VolcAsrReply.parse("not json"))
    }
}
