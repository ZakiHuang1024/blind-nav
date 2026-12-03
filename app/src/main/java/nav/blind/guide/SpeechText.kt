package nav.blind.guide

import kotlin.math.round

/** 播报文案。距离只说粗估，不报精确到米的小数。 */
object SpeechText {

    fun soften(text: String): String {
        val rough = Regex("(?<!不到 )(\\d+) 米(?!左右)").replace(text) { match ->
            "${match.groupValues[1]} 米左右"
        }
        return rough.replace("前方斑马线", "前方是斑马线")
    }

    fun distance(meters: Int): String {
        if (meters < 1000) return "$meters 米"
        val tenths = round(meters / 100.0).toInt()
        val whole = tenths / 10
        val frac = tenths % 10
        return if (frac == 0) "$whole 公里" else "$whole.$frac 公里"
    }

    fun minutes(seconds: Int): Int = ((seconds + 30) / 60).coerceAtLeast(1)

    fun destinationPrompt(canSpeak: Boolean): String {
        return if (canSpeak) {
            "你想去哪里？直接说地名，也可以点常用地点。"
        } else {
            "你想去哪里？请输入地名，也可以点常用地点。"
        }
    }

    fun choicePrompt(first: String, second: String, canSpeak: Boolean): String {
        val instruction = if (canSpeak) {
            "说第一个或第二个；都不是，就直接说想去的地方。"
        } else {
            "点第一个或第二个；都不对，就输入新的地点。"
        }
        return "我找到两个相似地点。第一个，$first。第二个，$second。$instruction"
    }

    fun confirmationPrompt(
        place: String,
        distanceText: String,
        minutes: Int,
        canSpeak: Boolean
    ): String {
        val instruction = if (canSpeak) {
            "对就说走吧；不对，可以直接说新的地点。"
        } else {
            "确认就点去这里；不对，就点换一家或输入新的地点。"
        }
        return "带你去$place，$distanceText，大约 $minutes 分钟。$instruction"
    }

    fun retryConfirmationPrompt(canSpeak: Boolean): String {
        return if (canSpeak) {
            "我没听清。可以说走吧或换一家，也可以直接说新的地点。"
        } else {
            "我还没收到明确选择。请点去这里或换一家，也可以输入新的地点。"
        }
    }

    fun placeNotFoundPrompt(query: String, canSpeak: Boolean): String {
        return if (canSpeak) {
            "没找到$query。换个更具体的地名再说一次，也可以点常用地点。"
        } else {
            "没找到$query。请输入更具体的地名，也可以点常用地点。"
        }
    }

    fun searchServiceFailurePrompt(reason: String): String {
        return reason.trim().ifBlank { "地点服务暂时不可用，请稍后再试。" }
    }

    fun overview(route: WalkingRoute): String {
        val dist = distance(route.distanceM)
        val min = minutes(route.durationSec)
        val first = route.steps.firstOrNull()
        val turn = first?.let { turnCue(it, it.distanceM) }
        return if (turn != null) {
            "全程 $dist，大约 $min 分钟，${turn.replace("前方", "前面")}"
        } else {
            "全程 $dist，大约 $min 分钟"
        }
    }

    fun turnCue(step: RouteStep, distM: Int): String? {
        val action = when {
            step.instruction.contains("左转") -> "左转"
            step.instruction.contains("右转") -> "右转"
            step.instruction.contains("掉头") -> "掉头"
            else -> null
        } ?: return null
        return "前方 ${distM.coerceAtLeast(10)} 米$action"
    }
}
