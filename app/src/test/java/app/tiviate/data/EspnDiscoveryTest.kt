package app.tiviate.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EspnDiscoveryTest {
    private fun body(ref: String, pages: Int = 1) = JSONObject().put("count",1).put("pageCount",pages)
        .put("items",JSONArray().put(JSONObject().put("\$ref",ref))).toString()
    @Test fun acceptsVerifiedReferenceWithoutFollowingIt() {
        assertEquals(listOf("volleyball/womens-college-volleyball"), EspnDiscovery.parse(
            body("http://sports.core.api.espn.com/v2/sports/volleyball/leagues/womens-college-volleyball?lang=en&region=us"),"volleyball"))
    }
    @Test fun rejectsWrongSportUnknownHostAndIncompletePage() {
        val valid = "http://sports.core.api.espn.com/v2/sports/soccer/leagues/eng.1"
        assertTrue(runCatching { EspnDiscovery.parse(body(valid),"hockey") }.isFailure)
        assertTrue(runCatching { EspnDiscovery.parse(body(valid.replace("sports.core.api.espn.com","example.test")),"soccer") }.isFailure)
        assertTrue(runCatching { EspnDiscovery.parse(body(valid,2),"soccer") }.isFailure)
    }
}
