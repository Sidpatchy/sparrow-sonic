package com.sidpatchy.sparrow.sonic.standalone

import com.sidpatchy.sparrow.opensubsonic.Album
import com.sidpatchy.sparrow.opensubsonic.HttpFailure
import com.sidpatchy.sparrow.opensubsonic.OpenSubsonicClient
import com.sidpatchy.sparrow.opensubsonic.SubsonicException
import com.sidpatchy.sparrow.opensubsonic.Track
import com.sidpatchy.sparrow.sonic.AudioKind
import com.sidpatchy.sparrow.sonic.CatalogTrack
import com.sidpatchy.sparrow.sonic.SonicConnector
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.plugins.timeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import java.io.IOException
import java.io.StringReader
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The caller supplies an identity unique to the library and account being indexed,
 * and owns the SDK client and its transport. Use the SDK's desktopHttpClient().
 */
class OpenSubsonicConnector(
    override val sourceId: String,
    private val client: OpenSubsonicClient,
) : SonicConnector {
    init {
        require(sourceId.isNotBlank()) { "A source identity is required" }
        require(client.http.pluginOrNull(HttpRedirect) == null) {
            "OpenSubsonic requires an HTTP client with redirects disabled"
        }
    }

    override fun tracks(): Flow<CatalogTrack> = flow {
        val albumIds = HashSet<String>()
        val trackIds = HashSet<String>()
        var offset = 0
        while (true) {
            val page = remote("album listing") {
                client.call(
                    "getAlbumList2",
                    listOf("type" to "alphabeticalByName", "size" to "$PAGE_SIZE", "offset" to "$offset"),
                ).getValue("albumList2").jsonObject.let { listing ->
                    if (listing.isNotEmpty() && "album" !in listing) {
                        throw ConnectorFailure("Unexpected album listing")
                    }
                    listing.objects("album")
                }
            }
            if (page.isEmpty()) break
            if (page.size > PAGE_SIZE) throw ConnectorFailure("Album page exceeds requested size")
            for (summary in page) {
                val albumId = remote("album identity") { summary.text("id").orEmpty() }
                if (albumId.isBlank() || !albumIds.add(albumId)) {
                    throw ConnectorFailure("Invalid or repeated album in inventory")
                }
                val songs = remote("album details") { albumTracks(albumId, summary) }
                for (song in songs) {
                    if (song.id.isBlank() || !trackIds.add(song.id)) {
                        throw ConnectorFailure("Invalid or repeated track in inventory")
                    }
                    emit(song)
                }
            }
            // A server may cap the requested page size. Only an empty page ends the scan.
            if (offset > Int.MAX_VALUE - page.size) {
                throw ConnectorFailure("Album inventory exceeds pagination bounds")
            }
            offset += page.size
        }
    }

    private suspend fun albumTracks(albumId: String, summary: JsonObject): List<CatalogTrack> {
        val detail = client.call("getAlbum", listOf("id" to albumId)).getValue("album").jsonObject
        val album = client.decode<Album>(detail)
        val entries = detail.objects("song")
        if (
            album.id != albumId ||
            listOf(summary, detail).any { albumInfo ->
                albumInfo["songCount"]?.jsonPrimitive?.int?.let { it != entries.size } ?: false
            } ||
            ("song" !in detail && "songCount" !in detail)
        ) {
            throw ConnectorFailure("Album inventory changed or is incomplete")
        }
        return entries.map { entry ->
            val song = client.decode<Track>(entry)
            if (song.albumId != null && song.albumId != albumId) {
                throw ConnectorFailure("Track and album identities disagree")
            }
            CatalogTrack(
                id = song.id,
                title = song.title,
                artist = song.artist.ifBlank { album.artist },
                album = song.album.ifBlank { album.name },
                albumId = albumId,
                artistId = song.artistId ?: album.artistId?.takeIf {
                    song.artist.isBlank() || song.artist == album.artist
                },
                durationSeconds = song.duration,
                disc = song.discNumber,
                position = song.track,
                size = song.size,
                // The standard API may only expose when the track was added.
                revision = entry.text("modified") ?: entry.text("changed") ?: entry.text("created"),
                starred = song.starred != null,
                rating = song.userRating,
            )
        }
    }

    override suspend fun copyAudio(track: CatalogTrack, write: suspend (ByteArray) -> Unit): AudioKind {
        if (remote("original download") { transfer(client.downloadUrl(track.id), true, write) }) {
            return AudioKind.ORIGINAL
        }
        remote("raw stream") { transfer(client.streamUrl(track.id, format = "raw"), false, write) }
        return AudioKind.RAW_STREAM
    }

    /**
     * Returns false only for an explicit download denial, before invoking the writer.
     * Once audio has started, any transfer or writer failure is terminal.
     */
    private suspend fun transfer(
        url: String,
        allowFallback: Boolean,
        write: suspend (ByteArray) -> Unit,
    ): Boolean = client.http.prepareGet(url) {
        expectSuccess = false
        with(client) { authenticate() }
        if (client.http.pluginOrNull(HttpTimeout) != null) {
            timeout {
                requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                connectTimeoutMillis = 10_000
                socketTimeoutMillis = 30_000
            }
        }
    }.execute { response ->
        val status = response.status.value
        if (status != 200) {
            if (allowFallback && status in DOWNLOAD_FALLBACK_STATUSES) return@execute false
            throw ConnectorFailure("Audio request returned HTTP $status")
        }

        val channel = response.bodyAsChannel()
        val buffer = ByteArray(BUFFER_SIZE)
        val contentType = response.headers[HttpHeaders.ContentType]
            ?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        // A binary endpoint can return a Subsonic JSON/XML error with HTTP 200,
        // sometimes even with an audio or octet-stream Content-Type.
        val prefixSize = readPrefix(channel, buffer)
        if (prefixSize == 0) throw ConnectorFailure("Empty audio response")
        val first = firstNonWhitespace(buffer, prefixSize)
        if (first == '{'.code || first == '<'.code || isTextContent(contentType)) {
            val size = readErrorBody(channel, buffer, prefixSize)
            val code = protocolError(buffer.decodeToString(0, size).trimStart('\uFEFF').trimStart())
            if (allowFallback && code in DOWNLOAD_FALLBACK_CODES) return@execute false
            throw ConnectorFailure(
                if (code != null) "Audio request failed (Subsonic error $code)"
                else "Unexpected non-audio response"
            )
        }
        if (first == null) throw ConnectorFailure("Unexpected blank audio response")

        write(buffer.copyOf(prefixSize))
        var received = prefixSize.toLong()
        while (true) {
            val count = channel.readAvailable(buffer, 0, buffer.size)
            if (count == -1) break
            if (count > 0) {
                write(buffer.copyOf(count))
                received += count
            }
        }
        val expected = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (expected != null && received != expected) {
            throw ConnectorFailure("Incomplete audio response")
        }
        true
    }

    private suspend fun readPrefix(channel: ByteReadChannel, buffer: ByteArray): Int {
        var size = 0
        while (size < buffer.size) {
            val count = channel.readAvailable(buffer, size, buffer.size - size)
            if (count == -1) break
            size += count
            // Also allow a UTF-8 BOM, even when it spans transport chunks.
            if (size >= 3 && firstNonWhitespace(buffer, size) != null) break
        }
        return size
    }

    private fun firstNonWhitespace(buffer: ByteArray, size: Int): Int? {
        val start = if (size >= 3 &&
            buffer[0] == 0xEF.toByte() && buffer[1] == 0xBB.toByte() && buffer[2] == 0xBF.toByte()
        ) 3 else 0
        for (i in start until size) {
            val value = buffer[i].toInt() and 0xFF
            if (value != 9 && value != 10 && value != 13 && value != 32) return value
        }
        return null
    }

    private fun isTextContent(contentType: String): Boolean =
        contentType.startsWith("text/") || contentType.endsWith("/json") ||
            contentType.endsWith("+json") || contentType.endsWith("/xml") || contentType.endsWith("+xml")

    private suspend fun readErrorBody(channel: ByteReadChannel, buffer: ByteArray, initialSize: Int): Int {
        var size = initialSize
        while (size < buffer.size) {
            val count = channel.readAvailable(buffer, size, buffer.size - size)
            if (count == -1) return size
            size += count
        }
        throw ConnectorFailure("Audio endpoint error body exceeds limit")
    }

    private fun protocolError(body: String): Int? = when {
        body.startsWith('{') -> {
            val envelope = client.json.parseToJsonElement(body).jsonObject["subsonic-response"]?.jsonObject
            if (envelope?.text("status") == "failed") {
                envelope["error"]?.jsonObject?.get("code")?.jsonPrimitive?.intOrNull
            } else null
        }
        body.startsWith('<') -> xmlError(body)
        else -> null
    }

    private fun xmlError(body: String): Int? {
        val factory = XMLInputFactory.newFactory().apply {
            setProperty(XMLInputFactory.SUPPORT_DTD, false)
            setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
        }
        val reader = factory.createXMLStreamReader(StringReader(body))
        try {
            while (reader.hasNext()) {
                if (reader.next() == XMLStreamConstants.START_ELEMENT) break
            }
            if (reader.localName != "subsonic-response" ||
                reader.getAttributeValue(null, "status") != "failed"
            ) return null
            while (reader.hasNext()) {
                if (reader.next() == XMLStreamConstants.START_ELEMENT && reader.localName == "error") {
                    return reader.getAttributeValue(null, "code")?.toIntOrNull()
                }
            }
            return null
        } finally {
            reader.close()
        }
    }

    private fun JsonObject.objects(name: String): List<JsonObject> =
        get(name)?.jsonArray?.map { it.jsonObject }.orEmpty()

    private fun JsonObject.text(name: String): String? = get(name)?.jsonPrimitive?.contentOrNull

    // The SDK and transport may include response contents or authenticated URLs in errors.
    // Expose only safe diagnostics, including during cancellation and failed scans.
    private suspend fun <T> remote(operation: String, block: suspend () -> T): T = try {
        block()
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: ConnectorFailure) {
        throw failure
    } catch (failure: HttpFailure) {
        throw ConnectorFailure("OpenSubsonic $operation returned HTTP ${failure.status}")
    } catch (failure: SubsonicException) {
        throw ConnectorFailure("OpenSubsonic $operation failed (Subsonic error ${failure.code})")
    } catch (_: Exception) {
        throw ConnectorFailure("OpenSubsonic $operation failed")
    }

    internal class ConnectorFailure(message: String) : IOException(message)

    private companion object {
        const val PAGE_SIZE = 500
        const val BUFFER_SIZE = 64 * 1024
        val DOWNLOAD_FALLBACK_STATUSES = setOf(401, 403, 404, 405, 501)
        val DOWNLOAD_FALLBACK_CODES = setOf(50, 70)
    }
}
