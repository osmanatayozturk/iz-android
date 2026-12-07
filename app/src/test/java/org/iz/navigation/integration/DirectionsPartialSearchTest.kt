package org.iz.navigation.integration

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.iz.navigation.data.OsmRef
import org.iz.navigation.data.OsmType
import org.iz.navigation.data.SelectedOsmPlace
import org.iz.navigation.weather.WeatherCoordinate
import org.iz.navigation.ui.OsmSearchController
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.MessageDigest

/** Saved synthetic responses; these coordinates are never device GPS or live acceptance. */
class DirectionsPartialSearchTest {
    @get:Rule val temporary = TemporaryFolder()
    private val origin = WeatherCoordinate(39.93, 32.85)

    @Test fun failedOverpassReadCanUseMirrorOnlyWithARemainingSubmissionRequest() = runTest {
        val fixture = Fixture(temporary.newFolder(), "[]", overpass(candidate(771, "Merkez Meydanı")))
        fixture.mirrorEnabled = true
        fixture.overpassEndpoint = OsmServiceEndpoints().overpass
        fixture.secondaryStatus = 502
        assertTrue(fixture.search("Merkez Meyd").isEmpty())
        assertEquals(listOf("fixture.invalid", "overpass-api.de"), fixture.requests.map { it.url.host })
        fixture.clock += 61_000
        fixture.requests.clear()
        assertEquals(listOf(771L), fixture.search("Merkez Meyd").map { it.osmRef?.id })
        assertEquals(listOf("overpass-api.de", "overpass.private.coffee"), fixture.requests.map { it.url.host })
    }

    @Test fun weakMultiwordNameUsesOnlyPhotonAfterNominatim() = runTest {
        val args = mutableListOf<String>()
        val target = SelectedOsmPlace("Keçiören Hamamı", 39.99, 32.86, OsmRef(OsmType.NODE, 14170085798L))
        val f = Fixture(temporary.newFolder(), primary("Başka yer"), """{"elements":[]}""") { text, diagnostic ->
            args += text
            diagnostic?.complete(false, 1, 1)
            listOf(target, target)
        }
        var diagnostic: DirectionsSearchDiagnostic? = null
        assertEquals(listOf(target), f.search("Keçiören Hama", null) { diagnostic = it })
        assertEquals(listOf("Keçiören Hama"), args)
        assertEquals(1, f.requests.size)
        assertEquals(listOf(DirectionsSearchService.NOMINATIM_FIRST, DirectionsSearchService.PHOTON),
            diagnostic?.attempts?.map { it.service })
    }

    @Test fun privateSearchServicesKeepTheSecondReadOnTheConfiguredEndpoint() = runTest {
        val f = Fixture(temporary.newFolder(), "[]", """{"elements":[]}""", allowPublicPhoton = { false }) { _, _ ->
            error("A private configuration must not contact the public Photon service")
        }
        var diagnostic: DirectionsSearchDiagnostic? = null
        f.search("Merkez Meyd", origin) { diagnostic = it }
        assertEquals(listOf(DirectionsSearchService.NOMINATIM_FIRST, DirectionsSearchService.OVERPASS),
            diagnostic?.attempts?.map { it.service })
        assertEquals(2, f.requests.size)
    }

    @Test fun unrelatedHungarianPrimaryUsesOneNearbyRequestForOriginalQuery() = runTest {
        val f = fixture(saved("tobb-primary"))
        f.overpassRows = rows(saved("tobb-nearby"))
        val result = f.search("TOBB ET")
        assertEquals(listOf(900000003L, 61403953L), result.take(2).map { it.osmRef!!.id })
        val university = result.single { it.osmRef!!.id == 61403953L }
        assertEquals(OsmType.WAY, university.osmRef!!.type)
        assertEquals("TOBB Ekonomi ve Teknoloji Üniversitesi", university.name)
        assertEquals("Söğütözü Caddesi 43", university.displayName)
        assertEquals(WeatherCoordinate(39.921, 32.798), WeatherCoordinate(university.latitude, university.longitude))
        assertEquals("University and hospital are separate identities", 2, result.map { it.osmRef }.distinct().size)
        assertEquals(listOf("GET", "POST"), f.requests.map { it.method })
        assertEquals("TOBB ET", f.requests.first().url.queryParameter("q"))
        assertEquals("32.65,40.10,33.15,39.70", f.requests.first().url.queryParameter("viewbox"))
        assertTrue(f.ql().contains("nwr(39.70,32.65,40.10,33.15)"))
        assertEquals(1, f.locations)
        assertEquals(1, f.budget.queries)
        assertTrue(f.budget.bytes > 0)
    }

    @Test fun coldSearchResolvesAnAreaAndKeepsTheEntireLiteralWithoutAViewbox() = runTest {
        val f = fixture(secondary = overpass(areaMarker("Keçiören"), candidate(14170085798L, "Keçiören Hamamı"),
            candidate(22, "Hamamı", "addr:street" to "Keçiören Hamamı"), candidate(23, "Keçiören Başka Hamam")))
        val result = f.search("Keçiören Hama", null)
        assertEquals(listOf(14170085798L), result.map { it.osmRef!!.id })
        assertEquals(listOf("GET", "POST"), f.requests.map { it.method })
        assertEquals("Keçiören Hama", f.requests.first().url.queryParameter("q"))
        assertNull(f.requests.first().url.queryParameter("viewbox"))
        assertTrue(f.ql().contains("rel(pivot.scope)"))
        assertTrue(f.ql().contains(".checked out tags bb 1;"))
        assertTrue(f.ql().contains("nwr(area.scope)"))
        assertEquals(result, f.search("Keçiören Hama", null))
        assertEquals(2, f.requests.size)
    }

    @Test fun invalidOrMissingNamedAreaProofCannotAcceptPlaces() = runTest {
        val venue = candidate(24, "Kapadokya")
        for (proof in listOf(null, areaMarker("Başka"), areaMarker("Nevşehir", id = 0),
            areaMarker("Nevşehir", east = 32.84))) {
            val f = fixture(secondary = overpass(*listOfNotNull(proof, venue).toTypedArray()))
            assertTrue(f.search("pado, Nevşehir", null).isEmpty())
            assertEquals(listOf("GET", "POST"), f.requests.map { it.method })
        }
        val f = fixture(secondary = overpass(areaMarker("Nevşehir"), venue))
        assertEquals(listOf(24L), f.search("pado, Nevşehir", null).map { it.osmRef!!.id })
    }

    @Test fun emptyPrimaryFindsRequiredHamamWithTurkishDiacriticsAndNoAddress() = runTest {
        val f = fixture()
        f.overpassRows = rows(saved("hamam-nearby"))
        val place = f.search("Kecioren Hama").single()
        assertEquals(14170085798L, place.osmRef!!.id)
        assertEquals(OsmType.NODE, place.osmRef!!.type)
        assertEquals("Keçiören Hamamı", place.name)
        assertNull(place.displayName)
        assertEquals(2, f.requests.size)
    }

    @Test fun overpassServerCapCannotBeFilledByScatteredInitials() = runTest {
        val f = fixture()
        val noise = (1L..75L).map { candidate(it, "Grand Ankara Bistro Otel " + it) } +
            (76L..125L).map { candidate(it, "Izgabo " + it) }
        val gabo = candidate(11011451353L, "Gabo Kitchen Ankara", lat = 39.923, lon = 32.835)
        f.overpassRows = (noise + gabo).map { JSONObject(it) }
        val oldGuess = Regex("(g|G|ğ|Ğ).*(a|A|â|Â).*b.*(o|O|ö|Ö)", RegexOption.IGNORE_CASE)
        val oldFirstFifty = f.overpassRows.orEmpty().filter {
            oldGuess.containsMatchIn(it.getJSONObject("tags").getString("name"))
        }.take(50)
        assertEquals(50, oldFirstFifty.size)
        assertFalse(oldFirstFifty.any { it.getLong("id") == 11011451353L })

        assertEquals(listOf(OsmRef(OsmType.NODE, 11011451353L)), f.searchOverpass("Gabo").map { it.osmRef })
        assertEquals(listOf("POST"), f.requests.map { it.method })
        assertEquals(listOf(11011451353L), f.overpassReturnedIds)
    }

    @Test fun distantGabonPrefixUsesASecondBoundedGetForThePublicGaboTarget() = runTest {
        val gabon = primary("Gabon", 192793, type = "relation", lat = -.59, lon = 11.61,
            category = "boundary", tagType = "administrative", addressType = "country")
        val f = fixture(gabon)
        f.bounded = nominatimRows(primary("Gabo Kitchen Ankara", 11011451353L),
            primary("Gabo", 90, lat = 41.0, lon = 29.0), primary("Other", 91))
        val diagnostics = mutableListOf<DirectionsSearchDiagnostic>()
        assertEquals(listOf(OsmRef(OsmType.NODE, 11011451353L), OsmRef(OsmType.RELATION, 192793L)),
            f.search("Gabo", diagnostic = { diagnostics.add(it) }).map { it.osmRef })
        assertEquals(listOf("GET", "GET"), f.requests.map { it.method })
        assertEquals(listOf("0", "1"), f.requests.map { it.url.queryParameter("bounded") })
        assertTrue(f.requests.all { it.url.queryParameter("q") == "Gabo" &&
            it.url.queryParameter("viewbox") == "32.65,40.10,33.15,39.70" &&
            it.url.queryParameter("exclude_place_ids") == null })
        assertEquals(1, f.locations)
        assertEquals(DirectionsSearchDiagnostic(true, true, listOf(
            DirectionsSearchAttempt(DirectionsSearchService.NOMINATIM_FIRST, false, 1, 1),
            DirectionsSearchAttempt(DirectionsSearchService.NOMINATIM_BOUNDED, false, 3, 1),
        ), DirectionsSearchResult.RESULTS, 2), diagnostics.single())

        f.search("Gabo", diagnostic = { diagnostics.add(it) })
        assertEquals(2, f.requests.size)
        assertTrue(diagnostics.last().attempts.all { it.fromCache })
        assertTrue(diagnostics.first().attempts.none { it.fromCache })
        assertFalse(diagnostics.last().toString().contains("Gabo"))
        assertFalse(diagnostics.last().toString().contains("32.65"))
    }

    @Test fun weakLocalPrefixMergesOnTypeAndIdWithoutEatingAnEqualIdFromAnotherType() = runTest {
        val first = primary("Gaboza", 11, type = "way")
        val way = JSONObject(candidate(11, "Gaboza")).put("type", "way")
            .put("center", JSONObject().put("lat", 39.90).put("lon", 32.80)).toString()
        val f = fixture(first, overpass(way, candidate(11, "Gabo Kitchen"), way))
        assertEquals(listOf(OsmRef(OsmType.NODE, 11), OsmRef(OsmType.WAY, 11)), f.search("Gabo").map { it.osmRef })
        assertEquals(listOf("GET", "POST"), f.requests.map { it.method })
    }

    @Test fun exactDistantBusinessNameDoesNotSuppressTheNearerLongerName() = runTest {
        val first = primary("Gabo", 77, lat = 41.0, lon = 29.0, category = "amenity", tagType = "restaurant",
            display = "Gabo, İstanbul, Türkiye")
        val f = fixture(first)
        f.bounded = primary("Gabo Kitchen Ankara", 11011451353L)
        assertEquals(listOf(11011451353L, 77L), f.search("Gabo").map { it.osmRef!!.id })
        assertEquals(listOf("0", "1"), f.requests.map { it.url.queryParameter("bounded") })
    }

    @Test fun unsuccessfulOrCancelledBoundedGetNeverUsesAThirdRequest() = runTest {
        for (status in listOf(200, 502)) {
            val f = fixture(primary("Gabon", lat = -.59, lon = 11.61))
            f.boundedStatus = status
            var diagnostic: DirectionsSearchDiagnostic? = null
            assertEquals(listOf("Gabon"), f.search("Gabo", diagnostic = { diagnostic = it }).map { it.name })
            assertEquals(listOf("0", "1"), f.requests.map { it.url.queryParameter("bounded") })
            assertEquals(if (status == 200) 0 else null, requireNotNull(diagnostic).attempts.last().rawCount)
        }
        val f = fixture(primary("Gabon", lat = -.59, lon = 11.61))
        f.bounded = primary("Gabo Kitchen Ankara", 11011451353L)
        val owner = Job(coroutineContext[Job])
        f.afterResponse = { request -> if (request.url.queryParameter("bounded") == "1") owner.cancel() }
        try {
            withContext(owner) { f.search("Gabo", diagnostic = { fail("Cancelled diagnostic was published") }) }
            fail("Bounded result must cancel")
        } catch (_: CancellationException) { } finally { owner.cancel() }
        assertEquals(2, f.requests.size)
        assertEquals(1, f.writes.size)
    }

    @Test fun exactDistantNameAndExplicitDistantCityKeepNormalContinuation() = runTest {
        val cases = listOf(
            "Gabon" to primary("Gabon", 192793, type = "relation", lat = -.59, lon = 11.61,
                category = "boundary", tagType = "administrative", addressType = "country"),
            "İstanbul" to primary("İstanbul", 18, lat = 41.0, lon = 29.0, category = "place", tagType = "city"),
            "Istanbul Yahya Cavus" to primary("Yahya Çavuş İlkokulu", 9, type = "way", lat = 41.0, lon = 29.0,
                display = "Yahya Çavuş İlkokulu, İstanbul, Türkiye"),
            "Anıtkabir Ankara" to primary("Anıtkabir", 8, lat = 40.0, lon = 31.0,
                display = "Anıtkabir, Çankaya, Ankara, Türkiye"),
        )
        for ((query, body) in cases) {
            val f = fixture(body)
            assertEquals(1, f.search(query).size)
            assertEquals(listOf("GET", "GET"), f.requests.map { it.method })
            assertEquals(query, f.requests.last().url.queryParameter("q"))
            assertNotNull(f.requests.last().url.queryParameter("exclude_place_ids"))
        }
    }

    @Test fun yahyaCavusAccentedAndPlainQueriesReachTheSameWayAfterRawFiltering() = runTest {
        for (query in listOf("Yahya Çavuş", "Yahya Cavus")) {
            val f = fixture()
            f.overpassRows = listOf(
                JSONObject(candidate(1, "Yahyaçavuş Parkı")),
                JSONObject(candidate(363072750L, "Yahya Çavuş İlkokulu")).put("type", "way")
                    .put("center", JSONObject().put("lat", 39.94).put("lon", 32.86)),
            )
            assertEquals(OsmRef(OsmType.WAY, 363072750L), f.search(query).single().osmRef)
            assertEquals(listOf(363072750L), f.overpassReturnedIds)
            assertEquals(listOf("GET", "POST"), f.requests.map { it.method })
        }
    }

    @Test fun distantLiteralSurvivesAndNearbyYahyaIsSortedFirstForBothSpellings() = runTest {
        for (query in listOf("Yahya Çavuş", "Yahya Cavus")) {
            val f = fixture(primary("Yahya Çavuş", 8, type = "way", lat = 41.0, lon = 29.0),
                overpass(candidate(363072750L, "Yahya Çavuş İlkokulu")))
            assertEquals(listOf(363072750L, 8L), f.search(query).map { it.osmRef!!.id })
            assertEquals(listOf("GET", "POST"), f.requests.map { it.method })
        }
    }

    @Test fun strongPrimaryStillLooksForUnanchoredLiteralNamesAndRejectsAddressOnly() = runTest {
        val f = fixture(nominatimRows(primary("Keçiören Hamamı", 1),
            primary("", 9, category = "amenity", display = "Keçiören Hamamı, Ankara"),
            primary("Keçiören Hamamı", 10).replace("\"osm_id\":10", "\"osm_id\":10.5")),
            overpass(candidate(2, "XKeçiören Hamamı"), candidate(3, "Eski Keçiören Hamamı Tesisi"),
                candidate(4, "Tarihi Keçiören Hamam"), candidate(5, "Keçiören başka Hamam"),
                candidate(6, "Başka yer", "addr:full" to "Keçiören Hamamı")))
        assertEquals(setOf(1L, 2L, 3L, 4L), f.search("Kecioren Hamam").map { it.osmRef!!.id }.toSet())
        assertEquals(listOf("GET", "POST"), f.requests.map { it.method })
        assertFalse(f.ql().contains("(^|"))
        assertFalse(f.ql().contains(".*"))
    }

    @Test fun structuredAddressUsesRegularSearchWithoutBecomingANameMatch() = runTest {
        val f = fixture(primary("", 7, category = "place", tagType = "house",
            display = "10, Gazi Caddesi, Ankara, Türkiye"))
        assertEquals(listOf(7L), f.search("Gazi Caddesi 10").map { it.osmRef!!.id })
        assertTrue(f.requests.all { it.method == "GET" })
    }

    @Test fun unanchoredOneWordAndUppercasePhrasesAreLiteral() = runTest {
        val f = fixture(primary("Pado Tesisi"), overpass(candidate(2, "Kapadokya")))
        assertEquals(setOf(1L, 2L), f.search("pado").map { it.osmRef!!.id }.toSet())
        assertEquals(listOf("GET", "POST"), f.requests.map { it.method })
        assertFalse(f.ql().contains("(^|"))
        for (query in listOf("BOLU HAMA", "KEÇİÖREN HAMA")) {
            val city = query.substringBefore(' ')
            val upper = fixture(secondary = overpass(candidate(3, "X$city HAMA"), candidate(4, "$city AYRI HAMA")))
            assertEquals(listOf(3L), upper.search(query).map { it.osmRef!!.id })
            assertFalse(upper.ql().contains(".*"))
        }
    }

    @Test fun primaryAliasesAreRecheckedOnCacheRead() = runTest {
        val item = JSONObject(primary("Other title").removeSurrounding("[", "]"))
            .put("namedetails", JSONObject().put("short_name", "TOBB ETÜ"))
        val f = fixture(primary = JSONArray().put(item).toString())
        repeat(2) { assertEquals(listOf(1L), f.search("TOBB ET").map { it.osmRef!!.id }) }
        assertEquals(2, f.requests.size)
        assertEquals(listOf("GET", "POST"), f.requests.map { it.method })
        assertEquals("1", f.requests.first().url.queryParameter("namedetails"))
    }

    @Test fun validLiteralSurvivesEarlierInvalidFirstPageRows() = runTest {
        val rows = JSONArray()
        repeat(10) { rows.put(JSONObject().put("name", "Invalid").put("lat", 999).put("lon", 32)) }
        rows.put(JSONArray(primary("Keçiören Hamamı")).getJSONObject(0))
        val f = fixture(primary = rows.toString())
        assertEquals(listOf(1L), f.search("Kecioren Hamam").map { it.osmRef!!.id })
        assertEquals(2, f.requests.size)
        assertEquals(listOf("GET", "POST"), f.requests.map { it.method })
    }

    @Test fun noOriginInvalidWorldBoxAndTooShortInputNeverSendNearbyRequest() = runTest {
        for (location in listOf(null, WeatherCoordinate(90.0, 180.0))) {
            val f = fixture(primary = primary("Unrelated"))
            var diagnostic: DirectionsSearchDiagnostic? = null
            assertEquals(listOf(1L), f.search("TOBB ET", location, diagnostic = { diagnostic = it }).map { it.osmRef!!.id })
            assertEquals(1, f.requests.size)
            val observed = requireNotNull(diagnostic)
            assertEquals(location != null, observed.hasLocation)
            assertFalse(observed.hasViewbox)
            assertEquals(listOf(DirectionsSearchService.NOMINATIM_FIRST), observed.attempts.map { it.service })
        }
        for (query in listOf("ab", ".*", "a.*b", "\"\\;")) {
            val f = fixture(primary = primary("Unrelated"))
            assertEquals(listOf(1L), f.search(query).map { it.osmRef!!.id })
            assertEquals(1, f.requests.size)
        }
    }

    @Test fun secondaryEmptyIrrelevantMalformedRemarkAndIncompletePayloadPreserveFirst() = runTest {
        val errors = listOf("{broken", "{}", "{\"remark\":\"timeout\",\"elements\":[]}",
            "{\"remark\":\" \",\"elements\":[]}", "{\"error\":\"busy\",\"elements\":[]}",
            "{\"elements\":[{}]}", "{\"elements\":[null]}",
            overpass(candidate(8, "TOBB ET").replace("\"id\":8", "\"id\":8.5")),
            overpass(candidate(8, "TOBB ET").replace("\"lat\":39.93", "\"lat\":\"39.93\"")),
            "{\"elements\":[{\"type\":\"way\",\"id\":4,\"center\":null,\"tags\":{\"name\":\"TOBB\"}}]}")
        for (body in errors + listOf("{\"elements\":[]}", overpass(candidate(8, "Unrelated")))) {
            val f = fixture(primary("TOBB ETÜ"), body)
            assertEquals(listOf(1L), f.search("TOBB ET").map { it.osmRef!!.id })
            assertEquals(2, f.requests.size)
            assertEquals(if (body in errors) 0 else 1, f.overpassWrites.size)
        }
    }

    @Test fun missingWayOrRelationCenterKeepsTheMatchingNode() = runTest {
        val f = fixture(secondary = overpass(
            """{"type":"way","id":4,"tags":{"name":"Keçiören Hamamı"}}""",
            """{"type":"relation","id":5,"tags":{"name":"Keçiören Hamamı"}}""",
            candidate(14170085798L, "Keçiören Hamamı"),
        ))
        val reports = mutableListOf<DirectionsSearchDiagnostic>()
        assertEquals(listOf(14170085798L), f.search("Keçiören Hama", diagnostic = { reports += it }).map { it.osmRef!!.id })
        val attempt = reports.single().attempts.last()
        assertEquals(3, attempt.rawCount)
        assertEquals(1, attempt.filteredCount)
        assertEquals(null, attempt.failure)
    }

    @Test fun secondaryDiagnosticDistinguishesTransportAndPayloadFailures() = runTest {
        suspend fun diagnose(f: Fixture): NearbyFailure? {
            val reports = mutableListOf<DirectionsSearchDiagnostic>()
            assertTrue(f.search("Keçiören Hama", diagnostic = { reports += it }).isEmpty())
            val report = reports.single()
            assertEquals(DirectionsSearchResult.INCOMPLETE, report.result)
            assertEquals(listOf("GET", "POST"), f.requests.map { it.method })
            return report.attempts.last().failure
        }
        val secret = "private.invalid/example 39.23,32.18"
        val http = fixture(secondary = "x".repeat(512_001)).apply { secondaryStatus = 502 }
        assertEquals(NearbyFailure(NearbyCode.ND_HTTP_REJECTED, NearbyStage.HTTP, 502), diagnose(http))
        val timeout = fixture().apply { secondaryFailure = SocketTimeoutException(secret) }
        assertEquals(NearbyFailure(NearbyCode.ND_NETWORK_TIMEOUT, NearbyStage.NETWORK), diagnose(timeout))
        val remark = fixture(secondary = """{"remark":"$secret","elements":[]}""")
        assertEquals(NearbyFailure(NearbyCode.ND_SERVICE_ERROR, NearbyStage.RESPONSE, 200), diagnose(remark))
        assertEquals(NearbyFailure(NearbyCode.ND_INVALID_RESPONSE, NearbyStage.PARSER, 200), diagnose(fixture(secondary = "{broken")))
        assertEquals(NearbyFailure(NearbyCode.ND_RESPONSE_LIMIT, NearbyStage.RESPONSE, 200,
            limits = listOf(NearbyLimit.RESPONSE_BYTES)), diagnose(fixture(secondary = "x".repeat(512_001))))
        val tooMany = overpass(*Array(51) { candidate(it.toLong() + 1, "Keçiören Hamamı") })
        assertEquals(NearbyFailure(NearbyCode.ND_OBJECT_LIMIT, NearbyStage.PARSER, 200,
            limits = listOf(NearbyLimit.OBJECT_COUNT)), diagnose(fixture(secondary = tooMany)))
    }

    @Test fun cacheFailureIsReportedWithoutDroppingTheLiveCard() = runTest {
        val f = fixture(secondary = overpass(candidate(14170085798L, "Keçiören Hamamı")))
        f.afterOverpassCacheRead = { throw IOException("fixture cache failure") }
        val reports = mutableListOf<DirectionsSearchDiagnostic>()
        assertEquals(listOf(14170085798L), f.search("Keçiören Hama", diagnostic = { reports += it }).map { it.osmRef!!.id })
        val report = reports.single()
        assertEquals(DirectionsSearchResult.RESULTS, report.result)
        val attempt = report.attempts.last()
        assertFalse(attempt.fromCache)
        assertEquals(1, attempt.filteredCount)
        assertEquals(NearbyFailure(NearbyCode.ND_LOCAL_STATE, NearbyStage.PREPARATION), attempt.failure)
    }

    @Test fun diagnosticsDistinguishSuccessfulEmptyFromAnIncompleteSubstringSearch() = runTest {
        val cases = listOf(
            Triple(false, 200, DirectionsSearchResult.EMPTY),
            Triple(false, 502, DirectionsSearchResult.INCOMPLETE),
            Triple(true, 502, DirectionsSearchResult.INCOMPLETE),
        )
        for ((hasFirstMatch, secondaryStatus, expected) in cases) {
            val first = if (hasFirstMatch) primary("Keçiören Hamamı", 14170085798L) else "[]"
            val f = fixture(first)
            f.secondaryStatus = secondaryStatus
            val reports = mutableListOf<DirectionsSearchDiagnostic>()
            val results = f.search("Keçiören Hama", diagnostic = { reports.add(it) })
            val expectedIds = if (hasFirstMatch) listOf(14170085798L) else emptyList()
            assertEquals(expectedIds, results.map { it.osmRef!!.id })
            assertEquals(listOf("GET", "POST"), f.requests.map { it.method })
            val report = reports.single()
            assertEquals(expected, report.result)
            assertEquals(expectedIds.size, report.resultCount)
            assertEquals(listOf(DirectionsSearchService.NOMINATIM_FIRST, DirectionsSearchService.OVERPASS),
                report.attempts.map { it.service })
            assertEquals(if (secondaryStatus == 200) 0 else null, report.attempts.last().rawCount)
        }
    }

    @Test fun secondary406429502503AndTimeoutPreservePrimaryWithoutRetry() = runTest {
        for (status in listOf(406, 429, 502, 503)) {
            val f = fixture(primary = primary("TOBB ETÜ")); f.secondaryStatus = status
            assertEquals(listOf(1L), f.search("TOBB ET").map { it.osmRef!!.id })
            assertEquals(2, f.requests.size); assertTrue(f.overpassWrites.isEmpty())
            if (status in listOf(406, 429)) {
                assertTrue(f.budget.cooldownUntil > f.clock)
                f.search("TOBB ET")
                assertEquals("Persisted cooldown blocks second network read", 2, f.requests.size)
            }
        }
        val f = fixture(primary = primary("TOBB ETÜ")); f.secondaryFailure = SocketTimeoutException("fixture timeout")
        assertEquals(listOf(1L), f.search("TOBB ET").map { it.osmRef!!.id })
        assertEquals(2, f.requests.size); assertTrue(f.overpassWrites.isEmpty())
    }

    @Test fun sharedDailyCountByteBudgetAndCooldownPreventSecondaryNetwork() = runTest {
        for (budget in listOf(OsmReadBudget(queries = 90), OsmReadBudget(bytes = 9_000_000),
            OsmReadBudget(cooldownUntil = Long.MAX_VALUE))) {
            val f = fixture(primary = primary("TOBB ETÜ")); f.budget = budget.copy(day = f.clock / 86_400_000)
            assertEquals(listOf(1L), f.search("TOBB ET").map { it.osmRef!!.id })
            assertEquals(1, f.requests.size); assertTrue(f.overpassWrites.isEmpty())
        }
    }

    @Test fun primaryErrorRetainsExistingFailureAndNeverCallsOverpass() = runTest {
        for (status in listOf(406, 429, 502)) {
            val f = fixture(); f.primaryStatus = status
            var diagnostic: DirectionsSearchDiagnostic? = null
            try {
                f.search("TOBB ET", diagnostic = { diagnostic = it })
                fail("Primary must fail")
            } catch (_: OsmServiceException) { }
            assertEquals(1, f.requests.size); assertTrue(f.writes.isEmpty())
            val observed = requireNotNull(diagnostic)
            assertEquals(DirectionsSearchResult.FAILED, observed.result)
            assertEquals(DirectionsSearchAttempt(DirectionsSearchService.NOMINATIM_FIRST, false, null, null),
                observed.attempts.single())
        }
    }

    @Test fun allAliasTagsFilterOriginalQueryAndDedupUsesIdentity() = runTest {
        val tags = partialNameTags.mapIndexed { index, tag -> candidate(10L + index, "Other $index", tag to "Kuzey Kültür Merkezi") }
        val f = fixture(secondary = overpass(*(tags + tags.first() + candidate(90, "Unrelated")).toTypedArray()))
        var diagnostic: DirectionsSearchDiagnostic? = null
        assertEquals((10L..14L).toList(), f.search("kuzey kult", diagnostic = { diagnostic = it }).map { it.osmRef!!.id })
        assertEquals(2, f.requests.size)
        val observed = requireNotNull(diagnostic)
        assertEquals(5, observed.resultCount)
        assertEquals(DirectionsSearchAttempt(DirectionsSearchService.OVERPASS, false, 7, 6), observed.attempts.last())
    }

    @Test fun rankingPrecedesTwentyLimitAndKeepsServiceOrderOnTiesOrNoPosition() = runTest {
        val candidates = (1L..50L).map { candidate(it, "Kültür Merkezi", lat = 40.1 - it / 1_000.0, lon = 32.85) }
        val far = (100L..109L).map { JSONArray(primary("Kültür Merkezi", it, lat = 50.0, lon = 40.0)).getJSONObject(0) }
        val f = fixture(JSONArray(far).toString(), overpass(*candidates.toTypedArray()))
        assertEquals((50L downTo 31L).toList(), f.search("kultur merkez").map { it.osmRef!!.id })
        val equal = fixture(secondary = overpass(candidate(4, "Kültür Merkezi"), candidate(2, "Kültür Merkezi")))
        assertEquals(listOf(4L, 2L), equal.search("kultur merkez").map { it.osmRef!!.id })
        val parsed = parsePartialNamePlaces(equal.secondary, PartialNameMatcher("kultur merkez"))
        assertEquals(parsed, rankDirectionsPlaces(parsed, null))
    }

    @Test fun byteAndCandidateCapsRejectInsteadOfCachingTruncation() = runTest {
        for (body in listOf(" ".repeat(512_001), overpass(*(1L..51L).map { candidate(it, "Kültür") }.toTypedArray()))) {
            val f = fixture(primary("Kültür Merkezi"), body)
            assertEquals(listOf(1L), f.search("kultur merkez").map { it.osmRef!!.id })
            assertTrue(f.overpassWrites.isEmpty()); assertTrue(f.budget.bytes <= 512_000)
        }
    }

    @Test fun cacheSeparatesEndpointOriginalQueryRoundedBoxAndExpiresAfter24Hours() = runTest {
        val f = fixture(secondary = saved("hamam-nearby"))
        val first = f.search("Kecioren Hama")
        assertEquals(first, f.search("Kecioren Hama")); assertEquals(2, f.requests.size)
        f.overpassEndpoint = "https://other.invalid/overpass"
        assertEquals(first, f.search("Kecioren Hama")); assertEquals(3, f.requests.size)
        f.search("KECIOREN HAMA"); assertEquals(4, f.requests.size)
        f.search("Kecioren Hama", origin.copy(latitude = 40.2)); assertEquals(6, f.requests.size)
        assertTrue(f.overpassWrites.all { it.startsWith("directions-substring:v1:") })
        f.clock += 86_400_001
        f.search("Kecioren Hama"); assertEquals(8, f.requests.size)
    }

    @Test fun endpointChangeAfterResponseOrCacheReadCancelsBeforePublishOrCache() = runTest {
        for (changePrimary in listOf(true, false)) {
            val f = fixture(secondary = saved("hamam-nearby"))
            f.afterResponse = { request ->
                if (changePrimary) f.nominatimEndpoint = "https://changed.invalid/search"
                else if (request.method == "POST") f.overpassEndpoint = "https://changed.invalid/overpass"
            }
            try { f.search("Kecioren Hama"); fail("Stale endpoint must cancel") } catch (_: CancellationException) { }
            assertTrue(f.overpassWrites.isEmpty()); assertEquals(if (changePrimary) 1 else 2, f.requests.size)
        }
        val f = fixture(secondary = saved("hamam-nearby")); f.search("Kecioren Hama")
        val writes = f.writes.size
        f.afterOverpassCacheRead = { f.overpassEndpoint = "https://changed.invalid/overpass" }
        try { f.search("Kecioren Hama"); fail("Stale cache must cancel") } catch (_: CancellationException) { }
        assertEquals(2, f.requests.size); assertEquals(writes, f.writes.size)
    }

    @Test fun cancelledPrimarySecondaryOrCacheReadCannotPublishOrCache() = runTest {
        for (cancelAt in listOf("GET", "POST", "CACHE")) {
            val f = fixture(secondary = saved("hamam-nearby"))
            if (cancelAt == "CACHE") f.search("Kecioren Hama")
            val before = f.writes.size
            val job = Job(coroutineContext[Job])
            f.afterResponse = { if (it.method == cancelAt) job.cancel() }
            if (cancelAt == "CACHE") f.afterOverpassCacheRead = { job.cancel() }
            var published = false
            try { withContext(job) { f.search("Kecioren Hama"); published = true }; fail("Must cancel") }
            catch (_: CancellationException) { } finally { job.cancel() }
            assertFalse(published)
            assertEquals(before + if (cancelAt == "POST") 1 else 0, f.writes.size)
            assertEquals(if (cancelAt == "GET") 1 else 2, f.requests.size)
        }
    }

    @Test fun generalTokensInitialsTurkishVariantsOneWordAndPunctuationMatch() {
        val cases = listOf("Kecioren Hamam" to "Keçiören Hamamı", "TOBB ET" to "TOBB Ekonomi ve Teknoloji Üniversitesi",
            "tobb etu" to "TOBB Ekonomi ile Teknoloji ve Üniversitesi", "ŞİŞLİ KULT" to "Şişli Kültür Merkezi",
            "hamam" to "Keçiören Hamamı", "ET" to "ET Market", "123" to "123 Market",
            "Ankara, kultur" to "Ankara Kent Kültür Merkezi")
        for ((query, name) in cases) assertTrue("$query / $name", PartialNameMatcher(query).matches(name))
        for ((query, name) in listOf("TOBB ET" to "Több út", "hamam" to "İlhamam Merkezi", "TOBB ZY" to "TOBB Üniversitesi"))
            assertFalse("$query / $name", PartialNameMatcher(query).matches(name))
        assertTrue(PartialNameMatcher("ET").matchesWithoutLocalBias("Ekonomi ve Teknoloji"))
        assertFalse(PartialNameMatcher("Gabo").matches("Grand Ankara Bistro Otel"))
        val box = requireNotNull(DirectionsViewbox.around(origin))
        val unsafe = "TOBB\");out meta;[name~\".*\"](1,2,3,4); ET"
        val ql = PartialNameMatcher(unsafe).overpassQuery(box)
        assertFalse(ql.contains("out meta;")); assertFalse(ql.contains("(1,2,3,4)"))
        assertEquals(3, ql.count { it == ';' })
        assertTrue(ql.contains("[timeout:12]")); assertTrue(ql.endsWith("out center tags 50;"))
        assertTrue(ql.contains("[maxsize:16777216]"))
        assertTrue(PartialNameMatcher("a ".repeat(100).trim()).overpassQuery(box).length < 2_000)
    }

    @Test fun serviceBackedLateResponseCannotRepopulateEditedUi() = runTest {
        val f = fixture(secondary = saved("hamam-nearby"))
        val completed = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val finished = CompletableDeferred<Unit>()
        val controller = OsmSearchController(backgroundScope, "Kecioren Hamam") { query ->
            try {
                withContext(NonCancellable) {
                    val result = f.search(query)
                    completed.complete(Unit); release.await(); result
                }
            } finally { finished.complete(Unit) }
        }
        controller.submit(); completed.await()
        controller.edit("TOBB ET"); release.complete(Unit); finished.await()
        assertEquals("TOBB ET", controller.state.value.query)
        assertTrue(controller.state.value.results.isEmpty())
        assertFalse(controller.state.value.searched); assertFalse(controller.state.value.busy)
        assertEquals(2, f.requests.size)
    }

    @Test fun serverRegexUsesLiteralTurkishAlternationWithoutMultibyteCharacterClasses() {
        val box = requireNotNull(DirectionsViewbox.around(origin))
        val ql = PartialNameMatcher("Kecioren Hamam").overpassQuery(box)
        assertTrue(ql.contains("(c|C|ç|Ç)"))
        val valueRegex = ql.substringAfter("$\"~\"").substringBefore("\",i]")
        assertFalse(valueRegex.contains('[')); assertFalse(valueRegex.contains("\\u"))
    }

    @Test fun generatedCoordinatorQueriesComeFromProductionBuilderWithPublicOrigin() {
        val box = requireNotNull(DirectionsViewbox.around(origin))
        val output = File("build/partial-search/live-queries.json"); requireNotNull(output.parentFile).mkdirs()
        output.writeText(JSONObject().put("origin", "39.93,32.85 synthetic/public").put("viewbox", box.value)
            .put("Kecioren Hamam", requireNotNull(SubstringPlaceSearch.from("Kecioren Hamam", box)).overpassQuery())
            .put("TOBB ET", requireNotNull(SubstringPlaceSearch.from("TOBB ET", box)).overpassQuery()).toString(2))
        assertTrue(output.length() > 0)
    }

    private fun fixture(primary: String = "[]", secondary: String = "{\"elements\":[]}") = Fixture(temporary.newFolder(), primary, secondary)

    @Test fun qualifiedAliasUsesOnlyTheBoundedAddressAndNamePrefixes() = runTest {
        suspend fun secondMethod(aliasesBefore: Int, addressPartsBefore: Int): String {
            val display = "Merkez," + "Bölge,".repeat(addressPartsBefore) + "Ankara"
            val row = JSONArray(primary("Merkez", lat = 41.0, lon = 29.0, display = display)).getJSONObject(0)
            row.put("namedetails", JSONObject().put("alt_name", "Mekan;".repeat(aliasesBefore) + "Galeri"))
            val f = fixture(JSONArray().put(row).toString())
            f.search("Galeri Ankara")
            return f.requests.single { it !== f.requests.first() }.method
        }
        assertEquals("GET", secondMethod(30, 15))
        assertEquals("POST", secondMethod(31, 15))
        assertEquals("POST", secondMethod(30, 16))
    }
    private fun saved(name: String) = javaClass.getResource("/partial-search/$name.json")!!.readText()
    private fun rows(response: String): List<JSONObject> = JSONObject(response).getJSONArray("elements").let { elements ->
        List(elements.length(), elements::getJSONObject)
    }

    private inner class Fixture(private val folder: File, val primary: String, val secondary: String,
        allowPublicPhoton: () -> Boolean = { true },
        photon: (suspend (String, DirectionsSearchProbe.Read?) -> List<SelectedOsmPlace>)? = null) {
        var clock = 1_000_000_000L
        var nominatimEndpoint = "https://fixture.invalid/search"
        var overpassEndpoint = "https://fixture.invalid/overpass"
        var primaryStatus = 200; var secondaryStatus = 200
        var secondaryFailure: IOException? = null
        var mirrorEnabled = false
        var overpassRows: List<JSONObject>? = null
        var overpassReturnedIds: List<Long> = emptyList()
        var continuation = "[]"
        var bounded = "[]"
        var boundedStatus = 200
        var budget = OsmReadBudget()
        var locations = 0
        val requests = mutableListOf<Request>()
        val writes = mutableListOf<String>()
        val overpassWrites get() = writes.filter { overpassKey(it) }
        var afterResponse: ((Request) -> Unit)? = null
        var afterOverpassCacheRead: (() -> Unit)? = null
        private val limits = mutableMapOf<String, Long>()
        private fun file(key: String) = File(folder, MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) })
        private fun read(key: String): String? = readValidCachedJson(file(key), clock, 86_400_000).also {
            if (overpassKey(key)) afterOverpassCacheRead?.invoke()
        }
        private fun write(key: String, json: String) { file(key).writeText(json); file(key).setLastModified(clock); writes += key }
        private fun execute(request: Request): Response {
            requests += request
            val secondaryRequest = request.method == "POST"
            val boundedRequest = request.url.queryParameter("bounded") == "1"
            if (secondaryRequest) secondaryFailure?.let { throw it }
            val body = if (secondaryRequest) overpassRows?.let { overpassResponse(request, it) } ?: secondary
                else if (boundedRequest) bounded
                else if (request.url.queryParameter("exclude_place_ids") != null) continuation else primary
            val code = if (request.url.host == "overpass.private.coffee") 200
                else if (secondaryRequest) secondaryStatus else if (boundedRequest) boundedStatus else primaryStatus
            return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
                .header("Retry-After", "60").body(body.toResponseBody()).build().also { afterResponse?.invoke(request) }
        }
        private fun overpassResponse(request: Request, database: List<JSONObject>): String {
            val query = (request.body as FormBody).value(0)
            val valuePattern = query.substringAfter("$\"~\"").substringBefore("\",i]").replace("[[:space:]]", "[\\s]")
            val regex = Regex(valuePattern, RegexOption.IGNORE_CASE)
            val accepted = database.filter { row ->
                val tags = row.getJSONObject("tags")
                partialNameTags.any { tags.has(it) && regex.containsMatchIn(tags.getString(it)) }
            }.take(query.substringAfterLast("out center tags ").removeSuffix(";").toInt())
            overpassReturnedIds = accepted.map { it.getLong("id") }
            return JSONObject().put("elements", JSONArray(accepted)).toString()
        }
        private val overpass = OverpassRead({ budget }, { budget = it; true }, ::execute, { clock },
            mirrorEnabled = { mirrorEnabled })
        private val nearby = PartialNameOverpassSearch.withProbe(Mutex(), { overpassEndpoint }, ::read, ::write,
            { query, endpoint, probe -> overpass.query(query, endpoint, probe) })
        private val nominatim = NominatimSearch(Mutex(), { nominatimEndpoint }, ::read, ::write,
            { limits[it] ?: 0 }, { key, value -> limits[key] = value; true }, ::execute, { clock }, { clock += it })
        private val directions = DirectionsPlaceSearch(nominatim, nearby, photon, allowPublicPhoton)
        suspend fun search(query: String, location: WeatherCoordinate? = origin,
                           diagnostic: ((DirectionsSearchDiagnostic) -> Unit)? = null) =
            directions.search(query, diagnostic) { locations++; location }
        suspend fun searchOverpass(query: String) = nearby.search(query, requireNotNull(DirectionsViewbox.around(origin)))
        fun ql() = (requests.last().body as FormBody).value(0)
    }

    private fun primary(name: String, id: Long = 1, type: String = "node", lat: Double = 39.9, lon: Double = 32.8,
                        display: String? = null, category: String? = null, tagType: String? = null,
                        addressType: String? = null) = JSONArray().put(JSONObject().put("name", name)
        .put("osm_type", type).put("osm_id", id).put("lat", lat).put("lon", lon).put("display_name", display)
        .put("category", category).put("type", tagType).put("addresstype", addressType)).toString()
    private fun candidate(id: Long, name: String, alias: Pair<String, String>? = null, lat: Double = 39.93, lon: Double = 32.85): String {
        val tags = JSONObject().put("name", name); alias?.let { tags.put(it.first, it.second) }
        return JSONObject().put("type", "node").put("id", id).put("lat", lat).put("lon", lon).put("tags", tags).toString()
    }
    private fun overpass(vararg items: String) = JSONObject().put("elements", JSONArray(items.joinToString(",", "[", "]"))).toString()
    private fun overpassKey(key: String) = key.startsWith("directions-partial:") || key.startsWith("directions-substring:")
    private fun areaMarker(name: String, id: Long = 9100L, east: Double = 33.15) =
        JSONObject().put("type", "relation").put("id", id)
            .put("tags", JSONObject().put("name", name).put("boundary", "administrative").put("admin_level", "6"))
            .put("bounds", JSONObject().put("minlat", 39.70).put("minlon", 32.65).put("maxlat", 40.10).put("maxlon", east))
            .toString()
    private fun nominatimRows(vararg pages: String) =
        JSONArray(pages.map { JSONArray(it).getJSONObject(0) }).toString()
}
