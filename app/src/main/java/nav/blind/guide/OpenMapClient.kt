package nav.blind.guide

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Photon 地名 + Valhalla 步行路线。network 边界使用 WGS84，应用内部仍为 BD09。
 */
class OpenMapClient(
    private val geocoderUrl: String,
    private val routerUrl: String,
    private val debug: Boolean
) : MapClient {
    private var cityCacheKey: String? = null
    private var cityCacheValue: String = ""

    override fun search(query: String, near: LatLng): SearchOutcome {
        val endpoint = MapEndpointPolicy.accept(
            geocoderUrl,
            MapEndpointKind.GEOCODER,
            debug
        )
        val base = endpoint.baseUrl ?: return SearchOutcome.Failed(endpoint.error.orEmpty())
        return try {
            val wgs = Coord.bd09ToWgs84(near.lat, near.lng)
            val url = "$base/api?q=${enc(query)}&lat=${coord(wgs.lat)}&lon=${coord(wgs.lng)}" +
                "&limit=5&location_bias_scale=0.2&zoom=13"
            val response = request(url)
            when {
                response.code == 429 -> SearchOutcome.Failed("地名服务请求过多，请稍后再试")
                response.code !in 200..299 -> SearchOutcome.Failed("地点服务暂时不可用")
                else -> {
                    val places = parsePhoton(JSONObject(response.body))
                    if (places.isEmpty()) SearchOutcome.NotFound
                    else SearchOutcome.Found(PhotonPlaceRanking.rank(query, near, places))
                }
            }
        } catch (e: UnknownHostException) {
            SearchOutcome.Offline
        } catch (e: IOException) {
            Log.w(TAG, "open geocoder failed", e)
            SearchOutcome.Failed("地点服务没连上")
        } catch (e: Exception) {
            Log.w(TAG, "open geocoder response invalid", e)
            SearchOutcome.Failed("地点服务返回了无法识别的数据")
        }
    }

    override fun route(from: LatLng, to: LatLng): RouteOutcome {
        val endpoint = MapEndpointPolicy.accept(
            routerUrl,
            MapEndpointKind.ROUTER,
            debug
        )
        val base = endpoint.baseUrl ?: return RouteOutcome.Failed(endpoint.error.orEmpty())
        return try {
            val response = request(
                "$base/route",
                method = "POST",
                body = buildRouteRequest(from, to).toString()
            )
            if (response.code !in 200..299) {
                routeFailure(response.code, response.body)
            } else {
                parseRoute(JSONObject(response.body), to)
            }
        } catch (e: UnknownHostException) {
            RouteOutcome.Offline
        } catch (e: IOException) {
            Log.w(TAG, "open router failed", e)
            RouteOutcome.Failed("路线服务没连上")
        } catch (e: Exception) {
            Log.w(TAG, "open router response invalid", e)
            RouteOutcome.Failed("路线服务返回了无法识别的数据")
        }
    }

    override fun cityName(near: LatLng): String {
        val wgs = Coord.bd09ToWgs84(near.lat, near.lng)
        val key = String.format(Locale.US, "%.2f,%.2f", wgs.lat, wgs.lng)
        if (key == cityCacheKey) return cityCacheValue
        val endpoint = MapEndpointPolicy.accept(
            geocoderUrl,
            MapEndpointKind.GEOCODER,
            debug
        )
        val base = endpoint.baseUrl ?: return ""
        return try {
            val url = "$base/reverse?lat=${coord(wgs.lat)}&lon=${coord(wgs.lng)}&limit=1"
            val response = request(url)
            if (response.code !in 200..299) return ""
            val city = parseCity(JSONObject(response.body))
            cityCacheKey = key
            cityCacheValue = city
            city
        } catch (e: Exception) {
            Log.w(TAG, "open reverse geocoder failed")
            ""
        }
    }

    internal fun parsePhoton(json: JSONObject): List<Place> {
        val features = json.optJSONArray("features") ?: return emptyList()
        val places = ArrayList<Place>()
        for (i in 0 until features.length()) {
            val feature = features.optJSONObject(i) ?: continue
            val properties = feature.optJSONObject("properties") ?: continue
            val geometry = feature.optJSONObject("geometry") ?: continue
            if (geometry.optString("type") != "Point") continue
            val coordinates = geometry.optJSONArray("coordinates") ?: continue
            if (coordinates.length() < 2) continue
            val lon = coordinates.optDouble(0, Double.NaN)
            val lat = coordinates.optDouble(1, Double.NaN)
            if (!validWgs(lat, lon)) continue
            val name = placeName(properties)
            if (name.isBlank()) continue
            val point = Coord.wgs84ToBd09(lat, lon)
            places += Place(
                name = name,
                address = placeAddress(properties),
                point = point
            )
        }
        return places
    }

    internal fun parseCity(json: JSONObject): String {
        val properties = json.optJSONArray("features")
            ?.optJSONObject(0)
            ?.optJSONObject("properties")
            ?: return ""
        return listOf("city", "county", "district", "state")
            .map { text(properties, it) }
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
    }

    internal fun buildRouteRequest(from: LatLng, to: LatLng): JSONObject {
        val fromWgs = Coord.bd09ToWgs84(from.lat, from.lng)
        val toWgs = Coord.bd09ToWgs84(to.lat, to.lng)
        val locations = JSONArray()
            .put(JSONObject().put("lat", fromWgs.lat).put("lon", fromWgs.lng).put("type", "break"))
            .put(JSONObject().put("lat", toWgs.lat).put("lon", toWgs.lng).put("type", "break"))
        val pedestrian = JSONObject()
            .put("type", "blind")
            .put("walking_speed", 4.2)
            .put("walkway_factor", 0.8)
            .put("sidewalk_factor", 0.8)
            .put("alley_factor", 3.0)
            .put("driveway_factor", 5.0)
            .put("step_penalty", 300.0)
            .put("use_ferry", 0.0)
            .put("use_lit", 0.4)
            .put("max_distance", 30.0)
        return JSONObject()
            .put("locations", locations)
            .put("costing", "pedestrian")
            .put("costing_options", JSONObject().put("pedestrian", pedestrian))
            .put("units", "kilometers")
            .put("language", "zh-CN")
            .put("directions_type", "instructions")
            .put("alternates", 0)
    }

    internal fun parseRoute(json: JSONObject, fallbackDest: LatLng): RouteOutcome {
        val trip = json.optJSONObject("trip")
            ?: return RouteOutcome.Failed("步行走不到")
        val status = trip.optInt("status", 0)
        if (status != 0) {
            return RouteOutcome.Failed(
                text(trip, "status_message").ifBlank { "步行走不到" }
            )
        }
        val units = trip.optString("units", "kilometers")
        val summary = trip.optJSONObject("summary")
        val summaryDistanceM = meters(summary?.optDouble("length", 0.0) ?: 0.0, units)
        val durationSec = summary?.optDouble("time", 0.0)?.roundToInt() ?: 0
        val legs = trip.optJSONArray("legs") ?: JSONArray()
        val steps = ArrayList<RouteStep>()

        for (i in 0 until legs.length()) {
            val leg = legs.optJSONObject(i) ?: continue
            val shapeWgs = ValhallaPolyline.decode(leg.optString("shape"))
            if (shapeWgs.size < 2) continue
            val shape = shapeWgs.map { Coord.wgs84ToBd09(it.lat, it.lng) }
            val maneuvers = leg.optJSONArray("maneuvers")
            if (maneuvers == null || maneuvers.length() == 0) {
                val legSummary = leg.optJSONObject("summary")
                val legDistance = meters(
                    legSummary?.optDouble("length", 0.0) ?: 0.0,
                    units
                ).takeIf { it > 0 } ?: pathMeters(shape)
                steps += RouteStep(
                    instruction = "沿步行路线前进",
                    distanceM = legDistance,
                    start = shape.first(),
                    end = shape.last(),
                    path = shape,
                    crossingKind = CrossingKind.NONE
                )
                continue
            }
            for (j in 0 until maneuvers.length()) {
                val maneuver = maneuvers.optJSONObject(j) ?: continue
                val begin = maneuver.optInt("begin_shape_index", -1)
                val end = maneuver.optInt("end_shape_index", -1)
                if (begin < 0 || end < begin || begin >= shape.size) continue
                val last = end.coerceAtMost(shape.lastIndex)
                if (last < begin) continue
                val path = shape.subList(begin, last + 1)
                if (path.isEmpty()) continue
                val from = path.first()
                val to = path.last()
                val instruction = mandarinInstruction(maneuver)
                val routeLength = meters(
                    maneuver.optDouble("length", 0.0),
                    units
                ).takeIf { it > 0 } ?: pathMeters(path)
                steps += RouteStep(
                    instruction = instruction,
                    distanceM = routeLength,
                    start = from,
                    end = to,
                    path = path.ifEmpty { listOf(from) },
                    crossingKind = CrossingClassifier.of(instruction)
                )
            }
        }
        if (steps.isEmpty()) return RouteOutcome.Failed("步行走不到")
        val distanceM = summaryDistanceM.takeIf { it > 0 }
            ?: steps.sumOf { it.distanceM }
        if (distanceM > MAX_ROUTE_M) return RouteOutcome.TooFar
        return RouteOutcome.Ok(
            WalkingRoute(
                distanceM = distanceM,
                durationSec = durationSec,
                steps = steps,
                destination = steps.last().end.takeIf { validLatLng(it) } ?: fallbackDest
            )
        )
    }

    internal fun mandarinInstruction(maneuver: JSONObject): String {
        val raw = stripMarkup(maneuver.optString("instruction"))
        if (hasMostlyChineseInstruction(raw)) return raw
        val type = maneuver.optInt("type", 0)
        val street = jsonStrings(maneuver.optJSONArray("street_names")).firstOrNull().orEmpty()
        return when (type) {
            1 -> if (street.isBlank()) "开始步行" else "出发，沿${street}步行"
            4 -> "到达目的地"
            8 -> "继续直行"
            9 -> turn("稍向右转", street)
            10 -> turn("向右转", street)
            11 -> turn("向右急转", street)
            12, 13 -> "掉头"
            14 -> turn("向左急转", street)
            15 -> turn("向左转", street)
            16 -> turn("稍向左转", street)
            18 -> turn("靠右进入匝道", street)
            19 -> turn("靠左进入匝道", street)
            20 -> turn("从右侧出口离开", street)
            21 -> turn("从左侧出口离开", street)
            22 -> "保持直行"
            23 -> "靠右行驶"
            24 -> "靠左行驶"
            26 -> "进入环岛"
            27 -> "离开环岛"
            28 -> "登上渡船"
            29 -> "离开渡船"
            39 -> "进入电梯"
            40 -> "经过台阶"
            41 -> "使用自动扶梯"
            42 -> "进入建筑物"
            43 -> "离开建筑物"
            else -> "继续沿步行路线前进"
        }
    }

    private fun routeFailure(httpCode: Int, body: String): RouteOutcome {
        if (httpCode == 429) return RouteOutcome.Failed("路线服务请求过多，请稍后再试")
        val json = try {
            JSONObject(body)
        } catch (_: Exception) {
            null
        }
        val errorCode = json?.optInt("error_code", 0) ?: 0
        val message = listOf(
            json?.let { text(it, "error") }.orEmpty(),
            json?.let { text(it, "status_message") }.orEmpty()
        ).firstOrNull { it.isNotBlank() }.orEmpty()
        return when (errorCode) {
            150, 151, 154 -> RouteOutcome.TooFar
            170, 171, 442 -> RouteOutcome.Failed("步行走不到")
            else -> RouteOutcome.Failed(message.ifBlank { "步行走不到" })
        }
    }

    private fun placeName(properties: JSONObject): String {
        text(properties, "name").takeIf { it.isNotBlank() }?.let { return it }
        val street = text(properties, "street")
        val house = text(properties, "housenumber")
        if (street.isNotBlank()) return listOf(street, house).filter { it.isNotBlank() }.joinToString(" ")
        return listOf(
            text(properties, "city"),
            text(properties, "district")
        ).filter { it.isNotBlank() }.joinToString(" ")
    }

    private fun placeAddress(properties: JSONObject): String {
        val street = text(properties, "street")
        val house = text(properties, "housenumber")
        val streetLine = listOf(street, house).filter { it.isNotBlank() }.joinToString(" ")
        val district = listOf("district", "locality", "suburb")
            .map { text(properties, it) }
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
        val city = listOf("city", "county")
            .map { text(properties, it) }
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
        val short = listOf(streetLine, district, city)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString("，")
        return short.ifBlank { text(properties, "state") }
    }

    private fun text(obj: JSONObject, key: String): String {
        val value = obj.opt(key)
        if (value == null || value == JSONObject.NULL) return ""
        return value.toString().trim()
    }

    private fun jsonStrings(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull {
            array.opt(it)?.takeUnless { value -> value == JSONObject.NULL }?.toString()?.trim()
        }.filter { it.isNotEmpty() }
    }

    private fun request(
        url: String,
        method: String = "GET",
        body: String? = null
    ): HttpResponse {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 8_000
            readTimeout = 12_000
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("X-Client-Id", "nav.blind")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (body != null) {
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            return HttpResponse(code, readLimited(stream))
        } finally {
            connection.disconnect()
        }
    }

    private fun readLimited(stream: InputStream?): String {
        if (stream == null) return ""
        return stream.bufferedReader(Charsets.UTF_8).use { reader ->
            val output = StringBuilder()
            val buffer = CharArray(4096)
            var total = 0
            while (true) {
                val count = reader.read(buffer)
                if (count < 0) break
                total += count
                if (total > MAX_RESPONSE_CHARS) throw IOException("response too large")
                output.append(buffer, 0, count)
            }
            output.toString()
        }
    }

    private fun validWgs(lat: Double, lon: Double): Boolean {
        return lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0
    }

    private fun validLatLng(point: LatLng): Boolean {
        return point.lat.isFinite() && point.lng.isFinite() &&
            point.lat in -90.0..90.0 && point.lng in -180.0..180.0
    }

    private fun pathMeters(path: List<LatLng>): Int {
        if (path.size < 2) return 0
        return path.zipWithNext { a, b -> Geo.meters(a, b) }
            .sum()
            .roundToInt()
    }

    private fun meters(value: Double, units: String): Int {
        if (!value.isFinite() || value <= 0) return 0
        val factor = when (units.lowercase()) {
            "miles", "mile", "mi" -> 1_609.344
            else -> 1_000.0
        }
        return (value * factor).roundToInt()
    }

    private fun turn(phrase: String, street: String): String {
        return if (street.isBlank()) phrase else "$phrase，进入$street"
    }

    private fun stripMarkup(html: String): String {
        return html.replace(Regex("<[^>]+>"), "").trim()
    }

    /**
     * 英文句子里的中文路名不能把整句当作中文。
     * 中文导航通常汉字数不少于拉丁字母数；否则使用 type + street_names 生成中文。
     */
    private fun hasMostlyChineseInstruction(value: String): Boolean {
        val cjk = value.count { it.code in 0x3400..0x9fff }
        val latin = value.count { it in 'A'..'Z' || it in 'a'..'z' }
        return cjk >= 2 && cjk >= latin
    }

    private fun coord(value: Double): String = String.format(Locale.US, "%.7f", value)

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private data class HttpResponse(val code: Int, val body: String)

    private companion object {
        const val TAG = "OpenMap"
        const val USER_AGENT = "blind-nav/0.3 (Android; open-map)"
        const val MAX_ROUTE_M = 30_000
        const val MAX_RESPONSE_CHARS = 2_000_000
    }
}
