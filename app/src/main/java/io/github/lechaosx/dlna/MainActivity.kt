package io.github.lechaosx.dlna

import android.Manifest.permission.ACCESS_LOCAL_NETWORK
import android.Manifest.permission.POST_NOTIFICATIONS
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.graphics.Typeface
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.format.DateUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import io.github.lechaosx.dlna.PlaybackLog.Event
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A caller requesting an activity result can keep even a singleTask activity in its own task.
        val playback = Intent(this, PlaybackActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.action == Intent.ACTION_MAIN) {
            startActivity(playback.setAction(Intent.ACTION_MAIN))
        } else if (intent.action == Intent.ACTION_VIEW && intent.scheme in listOf("http", "https")) {
            val title = intent.getCharSequenceExtra(Intent.EXTRA_TITLE)?.takeIf { it.isNotBlank() }
                ?: intent.getCharSequenceExtra("title")
            startActivity(playback
                .setAction(Intent.ACTION_VIEW)
                .setDataAndType(intent.data, intent.type)
                .putExtra(Intent.EXTRA_TITLE, title?.toString()))
        }
        finish()
    }
}

class PlaybackActivity : Activity() {
    private val scope = MainScope()
    private var observer: Job? = null
    private var inTestPicker = false
    private var testBack: OnBackInvokedCallback? = null
    private var picker: (() -> Unit)? = null
    private var discovery: Job? = null
    private var resumed = false
    private val probes by lazy {
        OkHttpClient.Builder().followRedirects(false).callTimeout(5, TimeUnit.SECONDS).build()
    }
    private var updateControls: ((Playback.Playing) -> Unit)? = null
    private var ticker: Job? = null
    private var started = false
    private var logDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        when {
            savedInstanceState?.getBoolean("observing") == true -> observe()
            savedInstanceState?.getBoolean("picking") == true -> requestCast()
            else -> open()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("observing", observer != null)
        outState.putBoolean("picking", picker != null)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        logDialog?.dismiss()
        stopDiscovery()
        picker = null
        setIntent(intent)
        open()
    }

    @Suppress("DEPRECATION")
    private fun open() {
        if (intent.action == PlaybackService.SHOW_FAILURE) {
            val current = PlaybackService.playback.value
            if (current is Playback.Playing || current is Playback.Starting) observe()
            else {
                observer?.cancel()
                observer = null
                render(Playback.Failure(intent.getIntExtra("message", R.string.playback_failed),
                    intent.getParcelableExtra("source"), action = intent.getIntExtra("action", R.string.retry)))
            }
            return
        }
        if (intent.action == Intent.ACTION_MAIN || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) {
            when (PlaybackService.playback.value) {
                Playback.Finished, is Playback.Failure -> showHome()
                else -> observe()
            }
            return
        }
        requestCast()
    }

    private fun showHome() {
        stopDiscovery()
        picker = null
        observer?.cancel()
        observer = null
        setIntent(Intent(Intent.ACTION_MAIN))
        render(null)
    }

    // Android 12 and earlier lack OnBackInvokedDispatcher.
    @SuppressLint("GestureBackNavigation")
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (inTestPicker) showHome() else super.onBackPressed()
    }

    private fun requestCast() {
        observer?.cancel()
        observer = null
        ticker?.cancel()
        updateControls = null
        getSystemService(NotificationManager::class.java).cancel(2)
        val permissions = buildList {
            if (Build.VERSION.SDK_INT >= 37 && checkSelfPermission(ACCESS_LOCAL_NETWORK) != PERMISSION_GRANTED) {
                add(ACCESS_LOCAL_NETWORK)
            }
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(POST_NOTIFICATIONS) != PERMISSION_GRANTED &&
                !shouldShowRequestPermissionRationale(POST_NOTIFICATIONS)
            ) add(POST_NOTIFICATIONS)
        }
        if (permissions.isEmpty()) showPicker() else requestPermissions(permissions.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (Build.VERSION.SDK_INT >= 37 && checkSelfPermission(ACCESS_LOCAL_NETWORK) != PERMISSION_GRANTED) {
            render(Playback.Failure(R.string.allow_local_network))
        } else {
            showPicker()
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        startDiscovery()
    }

    override fun onPause() {
        resumed = false
        stopDiscovery()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) startDiscovery()
    }

    private fun startDiscovery() {
        if (resumed && discovery == null && !getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            picker?.invoke()
        }
    }

    private fun stopDiscovery() {
        if (discovery == null) return
        discovery?.cancel()
        discovery = null
        probes.dispatcher.cancelAll()
    }

    private fun observe() {
        if (observer != null) return
        observer = scope.launch { PlaybackService.playback.collect(::render) }
    }

    private fun stopCasting() {
        startService(Intent(this, PlaybackService::class.java).setAction(PlaybackService.STOP))
    }

    override fun onStart() {
        super.onStart()
        started = true
        (PlaybackService.playback.value as? Playback.Playing)?.let { updateControls?.invoke(it) }
    }

    override fun onStop() {
        started = false
        ticker?.cancel()
        super.onStop()
    }

    private fun render(state: Playback?) {
        ticker?.cancel()
        if (state is Playback.Playing) updateControls?.let { return it(state) }
        updateControls = null
        val space = (24 * resources.displayMetrics.density).toInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(space, space * 2, space, space * 2)
        }
        fun title(label: String) {
            content.addView(TextView(this).apply {
                text = label
                textSize = 36f
                setTextColor(getColor(R.color.cream))
                typeface = resources.getFont(R.font.big_shoulders_bold)
                gravity = Gravity.CENTER
                setPadding(0, space, 0, space)
            })
        }
        fun description(label: String) {
            content.addView(TextView(this).apply {
                text = label
                textSize = 17f
                setTextColor(getColor(R.color.teal))
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, space / 2)
            })
        }
        fun button(label: String, click: () -> Unit) {
            content.addView(Button(this).apply {
                text = label
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                isAllCaps = false
                setBackgroundResource(R.drawable.action)
                setTextColor(getColor(R.color.navy))
                minWidth = space * 8
                minHeight = space * 2
                setPadding(space, space / 2, space, space / 2)
                setOnClickListener { click() }
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = space / 2 })
        }
        setTestBack(state is Playback.Failure && (state.source ?: intent).data == null)
        content.addView(ImageView(this).apply {
            setImageResource(R.drawable.tv)
            if (state == null) layoutParams = LinearLayout.LayoutParams(space * 5, space * 5)
            val waiting = state is Playback.Starting
            if (waiting && ValueAnimator.areAnimatorsEnabled()) {
                startAnimation(AlphaAnimation(1f, 0.3f).apply {
                    duration = 1100
                    repeatMode = Animation.REVERSE
                    repeatCount = Animation.INFINITE
                })
            }
        })
        when (state) {
            null -> {
                title(getString(R.string.app_name))
                content.addView(TextView(this).apply {
                    setText(R.string.external_player_hint)
                    textSize = 17f
                    setTextColor(getColor(R.color.cream))
                    gravity = Gravity.CENTER
                    setLineSpacing(0f, 1.15f)
                })
                content.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                    setText(R.string.test_connection)
                    textSize = 16f
                    isAllCaps = false
                    setTextColor(getColor(R.color.teal))
                    setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.display, 0, 0, 0)
                    compoundDrawablePadding = space / 2
                    setOnClickListener {
                        setIntent(Intent(Intent.ACTION_MAIN).putExtra(Intent.EXTRA_TITLE, getString(R.string.test_title)))
                        requestCast()
                    }
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = space * 3 })
            }
            is Playback.Starting -> title(getString(R.string.connecting, state.name))
            is Playback.Playing -> {
                title(state.title)
                addControls(content, space)
                updateControls?.invoke(state)
            }
            is Playback.Failure -> {
                title(getString(state.message))
                state.hint?.let(::description)
                button(getString(state.action)) {
                    state.source?.let { setIntent(it) }
                    requestCast()
                }
            }
            Playback.Finished -> return finish()
        }
        if (state is Playback.Starting) button(getString(R.string.stop), ::stopCasting)
        if (state == null || state is Playback.Failure) {
            content.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                setText(R.string.playback_log)
                isAllCaps = false
                setTextColor(getColor(R.color.cream))
                setOnClickListener { showPlaybackLog(it) }
            })
        }
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(content)
        })
    }

    private fun showPlaybackLog(button: View) {
        button.isEnabled = false
        scope.launch {
            val entries = withContext(Dispatchers.IO) { PlaybackLog(noBackupFilesDir).read() }
            button.isEnabled = true
            if (!button.isAttachedToWindow || isFinishing) return@launch
            val dialog = AlertDialog.Builder(this@PlaybackActivity)
                .setTitle(R.string.playback_log)
                .setPositiveButton(android.R.string.ok, null)
            if (entries.isEmpty()) {
                dialog.setMessage(R.string.log_empty)
            } else {
                val message = playbackLogText(entries)
                dialog.setMessage(message)
                    .setNegativeButton(android.R.string.copy) { _, _ ->
                        getSystemService(ClipboardManager::class.java).setPrimaryClip(
                            ClipData.newPlainText(getString(R.string.playback_log), message.toString())
                        )
                    }
                    .setNeutralButton(R.string.log_clear) { _, _ ->
                        logDialog = AlertDialog.Builder(this@PlaybackActivity)
                            .setMessage(R.string.log_confirm)
                            .setNegativeButton(android.R.string.cancel, null)
                            .setPositiveButton(R.string.log_clear) { _, _ ->
                                scope.launch(Dispatchers.IO) { PlaybackLog(noBackupFilesDir).clear() }
                            }.show()
                    }
            }
            logDialog = dialog.show()
        }
    }

    private fun playbackLogText(entries: List<PlaybackLog.Entry>): CharSequence {
        val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
        val text = SpannableStringBuilder()
        for ((time, event, detail) in entries.asReversed()) {
            if (text.isNotEmpty()) text.append("\n\n")
            text.append(date.format(Date(time)), ForegroundColorSpan(getColor(R.color.teal)), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.append('\n').append(getString(when (event) {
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
            }))
            if (detail != null) {
                val value = when (event) {
                    Event.CONTROL_FAILED, Event.DEVICE_ERROR -> "UPnP $detail"
                    else -> DateUtils.formatElapsedTime(detail.toLong())
                }
                text.append(" · ").append(value)
            }
        }
        return text
    }

    private fun addControls(content: LinearLayout, space: Int) {
        val description = TextView(this).apply {
            textSize = 17f
            setTextColor(getColor(R.color.teal))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, space)
        }
        content.addView(description)
        val seek = SeekBar(this).apply {
            contentDescription = getString(R.string.playback_position)
            minimumHeight = space * 2
        }
        content.addView(seek, MATCH_PARENT, WRAP_CONTENT)
        val times = LinearLayout(this).apply { setPadding(space * 2 / 3, 0, space * 2 / 3, space) }
        content.addView(times, MATCH_PARENT, WRAP_CONTENT)
        fun time(alignment: Int) = TextView(this).apply {
            gravity = alignment
            setTextColor(getColor(R.color.cream))
            fontFeatureSettings = "tnum"
            times.addView(this, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        val elapsed = time(Gravity.START)
        val total = time(Gravity.END)
        val buttons = LinearLayout(this).apply { gravity = Gravity.CENTER }
        content.addView(buttons)
        fun control(label: String, icon: Int, click: () -> Unit) =
            ImageButton(this, null, android.R.attr.borderlessButtonStyle).apply {
                contentDescription = label
                setImageResource(icon)
                setColorFilter(getColor(R.color.cream))
                setOnClickListener { click() }
                buttons.addView(this, space * 3, space * 3)
            }
        fun controls() = (PlaybackService.playback.value as? Playback.Playing)?.controls
        val back = control(getString(R.string.back_10), R.drawable.back_10) {
            controls()?.sendCustomAction(PlaybackService.BACK, null)
        }
        val toggle = control(getString(R.string.pause), R.drawable.pause) {
            controls()?.sendCustomAction(PlaybackService.TOGGLE, null)
        }.apply {
            setBackgroundResource(R.drawable.toggle)
            setColorFilter(getColor(R.color.navy))
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(space * 2 / 3, space * 2 / 3, space * 2 / 3, space * 2 / 3)
        }
        val forward = control(getString(R.string.forward_10), R.drawable.forward_10) {
            controls()?.sendCustomAction(PlaybackService.FORWARD, null)
        }
        content.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = getString(R.string.stop)
            isAllCaps = false
            textSize = 16f
            setTextColor(getColor(R.color.cream))
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.stop, 0, 0, 0)
            setOnClickListener { controls()?.stop() }
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = space })
        var dragging = false
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                elapsed.text = DateUtils.formatElapsedTime(progress.toLong())
                if (fromUser && !dragging) controls()?.seekTo(progress * 1000L)
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                dragging = false
                ticker?.cancel()
                controls()?.seekTo(bar.progress * 1000L)
            }
        })
        updateControls = { playing ->
            description.text = playing.description
            val state = playing.state
            val paused = state.state == PlaybackState.STATE_PAUSED
            toggle.contentDescription = getString(if (paused) R.string.play else R.string.pause)
            toggle.setImageResource(if (paused) R.drawable.play else R.drawable.pause)
            val duration = playing.duration
            val visibility = if (duration == null) View.GONE else View.VISIBLE
            back.visibility = visibility
            forward.visibility = visibility
            times.visibility = visibility
            seek.visibility = visibility
            if (duration != null && started) {
                seek.max = (duration / 1000).toInt()
                total.text = DateUtils.formatElapsedTime(duration / 1000)
                ticker = scope.launch {
                    while (true) {
                        val moving = state.playbackSpeed != 0f
                        val delta = if (moving) SystemClock.elapsedRealtime() - state.lastPositionUpdateTime else 0
                        if (!dragging) {
                            seek.progress = ((state.position + delta) / 1000).toInt()
                            elapsed.text = DateUtils.formatElapsedTime(seek.progress.toLong())
                        }
                        if (!moving) break
                        delay(500)
                    }
                }
            }
        }
    }

    private fun setTestBack(enabled: Boolean) {
        inTestPicker = enabled
        if (Build.VERSION.SDK_INT >= 33) {
            testBack?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
            testBack = if (enabled) OnBackInvokedCallback(::showHome).also {
                onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, it)
            } else null
        }
    }

    private fun showPicker() {
        setTestBack(intent.data == null)
        val space = (24 * resources.displayMetrics.density).toInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(space, space, space, space)
        }
        content.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 21f
            typeface = resources.getFont(R.font.big_shoulders_bold)
            setTextColor(getColor(R.color.cream))
            val mark = getDrawable(R.drawable.tv)?.apply { setBounds(0, 0, space * 3 / 2, space * 3 / 2) }
            setCompoundDrawablesRelative(mark, null, null, null)
            compoundDrawablePadding = space / 3
            gravity = Gravity.CENTER_VERTICAL
        })
        content.addView(TextView(this).apply {
            setText(R.string.choose_tv)
            textSize = 44f
            typeface = resources.getFont(R.font.big_shoulders_bold)
            setTextColor(getColor(R.color.cream))
            setPadding(0, space * 3 / 2, 0, space / 3)
            if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        })
        content.addView(TextView(this).apply {
            setText(R.string.check_wifi)
            textSize = 14f
            setTextColor(getColor(R.color.cream))
            alpha = 0.75f
            setPadding(0, 0, 0, space)
        })
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(rows, MATCH_PARENT, WRAP_CONTENT)
        val search = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, space, 0, 0)
        }
        search.addView(ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
            isIndeterminate = true
            indeterminateTintList = getColorStateList(R.color.teal)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, space, space)
        search.addView(TextView(this).apply {
            setText(R.string.search_devices)
            textSize = 16f
            setTextColor(getColor(R.color.teal))
            setPaddingRelative(space / 3, 0, 0, 0)
        })
        content.addView(search)
        picker = {
            rows.removeAllViews()
            addDivider(rows)
            discovery = scope.launch { searchDevices(rows, space) }
        }
        showDeviceList(content)
        startDiscovery()
    }

    private suspend fun searchDevices(rows: LinearLayout, space: Int) {
        var shown = emptyList<DlnaRenderer>()
        scanDevices {
            localAddress()?.let { discover(it, probes) } ?: emptyFlow()
        }.flowOn(Dispatchers.IO).collect { devices ->
            val canAppend = shown.size <= devices.size && shown.indices.all {
                val old = shown[it]
                val next = devices[it]
                old.id == next.id && old.name == next.name && old.audioOnly == next.audioOnly
            }
            if (!canAppend) {
                rows.removeAllViews()
                addDivider(rows)
            }
            val start = if (canAppend) shown.size else 0
            shown = devices
            for (index in start until devices.size) {
                addDevice(rows, devices[index], space) {
                    if (discovery != null) {
                        stopDiscovery()
                        picker = null
                        PlaybackService.start(this, intent, shown[index])
                        observe()
                    }
                }
            }
        }
    }

    private fun showDeviceList(content: LinearLayout) {
        setContentView(ScrollView(this).apply {
            if (Build.VERSION.SDK_INT >= 30) setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
            addView(content)
        })
    }

    private fun addDivider(content: LinearLayout) {
        content.addView(View(this).apply {
            setBackgroundColor(getColor(R.color.cream))
            alpha = 0.18f
        }, MATCH_PARENT, resources.displayMetrics.density.toInt().coerceAtLeast(1))
    }

    private fun addDevice(content: LinearLayout, device: DlnaRenderer, space: Int, select: () -> Unit) {
        content.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = if (device.audioOnly) getString(R.string.audio_only, device.name) else device.name
            isAllCaps = false
            isSingleLine = false
            textSize = 17f
            setTextColor(getColor(R.color.cream))
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.display, 0,
                if (device.audioOnly) 0 else R.drawable.chevron, 0)
            compoundDrawablePadding = space * 2 / 3
            setPadding(0, space * 3 / 4, 0, space * 3 / 4)
            minHeight = space * 3
            if (device.audioOnly) {
                isEnabled = false
                alpha = 0.65f
            } else setOnClickListener { if (isAttachedToWindow) select() }
        }, MATCH_PARENT, WRAP_CONTENT)
        addDivider(content)
    }

    override fun onDestroy() {
        logDialog?.dismiss()
        stopDiscovery()
        scope.cancel()
        super.onDestroy()
    }
}
