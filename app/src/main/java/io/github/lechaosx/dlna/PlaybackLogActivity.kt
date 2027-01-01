package io.github.lechaosx.dlna

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.lechaosx.dlna.PlaybackLog.Event
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PlaybackLogActivity : Activity() {
    private val scope = MainScope()
    private var confirmation: AlertDialog? = null
    private val cream by lazy { getColor(R.color.cream) }
    private val teal by lazy { getColor(R.color.teal) }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (Build.VERSION.SDK_INT >= 30) setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(12), dp(20), dp(12))
        }
        header.addView(ImageButton(this, null, android.R.attr.borderlessButtonStyle).apply {
            setImageResource(R.drawable.chevron)
            rotation = 180f
            contentDescription = getString(R.string.log_back)
            setOnClickListener { finish() }
        }, dp(48), dp(48))
        header.addView(TextView(this).apply {
            setText(R.string.playback_log)
            textSize = 34f
            typeface = resources.getFont(R.font.big_shoulders_bold)
            setTextColor(cream)
            if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        })
        root.addView(header)
        val rows = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), 0, dp(24), dp(24))
        }
        root.addView(ScrollView(this).apply {
            isFillViewport = true
            addView(rows)
        }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)
        scope.launch {
            val log = withContext(Dispatchers.IO) { PlaybackLog(noBackupFilesDir) }
            val entries = withContext(Dispatchers.IO) { log.read() }
            if (entries.isEmpty()) {
                showEmpty(rows)
                return@launch
            }
            val transcript = timeline(rows, entries)
            val actions = LinearLayout(this@PlaybackLogActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(12), dp(24), dp(16))
            }
            actions.addView(Button(this@PlaybackLogActivity, null, android.R.attr.borderlessButtonStyle).apply {
                setText(R.string.log_clear)
                setTextColor(cream)
                isAllCaps = false
                setOnClickListener {
                    confirmation = AlertDialog.Builder(this@PlaybackLogActivity)
                        .setMessage(R.string.log_confirm)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.log_clear) { _, _ ->
                            scope.launch {
                                withContext(Dispatchers.IO) { log.clear() }
                                root.removeView(actions)
                                showEmpty(rows)
                            }
                        }.show()
                }
            })
            actions.addView(Button(this@PlaybackLogActivity).apply {
                setText(R.string.log_copy)
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                isAllCaps = false
                setTextColor(getColor(R.color.navy))
                setBackgroundResource(R.drawable.action)
                minHeight = dp(48)
                setOnClickListener {
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(
                        ClipData.newPlainText(getString(R.string.playback_log), transcript)
                    )
                    if (Build.VERSION.SDK_INT < 33) {
                        Toast.makeText(context, R.string.log_copied, Toast.LENGTH_SHORT).show()
                    }
                }
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
            root.addView(actions)
        }
    }

    private fun showEmpty(rows: LinearLayout) {
        rows.removeAllViews()
        rows.gravity = Gravity.CENTER
        rows.addView(TextView(this).apply {
            setCompoundDrawablesWithIntrinsicBounds(0, R.drawable.tv, 0, 0)
            compoundDrawablePadding = dp(24)
            setText(R.string.log_empty)
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(cream)
        })
        rows.addView(TextView(this).apply {
            setPadding(0, dp(12), 0, 0)
            setText(R.string.log_empty_hint)
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(teal)
        })
    }

    private fun timeline(rows: LinearLayout, entries: List<PlaybackLog.Entry>): String {
        val date = DateFormat.getDateInstance(DateFormat.LONG)
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val transcript = StringBuilder()
        var day = ""
        for ((timestamp, event, detail) in entries.asReversed()) {
            val instant = Date(timestamp)
            val currentDay = date.format(instant)
            if (currentDay != day) {
                day = currentDay
                rows.addView(TextView(this).apply {
                    text = day
                    textSize = 16f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(teal)
                    setPadding(0, dp(20), 0, dp(12))
                    if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
                })
            }
            val clock = time.format(instant)
            val message = getString(when (event) {
                Event.PREPARING -> R.string.preparing
                Event.START -> R.string.log_start
                Event.PLAYING -> R.string.log_playing
                Event.PAUSED -> R.string.log_paused
                Event.BUFFERING -> R.string.log_buffering
                Event.SOURCE_WAITING -> R.string.log_source_waiting
                Event.SOURCE_FAILED -> R.string.log_source_failed
                Event.SOURCE_RECOVERED -> R.string.log_source_recovered
                Event.CONTROL_FAILED -> R.string.log_control_failed
                Event.CONTROL_RECOVERED -> R.string.log_control_recovered
                Event.DEVICE_STOPPED -> R.string.log_device_stopped
                Event.DEVICE_ERROR -> R.string.log_device_error
                Event.USER_STOP -> R.string.log_user_stop
                Event.NO_NETWORK -> R.string.log_no_network
                Event.CONNECTION_FAILED -> R.string.connection_failed
                Event.CONNECTION_LOST -> R.string.connection_lost
                Event.START_TIMEOUT -> R.string.log_start_timeout
            })
            val line = when {
                detail == null -> message
                event == Event.CONTROL_FAILED || event == Event.DEVICE_ERROR -> "$message · UPnP $detail"
                else -> "$message · ${DateUtils.formatElapsedTime(detail.toLong())}"
            }
            transcript.appendLine("$day  $clock  $line")
            val error = when (event) {
                Event.CONTROL_FAILED, Event.SOURCE_FAILED, Event.DEVICE_ERROR, Event.NO_NETWORK,
                Event.CONNECTION_FAILED, Event.CONNECTION_LOST, Event.START_TIMEOUT -> true
                else -> false
            }
            val amber = 0xfff2b33a.toInt()
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                if (Build.VERSION.SDK_INT >= 28) isScreenReaderFocusable = true else isFocusable = true
            }
            row.addView(TextView(this).apply {
                text = clock
                textSize = 14f
                fontFeatureSettings = "tnum"
                setTextColor(cream)
                alpha = 0.75f
            })
            row.addView(object : View(this) {
                private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                override fun onDraw(canvas: Canvas) {
                    val x = width / 2f
                    paint.color = teal
                    paint.alpha = 85
                    paint.strokeWidth = dp(1).toFloat()
                    canvas.drawLine(x, 0f, x, height.toFloat(), paint)
                    paint.color = if (error) amber else teal
                    canvas.drawCircle(x, height / 2f, dp(4).toFloat(), paint)
                }
            }, dp(32), MATCH_PARENT)
            row.addView(TextView(this).apply {
                text = line
                textSize = 16f
                setTextColor(if (error) amber else cream)
                setPadding(0, dp(12), 0, dp(12))
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            rows.addView(row)
        }
        return transcript.toString().trimEnd()
    }

    override fun onDestroy() {
        confirmation?.dismiss()
        scope.cancel()
        super.onDestroy()
    }
}
