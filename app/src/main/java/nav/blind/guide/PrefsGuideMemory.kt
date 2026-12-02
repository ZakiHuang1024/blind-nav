package nav.blind.guide

import android.content.Context
import org.json.JSONObject

class PrefsGuideMemory(context: Context) : GuideMemory {
    private val prefs = context.getSharedPreferences("blind_nav_guide", Context.MODE_PRIVATE)

    override fun getFavorite(alias: String): Place? = readPlace(prefs.getString("fav_$alias", null))

    override fun putFavorite(alias: String, place: Place) {
        prefs.edit().putString("fav_$alias", writePlace(place)).apply()
    }

    override fun getUnfinished(): Place? = readPlace(prefs.getString("unfinished", null))

    override fun setUnfinished(place: Place?) {
        prefs.edit().putString("unfinished", place?.let { writePlace(it) }).apply()
    }

    override fun recentNames(): List<String> {
        return prefs.getString(KEY_RECENT, null)
            ?.split('\n')
            ?.filter { it.isNotBlank() }
            ?: emptyList()
    }

    override fun rememberRecent(name: String) {
        val next = listOf(name) + recentNames().filter { it != name }
        prefs.edit().putString(KEY_RECENT, next.take(5).joinToString("\n")).apply()
    }

    private fun writePlace(place: Place): String {
        return JSONObject()
            .put("name", place.name)
            .put("address", place.address)
            .put("lat", place.point.lat)
            .put("lng", place.point.lng)
            .toString()
    }

    private fun readPlace(raw: String?): Place? {
        if (raw.isNullOrBlank()) return null
        return try {
            val json = JSONObject(raw)
            Place(
                name = json.getString("name"),
                address = json.optString("address"),
                point = LatLng(json.getDouble("lat"), json.getDouble("lng"))
            )
        } catch (e: Exception) {
            null
        }
    }

    private companion object {
        const val KEY_RECENT = "recent"
    }
}
