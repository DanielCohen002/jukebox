package com.djcohen.voiceplay

import android.content.ComponentName
import android.media.MediaDescription
import android.media.MediaMetadata
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.media.MediaBrowserService
import android.view.KeyEvent

/**
 * Makes Jukebox a media app for Android Auto and Google Assistant/Gemini. "Hey Google, play Creep on Jukebox" arrives
 * here as a play-from-search request on our media session; we hand it to the same parser and router the phone UI uses,
 * then mirror the real player's now-playing info and transport buttons back onto our session so the car screen works.
 */
class JukeboxAutoService : MediaBrowserService() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var session: MediaSession
    private var source: MediaController? = null
    private var pending: String? = null          // "Searching…" text until the real player reports playing
    private var problem: String? = null          // last failure, shown as an error on the car screen
    private val trustComp by lazy { ComponentName(this, TrustListener::class.java) }
    private val pkgs = Target.values().map { it.pkg }

    private val actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_STOP or
        PlaybackState.ACTION_PLAY_FROM_SEARCH or PlaybackState.ACTION_PLAY_FROM_MEDIA_ID or PlaybackState.ACTION_PREPARE_FROM_SEARCH

    private val sourceCb = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) { repick(); mirror() }
        override fun onMetadataChanged(metadata: MediaMetadata?) { mirror() }
        override fun onSessionDestroyed() { repick(); mirror() }
    }
    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { pick(it) }

    override fun onCreate() {
        super.onCreate()
        session = MediaSession(this, "Jukebox").apply {
            setCallback(callback, main)
            setSessionActivity(android.app.PendingIntent.getActivity(this@JukeboxAutoService, 0,
                android.content.Intent(this@JukeboxAutoService, MainActivity::class.java), android.app.PendingIntent.FLAG_IMMUTABLE))
            isActive = true
        }
        sessionToken = session.sessionToken
        mirror()
        // Needs notification access (the same one Metrolist wants); without it we just can't mirror the player's state.
        runCatching {
            val msm = getSystemService(MediaSessionManager::class.java)
            msm.addOnActiveSessionsChangedListener(sessionsListener, trustComp, main)
            pick(msm.getActiveSessions(trustComp))
        }
    }

    override fun onDestroy() {
        runCatching { getSystemService(MediaSessionManager::class.java).removeOnActiveSessionsChangedListener(sessionsListener) }
        source?.unregisterCallback(sourceCb)
        session.release()
        super.onDestroy()
    }

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?) = BrowserRoot("root", null)

    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaBrowser.MediaItem>>) {
        val items = mutableListOf<MediaBrowser.MediaItem>()
        items += item("resume", "Resume playing", "Or say “Hey Google, play <song or artist> on Jukebox”")
        Target.installed(this).forEach { items += item("open:${it.name}", "Play on ${it.label}", "Resumes ${it.label}") }
        result.sendResult(items)
    }

    private fun item(id: String, title: String, sub: String) = MediaBrowser.MediaItem(
        MediaDescription.Builder().setMediaId(id).setTitle(title).setSubtitle(sub).build(), MediaBrowser.MediaItem.FLAG_PLAYABLE)

    // ---- mirroring the real player ----

    private fun repick() = runCatching { pick(getSystemService(MediaSessionManager::class.java).getActiveSessions(trustComp)) }

    private fun pick(list: List<MediaController>?) {
        val ours = list.orEmpty().filter { it.packageName in pkgs }
        val c = ours.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: ours.firstOrNull()
        if (c?.sessionToken == source?.sessionToken) return
        source?.unregisterCallback(sourceCb)
        source = c
        c?.registerCallback(sourceCb, main)
        mirror()
    }

    private fun mirror() {
        val src = source
        val sp = src?.playbackState
        if (sp?.state == PlaybackState.STATE_PLAYING) { pending = null; problem = null }
        val b = PlaybackState.Builder().setActions(actions)
        when {
            problem != null -> b.setState(PlaybackState.STATE_ERROR, 0, 0f).setErrorMessage(problem)
            pending != null && sp?.state != PlaybackState.STATE_PLAYING -> b.setState(PlaybackState.STATE_BUFFERING, 0, 1f)
            sp != null -> b.setState(sp.state, sp.position, sp.playbackSpeed, sp.lastPositionUpdateTime)
            else -> b.setState(PlaybackState.STATE_PAUSED, 0, 0f)
        }
        session.setPlaybackState(b.build())
        val md = src?.metadata
        session.setMetadata(
            if (pending != null && sp?.state != PlaybackState.STATE_PLAYING)
                MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, pending).putString(MediaMetadata.METADATA_KEY_ARTIST, "Jukebox").build()
            else md ?: MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, "Jukebox")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "Say “play … on Jukebox”").build())
    }

    // ---- requests from Android Auto / Assistant ----

    private fun key(code: Int, label: String) =
        Router.run(applicationContext, Command.Key(code, label), null, {}, {})

    private fun play(query: String) {
        val cmd = Parser.parse("play $query".trim())
        if (cmd == null) { fail("Didn’t catch that"); return }
        problem = null
        if (cmd is Command.Play) { pending = "Searching “${cmd.query}”…"; mirror()
            main.postDelayed({ if (pending != null) { pending = null; mirror() } }, 20_000) }
        Router.run(applicationContext, cmd, Target.default(this),
            info = { msg -> main.post {
                if (msg.startsWith("Couldn") || msg.startsWith("No ")) fail(msg)
                else if (cmd is Command.Play) { pending = msg; mirror() }
            } },
            done = {})
    }

    private fun fail(msg: String) { pending = null; problem = msg; mirror()
        main.postDelayed({ if (problem == msg) { problem = null; mirror() } }, 8_000) }

    private val callback = object : MediaSession.Callback() {
        override fun onPlay() { problem = null; source?.transportControls?.play() ?: key(KeyEvent.KEYCODE_MEDIA_PLAY, "Playing") }
        override fun onPause() { source?.transportControls?.pause() ?: key(KeyEvent.KEYCODE_MEDIA_PAUSE, "Paused") }
        override fun onStop() = onPause()
        override fun onSkipToNext() { source?.transportControls?.skipToNext() ?: key(KeyEvent.KEYCODE_MEDIA_NEXT, "Next") }
        override fun onSkipToPrevious() { source?.transportControls?.skipToPrevious() ?: key(KeyEvent.KEYCODE_MEDIA_PREVIOUS, "Previous") }
        override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) = onPlay()
        override fun onPrepareFromSearch(query: String?, extras: Bundle?) {}
        override fun onPlayFromSearch(query: String?, extras: Bundle?) {
            // Gemini sends the free text in [query]; for "play <song> by <artist>" it may also fill title/artist extras.
            var q = query.orEmpty().trim()
            if (q.isEmpty() && extras != null) {
                val title = extras.getString(android.provider.MediaStore.EXTRA_MEDIA_TITLE).orEmpty()
                val artist = extras.getString(android.provider.MediaStore.EXTRA_MEDIA_ARTIST).orEmpty()
                val album = extras.getString(android.provider.MediaStore.EXTRA_MEDIA_ALBUM).orEmpty()
                q = listOf(title.ifEmpty { album }, artist.takeIf { it.isNotEmpty() }?.let { "by $it" }.orEmpty()).filter { it.isNotEmpty() }.joinToString(" ")
            }
            if (q.isEmpty()) onPlay() else play(q)
        }
    }
}
