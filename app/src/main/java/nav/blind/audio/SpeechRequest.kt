package nav.blind.audio

import nav.blind.decision.Vibrate

/**
 * 一条要念的话。所有出声都必须包成这个，交给 [AudioBus]。
 *
 * @param priority 播报等级，决定抢话顺序和走本地还是云端
 * @param vibrate 出声前先震动。安全类必须带，语音坏了也还能感觉到
 * @param interruptible 能不能被环境人声打断。安全句默认不能，停止词除外
 * @param validUntilMs 过期时间。排队太久的安全句（比如已经走过去的斑马线）不再补播
 */
data class SpeechRequest(
    val text: String,
    val priority: SpeechPriority,
    val vibrate: Vibrate = Vibrate.NONE,
    val interruptible: Boolean = priority.interruptibleByVoice,
    val validUntilMs: Long = Long.MAX_VALUE,
    val navigation: Boolean = false
) {
    fun expired(now: Long): Boolean = now > validUntilMs

    fun matches(other: SpeechRequest): Boolean =
        text == other.text && priority == other.priority && navigation == other.navigation
}
