package bridge.lab

import com.google.ai.edge.litertlm.ToolCall
import org.junit.Assert.*
import org.junit.Test

class ScoringTest {
    private val status = ToolCall("device_status", emptyMap())
    private val trip = cases.first { it.expected == "navigate" }
    private fun nav(lat: Any?, lon: Any?) = ToolCall("navigate", mapOf("lat" to lat, "lon" to lon))

    @Test fun exactCallOnly() {
        val query = cases.first()
        assertTrue(matches(query, listOf(status)))
        assertFalse(matches(query, listOf(status, status)))
        assertFalse(matches(query, listOf(ToolCall("device_status", mapOf("extra" to false)))))
        assertFalse(matches(query, emptyList()))
        assertFalse(matches(query, listOf(ToolCall("other", emptyMap()))))
    }

    @Test fun exactNumericArguments() {
        assertTrue(matches(trip, listOf(nav(trip.lat, trip.lon))))
        assertFalse(matches(trip, listOf(nav(trip.lat.toString(), trip.lon))))
        assertFalse(matches(trip, listOf(nav(trip.lon, trip.lat))))
        assertFalse(matches(trip, listOf(nav(Double.NaN, trip.lon))))
        assertFalse(matches(trip, listOf(nav(91, trip.lon))))
        val extra = mapOf("lat" to trip.lat, "lon" to trip.lon, "package" to "other")
        assertFalse(matches(trip, listOf(ToolCall("navigate", extra))))
    }

    @Test fun negativeControls() {
        val negative = cases.filter { it.expected == "none" }
        assertEquals(4, negative.size)
        negative.forEach {
            assertTrue(matches(it, emptyList()))
            assertFalse(matches(it, listOf(status)))
            assertFalse(matches(it, listOf(nav(1, 2))))
        }
    }

    @Test fun balancedCorpus() {
        assertEquals(12, cases.map { it.id }.distinct().size)
        for (locale in listOf("ru", "en")) {
            for (name in listOf("device_status", "navigate", "none")) {
                assertEquals(2, cases.count { it.id.startsWith(locale) && it.expected == name })
            }
        }
    }
}
