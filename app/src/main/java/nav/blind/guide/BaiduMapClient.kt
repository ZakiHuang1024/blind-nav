package nav.blind.guide

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException

/**
 * 百度步行路线。v0.2 的绕路偏好（有人行道、避开没灯的大路和施工）接口没有开关，
 * 这里用百度默认步行路线，它本身走步行路网。
 */
class BaiduMapClient(private val ak: String) : MapClient {

    /**
     * 解析过程的脱敏记录（P0-1）：只留长度、类型和去掉数字的前 24 个字，
     * 方便事后拿真机日志做 fixture，又不把真实地名和坐标发出去。
     */
    internal val parseTrace = ArrayList<String>()

    override fun search(query: String, near: LatLng): SearchOutcome {
        if (ak.isBlank()) return SearchOutcome.Failed("这台设备还没开通地图服务，暂时查不了地点。")
        return try {
            val city = cityOf(near)
            val local = if (city.isNullOrBlank()) emptyList() else placeSearch(query, city, near, limitCity = true)
            val places = local.ifEmpty { placeSearch(query, "全国", near, limitCity = false) }
            if (places.isEmpty()) SearchOutcome.NotFound else SearchOutcome.Found(places)
        } catch (e: UnknownHostException) {
            SearchOutcome.Offline
        } catch (e: IOException) {
            Log.w(TAG, "search failed", e)
            SearchOutcome.Failed("地点服务没连上")
        }
    }

    override fun route(from: LatLng, to: LatLng): RouteOutcome {
        if (ak.isBlank()) return RouteOutcome.Failed("这台设备还没开通地图服务，暂时无法规划路线。")
        return try {
            val url = "https://api.map.baidu.com/direction/v2/walking?origin=${from.lat},${from.lng}" +
                "&destination=${to.lat},${to.lng}&ak=${enc(ak)}&coord_type=bd09ll&ret_coordtype=bd09ll"
            parseWalking(get(url), to)
        } catch (e: UnknownHostException) {
            RouteOutcome.Offline
        } catch (e: IOException) {
            Log.w(TAG, "route failed", e)
            RouteOutcome.Failed("路线服务没连上")
        }
    }

    internal fun parseWalking(json: JSONObject, fallbackDest: LatLng): RouteOutcome {
        val status = json.optInt("status", -1)
        val message = json.optString("message")
        if (status != 0) return failure(message)
        val routes = json.optJSONObject("result")?.optJSONArray("routes")
        val route = routes?.optJSONObject(0) ?: return RouteOutcome.Failed("步行走不到")
        val distance = route.optInt("distance")
        val duration = route.optInt("duration")
        if (distance > 30_000) return RouteOutcome.TooFar
        val stepsJson = route.optJSONArray("steps") ?: JSONArray()
        val steps = ArrayList<RouteStep>()
        parseTrace.clear()
        for (i in 0 until stepsJson.length()) {
            val step = stepsJson.optJSONObject(i) ?: continue
            val instruction = plain(step.optString("instructions"))
            val path = parsePath(step.optString("path"))
            val start = point(step.optJSONObject("stepOriginLocation")) ?: path.firstOrNull() ?: continue
            val end = point(step.optJSONObject("stepDestinationLocation")) ?: path.lastOrNull() ?: continue
            // P0-1：“路口”单独不算斑马线，只有斑马线/人行横道/过马路这类才算
            val kind = CrossingClassifier.of(instruction)
            parseTrace += "step#$i kind=$kind len=${step.optInt("distance")} text=${mask(instruction)}"
            steps += RouteStep(
                instruction = instruction,
                distanceM = step.optInt("distance"),
                start = start,
                end = end,
                path = path.ifEmpty { listOf(start, end) },
                crossingKind = kind
            )
        }
        if (steps.isEmpty()) return RouteOutcome.Failed("步行走不到")
        val dest = steps.last().end
        return RouteOutcome.Ok(
            WalkingRoute(
                distanceM = distance,
                durationSec = duration,
                steps = steps,
                destination = dest.takeIf { it.lat != 0.0 || it.lng != 0.0 } ?: fallbackDest
            )
        )
    }

    private fun placeSearch(query: String, region: String, near: LatLng?, limitCity: Boolean): List<Place> {
        val bias = if (near != null && limitCity) "&location=${near.lat},${near.lng}&radius=20000" else ""
        val url = "https://api.map.baidu.com/place/v2/search?query=${enc(query)}&region=${enc(region)}" +
            "&output=json&ak=${enc(ak)}&scope=1&page_size=5&ret_coordtype=bd09ll" +
            "&city_limit=$limitCity$bias"
        val json = get(url)
        if (json.optInt("status", -1) != 0) return emptyList()
        val arr = json.optJSONArray("results") ?: return emptyList()
        val places = ArrayList<Place>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val loc = item.optJSONObject("location") ?: continue
            places += Place(
                name = item.optString("name"),
                address = item.optString("address"),
                point = LatLng(loc.optDouble("lat"), loc.optDouble("lng"))
            )
        }
        return places
    }

    override fun cityName(near: LatLng): String {
        return try {
            cityOf(near).orEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "city lookup failed")
            ""
        }
    }

    private fun cityOf(near: LatLng): String? {
        val url = "https://api.map.baidu.com/reverse_geocoding/v3/?ak=${enc(ak)}&output=json" +
            "&coordtype=bd09ll&location=${near.lat},${near.lng}"
        val json = get(url)
        if (json.optInt("status", -1) != 0) return null
        val city = json.optJSONObject("result")?.optJSONObject("addressComponent")?.optString("city")
        return city?.takeIf { it.isNotBlank() }
    }

    private fun failure(message: String): RouteOutcome {
        return when {
            message.contains("距离") || message.contains("过长") || message.contains("超出") ->
                RouteOutcome.TooFar
            message.contains("河") || message.contains("轮渡") -> RouteOutcome.NoBridge
            else -> RouteOutcome.Failed(message.ifBlank { "步行走不到" })
        }
    }

    private fun get(url: String): JSONObject {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 10000
            setRequestProperty("User-Agent", "blind-nav/0.2")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IOException("HTTP $code")
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    private fun point(obj: JSONObject?): LatLng? {
        if (obj == null || !obj.has("lat") || !obj.has("lng")) return null
        return LatLng(obj.getDouble("lat"), obj.getDouble("lng"))
    }

    private fun parsePath(raw: String): List<LatLng> {
        if (raw.isBlank()) return emptyList()
        return raw.split(';').mapNotNull { pair ->
            val parts = pair.split(',')
            if (parts.size < 2) return@mapNotNull null
            val lng = parts[0].toDoubleOrNull() ?: return@mapNotNull null
            val lat = parts[1].toDoubleOrNull() ?: return@mapNotNull null
            LatLng(lat, lng)
        }
    }

    private fun plain(html: String): String {
        return html.replace(Regex("<[^>]+>"), "")
            .replace(",", "，")
            .replace(";", "，")
            .trim()
    }

    /** 脱敏：数字全换成 ·，只留前 24 个字。地名靠上下文人工补，日志本身不带坐标。 */
    internal fun mask(instruction: String): String {
        val noDigits = instruction.replace(Regex("[0-9０-９]"), "·")
        return if (noDigits.length <= 24) noDigits else noDigits.take(24) + "…"
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    companion object {
        private const val TAG = "BaiduMap"
    }
}
