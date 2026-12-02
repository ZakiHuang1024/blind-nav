package nav.blind.guide

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * P0-1：百度指令里“路口”不能当斑马线；日志要脱敏。
 */
class BaiduMapClientTest {

    @Test
    fun junctionAlone_isNotACrosswalk() {
        assertEquals(CrossingKind.JUNCTION, CrossingClassifier.of("沿中山路向前，到路口"))
        assertEquals(CrossingKind.JUNCTION, CrossingClassifier.of("走到十字路口"))
        assertEquals(CrossingKind.NONE, CrossingClassifier.of("沿当前路直行 200 米"))
        assertEquals(CrossingKind.NONE, CrossingClassifier.of(""))
    }

    @Test
    fun realCrossingWords_areCrosswalks() {
        assertEquals(CrossingKind.CROSSWALK, CrossingClassifier.of("走斑马线过马路"))
        assertEquals(CrossingKind.CROSSWALK, CrossingClassifier.of("过人行横道"))
        assertEquals(CrossingKind.CROSSWALK, CrossingClassifier.of("走人行天桥过街"))
        // 路口 + 斑马线同时出现，判斑马线
        assertEquals(CrossingKind.CROSSWALK, CrossingClassifier.of("到路口走斑马线"))
    }

    @Test
    fun fixtureTrace_masksNumbers_andTruncates() {
        val client = BaiduMapClient("test-key")
        assertEquals("直行 ···· 米后左转", client.mask("直行 1200 米后左转"))
        val long = "沿中山路一直往前走，经过两个红绿灯之后再左转进小巷子一直走到头"
        val masked = client.mask(long)
        assertEquals(24, masked.removeSuffix("…").length)
        assertEquals(true, masked.endsWith("…"))
    }
}
