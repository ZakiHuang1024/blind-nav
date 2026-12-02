package nav.blind.guide

/** 界面上能点的那一层。语音仍是主路，这些只是同一套动作的按钮。 */
data class GuideUi(
    val headline: String,
    val showDestination: Boolean,
    val primaryLabel: String?,
    val secondaryLabel: String?,
    val showChoice: Boolean,
    val choiceA: String?,
    val choiceB: String?,
    val places: List<String>
)

/** 导航画面上跟语音同一套事实的只读快照。 */
data class NavLook(
    val place: String,
    val remainingM: Int,
    val toTurnM: Int,
    val bearingDeg: Float,
    val line: String,
    val stepIndex: Int
)
