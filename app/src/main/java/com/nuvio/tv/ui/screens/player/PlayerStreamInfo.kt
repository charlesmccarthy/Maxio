package com.nuvio.tv.ui.screens.player

import android.content.Context
import android.hardware.display.DisplayManager
import android.net.Uri
import android.view.Display
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import java.util.concurrent.atomic.AtomicLong

/**
 * Remembers which decoders the player picked and how audio leaves the device, for the
 * stream info panel. The player reports these once, when playback starts or a track changes.
 */
@OptIn(UnstableApi::class)
internal class StreamInfoProbe : AnalyticsListener {
    @Volatile var videoDecoder: String? = null
    @Volatile var audioDecoder: String? = null
    @Volatile var audioOutputEncoding: Int? = null
    @Volatile var audioTunneling: Boolean = false
    val bitrateMeter = LiveBitrateMeter()

    fun reset() {
        bitrateMeter.reset()
        videoDecoder = null
        audioDecoder = null
        audioOutputEncoding = null
        audioTunneling = false
    }

    override fun onVideoDecoderInitialized(
        eventTime: AnalyticsListener.EventTime,
        decoderName: String,
        initializedTimestampMs: Long,
        initializationDurationMs: Long
    ) {
        videoDecoder = decoderName
    }

    override fun onAudioDecoderInitialized(
        eventTime: AnalyticsListener.EventTime,
        decoderName: String,
        initializedTimestampMs: Long,
        initializationDurationMs: Long
    ) {
        audioDecoder = decoderName
    }

    override fun onAudioTrackInitialized(
        eventTime: AnalyticsListener.EventTime,
        audioTrackConfig: AudioSink.AudioTrackConfig
    ) {
        audioOutputEncoding = audioTrackConfig.encoding
        audioTunneling = audioTrackConfig.tunneling
    }
}

/** Passes data through untouched while adding up how many bytes the player has read. */
@OptIn(UnstableApi::class)
internal class CountingDataSourceFactory(
    private val upstream: DataSource.Factory,
    private val counter: AtomicLong
) : DataSource.Factory {
    override fun createDataSource(): DataSource {
        val source = upstream.createDataSource()
        return object : DataSource {
            override fun addTransferListener(transferListener: TransferListener) =
                source.addTransferListener(transferListener)
            override fun open(dataSpec: DataSpec): Long = source.open(dataSpec)
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val read = source.read(buffer, offset, length)
                if (read > 0) counter.addAndGet(read.toLong())
                return read
            }
            override fun getUri(): Uri? = source.uri
            override fun getResponseHeaders(): Map<String, List<String>> = source.responseHeaders
            override fun close() = source.close()
        }
    }
}

/**
 * Works out the bitrate of the part of the film on screen. Neither the file nor the player
 * states it, so this compares how many bytes were read with how much running time they
 * added to the buffer, and remembers the answer for each few seconds of film.
 */
internal class LiveBitrateMeter {
    private class Stretch(val startMs: Long, val endMs: Long, val bitsPerSecond: Int)

    private val stretches = ArrayDeque<Stretch>()
    private var counter: AtomicLong? = null
    private var anchorBytes = 0L
    private var anchorBufferedMs = 0L

    @Synchronized
    fun reset() {
        stretches.clear()
        counter = null
    }

    @Synchronized
    fun sample(counter: AtomicLong, bufferedPositionMs: Long) {
        val bytes = counter.get()
        val jumped = bufferedPositionMs < anchorBufferedMs ||
            bufferedPositionMs - anchorBufferedMs > MAX_STRETCH_MS
        if (this.counter !== counter || jumped) {
            // A new file, or a seek: what was measured before no longer lines up.
            if (this.counter !== counter) stretches.clear()
            this.counter = counter
            anchorBytes = bytes
            anchorBufferedMs = bufferedPositionMs
            return
        }
        val spanMs = bufferedPositionMs - anchorBufferedMs
        if (spanMs < MIN_STRETCH_MS) return
        val bits = (bytes - anchorBytes) * 8_000L / spanMs
        if (bits in 1..MAX_PLAUSIBLE_BITS) {
            stretches.addLast(Stretch(anchorBufferedMs, bufferedPositionMs, bits.toInt()))
            while (stretches.size > MAX_STRETCHES) stretches.removeFirst()
        }
        anchorBytes = bytes
        anchorBufferedMs = bufferedPositionMs
    }

    /** Bitrate around [positionMs], or of the nearest measured stretch after it. */
    @Synchronized
    fun bitrateAt(positionMs: Long): Int? {
        stretches.lastOrNull { positionMs >= it.startMs && positionMs < it.endMs }
            ?.let { return it.bitsPerSecond }
        return stretches.filter { it.startMs >= positionMs }.minByOrNull { it.startMs }
            ?.takeIf { it.startMs - positionMs < MAX_STRETCH_MS }?.bitsPerSecond
    }

    private companion object {
        const val MIN_STRETCH_MS = 4_000L
        const val MAX_STRETCH_MS = 90_000L
        const val MAX_STRETCHES = 600
        const val MAX_PLAUSIBLE_BITS = 400_000_000L
    }
}

private val MEDIA_EXTENSIONS = setOf("mkv", "mp4", "m4v", "avi", "mov", "ts", "m2ts", "webm", "wmv", "mpg", "mpeg", "iso")
private val FILENAME_IN_TEXT = Regex("""[^\s/\\|]+\.(?:mkv|mp4|m4v|avi|mov|m2ts|ts|webm|wmv)\b""", RegexOption.IGNORE_CASE)
private val SIZE_IN_TEXT = Regex("""(\d+(?:[.,]\d+)?)\s*(GiB|GB|MiB|MB)\b""", RegexOption.IGNORE_CASE)

/** The file name from the add-on, else from the link, else from the stream's description. */
private fun resolveFilename(given: String?, url: String, vararg texts: String?): String? {
    given?.takeIf { it.isNotBlank() }?.let { return it }
    val fromUrl = runCatching { Uri.parse(url).lastPathSegment }.getOrNull()
        ?.takeIf { it.substringAfterLast('.', "").lowercase() in MEDIA_EXTENSIONS }
    if (fromUrl != null) return fromUrl
    return texts.firstNotNullOfOrNull { text -> text?.let { FILENAME_IN_TEXT.find(it)?.value } }
}

/** The size from the add-on, else the size its description mentions ("45.2 GB"). */
private fun resolveFileSize(given: Long?, vararg texts: String?): Long? {
    given?.takeIf { it > 0 }?.let { return it }
    val match = texts.firstNotNullOfOrNull { text -> text?.let { SIZE_IN_TEXT.find(it) } } ?: return null
    val amount = match.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
    val unit = match.groupValues[2].lowercase()
    val multiplier = if (unit.startsWith("g")) 1_073_741_824.0 else 1_048_576.0
    return (amount * multiplier).toLong()
}

private fun containerName(filename: String?, mimeType: String?): String? {
    val extension = filename?.substringAfterLast('.', "")?.lowercase()
    return when {
        extension == "mkv" || mimeType == MimeTypes.VIDEO_MATROSKA -> "Matroska (MKV)"
        extension == "mp4" || extension == "m4v" || mimeType == MimeTypes.VIDEO_MP4 -> "MP4"
        extension == "ts" || extension == "m2ts" || mimeType == MimeTypes.VIDEO_MP2T -> "MPEG-TS"
        extension == "webm" || mimeType == MimeTypes.VIDEO_WEBM -> "WebM"
        extension == "avi" -> "AVI"
        mimeType == MimeTypes.APPLICATION_M3U8 -> "HLS"
        mimeType == MimeTypes.APPLICATION_MPD -> "DASH"
        else -> extension?.takeIf { it in MEDIA_EXTENSIONS }?.uppercase()
    }
}

/** "Dolby Vision, profile 7", "HDR10", "HLG" or "SDR". */
@OptIn(UnstableApi::class)
private fun dynamicRangeName(format: Format): String? {
    val codecs = format.codecs.orEmpty().lowercase()
    if (format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION || codecs.startsWith("dv")) {
        val profile = codecs.split('.').getOrNull(1)?.toIntOrNull()
        return if (profile != null) "Dolby Vision, profile $profile" else "Dolby Vision"
    }
    return when (format.colorInfo?.colorTransfer) {
        C.COLOR_TRANSFER_ST2084 -> "HDR10"
        C.COLOR_TRANSFER_HLG -> "HLG"
        C.COLOR_TRANSFER_SDR, C.COLOR_TRANSFER_SRGB -> "SDR"
        else -> null
    }
}

private fun describeDecoder(name: String?): String? {
    if (name.isNullOrBlank()) return null
    val lower = name.lowercase()
    val software = lower.startsWith("c2.android.") || lower.startsWith("omx.google.") ||
        "ffmpeg" in lower || "libgav1" in lower || "dav1d" in lower || "libvpx" in lower
    return "$name (${if (software) "software" else "hardware"})"
}

@OptIn(UnstableApi::class)
private fun describeAudioOutput(encoding: Int?, tunneling: Boolean): String? {
    val base = when (encoding) {
        null -> return null
        C.ENCODING_PCM_8BIT, C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN,
        C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN,
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN, C.ENCODING_PCM_FLOAT ->
            "Decoded on this device (PCM)"
        else -> "Passthrough to receiver"
    }
    return if (tunneling) "$base, tunneled" else base
}

private fun describeDisplayMode(context: Context): String? = runCatching {
    val manager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    val mode = manager.getDisplay(Display.DEFAULT_DISPLAY)?.mode ?: return@runCatching null
    "${mode.physicalWidth} × ${mode.physicalHeight} at ${"%.3f".format(mode.refreshRate).trimEnd('0').trimEnd('.')} Hz"
}.getOrNull()

@OptIn(UnstableApi::class)
internal fun PlayerRuntimeController.buildStreamInfoData(): StreamInfoData {
    val state = _uiState.value
    val selectedAudio = state.audioTracks.firstOrNull { it.isSelected }
    val selectedSubtitle = state.subtitleTracks.firstOrNull { it.isSelected }
    val addonSub = state.selectedAddonSubtitle
    val player = _exoPlayer
    val videoFormat = player?.videoFormat
    val audioFormat = player?.audioFormat

    val filename = resolveFilename(
        currentFilename ?: mediaSourceFactory.servedFilename,
        currentStreamUrl, currentStreamDescription, state.currentStreamName
    )
    // The server's own figure is exact; a size read out of a description is rounded.
    val fileSize = mediaSourceFactory.servedFileSize ?: currentVideoSize?.takeIf { it > 0 }
        ?: resolveFileSize(null, currentStreamDescription, state.currentStreamName)
    val durationMs = player?.duration?.takeIf { it > 0 && it != C.TIME_UNSET }
    val overallBitrate = if (fileSize != null && durationMs != null) {
        (fileSize * 8_000L / durationMs).takeIf { it in 1..Int.MAX_VALUE }?.toInt()
    } else null
    val audioIndex = state.audioTracks.indexOfFirst { it.isSelected }
    val passthrough = describeAudioOutput(streamInfoProbe.audioOutputEncoding, streamInfoProbe.audioTunneling)
        ?.startsWith("Passthrough") == true

    return StreamInfoData(
        addonName = currentAddonName,
        addonLogo = currentAddonLogo,
        streamName = state.currentStreamName,
        streamDescription = currentStreamDescription,
        filename = filename,
        fileSize = fileSize,
        container = containerName(filename, videoFormat?.containerMimeType ?: currentStreamMimeType),
        durationMs = durationMs,
        overallBitrate = overallBitrate,
        currentBitrate = player?.let { streamInfoProbe.bitrateMeter.bitrateAt(it.currentPosition) },
        videoCodec = currentVideoCodec,
        videoWidth = currentVideoWidth,
        videoHeight = currentVideoHeight,
        videoFrameRate = state.detectedFrameRate.takeIf { it > 0f }
            ?: videoFormat?.frameRate?.takeIf { it > 0f },
        videoBitrate = currentVideoBitrate ?: videoFormat?.bitrate?.takeIf { it > 0 },
        videoDynamicRange = videoFormat?.let { dynamicRangeName(it) },
        videoBitDepth = videoFormat?.colorInfo?.lumaBitdepth?.takeIf { it > 0 },
        videoDecoder = describeDecoder(streamInfoProbe.videoDecoder),
        droppedFrames = player?.videoDecoderCounters?.droppedBufferCount,
        audioCodec = selectedAudio?.codec,
        audioChannels = selectedAudio?.channelCount?.let {
            CustomDefaultTrackNameProvider.getChannelLayoutName(it)
        },
        audioSampleRate = selectedAudio?.sampleRate,
        audioLanguage = selectedAudio?.language,
        audioBitrate = audioFormat?.bitrate?.takeIf { it > 0 },
        audioOutput = describeAudioOutput(streamInfoProbe.audioOutputEncoding, streamInfoProbe.audioTunneling),
        audioDecoder = if (passthrough) null else describeDecoder(streamInfoProbe.audioDecoder),
        audioTrackPosition = if (audioIndex >= 0 && state.audioTracks.size > 1) {
            "${audioIndex + 1} of ${state.audioTracks.size}"
        } else null,
        subtitleName = selectedSubtitle?.name ?: addonSub?.lang,
        subtitleCodec = selectedSubtitle?.codec,
        subtitleLanguage = selectedSubtitle?.language ?: addonSub?.lang,
        subtitleSource = when {
            addonSub != null -> "Addon"
            selectedSubtitle != null -> "Embedded"
            else -> null
        },
        displayMode = describeDisplayMode(context),
        bufferedSeconds = player?.totalBufferedDuration?.takeIf { it >= 0 }?.let { (it / 1000).toInt() }
    )
}

/** Feeds the live bitrate reading; cheap enough to call on every progress tick. */
internal fun PlayerRuntimeController.sampleLiveBitrate() {
    val player = _exoPlayer ?: return
    streamInfoProbe.bitrateMeter.sample(mediaSourceFactory.loadedBytes, player.bufferedPosition)
}
