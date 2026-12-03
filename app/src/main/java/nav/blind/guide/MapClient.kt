package nav.blind.guide

import java.net.URI

/**
 * 地点和步行路线的统一边界。
 *
 * 所有实现返回的 [Place.point]、[WalkingRoute] 和路线几何都必须是 BD09，
 * 与定位转换及 [RouteTracker] 的内部坐标系保持一致。
 */
interface MapClient {
    fun search(query: String, near: LatLng): SearchOutcome
    fun route(from: LatLng, to: LatLng): RouteOutcome
    fun cityName(near: LatLng): String = ""
}

object MapClientFactory {
    fun create(
        openGeocoderUrl: String,
        openRouterUrl: String,
        baiduAk: String,
        debug: Boolean
    ): MapClient {
        if (openGeocoderUrl.isNotBlank() || openRouterUrl.isNotBlank()) {
            return OpenMapClient(openGeocoderUrl, openRouterUrl, debug)
        }
        if (baiduAk.isNotBlank()) return BaiduMapClient(baiduAk)
        return UnavailableMapClient(
            "这台设备还没配置在线地点和步行路线服务。"
        )
    }
}

enum class MapEndpointKind {
    GEOCODER,
    ROUTER
}

data class EndpointSelection(
    val baseUrl: String?,
    val error: String?
)

/**
 * 公共 Photon 和 FOSSGIS Valhalla 只允许 debug 包显式配置。
 * 自托管 HTTPS endpoint 在 debug 和 release 都可以使用。
 */
object MapEndpointPolicy {
    private val localHosts = setOf("localhost", "127.0.0.1", "::1", "[::1]", "10.0.2.2")

    fun accept(raw: String, kind: MapEndpointKind, debug: Boolean): EndpointSelection {
        val value = raw.trim()
        if (value.isEmpty()) {
            return EndpointSelection(null, "${label(kind)}服务未配置")
        }
        val uri = try {
            URI(value)
        } catch (_: Exception) {
            return EndpointSelection(null, "${label(kind)}服务地址格式不正确")
        }
        val scheme = uri.scheme?.lowercase()
            ?: return EndpointSelection(null, "${label(kind)}服务地址缺少协议")
        val host = uri.host?.lowercase()
            ?: return EndpointSelection(null, "${label(kind)}服务地址缺少主机名")
        if (scheme !in setOf("https", "http") ||
            uri.userInfo != null || uri.query != null || uri.fragment != null
        ) {
            return EndpointSelection(null, "${label(kind)}服务地址必须是完整的 HTTPS 基址")
        }
        val path = uri.rawPath.orEmpty().trimEnd('/')
        val lowerPath = path.lowercase()
        if (lowerPath.endsWith("/api") || lowerPath.endsWith("/route")) {
            return EndpointSelection(
                null,
                "${label(kind)}服务请填写不含 /api 或 /route 的 service base URL"
            )
        }
        if (host == "valhalla.openstreetmap.de") {
            return EndpointSelection(
                null,
                "这是网页演示站。公共 API 基址应使用 https://valhalla1.openstreetmap.de"
            )
        }
        if (scheme == "http") {
            if (!debug || host !in localHosts) {
                return EndpointSelection(null, "${label(kind)}服务在生产构建中必须使用 HTTPS")
            }
        }
        if (isPublicDemoHost(host) && !debug) {
            return EndpointSelection(null, "生产构建不能使用公共演示${label(kind)}服务")
        }
        val authority = uri.rawAuthority ?: return EndpointSelection(
            null,
            "${label(kind)}服务地址缺少主机名"
        )
        return EndpointSelection("$scheme://$authority$path", null)
    }

    private fun isPublicDemoHost(host: String): Boolean {
        return host == "photon.komoot.io" ||
            host == "valhalla.openstreetmap.de" ||
            (host.startsWith("valhalla") && host.endsWith(".openstreetmap.de"))
    }

    private fun label(kind: MapEndpointKind): String = when (kind) {
        MapEndpointKind.GEOCODER -> "地名"
        MapEndpointKind.ROUTER -> "路线"
    }
}

private class UnavailableMapClient(private val reason: String) : MapClient {
    override fun search(query: String, near: LatLng): SearchOutcome =
        SearchOutcome.Failed(reason)

    override fun route(from: LatLng, to: LatLng): RouteOutcome =
        RouteOutcome.Failed(reason)
}
