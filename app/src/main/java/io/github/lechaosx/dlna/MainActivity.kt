package io.github.lechaosx.dlna

import android.Manifest.permission.ACCESS_LOCAL_NETWORK
import android.Manifest.permission.POST_NOTIFICATIONS
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.graphics.Typeface
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.format.DateUtils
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
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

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
    private var updatePicker: ((Playback.Pick) -> Boolean)? = null
    private var updateControls: ((Playback.Playing) -> Unit)? = null
    private var ticker: Job? = null
    private var started = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState?.getBoolean("observing") == true) observe() else open()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("observing", observer != null)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        open()
    }

    private fun open() {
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
        observer?.cancel()
        observer = null
        setIntent(Intent(Intent.ACTION_MAIN))
        render(null)
    }

    private fun leaveTestPicker() {
        val state = PlaybackService.playback.value
        if (state is Playback.Pick && state.test) stopCasting()
        showHome()
    }

    // Android 12 and earlier lack OnBackInvokedDispatcher.
    @SuppressLint("GestureBackNavigation")
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (inTestPicker) leaveTestPicker() else super.onBackPressed()
    }

    private fun requestCast() {
        val permissions = buildList {
            if (Build.VERSION.SDK_INT >= 37 && checkSelfPermission(ACCESS_LOCAL_NETWORK) != PERMISSION_GRANTED) {
                add(ACCESS_LOCAL_NETWORK)
            }
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(POST_NOTIFICATIONS) != PERMISSION_GRANTED &&
                !shouldShowRequestPermissionRationale(POST_NOTIFICATIONS)
            ) add(POST_NOTIFICATIONS)
        }
        if (permissions.isEmpty()) startCasting() else requestPermissions(permissions.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (Build.VERSION.SDK_INT >= 37 && checkSelfPermission(ACCESS_LOCAL_NETWORK) != PERMISSION_GRANTED) {
            render(Playback.Failure("Allow local network access to find devices"))
        } else {
            startCasting()
        }
    }

    private fun startCasting() {
        PlaybackService.start(this, intent)
        observe()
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
        if (state is Playback.Pick && updatePicker?.invoke(state) == true) return
        updatePicker = null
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
        inTestPicker = when (state) {
            is Playback.Pick -> state.test
            is Playback.Failure -> (state.source ?: intent).data == null
            else -> false
        }
        if (Build.VERSION.SDK_INT >= 33) {
            testBack?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
            testBack = if (inTestPicker) OnBackInvokedCallback(::leaveTestPicker).also {
                onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, it)
            } else null
        }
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
                        setIntent(Intent(Intent.ACTION_MAIN).putExtra(Intent.EXTRA_TITLE, "DLNA connection test"))
                        requestCast()
                    }
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = space * 3 })
            }
            is Playback.Pick -> return showPicker(state, space)
            is Playback.Starting -> title("Connecting to ${state.name}…")
            is Playback.Playing -> {
                title(state.title)
                addControls(content, space)
                updateControls?.invoke(state)
            }
            is Playback.Failure -> {
                title(state.message)
                state.hint?.let(::description)
                button(state.action) {
                    if (state.source == null) requestCast() else PlaybackService.start(this, state.source)
                }
            }
            Playback.Finished -> return finish()
        }
        if (state is Playback.Starting) button(getString(R.string.stop), ::stopCasting)
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(content)
        })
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
            contentDescription = "Playback position"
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
        val toggle = control("Pause", R.drawable.pause) {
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
            toggle.contentDescription = if (paused) "Play" else "Pause"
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

    private fun showPicker(state: Playback.Pick, space: Int) {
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
        val subtitle = if (state.test) getString(R.string.pick_test_tv) else state.title
        content.addView(TextView(this).apply {
            setText(R.string.choose_tv)
            textSize = 44f
            typeface = resources.getFont(R.font.big_shoulders_bold)
            setTextColor(getColor(R.color.cream))
            setPadding(0, space * 3 / 2, 0, if (subtitle != null) space / 3 else space)
            if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        })
        if (subtitle != null) content.addView(TextView(this).apply {
            text = subtitle
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            textSize = 17f
            setTextColor(getColor(R.color.teal))
            setPadding(0, 0, 0, space * 3 / 2)
        })
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(rows, MATCH_PARENT, WRAP_CONTENT)
        addDivider(rows)
        val search = TextView(this).apply {
            setText(R.string.search_devices)
            textSize = 16f
            setTextColor(getColor(R.color.teal))
            setPadding(0, space, 0, 0)
        }
        content.addView(search)
        var current = state
        addDevices(rows, state, space, 0)
        search.visibility = if (state.searching) View.VISIBLE else View.GONE
        updatePicker = update@{ picker ->
            if (current.test != picker.test || current.title != picker.title ||
                current.devices.isNotEmpty() && current.onSelect !== picker.onSelect) return@update false
            addDevices(rows, picker, space, current.devices.size)
            current = picker
            search.visibility = if (picker.searching) View.VISIBLE else View.GONE
            true
        }
        showDeviceList(content)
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

    private fun addDevices(content: LinearLayout, state: Playback.Pick, space: Int, shown: Int) {
        for (index in shown until state.devices.size) {
            val device = state.devices[index]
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
                } else setOnClickListener { state.select(index) }
            }, MATCH_PARENT, WRAP_CONTENT)
            addDivider(content)
        }
    }

    override fun onDestroy() {
        if (isFinishing && observer != null) {
            val state = PlaybackService.playback.value
            if (state is Playback.Pick) stopCasting()
        }
        scope.cancel()
        super.onDestroy()
    }
}
