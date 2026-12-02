package nav.blind.audio

/**
 * 播报等级。数字越小越急，和 GuideSession 的仲裁顺序保持一致：
 * EMERGENCY(0) > SAFETY(1) > DIALOG(2) > ROUTE(3) > NOTICE(4)。
 *
 * 全双工改造的分层原则（任务卡 3.5）：
 * - 安全类（EMERGENCY/SAFETY）永远走本地离线 TTS，不等网络，也不允许被普通说话打断；
 * - 对话类（DIALOG）和路线类（ROUTE）才允许走云端 TTS。
 */
enum class SpeechPriority(val rank: Int) {
    EMERGENCY(0),
    SAFETY(1),
    DIALOG(2),
    ROUTE(3),
    NOTICE(4);

    val isSafety: Boolean get() = this == EMERGENCY || this == SAFETY

    /** 只有这一类可以走云端合成；断网时退回本地。 */
    val cloudAllowed: Boolean get() = this == DIALOG || this == ROUTE

    /** 默认能不能被环境人声打断：紧急句不行，只有“停一下”这类停止词能停它。 */
    val interruptibleByVoice: Boolean get() = this != EMERGENCY

    /** 问答页打开时可以暂停的路线/提示类；安全类和对话类不受影响。 */
    val pauseable: Boolean get() = this == ROUTE || this == NOTICE
}
