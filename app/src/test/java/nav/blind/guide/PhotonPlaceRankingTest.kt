package nav.blind.guide

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotonPlaceRankingTest {
    private val near = LatLng(24.4500, 118.0900)

    @Test
    fun actualNativePhotonResponse_keepsExactPoiAndRelevantSecondResult() {
        val client = OpenMapClient("https://maps.example.com/photon", "", false)
        val json = JSONObject(
            """
            {
              "features": [
                {
                  "properties": {
                    "name": "南普陀寺",
                    "city": "厦门市"
                  },
                  "geometry": {
                    "type": "Point",
                    "coordinates": [118.0915032, 24.4432578]
                  }
                },
                {
                  "properties": {
                    "name": "南普陀寺万寿塔",
                    "street": "思明南路",
                    "city": "厦门市"
                  },
                  "geometry": {
                    "type": "Point",
                    "coordinates": [118.0912044, 24.4431587]
                  }
                },
                {
                  "properties": {
                    "name": "Nanputou Pavilion",
                    "city": "厦门市"
                  },
                  "geometry": {
                    "type": "Point",
                    "coordinates": [118.090001, 24.450001]
                  }
                },
                {
                  "properties": {
                    "name": "Nanputuo Road",
                    "city": "厦门市"
                  },
                  "geometry": {
                    "type": "Point",
                    "coordinates": [118.090002, 24.449999]
                  }
                }
              ]
            }
            """.trimIndent()
        )

        val serviceOrder = client.parsePhoton(json)
        val ranked = PhotonPlaceRanking.rank("南普陀寺", near, serviceOrder)

        assertEquals(
            listOf("南普陀寺", "南普陀寺万寿塔", "Nanputou Pavilion", "Nanputuo Road"),
            ranked.map { it.name }
        )
    }

    @Test
    fun explicitNearbyIntent_putsExactFirst_thenUsesDistance() {
        val exact = Place("南普陀寺", "", LatLng(24.4600, 118.0900))
        val second = Place("另一地点", "", LatLng(24.4501, 118.0900))
        val third = Place("较远地点", "", LatLng(24.4504, 118.0900))

        val ranked = PhotonPlaceRanking.rank(
            query = "南普陀寺附近",
            near = near,
            places = listOf(third, exact, second)
        )

        assertEquals(listOf("南普陀寺", "另一地点", "较远地点"), ranked.map { it.name })
    }

    @Test
    fun withoutNearbyIntent_distanceDoesNotReplacePhotonRelevanceOrder() {
        val exact = Place("南普陀寺", "", LatLng(24.4600, 118.0900))
        val relevantSecond = Place("南普陀寺万寿塔", "", LatLng(24.4700, 118.0900))
        val closerOther = Place("近处酒店", "", LatLng(24.4501, 118.0900))

        val ranked = PhotonPlaceRanking.rank(
            query = "南普陀寺",
            near = near,
            places = listOf(closerOther, exact, relevantSecond)
        )

        assertEquals(
            listOf("南普陀寺", "近处酒店", "南普陀寺万寿塔"),
            ranked.map { it.name }
        )
        assertTrue(Geo.meters(near, closerOther.point) < Geo.meters(near, exact.point))
    }

    @Test
    fun nearbyMarkersAreRemovedBeforeNameComparison() {
        assertEquals("南普陀寺", PhotonPlaceRanking.coreQuery("南普陀寺附近"))
        assertTrue(PhotonPlaceRanking.hasNearbyIntent("最近南普陀寺"))
    }

    @Test
    fun whenLocalCandidateExists_remoteSameNameIsRemoved() {
        val localBeach = Place("白城沙滩", "思明南路，厦门市", LatLng(24.4360, 118.0950))
        val localParking = Place("白城沙滩停车场", "思明区，厦门市", LatLng(24.4370, 118.0960))
        val shanghaiBeach = Place("白城沙滩", "上海市", LatLng(31.2304, 121.4737))

        val ranked = PhotonPlaceRanking.rank(
            query = "白城沙滩",
            near = near,
            places = listOf(shanghaiBeach, localParking, localBeach)
        )

        assertEquals(
            listOf("白城沙滩", "白城沙滩停车场"),
            ranked.map { it.name }
        )
        assertTrue(ranked.none { it.address.contains("上海市") })
    }

    @Test
    fun whenNoLocalCandidateExists_remoteCandidatesRemainAvailable() {
        val shanghaiBeach = Place("白城沙滩", "上海市", LatLng(31.2304, 121.4737))
        val remoteTower = Place("白城沙滩观景台", "上海市", LatLng(31.2310, 121.4740))
        val serviceOrder = listOf(remoteTower, shanghaiBeach)

        assertEquals(
            serviceOrder,
            PhotonPlaceRanking.preferWalkable(serviceOrder, near)
        )
    }
}
