package nav.blind.feedback

import org.junit.Assert.assertEquals
import org.junit.Test

class VoicePreferenceTest {

    @Test
    fun keepsCurrentInstalledChineseOfflineVoiceFirst() {
        val current = voice("phone-cn", quality = 100, latency = 400)
        val better = voice("cloud-sounding-cn", quality = 500, latency = 50)

        assertEquals(
            listOf("phone-cn", "cloud-sounding-cn"),
            VoicePreference.ordered(current, listOf(better, current)).map { it.name }
        )
    }

    @Test
    fun choosesByQualityThenLatencyThenStableName() {
        val candidates = listOf(
            voice("z-low", quality = 200, latency = 50),
            voice("b-best", quality = 400, latency = 90),
            voice("a-best", quality = 400, latency = 90),
            voice("fast", quality = 400, latency = 20)
        )

        assertEquals(
            listOf("fast", "a-best", "b-best", "z-low"),
            VoicePreference.ordered(null, candidates).map { it.name }
        )
    }

    @Test
    fun skipsNetworkUninstalledAndNonMandarinVoices() {
        val candidates = listOf(
            voice("network", networkRequired = true),
            voice("missing", installed = false),
            voice("cantonese", country = "HK"),
            voice("english", language = "en", country = "US"),
            voice("usable", quality = 1)
        )

        assertEquals(
            listOf("usable"),
            VoicePreference.ordered(null, candidates).map { it.name }
        )
    }

    private fun voice(
        name: String,
        language: String = "zh",
        country: String = "CN",
        quality: Int = 300,
        latency: Int = 100,
        networkRequired: Boolean = false,
        installed: Boolean = true
    ) = TtsVoiceOption(
        name = name,
        language = language,
        country = country,
        quality = quality,
        latency = latency,
        networkRequired = networkRequired,
        installed = installed
    )
}
