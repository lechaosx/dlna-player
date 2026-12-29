package io.github.lechaosx.dlna

import android.Manifest.permission.ACCESS_LOCAL_NETWORK
import android.Manifest.permission.POST_NOTIFICATIONS
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.MainScope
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
    private var observing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState?.getBoolean("observing") == true) observe() else open()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("observing", observing)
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
                Playback.Finished, is Playback.Failure -> render(Playback.Home)
                else -> observe()
            }
            return
        }
        requestCast()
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
            render(Playback.Failure("Allow local network access to find your TV"))
        } else {
            startCasting()
        }
    }

    private fun startCasting() {
        PlaybackService.start(this, intent)
        observe()
    }

    private fun observe() {
        if (observing) return
        observing = true
        scope.launch { PlaybackService.playback.collect(::render) }
    }

    private fun stopCasting() {
        startService(Intent(this, PlaybackService::class.java).setAction(PlaybackService.STOP))
    }

    private fun render(state: Playback) {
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
        content.addView(ImageView(this).apply {
            setImageResource(R.drawable.tv)
            val waiting = state == Playback.Searching || state is Playback.Starting
            if (waiting && ValueAnimator.areAnimatorsEnabled()) {
                startAnimation(AlphaAnimation(1f, 0.3f).apply {
                    duration = 1100
                    repeatMode = Animation.REVERSE
                    repeatCount = Animation.INFINITE
                })
            }
        })
        when (state) {
            Playback.Home -> {
                title(getString(R.string.app_name))
                description("Choose DLNA Player when opening a video in another app.\n\nPlay a silent test clip to check your TV connection.")
                button("Test TV") {
                    setIntent(Intent().putExtra(Intent.EXTRA_TITLE, "TV connection test"))
                    requestCast()
                }
            }
            Playback.Searching -> title("Searching for TVs…")
            is Playback.Pick -> {
                title("Choose a TV")
                state.devices.forEachIndexed { index, name ->
                    button(name) { PlaybackService.select(index) }
                }
            }
            is Playback.Starting -> title("Connecting to ${state.name}…")
            is Playback.Playing -> {
                title(state.title)
                description(state.description)
            }
            is Playback.Failure -> {
                title(state.message)
                button("Retry") {
                    if (state.source == null) requestCast() else PlaybackService.start(this, state.source)
                }
            }
            Playback.Finished -> return finish()
        }
        if (state !is Playback.Failure && state != Playback.Home) button("Stop", ::stopCasting)
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(content)
        })
    }

    override fun onDestroy() {
        if (isFinishing && observing) {
            val state = PlaybackService.playback.value
            if (state == Playback.Searching || state is Playback.Pick) stopCasting()
        }
        scope.cancel()
        super.onDestroy()
    }
}
