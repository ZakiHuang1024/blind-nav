package nav.blind.feedback

/** Android Voice 的最小可测试投影，避免音色排序依赖设备或集合遍历顺序。 */
internal data class TtsVoiceOption(
    val name: String,
    val language: String,
    val country: String,
    val quality: Int,
    val latency: Int,
    val networkRequired: Boolean,
    val installed: Boolean
)

internal object VoicePreference {

    fun ordered(current: TtsVoiceOption?, available: List<TtsVoiceOption>): List<TtsVoiceOption> {
        val usable = available.filter(::isOfflineMandarin)
        val stable = usable.sortedWith(
            compareByDescending<TtsVoiceOption> { it.quality }
                .thenBy { it.latency }
                .thenBy { it.name }
        )
        val preserved = current?.takeIf(::isOfflineMandarin) ?: return stable
        return listOf(preserved) + stable.filterNot { it.name == preserved.name }
    }

    private fun isOfflineMandarin(voice: TtsVoiceOption): Boolean =
        voice.language.equals("zh", ignoreCase = true) &&
            voice.country.equals("CN", ignoreCase = true) &&
            !voice.networkRequired &&
            voice.installed
}
