package com.nimaga.carlauncher

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.util.Base64
import android.view.KeyEvent
import org.json.JSONObject
import java.io.ByteArrayOutputStream

class MediaListenerService : NotificationListenerService() {

    private var sessionManager: MediaSessionManager? = null
    private var activeController: MediaController? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            pushCurrentState()
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            pushCurrentState()
        }
    }

    private val sessionsListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            updateActiveController(controllers)
        }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        initSessionManager()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        cleanup()
        if (instance === this) {
            instance = null
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cleanup()
        if (instance === this) {
            instance = null
        }
    }

    private fun initSessionManager() {
        try {
            val manager = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            sessionManager = manager
            val component = ComponentName(this, MediaListenerService::class.java)
            manager.addOnActiveSessionsChangedListener(sessionsListener, component, mainHandler)
            updateActiveController(manager.getActiveSessions(component))
        } catch (_: SecurityException) {
            // Notification access not yet granted
        }
    }

    private fun cleanup() {
        try {
            activeController?.unregisterCallback(controllerCallback)
            sessionManager?.removeOnActiveSessionsChangedListener(sessionsListener)
        } catch (_: Exception) {
        }
        activeController = null
    }

    private fun updateActiveController(controllers: List<MediaController>?) {
        activeController?.unregisterCallback(controllerCallback)
        val list = controllers.orEmpty()
        val playing = list.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
        }
        val chosen = playing ?: list.firstOrNull()
        activeController = chosen
        chosen?.registerCallback(controllerCallback, mainHandler)
        pushCurrentState()
    }

    fun getCurrentMediaJson(): String {
        val controller = activeController
        val meta = controller?.metadata
        val state = controller?.playbackState
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: ""
        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: ""
        val isPlaying = state?.state == PlaybackState.STATE_PLAYING
        val pkg = controller?.packageName ?: ""
        val duration = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        val position = state?.position ?: 0L
        val art = extractAlbumArt(meta)

        return JSONObject().apply {
            put("hasSession", controller != null && title.isNotEmpty())
            put("title", title)
            put("artist", artist)
            put("isPlaying", isPlaying)
            put("package", pkg)
            put("appName", resolveAppLabel(pkg))
            put("duration", duration)
            put("position", position)
            put("art", art)
        }.toString()
    }

    private fun extractAlbumArt(meta: MediaMetadata?): String {
        if (meta == null) return ""
        val bitmap = meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: meta.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: meta.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        if (bitmap != null) {
            return encodeBitmapToDataUrl(bitmap)
        }

        val uriStr = meta.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
            ?: meta.getString(MediaMetadata.METADATA_KEY_ART_URI)
            ?: meta.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)
            ?: return ""

        if (uriStr.startsWith("http://") || uriStr.startsWith("https://")) {
            return uriStr
        }

        return try {
            val uri = Uri.parse(uriStr)
            contentResolver.openInputStream(uri)?.use { stream ->
                val decoded = BitmapFactory.decodeStream(stream)
                if (decoded != null) encodeBitmapToDataUrl(decoded) else ""
            } ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun encodeBitmapToDataUrl(source: Bitmap): String {
        return try {
            val maxDim = 128
            val w = source.width
            val h = source.height
            val scaled = if (w > maxDim || h > maxDim) {
                val ratio = minOf(maxDim.toFloat() / w, maxDim.toFloat() / h)
                Bitmap.createScaledBitmap(
                    source,
                    (w * ratio).toInt().coerceAtLeast(1),
                    (h * ratio).toInt().coerceAtLeast(1),
                    true
                )
            } else {
                source
            }
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 75, out)
            val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            "data:image/jpeg;base64,$b64"
        } catch (_: Exception) {
            ""
        }
    }

    private fun resolveAppLabel(pkg: String): String {
        if (pkg.isEmpty()) return "Медиа"
        return when {
            pkg.contains("yandex.music") -> "Яндекс Музыка"
            pkg.contains("spotify") -> "Spotify"
            pkg.contains("bluetooth") || pkg.contains(".bt") -> "BT Audio"
            pkg.contains("youtube") -> "YouTube"
            else -> try {
                val appInfo = packageManager.getApplicationInfo(pkg, 0)
                packageManager.getApplicationLabel(appInfo).toString()
            } catch (_: Exception) {
                pkg
            }
        }
    }

    private fun pushCurrentState() {
        val json = getCurrentMediaJson()
        onMediaChanged?.invoke(json)
    }

    fun playPause() {
        val controller = activeController
        if (controller != null) {
            val isPlaying = controller.playbackState?.state == PlaybackState.STATE_PLAYING
            if (isPlaying) {
                controller.transportControls.pause()
            } else {
                controller.transportControls.play()
            }
        } else {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        }
    }

    fun next() {
        val controller = activeController
        if (controller != null) {
            controller.transportControls.skipToNext()
        } else {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
        }
    }

    fun prev() {
        val controller = activeController
        if (controller != null) {
            controller.transportControls.skipToPrevious()
        } else {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        }
    }

    private fun dispatchMediaKey(keyCode: Int) {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val eventTime = SystemClock.uptimeMillis()
        audioManager.dispatchMediaKeyEvent(
            KeyEvent(eventTime, eventTime, KeyEvent.ACTION_DOWN, keyCode, 0)
        )
        audioManager.dispatchMediaKeyEvent(
            KeyEvent(eventTime, eventTime, KeyEvent.ACTION_UP, keyCode, 0)
        )
    }

    companion object {
        @Volatile
        var instance: MediaListenerService? = null

        @Volatile
        var onMediaChanged: ((String) -> Unit)? = null
    }
}
