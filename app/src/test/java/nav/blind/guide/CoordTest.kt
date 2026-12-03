package nav.blind.guide

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CoordTest {
    @Test
    fun wgs84Bd09RoundTrip_isSubMeterInChina() {
        val wgs = LatLng(39.9087, 116.3975)
        val bd = Coord.wgs84ToBd09(wgs.lat, wgs.lng)
        val restored = Coord.bd09ToWgs84(bd.lat, bd.lng)

        assertTrue(Geo.meters(wgs, restored) < 0.2)
    }

    @Test
    fun conversionOutsideChina_keepsWgs84() {
        val wgs = LatLng(48.8566, 2.3522)
        val bd = Coord.wgs84ToBd09(wgs.lat, wgs.lng)
        val restored = Coord.bd09ToWgs84(bd.lat, bd.lng)

        assertEquals(wgs.lat, bd.lat, 0.0)
        assertEquals(wgs.lng, bd.lng, 0.0)
        assertEquals(wgs.lat, restored.lat, 0.0)
        assertEquals(wgs.lng, restored.lng, 0.0)
    }
}
