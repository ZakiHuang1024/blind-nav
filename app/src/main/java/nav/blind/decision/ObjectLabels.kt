package nav.blind.decision

/** 场景描述、障碍提醒和调试叠层共用的中文名称。 */
internal object ObjectLabels {
    private val ZH = mapOf(
        "person" to "人",
        "bicycle" to "自行车",
        "car" to "车",
        "motorcycle" to "摩托车",
        "airplane" to "飞机",
        "bus" to "公交车",
        "train" to "火车",
        "truck" to "卡车",
        "boat" to "船",
        "traffic light" to "红绿灯",
        "fire hydrant" to "消防栓",
        "stop sign" to "停止标志",
        "parking meter" to "停车计时器",
        "bench" to "长椅",
        "bird" to "鸟",
        "cat" to "猫",
        "dog" to "狗",
        "horse" to "马",
        "sheep" to "羊",
        "cow" to "牛",
        "elephant" to "大象",
        "bear" to "熊",
        "zebra" to "斑马",
        "giraffe" to "长颈鹿",
        "backpack" to "背包",
        "umbrella" to "雨伞",
        "handbag" to "手提包",
        "tie" to "领带",
        "suitcase" to "行李箱",
        "frisbee" to "飞盘",
        "skis" to "滑雪板",
        "snowboard" to "单板",
        "sports ball" to "球",
        "kite" to "风筝",
        "baseball bat" to "球棒",
        "baseball glove" to "手套",
        "skateboard" to "滑板",
        "surfboard" to "冲浪板",
        "tennis racket" to "球拍",
        "bottle" to "瓶子",
        "wine glass" to "酒杯",
        "cup" to "杯子",
        "fork" to "叉子",
        "knife" to "刀",
        "spoon" to "勺子",
        "bowl" to "碗",
        "banana" to "香蕉",
        "apple" to "苹果",
        "sandwich" to "三明治",
        "orange" to "橙子",
        "broccoli" to "西兰花",
        "carrot" to "胡萝卜",
        "hot dog" to "热狗",
        "pizza" to "披萨",
        "donut" to "甜甜圈",
        "cake" to "蛋糕",
        "chair" to "椅子",
        "couch" to "沙发",
        "potted plant" to "盆栽",
        "bed" to "床",
        "dining table" to "餐桌",
        "toilet" to "马桶",
        "tv" to "电视",
        "laptop" to "笔记本",
        "mouse" to "鼠标",
        "remote" to "遥控器",
        "keyboard" to "键盘",
        "cell phone" to "手机",
        "microwave" to "微波炉",
        "oven" to "烤箱",
        "toaster" to "烤面包机",
        "sink" to "水槽",
        "refrigerator" to "冰箱",
        "book" to "书",
        "clock" to "钟",
        "vase" to "花瓶",
        "scissors" to "剪刀",
        "teddy bear" to "泰迪熊",
        "hair drier" to "吹风机",
        "toothbrush" to "牙刷",
        "wall" to "墙",
        "building" to "建筑",
        "house" to "房子"
    )

    // 先替换长名称，以免 hot dog 被 dog 提前截断。
    private val longestFirst = ZH.keys.sortedByDescending { it.length }

    fun zh(label: String): String = ZH[label] ?: label

    /** 把播报句子里没翻译的英文类名换成中文，例如「有bed」→「有床」。 */
    fun spokenChinese(text: String): String {
        var out = text
        for (label in longestFirst) {
            out = out.replace(label, ZH.getValue(label))
        }
        return out
    }
}
