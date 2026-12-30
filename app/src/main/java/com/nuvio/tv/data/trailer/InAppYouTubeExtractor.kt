package com.nuvio.tv.data.trailer

import android.net.Uri
import android.util.Log
import com.google.gson.Gson
import com.nuvio.tv.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withTimeout
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URL
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "InAppYouTubeExtractor"
private const val EXTRACTOR_TIMEOUT_MS = 30_000L
private const val MIN_LOOKUP_GAP_MS = 700L
private const val FRESH_IDENTITY_PERIOD_MS = 60L * 60L * 1000L
private const val DEFAULT_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 12; Android TV) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
private const val PREFERRED_SEPARATE_CLIENT = "visionos"
// Larger than any bitrate-based audio score, so the original track always outranks a dub.
private const val ORIGINAL_AUDIO_BONUS = 1e15

private val VIDEO_ID_REGEX = Regex("^[a-zA-Z0-9_-]{11}$")
private const val WATCH_CONFIG_TTL_MS = 30L * 60L * 1000L
private val API_KEY_REGEX = Regex("\"INNERTUBE_API_KEY\":\"([^\"]+)\"")
private val VISITOR_DATA_REGEX = Regex("\"VISITOR_DATA\":\"([^\"]+)\"")
private val QUALITY_LABEL_REGEX = Regex("(\\d{2,4})p")

private data class YouTubeClient(
    val key: String,
    val id: String,
    val version: String,
    val userAgent: String,
    val context: Map<String, Any>,
    val priority: Int
)

private data class WatchConfig(
    val apiKey: String?,
    val visitorData: String?
)

private data class StreamCandidate(
    val client: String,
    val priority: Int,
    val url: String,
    val score: Double,
    val hasN: Boolean,
    val itag: String,
    val height: Int,
    val fps: Int,
    val ext: String,
    val audioTrackName: String? = null
)

private data class ManifestBestVariant(
    val url: String,
    val width: Int,
    val height: Int,
    val bandwidth: Long
)

private data class ManifestCandidate(
    val client: String,
    val priority: Int,
    val manifestUrl: String,
    val selectedVariantUrl: String,
    val height: Int,
    val bandwidth: Long
)

private val DEFAULT_HEADERS = mapOf(
    "accept-language" to "en-US,en;q=0.9",
    "user-agent" to DEFAULT_USER_AGENT
)

private val CLIENTS = listOf(
    YouTubeClient(
        key = "visionos",
        id = "101",
        version = "1.02",
        userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 " +
            "(KHTML, like Gecko) Version/26.0 Safari/605.1.15",
        context = mapOf(
            "clientName" to "VISIONOS",
            "clientVersion" to "1.02",
            "deviceMake" to "Apple",
            "deviceModel" to "RealityDevice17,1",
            "osName" to "visionOS",
            "osVersion" to "26.5.23O471",
            "platform" to "MOBILE",
            "hl" to "en",
            "gl" to "US"
        ),
        priority = 0
    ),
    YouTubeClient(
        key = "android",
        id = "3",
        version = "21.26.364",
        userAgent = "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip",
        context = mapOf(
            "clientName" to "ANDROID",
            "clientVersion" to "21.26.364",
            "osName" to "Android",
            "osVersion" to "11",
            "platform" to "MOBILE",
            "androidSdkVersion" to 30,
            "hl" to "en",
            "gl" to "US"
        ),
        priority = 1
    ),
    YouTubeClient(
        key = "ios",
        id = "5",
        version = "21.26.4",
        userAgent = "com.google.ios.youtube/21.26.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
        context = mapOf(
            "clientName" to "IOS",
            "clientVersion" to "21.26.4",
            "deviceMake" to "Apple",
            "deviceModel" to "iPhone16,2",
            "osName" to "iPhone",
            "osVersion" to "18.3.2.22D82",
            "platform" to "MOBILE",
            "hl" to "en",
            "gl" to "US"
        ),
        priority = 2
    )
)

@Singleton
class InAppYouTubeExtractor @Inject constructor() {
    private val gson = Gson()

    private val httpClient = OkHttpClient.Builder()
        .dns(com.nuvio.tv.core.network.IPv4FirstDns())
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    suspend fun extractPlaybackSource(youtubeUrl: String): TrailerPlaybackSource? = withContext(Dispatchers.IO) {
        if (youtubeUrl.isBlank()) return@withContext null

        if (YouTubeRateLimitGate.isPaused()) {
            Log.w(TAG, "Skipping extraction for ${summarizeUrl(youtubeUrl)}: paused after a YouTube refusal")
            YouTubeRateLimitGate.lastRefusal =
                "direct lookups paused ${YouTubeRateLimitGate.pauseSecondsLeft()}s more after YouTube refused"
            return@withContext null
        }

        // One lookup at a time, with a short gap between them. YouTube answers bursts of
        // lookups (fast scrolling, several screens asking at once) with its bot check, even
        // though the same requests pass when spaced out.
        lookupLock.withLock {
            val wait = MIN_LOOKUP_GAP_MS - (System.currentTimeMillis() - lastLookupFinishedAtMs)
            if (wait > 0) delay(wait)
            try {
                extractThrottled(youtubeUrl)
            } finally {
                lastLookupFinishedAtMs = System.currentTimeMillis()
            }
        }
    }

    private val lookupLock = Mutex()

    @Volatile
    private var lastLookupFinishedAtMs = 0L

    @Volatile
    private var lastBotCheckAtMs = 0L

    @Volatile
    private var freshIdentityUntilMs = 0L

    private suspend fun extractThrottled(youtubeUrl: String): TrailerPlaybackSource? {
        if (YouTubeRateLimitGate.isPaused()) return null
        Log.d(TAG, "Starting Kotlin extraction for ${summarizeUrl(youtubeUrl)}")
        // The first client normally has everything, so the others are only asked when it
        // comes up empty. Asking all of them every time tripled the requests sent to YouTube.
        var botCheckMark = lastBotCheckAtMs
        var source = extractWithClients(youtubeUrl, CLIENTS.take(1))
        if (source == null && lastBotCheckAtMs != botCheckMark) {
            // YouTube challenged the saved visitor identity. Every later request made with
            // it is challenged too, so drop it and try this video once more with a new one.
            Log.w(TAG, "Retrying ${summarizeUrl(youtubeUrl)} with a fresh visitor identity")
            cachedWatchConfig = null
            botCheckMark = lastBotCheckAtMs
            source = extractWithClients(youtubeUrl, CLIENTS.take(1))
            if (source == null && lastBotCheckAtMs != botCheckMark) {
                cachedWatchConfig = null
                YouTubeRateLimitGate.onBotCheck()
            }
        }
        if (source == null && CLIENTS.size > 1 && !YouTubeRateLimitGate.isPaused()) {
            source = extractWithClients(youtubeUrl, CLIENTS.drop(1))
        }
        if (source != null) YouTubeRateLimitGate.onSuccess()

        if (source == null) {
            Log.w(TAG, "Kotlin extraction returned no playable source for ${summarizeUrl(youtubeUrl)}")
        } else {
            Log.d(
                TAG,
                "Kotlin extraction success for ${summarizeUrl(youtubeUrl)} " +
                    "(video=${summarizeUrl(source.videoUrl)}, audioPresent=${!source.audioUrl.isNullOrBlank()})"
            )
        }

        return source
    }

    // The innertube API key and visitorData are session-stable, not per-video; caching
    // them skips a full watch-page download (~0.5-1s) on every extraction after the first.
    @Volatile
    private var cachedWatchConfig: WatchConfig? = null

    @Volatile
    private var cachedWatchConfigAtMs: Long = 0L

    private suspend fun extractWithClients(
        youtubeUrl: String,
        clients: List<YouTubeClient>
    ): TrailerPlaybackSource? = try {
        withTimeout(EXTRACTOR_TIMEOUT_MS) {
            extractPlaybackSourceInternal(youtubeUrl, clients)
        }
    } catch (cancelled: kotlinx.coroutines.TimeoutCancellationException) {
        Log.w(TAG, "Kotlin extractor timed out for $youtubeUrl")
        YouTubeRateLimitGate.lastRefusal = "direct lookup timed out"
        null
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w(TAG, "Kotlin extractor failed for $youtubeUrl: ${error.message}")
        YouTubeRateLimitGate.lastRefusal = "direct lookup error: ${error.message?.take(80)}"
        null
    }

    private suspend fun extractPlaybackSourceInternal(
        youtubeUrl: String,
        clients: List<YouTubeClient>
    ): TrailerPlaybackSource? {
        val videoId = extractVideoId(youtubeUrl) ?: return null

        val cached = cachedWatchConfig
        // After a challenge, some devices have every reused identity challenged while a new
        // one passes, so for a while each lookup gets its own.
        val reuseIdentity = System.currentTimeMillis() >= freshIdentityUntilMs
        val watchConfig = if (reuseIdentity && cached?.apiKey != null &&
            System.currentTimeMillis() - cachedWatchConfigAtMs < WATCH_CONFIG_TTL_MS
        ) {
            cached
        } else {
            val watchUrl = "https://www.youtube.com/watch?v=$videoId&hl=en"
            val watchResponse = performRequest(
                url = watchUrl,
                method = "GET",
                headers = DEFAULT_HEADERS
            )
            if (watchResponse.status == 429) YouTubeRateLimitGate.onRateLimited()
            if (!watchResponse.ok) {
                throw IllegalStateException("Failed to fetch watch page (${watchResponse.status})")
            }
            getWatchConfig(watchResponse.body).also { fresh ->
                if (fresh.apiKey != null) {
                    cachedWatchConfig = fresh
                    cachedWatchConfigAtMs = System.currentTimeMillis()
                }
            }
        }
        val apiKey = watchConfig.apiKey
            ?: throw IllegalStateException("Unable to extract INNERTUBE_API_KEY")
        Log.d(
            TAG,
            "Watch config: ${if (watchConfig === cached) "cached" else "fresh"}, " +
                "visitor identity ${if (watchConfig.visitorData.isNullOrBlank()) "MISSING" else "present"}"
        )

        val progressive = java.util.Collections.synchronizedList(mutableListOf<StreamCandidate>())
        val adaptiveVideo = java.util.Collections.synchronizedList(mutableListOf<StreamCandidate>())
        val adaptiveAudio = java.util.Collections.synchronizedList(mutableListOf<StreamCandidate>())
        val manifestUrls = java.util.Collections.synchronizedList(mutableListOf<Triple<String, Int, String>>())

        for (client in clients) {
            if (YouTubeRateLimitGate.isPaused()) break
            run clientAttempt@{
                    try {
                val playerResponse = fetchPlayerResponse(
                    apiKey = apiKey,
                    videoId = videoId,
                    client = client,
                    visitorData = watchConfig.visitorData,
                    cookieHeader = null
                )

                // The main client being told to prove it is not a bot is YouTube's soft refusal.
                val refusal = playerResponse.mapValue("playabilityStatus")?.stringValue("reason").orEmpty()
                Log.d(
                    TAG,
                    "Client ${client.key}: status=" +
                        "${playerResponse.mapValue("playabilityStatus")?.stringValue("status")} " +
                        "reason=${refusal.take(60)} " +
                        "adaptive=${playerResponse.mapValue("streamingData")?.listMapValue("adaptiveFormats")?.size ?: 0}"
                )
                if (client.key == CLIENTS.first().key && refusal.contains("not a bot", ignoreCase = true)) {
                    Log.w(TAG, "Client ${client.key} was asked to confirm it is not a bot")
                    YouTubeRateLimitGate.lastRefusal = "YouTube asked ${client.key} to confirm it is not a bot"
                    lastBotCheckAtMs = System.nanoTime()
                    freshIdentityUntilMs = System.currentTimeMillis() + FRESH_IDENTITY_PERIOD_MS
                }

                val streamingData = playerResponse.mapValue("streamingData") ?: return@clientAttempt
                val hlsManifestUrl = streamingData.stringValue("hlsManifestUrl")
                if (!hlsManifestUrl.isNullOrBlank()) {
                    manifestUrls += Triple(client.key, client.priority, hlsManifestUrl)
                }

                for (format in streamingData.listMapValue("formats")) {
                    val url = format.stringValue("url") ?: continue
                    val mimeType = format.stringValue("mimeType").orEmpty()
                    if (!mimeType.contains("video/") && mimeType.isNotBlank()) continue

                    val height = (format.numberValue("height")
                        ?: parseQualityLabel(format.stringValue("qualityLabel"))?.toDouble()
                        ?: 0.0).toInt()
                    val fps = (format.numberValue("fps") ?: 0.0).toInt()
                    val bitrate = format.numberValue("bitrate")
                        ?: format.numberValue("averageBitrate")
                        ?: 0.0

                    progressive += StreamCandidate(
                        client = client.key,
                        priority = client.priority,
                        url = url,
                        score = videoScore(height, fps, bitrate),
                        hasN = hasNParam(url),
                        itag = format.stringValue("itag").orEmpty(),
                        height = height,
                        fps = fps,
                        ext = if (mimeType.contains("webm")) "webm" else "mp4"
                    )
                }

                for (format in streamingData.listMapValue("adaptiveFormats")) {
                    val url = format.stringValue("url") ?: continue
                    val mimeType = format.stringValue("mimeType").orEmpty()
                    val hasVideo = mimeType.contains("video/")
                    val hasAudio = mimeType.contains("audio/") || mimeType.startsWith("audio/")

                    if (hasVideo) {
                        val height = (format.numberValue("height")
                            ?: parseQualityLabel(format.stringValue("qualityLabel"))?.toDouble()
                            ?: 0.0).toInt()
                        val fps = (format.numberValue("fps") ?: 0.0).toInt()
                        val bitrate = format.numberValue("bitrate")
                            ?: format.numberValue("averageBitrate")
                            ?: 0.0

                        adaptiveVideo += StreamCandidate(
                            client = client.key,
                            priority = client.priority,
                            url = url,
                            score = videoScore(height, fps, bitrate),
                            hasN = hasNParam(url),
                            itag = format.stringValue("itag").orEmpty(),
                            height = height,
                            fps = fps,
                            ext = if (mimeType.contains("webm")) "webm" else "mp4"
                        )
                    } else if (hasAudio) {
                        val bitrate = format.numberValue("bitrate")
                            ?: format.numberValue("averageBitrate")
                            ?: 0.0
                        val asr = format.numberValue("audioSampleRate") ?: 0.0

                        adaptiveAudio += StreamCandidate(
                            client = client.key,
                            priority = client.priority,
                            url = url,
                            score = audioScore(bitrate, asr) + audioTrackBonus(format, url),
                            hasN = hasNParam(url),
                            itag = format.stringValue("itag").orEmpty(),
                            height = 0,
                            fps = 0,
                            ext = if (mimeType.contains("webm")) "webm" else "m4a",
                            audioTrackName = format.mapValue("audioTrack")?.stringValue("displayName")
                        )
                    }
                }
            } catch (error: Exception) {
                if (BuildConfig.DEBUG) {
                    Log.w(TAG, "Client ${client.key} failed: ${error.message}")
                    if (YouTubeRateLimitGate.lastRefusal == null) {
                        YouTubeRateLimitGate.lastRefusal = "${client.key} failed: ${error.message?.take(80)}"
                    }
                }
            }
                }
        }

        if (manifestUrls.isEmpty() && progressive.isEmpty() && adaptiveVideo.isEmpty() && adaptiveAudio.isEmpty()) {
            return null
        }

        var bestManifest: ManifestCandidate? = null
        for ((clientKey, priority, manifestUrl) in manifestUrls) {
            try {
                val variant = parseHlsManifest(manifestUrl) ?: continue
                val candidate = ManifestCandidate(
                    client = clientKey,
                    priority = priority,
                    manifestUrl = manifestUrl,
                    selectedVariantUrl = variant.url,
                    height = variant.height,
                    bandwidth = variant.bandwidth
                )
                if (
                    bestManifest == null ||
                    candidate.height > bestManifest.height ||
                    (candidate.height == bestManifest.height && candidate.bandwidth > bestManifest.bandwidth)
                ) {
                    bestManifest = candidate
                }
            } catch (error: Exception) {
                if (BuildConfig.DEBUG) {
                    Log.w(TAG, "Manifest parse failed: ${error.message}")
                }
            }
        }

        val bestProgressive = sortCandidates(progressive).firstOrNull()
        val bestVideo = pickBestForClient(adaptiveVideo, PREFERRED_SEPARATE_CLIENT)
        val bestAudio = pickBestForClient(adaptiveAudio, PREFERRED_SEPARATE_CLIENT)

        val bestCombinedIsManifest = bestManifest != null &&
            (bestProgressive == null || bestManifest.height > bestProgressive.height)

        val combinedUrl = if (bestCombinedIsManifest) {
            bestManifest.manifestUrl
        } else {
            bestProgressive?.url
        }

        // YouTube 403s stream URLs from clients it no longer trusts, and which client is
        // trusted varies per request. Verify candidates client by client and use the first
        // one that actually serves bytes; shipping a dead URL as "success" poisons the
        // session cache and blocks the backend fallback.
        val videoCandidatesInOrder = buildList {
            bestVideo?.let { add(it.client to it.url) }
            CLIENTS.map { it.key }.forEach { clientKey ->
                if (clientKey != bestVideo?.client) {
                    pickBestForClient(adaptiveVideo, clientKey)?.let { add(it.client to it.url) }
                }
            }
            combinedUrl?.let { add(null to it) }
        }.distinctBy { it.second }
        if (videoCandidatesInOrder.isEmpty()) return null

        var chosenClient: String? = null
        var chosenVideoUrl: String? = null
        for ((clientKey, candidateUrl) in videoCandidatesInOrder) {
            val resolved = resolveReachableUrl(candidateUrl)
            if (!resolved.contains("googlevideo.com") || isUrlReachable(resolved)) {
                chosenClient = clientKey
                chosenVideoUrl = resolved
                break
            }
            Log.w(TAG, "Candidate from client=${clientKey ?: "combined"} failed verification, trying next")
        }
        val videoUrl = chosenVideoUrl ?: run {
            Log.w(TAG, "All stream URL candidates failed playback verification; treating extraction as failed")
            YouTubeRateLimitGate.lastRefusal = "YouTube gave links but none could be opened"
            return null
        }

        // Pair audio from the same client as the working video when possible.
        val audioCandidate = chosenClient?.let { pickBestForClient(adaptiveAudio, it) } ?: bestAudio
        val audioUrl = audioCandidate?.url?.let { resolveReachableUrl(it) }
            ?.takeIf { !it.contains("googlevideo.com") || isUrlReachable(it) }
        val audioTrackNames = adaptiveAudio.mapNotNull { it.audioTrackName }.distinct()
        if (audioTrackNames.size > 1) {
            Log.d(TAG, "Audio track: ${audioCandidate?.audioTrackName} (of ${audioTrackNames.size} languages)")
        }

        if (BuildConfig.DEBUG) {
            Log.d(
                TAG,
                "Kotlin selection video=${summarizeUrl(videoUrl)} " +
                    "audioPresent=${!audioUrl.isNullOrBlank()} " +
                    "progressiveCount=${progressive.size} " +
                    "adaptiveVideoCount=${adaptiveVideo.size} adaptiveAudioCount=${adaptiveAudio.size}"
            )
        }

        return TrailerPlaybackSource(
            videoUrl = videoUrl,
            audioUrl = audioUrl
        )
    }

    private fun extractVideoId(input: String): String? {
        val trimmed = input.trim()
        if (VIDEO_ID_REGEX.matches(trimmed)) return trimmed

        val normalized = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "https://$trimmed"
        }

        return runCatching {
            val uri = Uri.parse(normalized)
            val host = uri.host?.lowercase().orEmpty()
            if (host.endsWith("youtu.be")) {
                val id = uri.pathSegments.firstOrNull()
                if (!id.isNullOrBlank() && VIDEO_ID_REGEX.matches(id)) {
                    return id
                }
            }

            val queryId = uri.getQueryParameter("v")
            if (!queryId.isNullOrBlank() && VIDEO_ID_REGEX.matches(queryId)) {
                return queryId
            }

            val segments = uri.pathSegments
            if (segments.size >= 2) {
                val first = segments[0]
                val second = segments[1]
                if ((first == "embed" || first == "shorts" || first == "live") && VIDEO_ID_REGEX.matches(second)) {
                    return second
                }
            }

            null
        }.getOrNull()
    }

    private fun getWatchConfig(html: String): WatchConfig {
        val apiKey = API_KEY_REGEX.find(html)?.groupValues?.getOrNull(1)
        val visitorData = VISITOR_DATA_REGEX.find(html)?.groupValues?.getOrNull(1)
        return WatchConfig(apiKey = apiKey, visitorData = visitorData)
    }

    private fun fetchPlayerResponse(
        apiKey: String,
        videoId: String,
        client: YouTubeClient,
        visitorData: String?,
        cookieHeader: String?
    ): Map<*, *> {
        val endpoint = "https://www.youtube.com/youtubei/v1/player?key=${Uri.encode(apiKey)}"

        val headers = buildMap {
            putAll(DEFAULT_HEADERS)
            put("content-type", "application/json")
            put("origin", "https://www.youtube.com")
            put("x-youtube-client-name", client.id)
            put("x-youtube-client-version", client.version)
            put("user-agent", client.userAgent)
            if (!visitorData.isNullOrBlank()) put("x-goog-visitor-id", visitorData)
            if (!cookieHeader.isNullOrBlank()) put("cookie", cookieHeader)
        }

        val payload = mapOf(
            "videoId" to videoId,
            "contentCheckOk" to true,
            "racyCheckOk" to true,
            "context" to mapOf("client" to client.context),
            "playbackContext" to mapOf(
                "contentPlaybackContext" to mapOf("html5Preference" to "HTML5_PREF_WANTS")
            )
        )

        val response = performRequest(
            url = endpoint,
            method = "POST",
            headers = headers,
            body = gson.toJson(payload)
        )
        if (response.status == 429) YouTubeRateLimitGate.onRateLimited()
        if (!response.ok) {
            val preview = response.body.take(200)
            throw IllegalStateException("player API ${client.key} failed (${response.status}): $preview")
        }

        val parsed = gson.fromJson(response.body, Map::class.java)
        return parsed ?: emptyMap<String, Any>()
    }

    private fun parseHlsManifest(manifestUrl: String): ManifestBestVariant? {
        val response = performRequest(
            url = manifestUrl,
            method = "GET",
            headers = DEFAULT_HEADERS
        )
        if (!response.ok) {
            throw IllegalStateException("Failed to fetch HLS manifest (${response.status})")
        }

        val lines = response.body
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .toList()

        var bestVariant: ManifestBestVariant? = null

        for (i in lines.indices) {
            val line = lines[i]
            if (!line.startsWith("#EXT-X-STREAM-INF:")) continue

            val attrs = parseHlsAttributeList(line)
            val nextLine = lines.getOrNull(i + 1) ?: continue
            if (nextLine.startsWith("#")) continue

            val resolution = attrs["RESOLUTION"].orEmpty()
            val (width, height) = parseResolution(resolution)
            val bandwidth = attrs["BANDWIDTH"]?.toLongOrNull() ?: 0L

            val candidate = ManifestBestVariant(
                url = absolutizeUrl(manifestUrl, nextLine),
                width = width,
                height = height,
                bandwidth = bandwidth
            )

            if (
                bestVariant == null ||
                candidate.height > bestVariant.height ||
                (candidate.height == bestVariant.height && candidate.bandwidth > bestVariant.bandwidth) ||
                (
                    candidate.height == bestVariant.height &&
                        candidate.bandwidth == bestVariant.bandwidth &&
                        candidate.width > bestVariant.width
                    )
            ) {
                bestVariant = candidate
            }
        }

        return bestVariant
    }

    private fun parseHlsAttributeList(line: String): Map<String, String> {
        val index = line.indexOf(':')
        if (index == -1) return emptyMap()

        val raw = line.substring(index + 1)
        val out = LinkedHashMap<String, String>()
        val key = StringBuilder()
        val value = StringBuilder()
        var inKey = true
        var inQuote = false

        for (ch in raw) {
            if (inKey) {
                if (ch == '=') {
                    inKey = false
                } else {
                    key.append(ch)
                }
                continue
            }

            if (ch == '"') {
                inQuote = !inQuote
                continue
            }

            if (ch == ',' && !inQuote) {
                val k = key.toString().trim()
                if (k.isNotEmpty()) {
                    out[k] = value.toString().trim()
                }
                key.clear()
                value.clear()
                inKey = true
                continue
            }

            value.append(ch)
        }

        val lastKey = key.toString().trim()
        if (lastKey.isNotEmpty()) {
            out[lastKey] = value.toString().trim()
        }

        return out
    }

    private fun parseResolution(raw: String): Pair<Int, Int> {
        val parts = raw.split('x')
        if (parts.size != 2) return 0 to 0
        val width = parts[0].toIntOrNull() ?: 0
        val height = parts[1].toIntOrNull() ?: 0
        return width to height
    }

    private fun parseQualityLabel(label: String?): Int? {
        if (label.isNullOrBlank()) return null
        val match = QUALITY_LABEL_REGEX.find(label) ?: return null
        return match.groupValues.getOrNull(1)?.toIntOrNull()
    }

    private fun hasNParam(url: String): Boolean {
        return runCatching {
            !Uri.parse(url).getQueryParameter("n").isNullOrBlank()
        }.getOrDefault(false)
    }

    private fun videoScore(height: Int, fps: Int, bitrate: Double): Double {
        return height * 1_000_000_000.0 + fps * 1_000_000.0 + bitrate
    }

    /**
     * Many trailers now carry machine-dubbed audio in several languages next to the original.
     * The original track must win over any dub, whatever the bitrates; a video with a
     * single audio track has no track information and counts as original.
     */
    private fun audioTrackBonus(format: Map<*, *>, url: String): Double {
        val track = format.mapValue("audioTrack") ?: return ORIGINAL_AUDIO_BONUS
        val name = track.stringValue("displayName").orEmpty().lowercase()
        val tags = (format.stringValue("xtags").orEmpty() + " " + url).lowercase()
        val isDub = track.stringValue("isAutoDubbed") == "true" || "dubbed" in tags || "dubbed" in name
        val isOriginal = "original" in name || "acont=original" in tags || "acont%3doriginal" in tags
        val isDefault = track["audioIsDefault"] == true || track.stringValue("audioIsDefault") == "true"
        return when {
            isOriginal -> ORIGINAL_AUDIO_BONUS
            isDefault && !isDub -> ORIGINAL_AUDIO_BONUS / 2
            isDub -> 0.0
            else -> ORIGINAL_AUDIO_BONUS / 4
        }
    }

    private fun audioScore(bitrate: Double, audioSampleRate: Double): Double {
        return bitrate * 1_000_000.0 + audioSampleRate
    }

    private fun sortCandidates(items: List<StreamCandidate>): List<StreamCandidate> {
        return items.sortedWith(
            compareByDescending<StreamCandidate> { it.score }
                .thenBy { if (it.hasN) 1 else 0 }
                .thenBy { containerPreference(it.ext) }
                .thenBy { it.priority }
        )
    }

    private fun containerPreference(ext: String): Int {
        return when (ext.lowercase()) {
            "mp4", "m4a" -> 0
            "webm" -> 1
            else -> 2
        }
    }

    private fun pickBestForClient(items: List<StreamCandidate>, clientKey: String): StreamCandidate? {
        val sameClient = items.filter { it.client == clientKey }
        if (sameClient.isNotEmpty()) {
            return sortCandidates(sameClient).firstOrNull()
        }
        return sortCandidates(items).firstOrNull()
    }

    private suspend fun resolveReachableUrl(url: String): String {
        if (!url.contains("googlevideo.com")) return url
        val uri = Uri.parse(url)
        val mnParam = uri.getQueryParameter("mn") ?: return url
        val servers = mnParam.split(",").map { it.trim() }.filter { it.isNotBlank() }
        if (servers.size < 2) return url

        val candidates = mutableListOf(url)
        for (server in servers) {
            val mviIndex = servers.indexOf(server)
            val altHost = uri.host?.replaceFirst(
                Regex("^rr\\d+---"),
                "rr${mviIndex + 1}---"
            )?.replaceFirst(
                Regex("sn-[a-z0-9]+-[a-z0-9]+"),
                server
            ) ?: continue
            if (altHost == uri.host) continue
            candidates += url.replace(uri.host!!, altHost)
        }

        if (candidates.size == 1) return candidates[0]
        val result = CompletableDeferred<String>()
        val probeScope = CoroutineScope(Dispatchers.IO)
        candidates.forEach { candidate ->
            probeScope.launch {
                val reachable = isUrlReachable(candidate)
                Log.d(TAG, "CDN probe: ${Uri.parse(candidate).host} -> $reachable")
                if (reachable) result.complete(candidate)
            }
        }
        return try {
            withTimeoutOrNull(2_000L) { result.await() } ?: url
        } finally {
            probeScope.cancel()
        }
    }

    private val probeClient = OkHttpClient.Builder()
        .dns(com.nuvio.tv.core.network.IPv4FirstDns())
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private fun isUrlReachable(url: String): Boolean {
        return runCatching {
            val request = Request.Builder()
                .url(url)
                .get()
                .headers(buildHeaders(DEFAULT_HEADERS))
                .header("Range", "bytes=0-0")
                .apply { youtubeUserAgentFor(url)?.let { header("user-agent", it) } }
                .build()
            probeClient.newCall(request).execute().use { val code = it.code; Log.d(TAG, "CDN probe code: ${Uri.parse(url).host} -> $code"); code in 200..399 }
        }.getOrDefault(false)
    }

    private fun absolutizeUrl(baseUrl: String, maybeRelative: String): String {
        return runCatching {
            URL(URL(baseUrl), maybeRelative).toString()
        }.getOrElse { maybeRelative }
    }

    private fun summarizeUrl(url: String): String {
        return runCatching {
            val parsed = URL(url)
            val host = parsed.host ?: "unknown-host"
            val path = parsed.path ?: "/"
            "$host$path"
        }.getOrDefault(url.take(80))
    }

    private fun performRequest(
        url: String,
        method: String,
        headers: Map<String, String>,
        body: String? = null
    ): RequestResponse {
        val requestBuilder = Request.Builder()
            .url(url)
            .headers(buildHeaders(headers))

        when (method.uppercase()) {
            "POST" -> requestBuilder.post((body ?: "").toRequestBody())
            "PUT" -> requestBuilder.put((body ?: "").toRequestBody())
            "DELETE" -> requestBuilder.delete()
            else -> requestBuilder.get()
        }

        httpClient.newCall(requestBuilder.build()).execute().use { response ->
            return RequestResponse(
                ok = response.isSuccessful,
                status = response.code,
                statusText = response.message,
                url = response.request.url.toString(),
                body = response.body?.string().orEmpty()
            )
        }
    }

    private fun buildHeaders(source: Map<String, String>): Headers {
        val headers = Headers.Builder()
        source.forEach { (name, value) ->
            if (!name.equals("Accept-Encoding", ignoreCase = true)) {
                headers.add(name, value)
            }
        }
        if (source.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
            headers.add("User-Agent", DEFAULT_USER_AGENT)
        }
        return headers.build()
    }
}

private data class RequestResponse(
    val ok: Boolean,
    val status: Int,
    val statusText: String,
    val url: String,
    val body: String
)

private fun Map<*, *>.mapValue(key: String): Map<*, *>? {
    return this[key] as? Map<*, *>
}

private fun Map<*, *>.listMapValue(key: String): List<Map<*, *>> {
    val raw = this[key] as? List<*> ?: return emptyList()
    return raw.mapNotNull { it as? Map<*, *> }
}

private fun Map<*, *>.stringValue(key: String): String? {
    val value = this[key] ?: return null
    return value.toString()
}

private fun Map<*, *>.numberValue(key: String): Double? {
    val value = this[key] ?: return null
    return when (value) {
        is Number -> value.toDouble()
        is String -> value.toDoubleOrNull()
        else -> null
    }
}
