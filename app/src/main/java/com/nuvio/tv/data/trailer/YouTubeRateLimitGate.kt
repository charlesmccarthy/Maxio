package com.nuvio.tv.data.trailer

import android.util.Log

/**
 * Stops trailer lookups for a while once YouTube starts refusing them (HTTP 429 or its
 * "confirm you're not a bot" check). Carrying on only prolongs the refusal, so nothing is
 * sent while paused. The pause doubles on each further refusal, up to 15 minutes, and a
 * successful lookup clears it.
 */
object YouTubeRateLimitGate {
    private const val TAG = "YouTubeRateLimitGate"
    private const val FIRST_PAUSE_MS = 60_000L
    private const val MAX_PAUSE_MS = 15 * 60_000L

    @Volatile
    private var pausedUntilMs = 0L

    @Volatile
    private var nextPauseMs = FIRST_PAUSE_MS

    private const val BOT_CHECKS_BEFORE_PAUSE = 2
    private var botChecksInARow = 0

    fun isPaused(nowMs: Long = System.currentTimeMillis()): Boolean = nowMs < pausedUntilMs

    fun pauseSecondsLeft(nowMs: Long = System.currentTimeMillis()): Long =
        ((pausedUntilMs - nowMs) / 1000).coerceAtLeast(0)

    /** Why the most recent lookup got no direct link; shown by the trailer diagnostics. */
    @Volatile var lastRefusal: String? = null

    @Synchronized
    fun onRateLimited(nowMs: Long = System.currentTimeMillis()) {
        // Several requests in flight can all report the same refusal; count it once.
        if (isPaused(nowMs)) return
        pausedUntilMs = nowMs + nextPauseMs
        Log.w(TAG, "YouTube is refusing requests; pausing trailer lookups for ${nextPauseMs / 1000}s")
        nextPauseMs = (nextPauseMs * 2).coerceAtMost(MAX_PAUSE_MS)
    }

    /**
     * YouTube asks single videos to "confirm you're not a bot" even when all is well, so one
     * such answer means nothing. Several in a row with no success between them is a refusal.
     */
    @Synchronized
    fun onBotCheck(nowMs: Long = System.currentTimeMillis()) {
        botChecksInARow += 1
        if (botChecksInARow >= BOT_CHECKS_BEFORE_PAUSE) {
            botChecksInARow = 0
            onRateLimited(nowMs)
        }
    }

    @Synchronized
    fun onSuccess() {
        pausedUntilMs = 0L
        nextPauseMs = FIRST_PAUSE_MS
        botChecksInARow = 0
    }
}
