package com.sidpatchy.sparrow.sonic.standalone

import com.sidpatchy.sparrow.opensubsonic.Credentials
import com.sidpatchy.sparrow.opensubsonic.OpenSubsonicClient
import com.sidpatchy.sparrow.sonic.AudioKind
import com.sidpatchy.sparrow.sonic.CatalogTrack
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

class OpenSubsonicConnectorTest {
    @Test
    fun paginatesPastShortPagesAndPreservesUserMetadata() = runBlocking {
        val offsets = mutableListOf<String>()
        val engine = MockEngine { request ->
            assertEquals("Bearer secret", request.headers[HttpHeaders.Authorization])
            assertNull(request.url.parameters["apiKey"])
            when (request.url.encodedPath.substringAfterLast('/')) {
                "getAlbumList2.view" -> {
                    assertEquals("alphabeticalByName", request.url.parameters["type"])
                    assertEquals("500", request.url.parameters["size"])
                    val offset = request.url.parameters["offset"]!!
                    offsets += offset
                    respond(envelope("albumList2", when (offset) {
                        "0" -> """{"album":[{"id":"a","songCount":1}]}"""
                        "1" -> """{"album":[{"id":"b","songCount":1}]}"""
                        "2" -> "{}"
                        else -> error("Unexpected offset")
                    }))
                }
                "getAlbum.view" -> {
                    val id = request.url.parameters["id"]!!
                    respond(envelope("album", """{
                        "id":"$id","name":"Album","artist":"Album Artist","artistId":"album-artist",
                        "songCount":1,"song":[{
                          "id":"song-$id","title":"Title","artist":"Artist","artistId":"artist",
                          "duration":120,"discNumber":2,"track":3,"size":4000000000,
                          "created":"2024-01-01","changed":"2025-01-01","starred":"2025-02-01","userRating":5
                        }]
                    }"""))
                }
                else -> error("Unexpected endpoint")
            }
        }
        http(engine).use { client ->
            val connector = connector(client)
            val tracks = connector.tracks().toList()
            assertEquals("user-and-library", connector.sourceId)
            assertEquals(listOf("0", "1", "2"), offsets)
            assertEquals(listOf("song-a", "song-b"), tracks.map { it.id })
            assertEquals(
                CatalogTrack(
                    id = "song-a", title = "Title", artist = "Artist", album = "Album",
                    albumId = "a", artistId = "artist", durationSeconds = 120, disc = 2,
                    position = 3, size = 4000000000L, revision = "2025-01-01", starred = true,
                    rating = 5,
                ),
                tracks.first(),
            )
        }
    }

    @Test
    fun repeatedAlbumPageFailsInventory() = runBlocking {
        val engine = MockEngine { request ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "getAlbumList2.view" -> respond(envelope("albumList2", """{"album":[{"id":"a","songCount":1}]}"""))
                "getAlbum.view" -> respond(envelope("album", """{"id":"a","name":"Album","songCount":1,"song":[{"id":"t","title":"Track"}]}"""))
                else -> error("Unexpected endpoint")
            }
        }
        http(engine).use { client ->
            assertFailsWith<IOException> { connector(client).tracks().toList() }
        }
        Unit
    }

    @Test
    fun inconsistentAlbumCountAndDuplicateTrackFailInventory() = runBlocking {
        for (songs in listOf(
            """[{"id":"t","title":"One"}]""",
            """[{"id":"t","title":"One"},{"id":"t","title":"Two"}]""",
        )) {
            val engine = MockEngine { request ->
                when (request.url.encodedPath.substringAfterLast('/')) {
                    "getAlbumList2.view" -> respond(envelope("albumList2", """{"album":[{"id":"a","songCount":2}]}"""))
                    "getAlbum.view" -> respond(envelope("album", """{"id":"a","name":"Album","songCount":2,"song":$songs}"""))
                    else -> error("Unexpected endpoint")
                }
            }
            http(engine).use { client ->
                assertFailsWith<IOException> { connector(client).tracks().toList() }
            }
        }
    }

    @Test
    fun originalTransferIsChunkedAndAuthorized() = runBlocking {
        val audio = ByteArray(200_000) { (it % 256).toByte() }
        val engine = MockEngine { request ->
            assertEquals("/music/rest/download.view", request.url.encodedPath)
            assertEquals("song+&id", request.url.parameters["id"])
            assertEquals("Bearer secret", request.headers[HttpHeaders.Authorization])
            respond(audio, headers = headersOf(HttpHeaders.ContentType, "application/octet-stream"))
        }
        http(engine).use { client ->
            val received = ByteArrayOutputStream()
            var chunks = 0
            val kind = connector(client).copyAudio(track) {
                assertTrue(it.size <= 64 * 1024)
                chunks++
                received.write(it)
            }
            assertEquals(AudioKind.ORIGINAL, kind)
            assertTrue(chunks > 1)
            assertContentEquals(audio, received.toByteArray())
        }
    }

    @Test
    fun audioTimeoutKeepsFiniteConnectAndSocketLimits() = runBlocking {
        val engine = MockEngine { request ->
            val timeout = assertNotNull(request.getCapabilityOrNull(HttpTimeoutCapability))
            assertEquals(HttpTimeoutConfig.INFINITE_TIMEOUT_MS, timeout.requestTimeoutMillis)
            assertEquals(10_000L, timeout.connectTimeoutMillis)
            assertEquals(30_000L, timeout.socketTimeoutMillis)
            respond("fLaC audio")
        }
        HttpClient(engine) {
            followRedirects = false
            install(HttpTimeout) {
                requestTimeoutMillis = 30_000
                connectTimeoutMillis = 10_000
            }
        }.use { client ->
            assertEquals(AudioKind.ORIGINAL, connector(client).copyAudio(track) {})
        }
    }

    @Test
    fun httpAndProtocolDenialFallBackWithoutWritingErrorBytes() = runBlocking {
        for (denial in listOf("http", "unsupported", "json", "xml")) {
            val endpoints = mutableListOf<String>()
            val audio = "fLaC audio".encodeToByteArray()
            val engine = MockEngine { request ->
                assertEquals("Bearer secret", request.headers[HttpHeaders.Authorization])
                val endpoint = request.url.encodedPath.substringAfterLast('/')
                endpoints += endpoint
                when (endpoint) {
                    "download.view" -> when (denial) {
                        "http" -> respond("Forbidden", HttpStatusCode.Forbidden)
                        "unsupported" -> respond("Unsupported", HttpStatusCode.NotImplemented)
                        "json" -> respond(
                            """ {"subsonic-response":{"status":"failed","error":{"code":50,"message":"Denied"}}}""",
                            headers = headersOf(HttpHeaders.ContentType, "audio/mpeg"),
                        )
                        else -> respond(
                            """<?xml version="1.0"?><subsonic-response status="failed"><error code="50" message="Denied"/></subsonic-response>""",
                            headers = headersOf(HttpHeaders.ContentType, "application/xml"),
                        )
                    }
                    "stream.view" -> {
                        assertEquals("raw", request.url.parameters["format"])
                        assertNull(request.url.parameters["maxBitRate"])
                        respond(audio)
                    }
                    else -> error("Unexpected endpoint")
                }
            }
            http(engine).use { client ->
                val received = ByteArrayOutputStream()
                assertEquals(AudioKind.RAW_STREAM, connector(client).copyAudio(track) { received.write(it) })
                assertEquals(listOf("download.view", "stream.view"), endpoints)
                assertContentEquals(audio, received.toByteArray())
            }
        }
    }

    @Test
    fun writerFailureAndUnexpectedResponsesNeverFallBack() = runBlocking {
        for (failure in listOf("writer", "protocol", "redirect", "incomplete")) {
            var requests = 0
            var wrote = false
            val engine = MockEngine { request ->
                requests++
                assertEquals("/music/rest/download.view", request.url.encodedPath)
                when (failure) {
                    "writer" -> respond("fLaC audio")
                    "protocol" -> respond("""{"subsonic-response":{"status":"failed","error":{"code":40,"message":"secret"}}}""")
                    "redirect" -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://other.test/"))
                    else -> respond("fLaC audio", headers = headersOf(HttpHeaders.ContentLength, "100"))
                }
            }
            http(engine).use { client ->
                val error = assertFailsWith<IOException> {
                    connector(client).copyAudio(track) {
                        wrote = true
                        if (failure == "writer") throw IOException("Disk full")
                    }
                }
                assertEquals(1, requests)
                assertFalse(error.message.orEmpty().contains("secret"))
                assertEquals(failure == "writer" || failure == "incomplete", wrote)
            }
        }
    }

    @Test
    fun rejectsRedirectFollowingTransport() {
        HttpClient(MockEngine { error("No requests expected") }).use { client ->
            assertFailsWith<IllegalArgumentException> { connector(client) }
        }
    }

    private fun http(engine: MockEngine): HttpClient = HttpClient(engine) { followRedirects = false }

    private fun connector(http: HttpClient) = OpenSubsonicConnector(
        "user-and-library",
        OpenSubsonicClient("https://example.test/music", http, Credentials.Bearer("secret")),
    )

    private fun envelope(field: String, body: String) = """{"subsonic-response":{"status":"ok","$field":$body}}"""

    private val track = CatalogTrack("song+&id", "Track")
}
