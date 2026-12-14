package nl.tv.ravcast

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.github.serezhka.airplay.protocol.media.AudioStreamInfo
import com.github.serezhka.airplay.protocol.media.VideoStreamInfo
import com.github.serezhka.airplay.server.Playback

/**
 * Everything that is playing, independent of the screen. The AirPlay server (in [CastService]) calls in
 * here from its network threads; [MainActivity] only borrows the picture: it [attach]es its surfaces while
 * visible and detaches them when it goes away. So a cast keeps running while another app is open, and
 * reopening RavCast shows the same stream again without the sender having to reconnect.
 *
 * While no screen is attached: mirroring keeps decoding without showing (its sound muted), a video cast
 * (HLS, e.g. from YouTube) pauses and resumes when the screen is back, music (audio only) keeps playing.
 */
object Cast : Playback {
    private const val TAG = "RavCast"

    enum class Mode { IDLE, MIRROR, VIDEO, AUDIO }

    interface Listener {
        fun onMode(mode: Mode)
        fun onMirrorSize(width: Int, height: Int)
        fun onMirrorFirstFrame()
        fun onVideoSize(width: Int, height: Int)
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context

    @Volatile var listener: Listener? = null
        set(v) { field = v; v?.let { l -> main.post { l.onMode(mode); if (mirrorW > 0) l.onMirrorSize(mirrorW, mirrorH) } } }

    @Volatile var mode = Mode.IDLE
        private set

    /** Called by the service when a new stream starts while RavCast isn't on screen. */
    @Volatile var onStreamStarted: (() -> Unit)? = null

    private var mirror: MirrorVideo? = null
    private var mirrorSurface: Surface? = null
    @Volatile private var mirrorW = 0
    @Volatile private var mirrorH = 0
    private var audio: AudioOut? = null
    @Volatile private var volumeLinear = 1.0
    @Volatile private var visible = false

    fun init(ctx: Context) { app = ctx.applicationContext }

    // ---- screen ----

    /** The mirror surface while RavCast is on screen, null when it's gone. Main thread. */
    fun attachMirror(surface: Surface?) {
        mirrorSurface = surface
        synchronized(this) { mirror }?.attach(surface)
    }

    /** The mirror screen changed size. Main thread. */
    fun mirrorResized() {
        synchronized(this) { mirror }?.redraw()
    }

    /** The video-cast surface while RavCast is on screen, null when it's gone. Main thread. */
    fun attachVideo(surface: Surface?) {
        player?.setVideoSurface(surface)
        videoSurface = surface
    }

    /** RavCast came on screen / went away. Main thread. */
    fun setVisible(v: Boolean) {
        visible = v
        synchronized(this) { audio?.muted = !v && mirror != null }
        player?.let { if (v) { if (wantPlaying) it.play() } else it.pause() }
    }

    private fun setMode(m: Mode) {
        mode = m
        main.post { listener?.onMode(m) }
    }

    private fun refreshMode() {
        val m = when {
            player != null -> Mode.VIDEO
            mirror != null -> Mode.MIRROR
            audio != null -> Mode.AUDIO
            else -> Mode.IDLE
        }
        if (m != mode) {
            val wasIdle = mode == Mode.IDLE
            setMode(m)
            if (wasIdle && m != Mode.IDLE && !visible) main.post { onStreamStarted?.invoke() }
        }
    }

    // ---- mirroring ----

    override fun onVideoFormat(videoStreamInfo: VideoStreamInfo) {
        Log.i(TAG, "mirror start $videoStreamInfo")
        main.post { stopPlayer() } // mirroring replaces a video cast
        synchronized(this) {
            mirror?.release()
            mirror = MirrorVideo(
                onSize = { w, h -> mirrorW = w; mirrorH = h; main.post { listener?.onMirrorSize(w, h) } },
                onShown = { main.post { listener?.onMirrorFirstFrame() } },
            )
            audio?.muted = !visible
        }
        main.post { synchronized(this) { mirror }?.attach(mirrorSurface) }
        refreshMode()
    }

    override fun onVideo(bytes: ByteArray) {
        synchronized(this) { mirror }?.feed(bytes)
    }

    override fun onVideoSrcDisconnect() {
        Log.i(TAG, "mirror end")
        synchronized(this) { mirror?.release(); mirror = null; mirrorW = 0; mirrorH = 0; audio?.muted = false }
        refreshMode()
    }

    override fun onPresentationEnded() {
        Log.i(TAG, "presentation ended")
        onVideoSrcDisconnect()
        main.post { stopPlayer() }
    }

    // ---- audio ----

    override fun onAudioFormat(audioStreamInfo: AudioStreamInfo) {
        Log.i(TAG, "audio $audioStreamInfo")
        synchronized(this) {
            audio?.release()
            audio = try {
                AudioOut(audioStreamInfo.compressionType, audioStreamInfo.samplesPerFrame).apply {
                    volume = volumeLinear.toFloat()
                    muted = !visible && mirror != null
                }
            } catch (e: Exception) {
                Log.w(TAG, "audio out", e); null
            }
        }
        refreshMode()
    }

    override fun onAudio(bytes: ByteArray) = onAudio(bytes, 0, bytes.size)

    override fun onAudio(bytes: ByteArray, offset: Int, length: Int) {
        synchronized(this) { audio }?.feed(bytes, offset, length)
    }

    override fun onAudioSrcDisconnect() {
        synchronized(this) { audio?.release(); audio = null }
        refreshMode()
    }

    override fun onVolume(volumeLinear: Double) {
        this.volumeLinear = volumeLinear.coerceIn(0.0, 1.0)
        synchronized(this) { audio }?.volume = this.volumeLinear.toFloat()
        main.post { player?.volume = this.volumeLinear.toFloat() }
    }

    override fun volume() = volumeLinear

    // ---- video casts (HLS) ----

    private var player: ExoPlayer? = null
    private var videoSurface: Surface? = null
    private var observer: Playback.Observer = Playback.Observer.NONE
    @Volatile private var info = Playback.Info.idle()
    private var wantPlaying = true
    private var presented = false
    private var seeking = false

    override fun setObserver(observer: Playback.Observer?) {
        this.observer = observer ?: Playback.Observer.NONE
    }

    override fun onPlaylist(playlistUri: String) {
        Log.i(TAG, "video cast $playlistUri")
        main.post {
            stopPlayer()
            val p = ExoPlayer.Builder(app).build()
            player = p
            presented = false
            seeking = false
            wantPlaying = true
            p.volume = volumeLinear.toFloat()
            p.setVideoSurface(videoSurface)
            p.addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    if (!presented) { presented = true; observer.onPresented() }
                    if (seeking) { seeking = false; observer.onSeekDisplayed() }
                }
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_ENDED) observer.onEnded()
                }
                override fun onVideoSizeChanged(size: androidx.media3.common.VideoSize) {
                    if (size.width > 0) listener?.onVideoSize((size.width * size.pixelWidthHeightRatio).toInt(), size.height)
                }
                override fun onPlayerError(error: PlaybackException) { Log.w(TAG, "video cast", error) }
            })
            p.setMediaItem(MediaItem.Builder().setUri(Uri.parse(playlistUri)).setMimeType(MimeTypes.APPLICATION_M3U8).build())
            p.prepare()
            p.playWhenReady = visible
            pollInfo(p)
            refreshMode()
        }
    }

    override fun onPlaylistRemoved() {
        main.post { stopPlayer() }
    }

    override fun onPause() { main.post { wantPlaying = false; player?.pause() } }

    override fun onResume() { main.post { wantPlaying = true; if (visible) player?.play() } }

    override fun onSeek(positionSeconds: Double) {
        main.post { player?.let { seeking = true; it.seekTo((positionSeconds * 1000).toLong()) } }
    }

    override fun info(): Playback.Info = if (player == null) Playback.Info.idle() else info

    private fun pollInfo(p: ExoPlayer) {
        if (player !== p) return
        val d = p.duration.takeIf { it > 0 }?.div(1000.0) ?: 0.0
        val pos = p.currentPosition / 1000.0
        info = Playback.Info(d, if (d > 0) minOf(pos, d) else pos, if (p.isPlaying || p.playbackState == Player.STATE_ENDED) 1.0 else 0.0)
        main.postDelayed({ pollInfo(p) }, 250)
    }

    /** Remote control during a video cast. Main thread. */
    fun togglePause() {
        val p = player ?: return
        wantPlaying = !p.playWhenReady
        p.playWhenReady = wantPlaying
    }

    fun seekBy(ms: Long) {
        val p = player ?: return
        p.seekTo((p.currentPosition + ms).coerceAtLeast(0))
    }

    fun videoPaused() = player?.playWhenReady == false

    private fun stopPlayer() {
        player?.let { it.release(); player = null; info = Playback.Info.idle(); refreshMode() }
    }
}
