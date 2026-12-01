package dev.fredol.open_tv

import android.app.AlertDialog
import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Rational
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerView
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.platform.PlatformView
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class ExoPlayerView(
    context: Context,
    messenger: BinaryMessenger,
    viewId: Int,
    params: Map<String, Any?>,
) : PlatformView, MethodChannel.MethodCallHandler {

    val isLive = params["isLive"] as? Boolean ?: false
    private val url = params["url"] as String
    private val startPositionMs = (params["startPositionMs"] as? Number)?.toLong() ?: 0L
    private val title = params["title"] as? String ?: ""
    private val debug = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    private val methodChannel = MethodChannel(messenger, "dev.fredol.open_tv/exoplayer_$viewId")
    private val handler = Handler(Looper.getMainLooper())
    private val player: ExoPlayer
    private val playerView: PlayerView
    private val root: FrameLayout
    private val playbackError: View
    private val retryButton: View
    private val playbackStats: TextView
    private var showStats = false
    private val measuringTraffic = AtomicBoolean(false)
    private val transferredBytes = AtomicLong(0)
    private var measurementStartedAt = 0L
    private var measuredBitrate: Double? = null
    private val trafficListener = object : TransferListener {
        override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}
        override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}
        override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
            if (isNetwork && measuringTraffic.get()) transferredBytes.addAndGet(bytesTransferred.toLong())
        }
        override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}
    }
    private val measureTraffic = object : Runnable {
        override fun run() {
            if (!measuringTraffic.get()) return
            val now = SystemClock.elapsedRealtime()
            val elapsedMs = now - measurementStartedAt
            val bytes = transferredBytes.getAndSet(0)
            measuredBitrate = if (elapsedMs > 0) bytes * 8.0 / elapsedMs / 1000.0 else null
            measurementStartedAt = now
            handler.postDelayed(this, 5_000)
        }
    }
    private val updateStats = object : Runnable {
        override fun run() {
            if (!showStats || stopped || inPip) return
            val format = player.videoFormat
            val resolution = if (format != null && format.width > 0 && format.height > 0) {
                "${format.width} × ${format.height}"
            } else {
                "Unknown"
            }
            val frameRate = if (format != null && format.frameRate > 0) {
                String.format(Locale.US, "%.1f fps", format.frameRate)
            } else {
                "Unknown"
            }
            val videoBitrate = format?.bitrate ?: Format.NO_VALUE
            val codec = format?.sampleMimeType ?: "Unknown"
            val currentTraffic = measuredBitrate?.let {
                String.format(Locale.US, "%.2f Mbps", it)
            } ?: "Measuring…"
            playbackStats.text = listOf(
                "Resolution: $resolution",
                "Frame rate: $frameRate",
                "Video bitrate: ${formatBitrate(videoBitrate.toLong())}",
                "Player download (5 s): $currentTraffic",
                "Video codec: $codec",
                String.format(Locale.US, "Buffered: %.1f s", player.totalBufferedDuration / 1000.0),
            ).joinToString("\n")
            handler.postDelayed(this, 1_000)
        }
    }

    private var zoomed = false
    private var reconnecting = false
    private var reconnectAttempts = 0
    private var stopped = false
    private var inPip = false
    private val resetReconnectAttempts = Runnable { reconnectAttempts = 0 }

    companion object {
        var active: ExoPlayerView? = null
        const val DIAG_TAG = "ExoPlayerDiag"
        const val SEEK_INCREMENT_MS = 10_000L
        const val CONTROLLER_TIMEOUT_MS = 1500
        const val PIP_MIN_RATIO = 0.42f
        const val PIP_MAX_RATIO = 2.39f
        val RECONNECT_DELAYS_MS = longArrayOf(1_000L, 3_000L, 5_000L)
        const val STABLE_PLAYBACK_MS = 30_000L
        const val MAX_LOAD_RETRIES = 2
        const val BUFFER_MIN_MS = 30_000
        const val BUFFER_MAX_MS = 60_000
        const val BUFFER_FOR_PLAYBACK_MS = 10_000
        const val BUFFER_RESUME_AFTER_REBUFFER_MS = 10_000
        const val HTTP_CONNECT_TIMEOUT_MS = 15_000
        const val HTTP_READ_TIMEOUT_MS = 60_000
    }

    init {
        methodChannel.setMethodCallHandler(this)
        player = ExoPlayer.Builder(context)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(context)
                    .setDataSourceFactory(createHttpFactory(params))
                    .setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy(MAX_LOAD_RETRIES) {
                        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorInfo): Long {
                            if (loadErrorInfo.errorCount > MAX_LOAD_RETRIES ||
                                !isTransientFailure(loadErrorInfo.exception)
                            ) return C.TIME_UNSET
                            return super.getRetryDelayMsFor(loadErrorInfo)
                        }
                    })
            )
            .setLoadControl(tolerantLoadControl())
            .setSeekBackIncrementMs(SEEK_INCREMENT_MS)
            .setSeekForwardIncrementMs(SEEK_INCREMENT_MS)
            .build()
        root = LayoutInflater.from(context)
            .inflate(R.layout.exo_player_container, null) as FrameLayout
        root.keepScreenOn = true
        playerView = root.findViewById(R.id.player_view)
        playbackStats = root.findViewById(R.id.playback_stats)
        playbackError = root.findViewById(R.id.playback_error)
        retryButton = root.findViewById(R.id.retry_playback)
        retryButton.setOnClickListener {
            reconnectAttempts = 0
            startPlayback(player.currentPosition)
        }
        attachPlayer()
        bindControls()
        observeForReconnect()
        active = this
        startPlayback()
    }

    private fun createHttpFactory(params: Map<String, Any?>): DefaultHttpDataSource.Factory {
        val headers = HashMap<String, String>()
        (params["referer"] as? String)?.takeIf { it.isNotEmpty() }?.let { headers["Referer"] = it }
        (params["origin"] as? String)?.takeIf { it.isNotEmpty() }?.let { headers["Origin"] = it }
        val userAgent = params["userAgent"] as? String
        return DefaultHttpDataSource.Factory()
            .setTransferListener(trafficListener)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(HTTP_CONNECT_TIMEOUT_MS)
            .setReadTimeoutMs(HTTP_READ_TIMEOUT_MS)
            .apply {
                if (headers.isNotEmpty()) setDefaultRequestProperties(headers)
                if (!userAgent.isNullOrEmpty()) setUserAgent(userAgent)
            }
    }

    private fun attachPlayer() {
        playerView.player = restrictedPlayer(player, isLive)
        playerView.setShowNextButton(false)
        playerView.setShowPreviousButton(false)
        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
        playerView.controllerShowTimeoutMs = CONTROLLER_TIMEOUT_MS
        playerView.setControllerAnimationEnabled(false)
        playerView.isFocusable = true
        makeSeekBarGranular()
        syncControllerVisibility()
        if (isLive) hideLiveControls()
    }

    private fun makeSeekBarGranular() {
        val timeBar = playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_progress) as? DefaultTimeBar
        timeBar?.setKeyTimeIncrement(SEEK_INCREMENT_MS)
    }

    private fun syncControllerVisibility() {
        val topBar = playerView.findViewById<View>(R.id.top_bar)
        playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visibility ->
                topBar.visibility = visibility
                if (isLive && visibility == View.VISIBLE) hideLiveControls()
            }
        )
    }

    private fun bindControls() {
        playerView.findViewById<TextView>(R.id.title_text).text = title
        playerView.findViewById<View>(R.id.back_button).setOnClickListener {
            methodChannel.invokeMethod("onBack", null)
        }
        playerView.findViewById<View>(R.id.audio_button).setOnClickListener {
            showTrackDialog(C.TRACK_TYPE_AUDIO, R.string.exo_audio)
        }
        playerView.findViewById<View>(R.id.subtitle_button).setOnClickListener {
            showTrackDialog(C.TRACK_TYPE_TEXT, R.string.exo_subtitles)
        }
        playerView.findViewById<View>(R.id.zoom_button).setOnClickListener {
            toggleZoom()
            playerView.showController()
        }
        val statsButton = playerView.findViewById<View>(R.id.stats_button)
        statsButton.setOnClickListener {
            showStats = !showStats
            statsButton.contentDescription = playerView.context.getString(
                if (showStats) R.string.exo_hide_stats else R.string.exo_show_stats
            )
            updateStatsVisibility()
            playerView.showController()
        }
    }

    private fun formatBitrate(bitsPerSecond: Long): String =
        if (bitsPerSecond > 0 && bitsPerSecond != Long.MAX_VALUE) {
            String.format(Locale.US, "%.2f Mbps", bitsPerSecond / 1_000_000.0)
        } else {
            "Unknown"
        }

    private fun updateStatsVisibility() {
        handler.removeCallbacks(updateStats)
        handler.removeCallbacks(measureTraffic)
        val visible = showStats && !stopped && !inPip
        measuringTraffic.set(false)
        transferredBytes.set(0)
        measuredBitrate = null
        playbackStats.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            measurementStartedAt = SystemClock.elapsedRealtime()
            measuringTraffic.set(true)
            handler.postDelayed(measureTraffic, 5_000)
            handler.post(updateStats)
        }
    }

    private fun tolerantLoadControl(): LoadControl =
        DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                BUFFER_MIN_MS,
                BUFFER_MAX_MS,
                BUFFER_FOR_PLAYBACK_MS,
                BUFFER_RESUME_AFTER_REBUFFER_MS,
            )
            .build()

    private fun observeForReconnect() {
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                if (debug) Log.e(DIAG_TAG, "onPlayerError code=${error.errorCodeName}")
                handlePlaybackFailure(
                    isTransientErrorCode(error.errorCode) || isTransientFailure(error.cause),
                )
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (debug) Log.i(DIAG_TAG, "onPlaybackStateChanged state=${stateName(state)}")
                if (state == Player.STATE_ENDED && isLive) handlePlaybackFailure(retryable = true)
                holdControllerWhenIdle()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                handler.removeCallbacks(resetReconnectAttempts)
                if (isLive && isPlaying && !stopped) {
                    handler.postDelayed(resetReconnectAttempts, STABLE_PLAYBACK_MS)
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                holdControllerWhenIdle()
            }

            override fun onTracksChanged(tracks: Tracks) {
                updateSubtitleButton(tracks)
            }
        })
    }

    private fun holdControllerWhenIdle() {
        val hold = !isLive && (!player.playWhenReady || player.playbackState == Player.STATE_ENDED)
        playerView.controllerShowTimeoutMs = if (hold) 0 else CONTROLLER_TIMEOUT_MS
        if (hold && !inPip && playbackError.visibility != View.VISIBLE) playerView.showController()
    }

    fun onHostStop() {
        stopped = true
        updateStatsVisibility()
        reconnecting = false
        handler.removeCallbacksAndMessages(null)
        if (isLive) {
            player.stop()
        } else {
            player.pause()
            methodChannel.invokeMethod("savePosition", player.currentPosition)
        }
    }

    fun onHostStart() {
        if (!stopped) return
        stopped = false
        updateStatsVisibility()
        if (isLive && playbackError.visibility != View.VISIBLE) {
            reconnectAttempts = 0
            startPlayback()
        }
    }

    fun shouldEnterPip(): Boolean = player.playWhenReady

    fun isPlaying(): Boolean = player.playWhenReady

    fun togglePlayPause() {
        if (player.playWhenReady) player.pause() else player.play()
    }

    fun pipAspectRatio(): Rational {
        val size = player.videoSize
        if (size.width <= 0 || size.height <= 0) return Rational(16, 9)
        val ratio = (size.width * size.pixelWidthHeightRatio / size.height)
            .coerceIn(PIP_MIN_RATIO, PIP_MAX_RATIO)
        return Rational((ratio * 1000).toInt(), 1000)
    }

    fun onPipModeChanged(inPip: Boolean) {
        this.inPip = inPip
        updateStatsVisibility()
        if (inPip) playerView.hideController()
        playerView.useController = !inPip
        if (!inPip) holdControllerWhenIdle()
    }

    private fun stateName(state: Int): String = when (state) {
        Player.STATE_IDLE -> "IDLE"
        Player.STATE_BUFFERING -> "BUFFERING"
        Player.STATE_READY -> "READY"
        Player.STATE_ENDED -> "ENDED"
        else -> "UNKNOWN($state)"
    }

    private fun startPlayback(positionMs: Long = startPositionMs) {
        playbackError.visibility = View.GONE
        player.setMediaItem(MediaItem.fromUri(Uri.parse(url)))
        if (!isLive && positionMs > 0) player.seekTo(positionMs)
        player.playWhenReady = true
        player.prepare()
    }

    private fun restrictedPlayer(delegate: Player, isLive: Boolean): Player {
        val blocked = blockedCommands(isLive)
        return object : ForwardingPlayer(delegate) {
            override fun getAvailableCommands(): Player.Commands {
                val builder = super.getAvailableCommands().buildUpon()
                for (command in blocked) builder.remove(command)
                return builder.build()
            }

            override fun isCommandAvailable(command: Int): Boolean =
                command !in blocked && super.isCommandAvailable(command)
        }
    }

    private fun blockedCommands(isLive: Boolean): IntArray {
        val blocked = mutableListOf(Player.COMMAND_SET_SPEED_AND_PITCH)
        if (isLive) {
            blocked += listOf(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_SEEK_BACK,
                Player.COMMAND_SEEK_FORWARD,
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            )
        }
        return blocked.toIntArray()
    }

    private fun hideLiveControls() {
        intArrayOf(
            androidx.media3.ui.R.id.exo_progress,
            androidx.media3.ui.R.id.exo_time,
            androidx.media3.ui.R.id.exo_play_pause,
            androidx.media3.ui.R.id.exo_rew_with_amount,
            androidx.media3.ui.R.id.exo_ffwd_with_amount,
        ).forEach { id -> playerView.findViewById<View?>(id)?.visibility = View.GONE }
    }

    private fun showTrackDialog(trackType: Int, title: Int) {
        val activePlayer = playerView.player ?: return
        val groups = activePlayer.currentTracks.groups.filter { it.type == trackType }
        if (groups.isEmpty()) return
        val isText = trackType == C.TRACK_TYPE_TEXT

        val labels = mutableListOf(
            when {
                !isText -> "Auto"
                groups.none { it.isSelected } -> "✓ Off"
                else -> "Off"
            }
        )
        val overrides = mutableListOf<TrackSelectionOverride?>(null)
        for (group in groups) {
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val prefix = if (group.isTrackSelected(i)) "✓ " else ""
                labels.add(prefix + trackLabel(group.getTrackFormat(i), overrides.size, isText))
                overrides.add(TrackSelectionOverride(group.mediaTrackGroup, i))
            }
        }

        playerView.controllerShowTimeoutMs = 0
        playerView.showController()
        AlertDialog.Builder(playerView.context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)
            .setOnDismissListener {
                holdControllerWhenIdle()
                playerView.showController()
            }
            .setItems(labels.toTypedArray()) { dialog, which ->
                val params = activePlayer.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(trackType)
                    .setTrackTypeDisabled(trackType, isText && overrides[which] == null)
                overrides[which]?.let { params.addOverride(it) }
                activePlayer.trackSelectionParameters = params.build()
                dialog.dismiss()
            }
            .show()
    }

    private fun trackLabel(format: Format, fallbackIndex: Int, isText: Boolean): String {
        format.label?.let { return it }
        val lang = format.language
        if (!lang.isNullOrEmpty() && lang != "und") {
            val display = Locale(lang).displayLanguage
            return if (display.isNotEmpty()) display else lang
        }
        if (isText) return "Subtitles $fallbackIndex"
        return when (format.channelCount) {
            1 -> "Mono"
            2 -> "Stereo"
            6 -> "5.1"
            8 -> "7.1"
            Format.NO_VALUE -> "Audio $fallbackIndex"
            else -> "${format.channelCount} channels"
        }
    }

    private fun updateSubtitleButton(tracks: Tracks) {
        val button = playerView.findViewById<ImageButton>(R.id.subtitle_button)
        val textGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT && it.isSupported }
        button.visibility = if (textGroups.isEmpty()) View.GONE else View.VISIBLE
        button.setImageResource(
            if (textGroups.any { it.isSelected }) {
                androidx.media3.ui.R.drawable.exo_styled_controls_subtitle_on
            } else {
                androidx.media3.ui.R.drawable.exo_styled_controls_subtitle_off
            }
        )
    }

    private fun toggleZoom() {
        zoomed = !zoomed
        playerView.resizeMode = if (zoomed) {
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        } else {
            AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
    }

    fun dispatchDpad(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        if (!isNavOrSelect(keyCode)) return false
        if (playbackError.visibility == View.VISIBLE) {
            retryButton.requestFocus()
            return retryButton.dispatchKeyEvent(event) || isDirection(keyCode)
        }

        if (controlsNeedWaking()) {
            if (event.action == KeyEvent.ACTION_DOWN) wakeControls()
            return true
        }

        val focused = root.findFocus()!!
        if (focused.dispatchKeyEvent(event)) {
            playerView.showController()
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && isDirection(keyCode)) {
            moveFocus(focused, keyCode)
        }
        return true
    }

    private fun controlsNeedWaking(): Boolean =
        !playerView.isControllerFullyVisible || root.findFocus() == null

    private fun wakeControls() {
        playerView.showController()
        focusDefaultControl()
    }

    private fun moveFocus(from: View, keyCode: Int) {
        val direction = directionFor(keyCode)
        from.focusSearch(direction)?.requestFocus(direction)
        playerView.showController()
    }

    private fun focusDefaultControl() {
        val candidates = listOfNotNull(
            playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_play_pause),
            playerView.findViewById<View?>(R.id.audio_button),
            playerView.findViewById<View?>(R.id.zoom_button),
        )
        candidates.firstOrNull { it.isShown }?.requestFocus()
    }

    private fun isNavOrSelect(keyCode: Int): Boolean =
        isDirection(keyCode) ||
            keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            keyCode == KeyEvent.KEYCODE_ENTER ||
            keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER

    private fun isDirection(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_DPAD_UP ||
            keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
            keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
            keyCode == KeyEvent.KEYCODE_DPAD_RIGHT

    private fun directionFor(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
        KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
        else -> View.FOCUS_RIGHT
    }

    private fun handlePlaybackFailure(retryable: Boolean) {
        if (reconnecting || stopped) return
        handler.removeCallbacks(resetReconnectAttempts)
        if (!isLive || !retryable || reconnectAttempts >= RECONNECT_DELAYS_MS.size) {
            playbackError.visibility = View.VISIBLE
            player.pause()
            playerView.hideController()
            if (!inPip) retryButton.requestFocus()
            return
        }
        reconnecting = true
        val delay = RECONNECT_DELAYS_MS[reconnectAttempts]
        if (debug) Log.w(DIAG_TAG, "scheduleReconnect attempt=$reconnectAttempts delayMs=$delay")
        reconnectAttempts++
        handler.postDelayed({
            reconnecting = false
            startPlayback()
        }, delay)
    }

    private fun isTransientFailure(cause: Throwable?): Boolean =
        generateSequence(cause) { it.cause }.any {
            when (it) {
                is HttpDataSource.InvalidResponseCodeException ->
                    it.responseCode == 408 || it.responseCode == 429 || it.responseCode in 500..599
                is DataSourceException -> isTransientErrorCode(it.reason)
                is SocketTimeoutException -> true
                else -> false
            }
        }

    private fun isTransientErrorCode(code: Int): Boolean =
        code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
            code == PlaybackException.ERROR_CODE_TIMEOUT

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "getPosition" -> result.success(player.currentPosition)
            else -> result.notImplemented()
        }
    }

    override fun getView(): View = root

    override fun dispose() {
        measuringTraffic.set(false)
        if (active === this) active = null
        methodChannel.setMethodCallHandler(null)
        handler.removeCallbacksAndMessages(null)
        playerView.player = null
        player.release()
    }
}
