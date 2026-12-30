package com.nuvio.tv.data.trailer

import android.app.Activity
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Shows what each trailer is doing in a small box at the top right of the screen, so a
 * trailer that will not play can be reported with its actual reason. Switched on and off
 * in Settings; when off nothing is drawn.
 */
object TrailerDiagnostics {
    private const val TAG = "TrailerDiagnostics"
    private const val MAX_LINES = 5
    private const val VISIBLE_MS = 30_000L

    @Volatile var enabled: Boolean = false
        set(value) {
            field = value
            if (!value) mainHandler.post { lines.clear(); label?.get()?.visibility = View.GONE }
        }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lines = ArrayDeque<String>()
    private var label: WeakReference<TextView>? = null
    private val hide = Runnable { label?.get()?.visibility = View.GONE }
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)

    /** Adds the box on top of everything the activity draws. */
    fun attach(activity: Activity) {
        val view = TextView(activity).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(190, 0, 0, 0))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            val pad = (8 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            isFocusable = false
            isClickable = false
            visibility = View.GONE
        }
        val margin = (16 * activity.resources.displayMetrics.density).toInt()
        activity.addContentView(
            view,
            FrameLayout.LayoutParams(
                (activity.resources.displayMetrics.widthPixels * 0.46f).toInt(),
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply { setMargins(margin, margin, margin, margin) }
        )
        label = WeakReference(view)
    }

    /** [videoId] is the YouTube video, when known; [what] is a short plain description. */
    fun report(videoId: String?, what: String) {
        Log.d(TAG, "${videoId ?: "?"}: $what")
        if (!enabled) return
        mainHandler.post {
            lines.addLast("${clock.format(Date())}  ${videoId ?: "unknown video"}  $what")
            while (lines.size > MAX_LINES) lines.removeFirst()
            val view = label?.get() ?: return@post
            view.text = lines.joinToString("\n")
            view.visibility = View.VISIBLE
            mainHandler.removeCallbacks(hide)
            mainHandler.postDelayed(hide, VISIBLE_MS)
        }
    }
}
