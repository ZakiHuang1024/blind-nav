package nav.blind.guide

/**
 * Valhalla 路线 shape 使用六位精度的 encoded polyline。
 * [precision] 只用于测试或兼容其他 Valhalla 配置。
 */
object ValhallaPolyline {
    fun decode(encoded: String, precision: Int = 1_000_000): List<LatLng> {
        if (encoded.isBlank() || precision <= 0) return emptyList()
        val points = ArrayList<LatLng>()
        var index = 0
        var lat = 0
        var lng = 0
        while (index < encoded.length) {
            val latPart = decodeValue(encoded, index) ?: break
            index = latPart.next
            val lngPart = decodeValue(encoded, index) ?: break
            index = lngPart.next
            lat += latPart.delta
            lng += lngPart.delta
            points += LatLng(lat.toDouble() / precision, lng.toDouble() / precision)
        }
        return points
    }

    private fun decodeValue(encoded: String, start: Int): DecodedValue? {
        var index = start
        var result = 0
        var shift = 0
        var byte: Int
        do {
            if (index >= encoded.length || shift > 30) return null
            byte = encoded[index++].code - 63
            if (byte < 0) return null
            result = result or ((byte and 0x1f) shl shift)
            shift += 5
        } while (byte >= 0x20)
        val delta = if ((result and 1) != 0) (result shr 1).inv() else result shr 1
        return DecodedValue(delta, index)
    }

    private data class DecodedValue(val delta: Int, val next: Int)
}
