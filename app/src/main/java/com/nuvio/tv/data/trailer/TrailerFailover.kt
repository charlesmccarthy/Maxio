package com.nuvio.tv.data.trailer

import java.util.concurrent.ConcurrentHashMap

/**
 * Remembers which YouTube video each direct trailer link belongs to, and which links turned
 * out not to play. A link can pass every check and still fail on the TV itself (refused,
 * expired, or a format the set cannot decode); the player then switches that trailer to
 * YouTube's own embedded player instead of leaving a black screen.
 */
object TrailerFailover {
    private const val MAX_LINKS = 600
    private val videoIdByLink = ConcurrentHashMap<String, String>()
    private val failedVideoIds = ConcurrentHashMap.newKeySet<String>()

    fun register(videoUrl: String, videoId: String) {
        if (videoIdByLink.size >= MAX_LINKS) videoIdByLink.clear()
        videoIdByLink[videoUrl] = videoId
    }

    fun videoIdFor(videoUrl: String?): String? = videoUrl?.let { videoIdByLink[it] }

    /** The video to play in the embedded player when this link is already known to fail. */
    fun failedVideoIdFor(videoUrl: String?): String? =
        videoUrl?.let { videoIdByLink[it] }?.takeIf { it in failedVideoIds }

    /** Marks the link as unplayable; returns its video id when it is known. */
    fun reportFailed(videoUrl: String): String? =
        videoIdByLink[videoUrl]?.also { failedVideoIds.add(it) }

    fun hasFailed(videoId: String): Boolean = videoId in failedVideoIds
}
