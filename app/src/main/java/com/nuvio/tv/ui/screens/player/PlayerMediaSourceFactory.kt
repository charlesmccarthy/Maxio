package com.nuvio.tv.ui.screens.player

import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.SubtitleParser
import com.nuvio.tv.core.network.IPv4FirstDns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.TimeUnit

private const val MIN_MEDIA_FILE_BYTES = 20L * 1024 * 1024
private val MEDIA_FILE_EXTENSIONS = setOf("mkv", "mp4", "m4v", "avi", "mov", "ts", "m2ts", "webm", "wmv")

internal class PlayerMediaSourceFactory(
    private val cache: androidx.media3.datasource.cache.Cache? = null
) {
    private var customExtractorsFactory: ExtractorsFactory? = null
    private var customSubtitleParserFactory: SubtitleParser.Factory? = null
    private val playbackHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(IPv4FirstDns())
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .addNetworkInterceptor { chain ->
                val response = chain.proceed(chain.request())
                runCatching { recordMediaResponse(response) }
                response
            }
            .build()
    }

    /** What the server said about the file being played; filled in as it is opened. */
    @Volatile var servedFileSize: Long? = null
        private set
    @Volatile var servedFilename: String? = null
        private set

    /** Bytes the player has read from the current file; replaced for each new file. */
    @Volatile var loadedBytes = java.util.concurrent.atomic.AtomicLong()
        private set

    fun clearServedFileInfo() {
        servedFileSize = null
        servedFilename = null
    }

    private fun recordMediaResponse(response: okhttp3.Response) {
        // A redirect on the way to the file often still has the real name in its address.
        val fromUrl = response.request.url.pathSegments.lastOrNull { it.isNotBlank() }
            ?.takeIf { it.substringAfterLast('.', "").lowercase(Locale.US) in MEDIA_FILE_EXTENSIONS }
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
        if (response.isRedirect) {
            if (servedFilename == null && fromUrl != null) servedFilename = fromUrl
            return
        }
        if (!response.isSuccessful) return
        // "bytes 0-1023/26840000000" carries the whole size even on a partial request.
        val total = response.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
            ?: response.header("Content-Length")?.toLongOrNull()?.takeIf { response.code == 200 }
        // Playlists, subtitles and artwork are small; only a real media file is this big.
        if (total == null || total < MIN_MEDIA_FILE_BYTES) return
        servedFileSize = total
        val disposition = response.header("Content-Disposition").orEmpty()
        val named = Regex("""filename\*?=(?:UTF-8'')?"?([^";]+)"?""", RegexOption.IGNORE_CASE)
            .find(disposition)?.groupValues?.get(1)
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            ?.trim()?.takeIf { it.isNotBlank() }
        (named ?: fromUrl)?.let { servedFilename = it }
        android.util.Log.d(
            "StreamInfo",
            "file response: host=${response.request.url.host} code=${response.code} size=$total " +
                "nameHeader=${disposition.isNotBlank()} nameInAddress=${fromUrl != null} " +
                "type=${response.header("Content-Type")} resolved=$servedFilename"
        )
    }

    fun configureSubtitleParsing(
        extractorsFactory: ExtractorsFactory?,
        subtitleParserFactory: SubtitleParser.Factory?
    ) {
        customExtractorsFactory = extractorsFactory
        customSubtitleParserFactory = subtitleParserFactory
    }

    fun createMediaSource(
        url: String,
        headers: Map<String, String>,
        subtitleConfigurations: List<MediaItem.SubtitleConfiguration> = emptyList(),
        mimeTypeOverride: String? = null
    ): MediaSource {
        clearServedFileInfo()
        val counter = java.util.concurrent.atomic.AtomicLong().also { loadedBytes = it }
        val sanitizedHeaders = sanitizeHeaders(headers)
        val plainHttpFactory = OkHttpDataSource.Factory(playbackHttpClient).apply {
            setDefaultRequestProperties(sanitizedHeaders)
            setUserAgent(DEFAULT_USER_AGENT)
        }
        val httpDataSourceFactory: androidx.media3.datasource.DataSource.Factory =
            CountingDataSourceFactory(plainHttpFactory, counter)

        // Read progressive playback through the shared media cache so any bytes
        // pre-buffered on the details page (Tier 2 instant play) are served from
        // disk. Falls back to plain network when there's no cache / no cached bytes.
        val progressiveDataSourceFactory: androidx.media3.datasource.DataSource.Factory = cache?.let { c ->
            androidx.media3.datasource.cache.CacheDataSource.Factory()
                .setCache(c)
                .setUpstreamDataSourceFactory(plainHttpFactory)
                .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                .let { CountingDataSourceFactory(it, counter) }
        } ?: httpDataSourceFactory

        val resolvedMimeType = mimeTypeOverride ?: inferMimeType(url = url, filename = null)
        val isHls = resolvedMimeType == MimeTypes.APPLICATION_M3U8
        val isDash = resolvedMimeType == MimeTypes.APPLICATION_MPD

        val mediaItemBuilder = MediaItem.Builder().setUri(url)
        resolvedMimeType?.let(mediaItemBuilder::setMimeType)

        if (subtitleConfigurations.isNotEmpty()) {
            mediaItemBuilder.setSubtitleConfigurations(subtitleConfigurations)
        }

        val mediaItem = mediaItemBuilder.build()
        val extractorsFactory = customExtractorsFactory ?: DefaultExtractorsFactory()
        val defaultFactory = DefaultMediaSourceFactory(progressiveDataSourceFactory, extractorsFactory).apply {
            customSubtitleParserFactory?.let { parserFactory ->
                setSubtitleParserFactory(parserFactory)
            }
        }
        val forceDefaultFactory = customExtractorsFactory != null || customSubtitleParserFactory != null

        // Sidecar subtitles are more reliable through DefaultMediaSourceFactory.
        if (subtitleConfigurations.isNotEmpty()) {
            return defaultFactory.createMediaSource(mediaItem)
        }

        return when {
            isHls && !forceDefaultFactory -> HlsMediaSource.Factory(httpDataSourceFactory)
                .setAllowChunklessPreparation(true)
                .createMediaSource(mediaItem)
            isDash && !forceDefaultFactory -> DashMediaSource.Factory(httpDataSourceFactory)
                .createMediaSource(mediaItem)
            else -> defaultFactory.createMediaSource(mediaItem)
        }
    }

    fun shutdown() = Unit

    companion object {
        private const val PROBE_TIMEOUT_MS = 4000
        private const val PROBE_BYTES = 1024
        private val PROGRESSIVE_CONTAINER_EXTENSIONS = listOf(
            ".mkv", ".mp4", ".m4v", ".avi", ".mov", ".webm", ".flv",
            ".wmv", ".mpg", ".mpeg", ".m2ts", ".mts", ".ts", ".3gp", ".ogv", ".divx"
        )
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        fun sanitizeHeaders(headers: Map<String, String>?): Map<String, String> {
            val raw: Map<*, *> = headers ?: return emptyMap()
            if (raw.isEmpty()) return emptyMap()

            val sanitized = LinkedHashMap<String, String>(raw.size)
            raw.forEach { (rawKey, rawValue) ->
                val key = (rawKey as? String)?.trim().orEmpty()
                val value = (rawValue as? String)?.trim().orEmpty()
                if (key.isEmpty() || value.isEmpty()) return@forEach
                if (key.equals("Range", ignoreCase = true)) return@forEach
                sanitized[key] = value
            }
            return sanitized
        }

        fun parseHeaders(headers: String?): Map<String, String> {
            if (headers.isNullOrEmpty()) return emptyMap()

            return try {
                val parsed = headers.split("&").associate { pair ->
                    val parts = pair.split("=", limit = 2)
                    if (parts.size == 2) {
                        URLDecoder.decode(parts[0], "UTF-8") to URLDecoder.decode(parts[1], "UTF-8")
                    } else {
                        "" to ""
                    }
                }.filterKeys { it.isNotEmpty() }
                sanitizeHeaders(parsed)
            } catch (_: Exception) {
                emptyMap()
            }
        }

        internal fun inferMimeType(url: String, filename: String?): String? {
            return inferMimeTypeFromPath(filename)
                ?: inferMimeTypeFromPath(url)
        }

        internal fun normalizeMimeType(contentType: String?): String? {
            val normalized = contentType
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase(Locale.US)
                ?: return null

            return when (normalized) {
                "application/vnd.apple.mpegurl",
                "application/x-mpegurl",
                "audio/mpegurl",
                "audio/x-mpegurl" -> MimeTypes.APPLICATION_M3U8

                "application/dash+xml" -> MimeTypes.APPLICATION_MPD
                else -> null
            }
        }

        internal fun sniffManifestMimeType(snippet: String?): String? {
            val normalized = snippet
                ?.trimStart()
                ?.lowercase(Locale.US)
                ?: return null

            return when {
                normalized.startsWith("#extm3u") -> MimeTypes.APPLICATION_M3U8
                normalized.startsWith("<?xml") && normalized.contains("<mpd") -> MimeTypes.APPLICATION_MPD
                normalized.startsWith("<mpd") -> MimeTypes.APPLICATION_MPD
                else -> null
            }
        }

        suspend fun probeMimeType(
            url: String,
            headers: Map<String, String>,
            filename: String? = null
        ): String? {
            inferMimeType(url = url, filename = filename)?.let { return it }

            // If the filename/URL clearly points at a self-contained progressive
            // container (mkv/mp4/avi/...), skip the network probe entirely: ExoPlayer
            // plays it as a progressive source with a null mime type anyway. Probing
            // would fire a redundant HEAD/Range request that, for debrid redirect
            // links, resolves the whole redirect chain server-side — costing several
            // seconds before the player even connects. Debrid streams always carry a
            // real release filename, so this shaves that time off startup.
            if (isProgressiveContainer(filename) || isProgressiveContainer(url)) {
                return null
            }

            val sanitizedHeaders = sanitizeHeaders(headers)

            return withContext(Dispatchers.IO) {
                probeMimeTypeWithHead(url, sanitizedHeaders)
                    ?: probeMimeTypeWithRangeGet(url, sanitizedHeaders)
            }
        }

        private fun isProgressiveContainer(pathOrUrl: String?): Boolean {
            val normalized = pathOrUrl
                ?.substringBefore('#')
                ?.substringBefore('?')
                ?.lowercase(Locale.US)
                ?.trim()
                ?: return false
            return PROGRESSIVE_CONTAINER_EXTENSIONS.any { normalized.endsWith(it) }
        }

        private fun inferMimeTypeFromPath(path: String?): String? {
            val normalized = path
                ?.substringBefore('#')
                ?.substringBefore('?')
                ?.lowercase(Locale.US)
                ?.trim()
                ?: return null

            return when {
                normalized.endsWith(".m3u8") ||
                    normalized.contains("/playlist") ||
                    normalized.contains("/hls") ||
                    normalized.contains("m3u8") -> MimeTypes.APPLICATION_M3U8

                normalized.endsWith(".mpd") ||
                    normalized.contains("/dash") -> MimeTypes.APPLICATION_MPD

                else -> null
            }
        }

        private fun probeMimeTypeWithHead(url: String, headers: Map<String, String>): String? {
            val connection = openConnection(url = url, headers = headers, method = "HEAD")
            return try {
                connection.responseCode
                normalizeMimeType(connection.contentType)
                    ?: inferMimeType(url = connection.url?.toString().orEmpty(), filename = null)
            } catch (_: Exception) {
                null
            } finally {
                connection.disconnect()
            }
        }

        private fun probeMimeTypeWithRangeGet(url: String, headers: Map<String, String>): String? {
            val connection = openConnection(
                url = url,
                headers = headers,
                method = "GET",
                range = "bytes=0-${PROBE_BYTES - 1}"
            )
            return try {
                connection.responseCode
                normalizeMimeType(connection.contentType)
                    ?: inferMimeType(url = connection.url?.toString().orEmpty(), filename = null)
                    ?: sniffManifestMimeType(readProbeSnippet(connection.inputStream))
            } catch (_: Exception) {
                null
            } finally {
                connection.disconnect()
            }
        }

        private fun openConnection(
            url: String,
            headers: Map<String, String>,
            method: String,
            range: String? = null
        ): HttpURLConnection {
            return (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = PROBE_TIMEOUT_MS
                readTimeout = PROBE_TIMEOUT_MS
                requestMethod = method
                setRequestProperty("User-Agent", headers["User-Agent"] ?: DEFAULT_USER_AGENT)
                headers.forEach { (key, value) ->
                    if (key.equals("Range", ignoreCase = true)) return@forEach
                    if (key.equals("User-Agent", ignoreCase = true)) return@forEach
                    setRequestProperty(key, value)
                }
                range?.let { setRequestProperty("Range", it) }
            }
        }

        private fun readProbeSnippet(inputStream: InputStream?): String? {
            if (inputStream == null) return null
            val buffer = ByteArray(PROBE_BYTES)
            val read = inputStream.read(buffer)
            if (read <= 0) return null
            return String(buffer, 0, read, Charsets.UTF_8)
        }
    }
}
