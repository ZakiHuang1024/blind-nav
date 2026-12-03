package nav.blind.guide

/**
 * Photon 的 features 已按服务相关性排序。
 * 中文地名默认保留 native name；这里只把完全名称匹配提前，不用距离重排整张结果表。
 */
object PhotonPlaceRanking {
    private val nearbyWords = listOf("附近的", "附近", "周边", "周围", "最近", "离我近", "旁边")

    fun rank(query: String, near: LatLng, places: List<Place>): List<Place> {
        val candidates = preferWalkable(places, near)
        if (candidates.size < 2) return candidates
        val core = coreQuery(query)
        if (core.isBlank()) return candidates
        val indexed = candidates.withIndex()
        val exact = indexed.filter { normalize(it.value.name) == normalize(core) }
            .sortedBy { Geo.meters(near, it.value.point) }
        val rest = indexed.filterNot { normalize(it.value.name) == normalize(core) }
        val rankedRest = if (hasNearbyIntent(query)) {
            rest.sortedBy { Geo.meters(near, it.value.point) }
        } else {
            rest
        }
        return (exact + rankedRest).map { it.value }
    }

    fun preferWalkable(places: List<Place>, near: LatLng): List<Place> {
        val local = places.filter { Geo.meters(near, it.point) <= LOCAL_WALK_RADIUS_M }
        return if (local.isNotEmpty()) local else places
    }

    fun hasNearbyIntent(query: String): Boolean = nearbyWords.any { query.contains(it) }

    fun coreQuery(query: String): String {
        return nearbyWords.fold(query.trim()) { value, marker ->
            value.replace(marker, "")
        }.trim()
    }

    private fun normalize(value: String): String {
        return value.trim().replace(Regex("\\s+"), " ").lowercase()
    }

    private const val LOCAL_WALK_RADIUS_M = 30_000.0
}
