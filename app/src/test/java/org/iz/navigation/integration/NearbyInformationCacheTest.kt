package org.iz.navigation.integration

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.iz.navigation.data.OsmRef
import org.iz.navigation.data.OsmType
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NearbyInformationCacheTest {
    @get:Rule val temporary = TemporaryFolder()

    private val objects = """
        {"elements":[
          {"type":"node","id":11011451353,"lat":39.9,"lon":32.8,"tags":{"amenity":"restaurant","name":"Gabo Kitchen Ankara"}},
          {"type":"way","id":89,"center":{"lat":39.9001,"lon":32.8},"tags":{"building":"yes"}},
          {"type":"way","id":92,"center":{"lat":39.9,"lon":32.8},"tags":{"highway":"residential","name":"Yol"}},
          {"type":"node","id":93,"lat":39.901,"lon":32.8,"tags":{"shop":"bakery"}},
          {"type":"node","lat":39.9,"lon":32.8,"tags":{"amenity":"cafe"}},
          {"type":"node","id":97.2,"lat":39.9,"lon":32.8,"tags":{"amenity":"cafe"}},
          {"type":"way","id":98,"center":{"lat":39.9,"lon":32.8},"tags":{"addr:housenumber":"10"}},
          {"type":"node","id":99,"lat":39.9,"lon":32.8,"tags":{"amenity":"parking_entrance"}}
        ]}
    """.trimIndent()

    @Test fun adjacentFreshCellOffersOnlyNearbyTypedObjectsAndRequiresConfirmation() = runBlocking {
        val found = recoverNearbyInformationFromCache(39.9, 32.80004) { lat, lon ->
            if (lat == 39.9 && lon == 32.8001) parseOverpassMapCandidates(objects, cachedInformationOnly = true)
            else emptyList()
        }
        assertEquals(listOf(OsmRef(OsmType.NODE, 11011451353), OsmRef(OsmType.WAY, 89)), found.map { it.place.osmRef })
        assertEquals(listOf("OSM yeri", "Bina"), found.map { it.typeLabel })
        assertTrue(found.all { it.requiresConfirmation && it.outline == null && it.distanceMeters in 0.0..30.0 })
        assertEquals(32.8, found.first().place.longitude, 0.0)
    }

    @Test fun cacheAgeAndEndpointStayBoundToTheExistingJournalKey() = runBlocking {
        val endpoint = "https://example.test/api/interpreter"
        val file = temporary.newFile().apply { writeText(objects) }
        val now = file.lastModified() + NEARBY_PLACE_CACHE_AGE_MS
        val matching = nearbyPlaceCacheKey("preset", endpoint, 39.9, 32.8)
        assertEquals("nearby:editor-v2:preset:https://example.test/api/interpreter:39.9000:32.8000", matching)
        suspend fun lookup(at: Long, provider: String) = recoverNearbyInformationFromCache(39.9, 32.8) { lat, lon ->
            if (nearbyPlaceCacheKey("preset", provider, lat, lon) != matching) emptyList()
            else readValidCachedJson(file, at, NEARBY_PLACE_CACHE_AGE_MS)
                ?.let { parseOverpassMapCandidates(it, cachedInformationOnly = true) }.orEmpty()
        }
        assertEquals(2, lookup(now, endpoint).size)
        assertTrue(lookup(now + TimeUnit.SECONDS.toMillis(1), endpoint).isEmpty())
        assertTrue(lookup(now, "https://elsewhere.test/api/interpreter").isEmpty())
        assertTrue(lookup(file.lastModified() - 1, endpoint).isEmpty())
    }

    @Test fun cancelledTapStopsBeforeAnotherCacheCellAndPublishesNothing() = runBlocking {
        var reads = 0
        val child = async {
            val context = currentCoroutineContext()
            recoverNearbyInformationFromCache(39.9, 32.8) { _, _ ->
                reads++
                context.cancel()
                parseOverpassMapCandidates(objects, cachedInformationOnly = true)
            }
        }
        try { child.await(); fail("Cancelled taps cannot publish candidates") }
        catch (_: CancellationException) { assertEquals(1, reads) }
    }
}
