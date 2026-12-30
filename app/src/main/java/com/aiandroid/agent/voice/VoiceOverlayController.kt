package com.aiandroid.agent.voice

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import com.aiandroid.agent.R
import kotlin.math.abs

/**
 * Bottone flottante sempre visibile tramite `TYPE_ACCESSIBILITY_OVERLAY`:
 * - ZERO permesso `SYSTEM_ALERT_WINDOW` richiesto.
 * - `FLAG_NOT_FOCUSABLE` così non ruba mai il focus alle app né entra in `UiSnapshot`.
 * - Premi -> ascolta -> ripremi -> ferma e processa il prompt. Trascinabile lungo i bordi.
 */
class VoiceOverlayController(
    private val serviceContext: Context,
    private val onTap: () -> Unit,
) {
    private val prefs = serviceContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val wm = serviceContext.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootView: View? = null
    private var ivFab: ImageView? = null
    private var tvChip: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var listeningStartMs: Long = 0L

    private val clearChipRunnable = Runnable {
        tvChip?.visibility = View.GONE
    }

    private val timerRunnable = object : Runnable {
        override fun run() {
            val sec = ((System.currentTimeMillis() - listeningStartMs) / 1000L).coerceAtLeast(0L)
            tvChip?.text = "Ascolto 0:%02d".format(sec)
            tvChip?.visibility = View.VISIBLE
            mainHandler.postDelayed(this, 500L)
        }
    }

    fun isEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, true)

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        mainHandler.post {
            if (enabled) show() else hide()
        }
    }

    fun isShowing(): Boolean = rootView != null

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    fun show() {
        mainHandler.post {
            if (rootView != null || wm == null) return@post
            val inflater = LayoutInflater.from(serviceContext)
            val view = inflater.inflate(R.layout.overlay_voice_button, null)
            val fab = view.findViewById<ImageView>(R.id.ivVoiceFab)
            val chip = view.findViewById<TextView>(R.id.tvVoiceChip)

            val dm = serviceContext.resources.displayMetrics
            val defaultX = 16
            val defaultY = (dm.heightPixels * 0.52f).toInt()
            val savedX = prefs.getInt(KEY_POS_X, defaultX)
            val savedY = prefs.getInt(KEY_POS_Y, defaultY)

            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = savedX
                y = savedY
            }

            val slop = ViewConfiguration.get(serviceContext).scaledTouchSlop
            var downRawX = 0f
            var downRawY = 0f
            var startX = 0
            var startY = 0
            var dragging = false

            fab.setOnTouchListener { _, ev ->
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = ev.rawX
                        downRawY = ev.rawY
                        startX = lp.x
                        startY = lp.y
                        dragging = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.rawX - downRawX
                        val dy = ev.rawY - downRawY
                        if (!dragging && (abs(dx) > slop || abs(dy) > slop)) {
                            dragging = true
                        }
                        if (dragging) {
                            // Gravity.END: x aumenta verso sinistra
                            lp.x = (startX - dx.toInt()).coerceIn(0, dm.widthPixels - fab.width.coerceAtLeast(100))
                            lp.y = (startY + dy.toInt()).coerceIn(80, dm.heightPixels - 180)
                            runCatching { wm.updateViewLayout(view, lp) }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (dragging) {
                            prefs.edit().putInt(KEY_POS_X, lp.x).putInt(KEY_POS_Y, lp.y).apply()
                        } else {
                            onTap()
                        }
                        true
                    }
                    else -> false
                }
            }

            runCatching {
                wm.addView(view, lp)
                rootView = view
                ivFab = fab
                tvChip = chip
                layoutParams = lp
                Log.i(TAG, "Voice overlay attached (x=${lp.x}, y=${lp.y})")
            }.onFailure {
                Log.e(TAG, "Failed to attach voice overlay: ${it.message}", it)
            }
        }
    }

    fun hide() {
        mainHandler.post {
            mainHandler.removeCallbacks(timerRunnable)
            mainHandler.removeCallbacks(clearChipRunnable)
            val v = rootView ?: return@post
            runCatching { wm?.removeView(v) }
            rootView = null
            ivFab = null
            tvChip = null
            layoutParams = null
            Log.i(TAG, "Voice overlay removed")
        }
    }

    fun updateState(state: VoiceCommandCoordinator.VoiceState, chipMessage: String? = null, autoHideMs: Long = 0L) {
        mainHandler.post {
            val fab = ivFab ?: return@post
            val chip = tvChip ?: return@post
            mainHandler.removeCallbacks(timerRunnable)
            mainHandler.removeCallbacks(clearChipRunnable)

            when (state) {
                VoiceCommandCoordinator.VoiceState.IDLE -> {
                    fab.setBackgroundResource(R.drawable.bg_voice_fab_idle)
                    fab.setImageResource(R.drawable.ic_mic)
                }
                VoiceCommandCoordinator.VoiceState.LISTENING -> {
                    fab.setBackgroundResource(R.drawable.bg_voice_fab_listening)
                    fab.setImageResource(R.drawable.ic_stop_voice)
                    listeningStartMs = System.currentTimeMillis()
                    mainHandler.post(timerRunnable)
                    return@post
                }
                VoiceCommandCoordinator.VoiceState.TRANSCRIBING -> {
                    fab.setBackgroundResource(R.drawable.bg_voice_fab_busy)
                    fab.setImageResource(R.drawable.ic_stop_voice)
                }
                VoiceCommandCoordinator.VoiceState.EXECUTING -> {
                    fab.setBackgroundResource(R.drawable.bg_voice_fab_exec)
                    fab.setImageResource(R.drawable.ic_stop_voice)
                }
            }

            if (!chipMessage.isNullOrBlank()) {
                chip.text = chipMessage
                chip.visibility = View.VISIBLE
                if (autoHideMs > 0L) {
                    mainHandler.postDelayed(clearChipRunnable, autoHideMs)
                }
            } else {
                chip.visibility = View.GONE
            }
        }
    }

    companion object {
        private const val TAG = "VoiceOverlayController"
        private const val PREFS_NAME = "voice_overlay_prefs"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_POS_X = "pos_x"
        private const val KEY_POS_Y = "pos_y"
    }
}
