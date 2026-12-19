package krazy.books.reader.services.audio

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import krazy.books.reader.model.AudioSettings
import krazy.books.reader.model.AudioSkipUnit
import krazy.books.reader.ui.library.LibraryActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.jsoup.Jsoup
import java.util.Locale

data class TtsChapterItem(
    val chapterIndex: Int,
    val title: String,
    val author: String
)

data class AudioPlaybackState(
    val isPlaying: Boolean = false,
    val isStreaming: Boolean = false,
    val isTtsActive: Boolean = false,
    val title: String = "No Track",
    val author: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val speed: Float = 1.0f,
    val errorMessage: String? = null,
    val currentTtsParagraphIndex: Int = 0,
    val ttsQueue: List<TtsChapterItem> = emptyList(),
    val currentTtsChapterIndex: Int = 0,
    val m3uQueue: List<M3uTrack> = emptyList(),
    val currentM3uIndex: Int = 0,
    val activePlaylistName: String = ""
)

/**
 * Strips XHTML/HTML tags, CSS, scripts, code blocks, and entities so TTS reads clean natural prose
 * matching what the user sees on the page.
 */
object TtsTextSanitizer {
    private val codeBlockRegex = Regex("```[\\s\\S]*?```|`[^`]+`")
    private val htmlTagRegex = Regex("<[^>]+>")
    @Suppress("RegExpRedundantEscape")
    private val cssBraceRegex = Regex("[a-zA-Z0-9.#_-]+\\s*\\{[^}]*\\}")

    fun extractVisibleProse(raw: String): String {
        if (raw.isBlank()) return ""
        val cleaned = if (raw.contains("<") && raw.contains(">")) {
            val doc = Jsoup.parse(raw)
            doc.select("script, style, pre, code, noscript, svg, nav").remove()
            doc.text()
        } else {
            raw
        }
        return cleaned
            .replace(codeBlockRegex, " ")
            .replace(cssBraceRegex, " ")
            .replace(htmlTagRegex, " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}

/**
 * Custom Media3 Player representing the TOC chapter queue for active TTS reading,
 * exposing book author + chapter titles to Android Media Notifications & KMC.
 */
@OptIn(UnstableApi::class)
class TtsQueuePlayer(
    private val onSetPlaying: (Boolean) -> Unit,
    private val onJumpChapterIndex: (Int) -> Unit
) : SimpleBasePlayer(Looper.getMainLooper()) {

    private var queue: List<TtsChapterItem> = emptyList()
    private var currentIndex: Int = 0
    private var playing: Boolean = false

    fun updateQueue(items: List<TtsChapterItem>, activeIndex: Int, isPlayingNow: Boolean) {
        queue = items
        currentIndex = activeIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        playing = isPlayingNow
        if (Looper.myLooper() == Looper.getMainLooper()) {
            invalidateState()
        } else {
            android.os.Handler(Looper.getMainLooper()).post { invalidateState() }
        }
    }

    override fun getState(): State {
        val commands = Player.Commands.Builder()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_PREPARE,
                Player.COMMAND_STOP,
                Player.COMMAND_SEEK_TO_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_GET_MEDIA_ITEMS_METADATA
            )
            .build()

        val mediaItemsData = queue.mapIndexed { idx, item ->
            val metadata = MediaMetadata.Builder()
                .setTitle(item.title)
                .setArtist(item.author.ifBlank { "Krazy Reader TTS" })
                .setAlbumTitle("Read Aloud Queue")
                .build()
            val mediaItem = MediaItem.Builder()
                .setMediaId("tts_ch_${item.chapterIndex}_$idx")
                .setMediaMetadata(metadata)
                .build()
            MediaItemData.Builder("tts_uid_${item.chapterIndex}_$idx")
                .setMediaItem(mediaItem)
                .setMediaMetadata(metadata)
                .setDurationUs(60_000_000L)
                .setIsSeekable(true)
                .build()
        }

        val builder = State.Builder()
            .setAvailableCommands(commands)
            .setPlayWhenReady(playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(if (queue.isEmpty()) Player.STATE_IDLE else Player.STATE_READY)
            .setPlaylist(mediaItemsData)

        if (mediaItemsData.isNotEmpty()) {
            builder.setCurrentMediaItemIndex(currentIndex.coerceIn(0, mediaItemsData.lastIndex))
        }
        return builder.build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        onSetPlaying(playWhenReady)
        return Futures.immediateVoidFuture()
    }

    override fun handlePrepare(): ListenableFuture<*> = Futures.immediateVoidFuture()

    override fun handleStop(): ListenableFuture<*> {
        onSetPlaying(false)
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int
    ): ListenableFuture<*> {
        if (mediaItemIndex in queue.indices) {
            onJumpChapterIndex(mediaItemIndex)
        } else {
            when (seekCommand) {
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> {
                    val next = (currentIndex + 1).coerceAtMost((queue.size - 1).coerceAtLeast(0))
                    if (next != currentIndex) onJumpChapterIndex(next)
                }
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> {
                    val prev = (currentIndex - 1).coerceAtLeast(0)
                    if (prev != currentIndex) onJumpChapterIndex(prev)
                }
            }
        }
        return Futures.immediateVoidFuture()
    }
}

/**
 * Media3 MediaSessionService managing both ExoPlayer audiobook/M3U playback and
 * TOC-backed TTS Chapter Queue playback for Android system media notifications.
 */
@OptIn(UnstableApi::class)
class AudioPlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private var exoPlayer: ExoPlayer? = null
    private var ttsQueuePlayer: TtsQueuePlayer? = null

    override fun onCreate() {
        super.onCreate()

        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
        val dataSourceFactory = DefaultDataSource.Factory(this, httpFactory)
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(8))

        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
        val ttsPlayer = TtsQueuePlayer(
            onSetPlaying = { shouldPlay ->
                if (shouldPlay && !AudioPlayerController.state.value.isPlaying) {
                    AudioPlayerController.togglePlayPause()
                } else if (!shouldPlay && AudioPlayerController.state.value.isPlaying) {
                    AudioPlayerController.togglePlayPause()
                }
            },
            onJumpChapterIndex = { queuePos ->
                AudioPlayerController.jumpToTtsQueuePosition(queuePos)
            }
        )

        exoPlayer = exo
        ttsQueuePlayer = ttsPlayer

        val launchIntent = Intent(this, LibraryActivity::class.java)
        val sessionActivityPending = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        mediaSession = MediaSession.Builder(this, exo)
            .setSessionActivity(sessionActivityPending)
            .build()

        AudioPlayerController.attachSession(
            context = this,
            exoPlayer = exo,
            ttsQueuePlayer = ttsPlayer,
            session = mediaSession!!
        )
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onDestroy() {
        AudioPlayerController.detachSession()
        mediaSession?.release()
        mediaSession = null
        exoPlayer?.release()
        exoPlayer = null
        super.onDestroy()
    }
}

@OptIn(UnstableApi::class)
object AudioPlayerController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var exoPlayer: ExoPlayer? = null
    private var ttsQueuePlayer: TtsQueuePlayer? = null
    private var mediaSession: MediaSession? = null
    private var appContext: Context? = null
    private var progressTicker: Job? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsParagraphs: List<String> = emptyList()
    private var ttsIndex = 0
    private var lastAudioSettings: AudioSettings = AudioSettings()

    @Volatile
    var onTtsChapterSwitchCallback: ((Int) -> Unit)? = null

    @Volatile
    var onTtsPageFinishedCallback: (() -> Unit)? = null

    private val _state = MutableStateFlow(AudioPlaybackState())
    val state: StateFlow<AudioPlaybackState> = _state.asStateFlow()

    fun attachSession(
        context: Context,
        exoPlayer: ExoPlayer,
        ttsQueuePlayer: TtsQueuePlayer,
        session: MediaSession
    ) {
        appContext = context.applicationContext
        this.exoPlayer = exoPlayer
        this.ttsQueuePlayer = ttsQueuePlayer
        this.mediaSession = session

        exoPlayer.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (_state.value.isTtsActive) return
                _state.value = _state.value.copy(
                    isPlaying = isPlaying,
                    durationMs = exoPlayer.duration.coerceAtLeast(0L)
                )
                if (isPlaying) startTicker() else progressTicker?.cancel()
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (_state.value.isTtsActive) return
                val idx = exoPlayer.currentMediaItemIndex
                val m3uList = _state.value.m3uQueue
                val trackTitle = mediaItem?.mediaMetadata?.title?.toString()
                    ?: m3uList.getOrNull(idx)?.title
                    ?: _state.value.title
                _state.value = _state.value.copy(
                    title = trackTitle,
                    currentM3uIndex = idx.coerceAtLeast(0)
                )
            }

            override fun onPlayerError(error: PlaybackException) {
                val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
                _state.value = _state.value.copy(
                    errorMessage = "Stream interrupted (${error.errorCodeName}). Retrying from ${pos / 1000}s..."
                )
                scope.launch {
                    delay(1800)
                    exoPlayer.prepare()
                    exoPlayer.seekTo(pos)
                    exoPlayer.playWhenReady = true
                }
            }
        })

        // Sync pending TTS queue if TTS started before service bound
        if (_state.value.isTtsActive && _state.value.ttsQueue.isNotEmpty()) {
            session.player = ttsQueuePlayer
            ttsQueuePlayer.updateQueue(
                _state.value.ttsQueue,
                _state.value.currentTtsChapterIndex,
                _state.value.isPlaying
            )
        }
    }

    fun detachSession() {
        progressTicker?.cancel()
        mediaSession = null
        ttsQueuePlayer = null
        exoPlayer = null
    }

    private fun startAudioService(context: Context) {
        runCatching {
            val intent = Intent(context, AudioPlaybackService::class.java)
            context.startService(intent)
        }
    }

    fun playUri(context: Context, uri: Uri, title: String, startMs: Long = 0L, author: String = "") {
        appContext = context.applicationContext
        stopTtsInternal()
        exoPlayer?.stop()
        exoPlayer?.clearMediaItems()
        startAudioService(context)
        val isStreaming = uri.scheme?.startsWith("http") == true
        val exo = exoPlayer ?: ExoPlayer.Builder(context.applicationContext).build().also {
            exoPlayer = it
        }
        mediaSession?.player = exo

        val item = MediaItem.Builder()
            .setUri(uri)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setArtist(author.ifBlank { "Krazy Media" })
                    .build()
            )
            .build()
        exo.setMediaItem(item)
        exo.prepare()
        if (startMs > 0L) exo.seekTo(startMs)
        exo.playWhenReady = true
        _state.value = _state.value.copy(
            title = title,
            author = author,
            isStreaming = isStreaming,
            isTtsActive = false,
            errorMessage = null,
            m3uQueue = emptyList(),
            currentM3uIndex = 0
        )
    }

    fun queueM3uPlaylist(
        context: Context,
        tracks: List<M3uTrack>,
        playlistName: String,
        startIndex: Int = 0
    ) {
        if (tracks.isEmpty()) return
        appContext = context.applicationContext
        stopTtsInternal()
        exoPlayer?.stop()
        exoPlayer?.clearMediaItems()
        startAudioService(context)
        val exo = exoPlayer ?: ExoPlayer.Builder(context.applicationContext).build().also {
            exoPlayer = it
        }
        mediaSession?.player = exo

        val clampedStart = startIndex.coerceIn(0, tracks.lastIndex)
        val mediaItems = tracks.map { track ->
            MediaItem.Builder()
                .setUri(Uri.parse(track.uriString))
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(track.title)
                        .setAlbumTitle(playlistName)
                        .build()
                )
                .build()
        }
        exo.setMediaItems(mediaItems, clampedStart, 0L)
        exo.prepare()
        exo.playWhenReady = true

        val activeTrack = tracks[clampedStart]
        _state.value = _state.value.copy(
            title = activeTrack.title,
            author = playlistName,
            isStreaming = activeTrack.uriString.startsWith("http", ignoreCase = true),
            isTtsActive = false,
            errorMessage = null,
            m3uQueue = tracks,
            currentM3uIndex = clampedStart,
            activePlaylistName = playlistName
        )
    }

    fun jumpToM3uTrack(index: Int) {
        val list = _state.value.m3uQueue
        if (index !in list.indices) return
        exoPlayer?.seekTo(index, 0L)
        exoPlayer?.playWhenReady = true
        _state.value = _state.value.copy(
            currentM3uIndex = index,
            title = list[index].title
        )
    }

    fun togglePlayPause() {
        if (_state.value.isTtsActive) {
            if (_state.value.isPlaying) {
                tts?.stop()
                _state.value = _state.value.copy(isPlaying = false)
                syncTtsSessionState()
            } else {
                speakCurrentParagraph()
            }
            return
        }
        val exo = exoPlayer ?: return
        if (exo.isPlaying) exo.pause() else exo.play()
    }

    fun skip(unit: AudioSkipUnit, forward: Boolean, settings: AudioSettings) {
        if (_state.value.isTtsActive) {
            val delta = when (unit) {
                AudioSkipUnit.SENTENCE -> if (forward) 1 else -1
                AudioSkipUnit.PARAGRAPH -> if (forward) 1 else -1
                AudioSkipUnit.PAGE -> if (forward) 3 else -3
            }
            if (ttsParagraphs.isNotEmpty()) {
                val target = ttsIndex + delta
                if (target < 0) {
                    jumpToTtsQueuePosition(_state.value.currentTtsChapterIndex - 1)
                } else if (target >= ttsParagraphs.size) {
                    jumpToTtsQueuePosition(_state.value.currentTtsChapterIndex + 1)
                } else {
                    ttsIndex = target
                    speakCurrentParagraph()
                }
            }
            return
        }
        val exo = exoPlayer ?: return
        val deltaMs = when (unit) {
            AudioSkipUnit.SENTENCE -> settings.sentenceSkipSeconds * 1000L
            AudioSkipUnit.PARAGRAPH -> settings.paragraphSkipSeconds * 1000L
            AudioSkipUnit.PAGE -> settings.pageSkipSeconds * 1000L
        } * if (forward) 1 else -1
        val maxDur = exo.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
        val target = (exo.currentPosition + deltaMs).coerceIn(0L, maxDur)
        exo.seekTo(target)
        _state.value = _state.value.copy(positionMs = target)
    }

    fun seekTo(positionMs: Long) {
        exoPlayer?.seekTo(positionMs.coerceAtLeast(0L))
        _state.value = _state.value.copy(positionMs = positionMs)
    }

    fun setSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 3.0f)
        exoPlayer?.setPlaybackSpeed(clamped)
        tts?.setSpeechRate(clamped)
        _state.value = _state.value.copy(speed = clamped)
    }

    fun startTts(
        context: Context,
        title: String,
        author: String = "",
        rawText: String,
        settings: AudioSettings,
        chapterQueue: List<TtsChapterItem> = emptyList(),
        currentQueueIndex: Int = 0
    ) {
        appContext = context.applicationContext
        lastAudioSettings = settings
        val cleanProse = TtsTextSanitizer.extractVisibleProse(rawText)
        val paragraphs = cleanProse.split(Regex("(?<=[.!?])\\s+|\\n+"))
            .map { it.trim() }
            .filter { it.length > 1 }
            .ifEmpty { listOf(cleanProse.ifBlank { title }) }

        val effectiveQueue = if (chapterQueue.isNotEmpty()) chapterQueue else listOf(
            TtsChapterItem(0, title, author)
        )
        val clampedQIdx = currentQueueIndex.coerceIn(0, effectiveQueue.lastIndex)

        exoPlayer?.pause()
        exoPlayer?.stop()
        exoPlayer?.clearMediaItems()
        startAudioService(context)
        ttsQueuePlayer?.let { mediaSession?.player = it }

        ttsParagraphs = paragraphs
        ttsIndex = 0
        _state.value = _state.value.copy(
            title = effectiveQueue[clampedQIdx].title,
            author = author.ifBlank { effectiveQueue[clampedQIdx].author },
            isTtsActive = true,
            isPlaying = true,
            currentTtsParagraphIndex = 0,
            ttsQueue = effectiveQueue,
            currentTtsChapterIndex = clampedQIdx,
            speed = settings.ttsSpeechRate
        )
        syncTtsSessionState()

        if (tts == null) {
            tts = TextToSpeech(context.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    ttsReady = true
                    tts?.language = Locale.getDefault()
                    tts?.setSpeechRate(settings.ttsSpeechRate)
                    tts?.setPitch(settings.ttsPitch)
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) = Unit
                        override fun onDone(utteranceId: String?) {
                            scope.launch {
                                if (_state.value.isTtsActive && ttsIndex + 1 < ttsParagraphs.size) {
                                    ttsIndex++
                                    speakCurrentParagraph()
                                } else if (_state.value.isTtsActive && onTtsPageFinishedCallback != null) {
                                    onTtsPageFinishedCallback?.invoke()
                                } else if (_state.value.isTtsActive &&
                                    _state.value.currentTtsChapterIndex + 1 < _state.value.ttsQueue.size
                                ) {
                                    jumpToTtsQueuePosition(_state.value.currentTtsChapterIndex + 1)
                                } else {
                                    _state.value = _state.value.copy(isPlaying = false)
                                    syncTtsSessionState()
                                }
                            }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) = Unit
                    })
                    speakCurrentParagraph()
                }
            }
        } else if (ttsReady) {
            tts?.setSpeechRate(settings.ttsSpeechRate)
            tts?.setPitch(settings.ttsPitch)
            speakCurrentParagraph()
        }
    }

    fun jumpToTtsQueuePosition(queuePos: Int) {
        val queue = _state.value.ttsQueue
        if (queuePos !in queue.indices) return
        val item = queue[queuePos]
        tts?.stop()
        _state.value = _state.value.copy(
            currentTtsChapterIndex = queuePos,
            title = item.title,
            author = item.author.ifBlank { _state.value.author },
            isPlaying = true,
            currentTtsParagraphIndex = 0
        )
        syncTtsSessionState()
        onTtsChapterSwitchCallback?.invoke(item.chapterIndex)
    }

    fun updateTtsChapterContent(rawText: String, queuePos: Int, title: String) {
        val cleanProse = TtsTextSanitizer.extractVisibleProse(rawText)
        val paragraphs = cleanProse.split(Regex("(?<=[.!?])\\s+|\\n+"))
            .map { it.trim() }
            .filter { it.length > 1 }
            .ifEmpty { listOf(cleanProse.ifBlank { title }) }
        ttsParagraphs = paragraphs
        ttsIndex = 0
        _state.value = _state.value.copy(
            title = title,
            currentTtsChapterIndex = queuePos.coerceIn(0, (_state.value.ttsQueue.size - 1).coerceAtLeast(0)),
            currentTtsParagraphIndex = 0
        )
        if (_state.value.isTtsActive && ttsReady) {
            speakCurrentParagraph()
        }
    }

    fun continueTtsPage(rawPageText: String, title: String? = null) {
        if (!_state.value.isTtsActive) return
        val cleanProse = TtsTextSanitizer.extractVisibleProse(rawPageText)
        val paragraphs = cleanProse.split(Regex("(?<=[.!?])\\s+|\\n+"))
            .map { it.trim() }
            .filter { it.length > 1 }
        if (paragraphs.isEmpty()) {
            val nextIdx = _state.value.currentTtsChapterIndex + 1
            if (nextIdx < _state.value.ttsQueue.size) {
                jumpToTtsQueuePosition(nextIdx)
            } else {
                _state.value = _state.value.copy(isPlaying = false)
                syncTtsSessionState()
            }
            return
        }
        ttsParagraphs = paragraphs
        ttsIndex = 0
        if (!title.isNullOrBlank()) {
            _state.value = _state.value.copy(title = title, currentTtsParagraphIndex = 0)
        }
        if (ttsReady) {
            speakCurrentParagraph()
        }
    }

    fun stopTts() {
        stopTtsInternal()
        exoPlayer?.let { mediaSession?.player = it }
        syncTtsSessionState()
    }

    private fun stopTtsInternal() {
        tts?.stop()
        _state.value = _state.value.copy(isTtsActive = false, isPlaying = false)
    }

    private fun syncTtsSessionState() {
        val st = _state.value
        ttsQueuePlayer?.updateQueue(st.ttsQueue, st.currentTtsChapterIndex, st.isPlaying)
    }

    private fun speakCurrentParagraph() {
        val text = ttsParagraphs.getOrNull(ttsIndex) ?: return
        _state.value = _state.value.copy(
            isPlaying = true,
            currentTtsParagraphIndex = ttsIndex
        )
        syncTtsSessionState()
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), "krazy_tts_$ttsIndex")
    }

    private fun startTicker() {
        progressTicker?.cancel()
        progressTicker = scope.launch {
            while (true) {
                val exo = exoPlayer
                if (exo != null && exo.isPlaying && !_state.value.isTtsActive) {
                    _state.value = _state.value.copy(
                        positionMs = exo.currentPosition.coerceAtLeast(0L),
                        durationMs = exo.duration.coerceAtLeast(0L)
                    )
                }
                delay(500)
            }
        }
    }
}
