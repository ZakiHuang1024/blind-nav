package nav.blind.ml

/**
 * v0.1 使用 YOLO11n（COCO 80 类）预训练模型。
 * COCO 认不出墙/建筑，也认不出斑马线——那几类留给后续自定义训练批，
 * 决策层里 wall/building 的口子已经接好（见 DecisionEngine 的障碍物类别表）。
 */
object CocoClasses {
    val LABELS: List<String> = listOf(
        "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat",
        "traffic light", "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat",
        "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe", "backpack",
        "umbrella", "handbag", "tie", "suitcase", "frisbee", "skis", "snowboard", "sports ball",
        "kite", "baseball bat", "baseball glove", "skateboard", "surfboard", "tennis racket",
        "bottle", "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple",
        "sandwich", "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "chair",
        "couch", "potted plant", "bed", "dining table", "toilet", "tv", "laptop", "mouse",
        "remote", "keyboard", "cell phone", "microwave", "oven", "toaster", "sink",
        "refrigerator", "book", "clock", "vase", "scissors", "teddy bear", "hair drier",
        "toothbrush"
    )

    /** 红绿灯类在 COCO 中的下标 */
    const val TRAFFIC_LIGHT_INDEX = 9
}
