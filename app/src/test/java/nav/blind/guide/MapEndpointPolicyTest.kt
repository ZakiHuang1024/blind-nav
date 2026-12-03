package nav.blind.guide

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class MapEndpointPolicyTest {
    @Test
    fun selfHostedHttps_isAcceptedInRelease() {
        val result = MapEndpointPolicy.accept(
            "https://maps.example.com/photon/",
            MapEndpointKind.GEOCODER,
            debug = false
        )

        assertEquals("https://maps.example.com/photon", result.baseUrl)
        assertNull(result.error)
    }

    @Test
    fun publicDemo_isAllowedOnlyInDebug() {
        val release = MapEndpointPolicy.accept(
            "https://photon.komoot.io",
            MapEndpointKind.GEOCODER,
            debug = false
        )
        val debug = MapEndpointPolicy.accept(
            "https://photon.komoot.io",
            MapEndpointKind.GEOCODER,
            debug = true
        )

        assertNotNull(release.error)
        assertEquals("https://photon.komoot.io", debug.baseUrl)
    }

    @Test
    fun fosseisValhallaApi_isAllowedOnlyInDebug() {
        val release = MapEndpointPolicy.accept(
            "https://valhalla1.openstreetmap.de",
            MapEndpointKind.ROUTER,
            debug = false
        )
        val debug = MapEndpointPolicy.accept(
            "https://valhalla1.openstreetmap.de",
            MapEndpointKind.ROUTER,
            debug = true
        )

        assertNotNull(release.error)
        assertEquals("https://valhalla1.openstreetmap.de", debug.baseUrl)
    }

    @Test
    fun localHttp_isAllowedOnlyInDebug() {
        val debug = MapEndpointPolicy.accept(
            "http://10.0.2.2:8002",
            MapEndpointKind.ROUTER,
            debug = true
        )
        val release = MapEndpointPolicy.accept(
            "http://10.0.2.2:8002",
            MapEndpointKind.ROUTER,
            debug = false
        )

        assertEquals("http://10.0.2.2:8002", debug.baseUrl)
        assertNotNull(release.error)
    }

    @Test
    fun serviceActionSuffix_isRejected() {
        val result = MapEndpointPolicy.accept(
            "https://maps.example.com/valhalla/route",
            MapEndpointKind.ROUTER,
            debug = true
        )

        assertNull(result.baseUrl)
        assertNotNull(result.error)
    }

    @Test
    fun fossgisWebDemoHost_isRejected() {
        val result = MapEndpointPolicy.accept(
            "https://valhalla.openstreetmap.de",
            MapEndpointKind.ROUTER,
            debug = true
        )

        assertNull(result.baseUrl)
        assertNotNull(result.error)
    }

    @Test
    fun blankConfiguredUrl_isReported() {
        val result = MapEndpointPolicy.accept(
            "",
            MapEndpointKind.GEOCODER,
            debug = true
        )

        assertNull(result.baseUrl)
        assertNotNull(result.error)
    }
}
