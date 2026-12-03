package nav.blind.guide

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenMapClientTest {
    private val client = OpenMapClient(
        geocoderUrl = "https://maps.example.com/photon",
        routerUrl = "https://maps.example.com/valhalla",
        debug = false
    )

    @Test
    fun photonPoint_isConvertedToInternalBd09() {
        val json = JSONObject(
            """
            {
              "features": [{
                "properties": {
                  "name": "天安门广场",
                  "state": "北京市",
                  "city": "北京市",
                  "district": "东城区"
                },
                "geometry": {
                  "type": "Point",
                  "coordinates": [116.3975, 39.9087]
                }
              }]
            }
            """.trimIndent()
        )

        val place = client.parsePhoton(json).single()
        val expected = Coord.wgs84ToBd09(39.9087, 116.3975)

        assertEquals("天安门广场", place.name)
        assertTrue(place.address.contains("东城区"))
        assertTrue(Geo.meters(expected, place.point) < 0.01)
    }

    @Test
    fun nativePlaceAddress_prefersStreetAndDistrict_withoutProvince() {
        val json = JSONObject(
            """
            {
              "features": [{
                "properties": {
                  "name": "南普陀寺万寿塔",
                  "state": "福建省",
                  "city": "厦门市",
                  "district": "滨海街道",
                  "street": "思明南路"
                },
                "geometry": {
                  "type": "Point",
                  "coordinates": [118.0912044, 24.4431587]
                }
              }]
            }
            """.trimIndent()
        )

        val address = client.parsePhoton(json).single().address

        assertEquals("思明南路，滨海街道，厦门市", address)
        assertFalse(address.contains("福建省"))
        assertFalse(address.endsWith("，"))
    }

    @Test
    fun addressWithoutStreet_fallsBackToDistrictAndCity() {
        val json = JSONObject(
            """
            {
              "features": [{
                "properties": {
                  "name": "同名地点",
                  "state": "福建省",
                  "city": "厦门市",
                  "district": "思明区"
                },
                "geometry": {
                  "type": "Point",
                  "coordinates": [118.09, 24.45]
                }
              }]
            }
            """.trimIndent()
        )

        assertEquals(
            "思明区，厦门市",
            client.parsePhoton(json).single().address
        )
    }

    @Test
    fun routeRequest_convertsBd09InputToWgs84_andRequestsBlindPedestrianChinese() {
        val from = Coord.wgs84ToBd09(39.9087, 116.3975)
        val to = Coord.wgs84ToBd09(39.9095, 116.3985)
        val request = client.buildRouteRequest(from, to)
        val locations = request.getJSONArray("locations")
        val fromWgs = Coord.bd09ToWgs84(from.lat, from.lng)

        assertEquals("pedestrian", request.getString("costing"))
        assertEquals("blind", request.getJSONObject("costing_options")
            .getJSONObject("pedestrian")
            .getString("type"))
        assertEquals("zh-CN", request.getString("language"))
        assertEquals("kilometers", request.getString("units"))
        assertEquals(fromWgs.lat, locations.getJSONObject(0).getDouble("lat"), 0.0000001)
        assertEquals(fromWgs.lng, locations.getJSONObject(0).getDouble("lon"), 0.0000001)
    }

    @Test
    fun valhallaPolyline6_decodesExpectedWgs84Points() {
        val points = ValhallaPolyline.decode("onybkAoti_}E_X??od@g^?")

        assertEquals(4, points.size)
        assertEquals(39.9086, points[0].lat, 0.0000001)
        assertEquals(116.3974, points[0].lng, 0.0000001)
        assertEquals(39.9095, points[3].lat, 0.0000001)
        assertEquals(116.3980, points[3].lng, 0.0000001)
    }

    @Test
    fun valhallaWalkingRoute_isReturnedAsBd09ForTracker() {
        val fallback = Coord.wgs84ToBd09(39.9095, 116.3980)
        val json = JSONObject(
            """
            {
              "trip": {
                "status": 0,
                "units": "kilometers",
                "summary": { "length": 0.14, "time": 120 },
                "legs": [{
                  "summary": { "length": 0.14, "time": 120 },
                  "shape": "onybkAoti_}E_X??od@g^?",
                  "maneuvers": [
                    {
                      "type": 1,
                      "instruction": "沿步行路线向北",
                      "length": 0.04,
                      "time": 30,
                      "begin_shape_index": 0,
                      "end_shape_index": 1
                    },
                    {
                      "type": 10,
                      "instruction": "右转，穿过街道",
                      "length": 0.10,
                      "time": 90,
                      "begin_shape_index": 1,
                      "end_shape_index": 3
                    }
                  ]
                }]
              }
            }
            """.trimIndent()
        )

        val outcome = client.parseRoute(json, fallback)
        assertTrue(outcome is RouteOutcome.Ok)
        val route = (outcome as RouteOutcome.Ok).route
        assertEquals(140, route.distanceM)
        assertEquals(2, route.steps.size)
        assertEquals(CrossingKind.CROSSWALK, route.steps[1].crossingKind)
        assertTrue(Geo.meters(
            Coord.wgs84ToBd09(39.9086, 116.3974),
            route.steps.first().start
        ) < 0.01)
        assertTrue(Geo.meters(fallback, route.destination) < 0.01)
    }

    @Test
    fun englishIntersectionInstruction_isLocalizedWithoutInventingCrosswalk() {
        val maneuver = JSONObject(
            """{"type":10,"instruction":"Turn right at the intersection"}"""
        )
        val instruction = client.mandarinInstruction(maneuver)

        assertEquals("向右转", instruction)
        assertFalse(instruction.contains("斑马线"))
        assertEquals(CrossingKind.NONE, CrossingClassifier.of(instruction))
    }

    @Test
    fun englishInstructionWithChineseRoadName_isNotTreatedAsChinese() {
        val maneuver = JSONObject(
            """
            {
              "type": 10,
              "instruction": "Turn right onto 思明南路",
              "street_names": ["思明南路"]
            }
            """.trimIndent()
        )

        assertEquals(
            "向右转，进入思明南路",
            client.mandarinInstruction(maneuver)
        )
    }

    @Test
    fun existingChineseInstruction_isKeptUnchanged() {
        val maneuver = JSONObject(
            """
            {
              "type": 10,
              "instruction": "右转进入思明南路",
              "street_names": ["思明南路"]
            }
            """.trimIndent()
        )

        assertEquals("右转进入思明南路", client.mandarinInstruction(maneuver))
    }

    @Test
    fun explicitCrossStreetInstruction_isOnlyThenClassifiedAsCrossing() {
        assertEquals(
            CrossingKind.CROSSWALK,
            CrossingClassifier.of("沿人行路线穿过街道")
        )
        assertEquals(
            CrossingKind.JUNCTION,
            CrossingClassifier.of("经过路口后继续直行")
        )
    }
}
