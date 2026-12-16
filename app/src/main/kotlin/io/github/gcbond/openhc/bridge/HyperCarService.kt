package io.github.gcbond.openhc.bridge

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.input.MediaKeys
import io.github.gcbond.openhc.wireless.WirelessPhase
import io.github.hypercar.bridge.CarLinkBridge as Wire
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

internal object HyperCarLink {
    @Volatile var window: java.lang.ref.WeakReference<android.app.Activity>? = null
    @Volatile var attached = false
    val state = MutableStateFlow(Status())
    var clusterFrame: ((Bitmap) -> Unit)? = null
    var returnToCar: (() -> Boolean)? = null
    @Volatile var assistantPcm: ((ByteArray, Int, Int, Int, Int) -> Boolean)? = null
    @Volatile var callPcm: ((ByteArray, Int, Int, Int, Int) -> Boolean)? = null

    data class Status(
        val call: Int = 0,
        val recording: Boolean = false,
        val playing: Boolean = false,
        val keysReady: Boolean = false,
        val assistant: Boolean = false,
    )
}

/** Session messages are accepted only from the HyperCar UID and its current reply Binder. */
class HyperCarService : Service() {
    private val main = Handler(Looper.getMainLooper(), ::receive)
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val messenger = Messenger(main)
    private val app get() = application as OpenHcApp
    @Volatile private var peer: Messenger? = null
    private var death: IBinder.DeathRecipient? = null
    private var audioTaken: Boolean? = null
    @Volatile private var linked = false
    private var statusSupported = false
    private var encodingCluster = false
    private var linkGeneration = 0L
    private val touchGate = BridgeTouchGate()
    private var lastTouch: MotionEvent? = null
    private var touchWindow: java.lang.ref.WeakReference<android.app.Activity>? = null

    private fun cancelTouch() {
        val last = lastTouch ?: return
        lastTouch = null
        val activity = touchWindow?.get()
        touchWindow = null
        try {
            last.action = MotionEvent.ACTION_CANCEL
            if (activity != null && !activity.isDestroyed) activity.dispatchTouchEvent(last)
        } finally { last.recycle() }
    }

    private fun resetTouch() {
        touchGate.reset(SystemClock.uptimeMillis())
        cancelTouch()
    }
    @Volatile private var callAudioActive = false
    private val hyperCarUid by lazy {
        runCatching { packageManager.getApplicationInfo(Wire.HYPERCAR, 0).uid }.getOrDefault(-1)
    }

    override fun onCreate() {
        super.onCreate()
        scope.launch {
            combine(app.connection.state, app.wireless.state, HyperCarLink.state) { wired, wireless, status ->
                val connected = wired.phase == Phase.PROJECTING || wireless.phase == WirelessPhase.PROJECTING
                connected to if (connected) status else HyperCarLink.Status()
            }.distinctUntilChanged().collect { (connected, status) ->
                if (peer == null) return@collect
                if (linked != connected) {
                    resetTouch()
                    linked = connected
                    linkGeneration++
                    if (!linked) callAudioActive = false
                    send(Wire.LINK, if (linked) 1 else 0)
                    if (linked) audioTaken?.let(::publishFocus)
                }
                send(Wire.CALL, status.call)
                send(Wire.RECORDING, if (status.recording) 1 else 0)
                sendPlayback(status.playing)
                publishStatus(status)
            }
        }
    }

    override fun onBind(intent: Intent): IBinder = messenger.binder

    private fun receive(msg: Message): Boolean {
        if (hyperCarUid < 0 || msg.sendingUid != hyperCarUid) return true
        val reply = msg.replyTo ?: return true
        if (msg.what == Wire.ATTACH && msg.arg1 == Wire.VERSION) {
            attach(reply, msg.arg2)
            return true
        }
        if (peer?.binder != reply.binder) return true
        when (msg.what) {
            Wire.DETACH -> detach()
            Wire.OPENHC_TOUCH -> {
                @Suppress("DEPRECATION")
                val event = msg.data.getParcelable<MotionEvent>("motion") ?: return true
                try {
                    val activity = HyperCarLink.window?.get()
                    val display = activity?.window?.decorView?.display
                    val start = event.actionMasked == MotionEvent.ACTION_DOWN
                    val end = event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL
                    if (activity == null || display == null || display.displayId != msg.arg1 ||
                        display.name != "hypercar-d1" || !activity.hasWindowFocus() || activity.isFinishing ||
                        (!start && touchWindow?.get() !== activity) ||
                        !touchGate.accept(event.downTime, event.eventTime, SystemClock.uptimeMillis(), start, end)) {
                        cancelTouch()
                        return true
                    }
                    if (start) {
                        cancelTouch()
                        touchWindow = java.lang.ref.WeakReference(activity)
                    }
                    lastTouch?.recycle()
                    lastTouch = if (end) null else MotionEvent.obtainNoHistory(event)
                    if (end) touchWindow = null
                    activity.dispatchTouchEvent(event)
                } finally { event.recycle() }
            }
            Wire.KEY -> if (linked) {
                val callState = HyperCarLink.state.value.call
                val allowed = when (msg.arg1) {
                    0xb0020 -> callState == 2
                    0xb0026 -> callState == 2 || callState == 4
                    else -> true
                }
                if (allowed) hyperCarKey(msg.arg1)?.let(MediaKeys::tapFromProjection)
            }
            Wire.AUDIO_TAKE -> {
                audioTaken = msg.arg1 != 0
                if (linked) publishFocus(msg.arg1 != 0)
            }
            Wire.OPENHC_CALL_AUDIO_ACTIVE -> callAudioActive = linked && msg.arg1 != 0
            Wire.MICROPHONE -> if (linked && msg.arg2 == 0 && msg.arg1 in 8_000..48_000) {
                val pcm = msg.data.getByteArray("pcm")
                val sentAt = msg.data.getLong("sentAtMs", Long.MIN_VALUE)
                val now = SystemClock.elapsedRealtime()
                if (pcm != null && pcm.size in 2..Wire.MAX_PCM && pcm.size % 2 == 0 && sentAt in (now - 500)..now) {
                    if (app.connection.state.value.phase == Phase.PROJECTING) {
                        app.connection.sendProjectionMic(pcm, msg.arg1)
                    } else {
                        app.wirelessIfCreated?.sendProjectionMic(pcm, msg.arg1)
                    }
                }
            }
        }
        return true
    }

    private fun publishFocus(taken: Boolean) {
        if (app.connection.state.value.phase == Phase.PROJECTING) app.connection.projectionFocus(taken)
        else app.wirelessIfCreated?.projectionFocus(taken)
    }

    private fun attach(reply: Messenger, capabilities: Int) {
        detach()
        resetTouch()
        val recipient = IBinder.DeathRecipient { main.post { if (peer?.binder == reply.binder) detach() } }
        if (runCatching { reply.binder.linkToDeath(recipient, 0) }.isFailure) return
        peer = reply
        death = recipient
        statusSupported = capabilities and Wire.CAP_OPENHC_STATUS != 0
        HyperCarLink.attached = true
        if (capabilities and Wire.CAP_OPENHC_ASSISTANT_AUDIO != 0) {
            HyperCarLink.assistantPcm = stream@{ data, offset, length, rate, channels ->
                if (peer !== reply || !linked || rate !in 8_000..48_000 || channels !in 1..2) return@stream false
                sendPcm(reply, Wire.OPENHC_ASSISTANT_PCM, data, offset, length, rate, channels)
            }
        }
        if (capabilities and Wire.CAP_OPENHC_CALL_AUDIO != 0) {
            HyperCarLink.callPcm = stream@{ data, offset, length, rate, channels ->
                if (peer !== reply || !linked || HyperCarLink.state.value.call != 4 ||
                    rate !in 8_000..48_000 || channels !in 1..2) return@stream false
                sendPcm(reply, Wire.OPENHC_CALL_PCM, data, offset, length, rate, channels) && callAudioActive
            }
        }
        HyperCarLink.returnToCar = if (capabilities and Wire.CAP_RETURN_TO_CAR != 0) {
            {
                peer === reply && linked && send(Wire.RETURN_TO_CAR, 0)
            }
        } else null
        HyperCarLink.clusterFrame = { bitmap ->
            if (encodingCluster || peer !== reply || !linked) {
                bitmap.recycle()
            } else {
                encodingCluster = true
                val generation = linkGeneration
                scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    try {
                        val jpeg = withContext(Dispatchers.Default) {
                            ByteArrayOutputStream().use {
                                if (bitmap.compress(Bitmap.CompressFormat.JPEG, 72, it) &&
                                    it.size() in 1..Wire.MAX_ARTWORK) it.toByteArray() else null
                            }
                        }
                        if (jpeg != null && linked && peer === reply && generation == linkGeneration) {
                            send(Wire.CLUSTER_FRAME, 0, Bundle().apply { putByteArray("jpeg", jpeg) })
                        }
                    } finally {
                        encodingCluster = false
                        bitmap.recycle()
                    }
                }
            }
        }
        linked = app.connection.state.value.phase == Phase.PROJECTING ||
            app.wireless.state.value.phase == WirelessPhase.PROJECTING
        send(Wire.READY, Wire.VERSION, Bundle().apply { putBoolean(Wire.OPENHC_TOUCH_READY, true) })
        send(Wire.LINK, if (linked) 1 else 0)
        send(Wire.CALL, if (linked) HyperCarLink.state.value.call else 0)
        send(Wire.RECORDING, if (linked && HyperCarLink.state.value.recording) 1 else 0)
        sendPlayback(linked && HyperCarLink.state.value.playing)
        publishStatus(if (linked) HyperCarLink.state.value else HyperCarLink.Status())
    }

    private fun publishStatus(status: HyperCarLink.Status) {
        if (!statusSupported) return
        val keys = if (status.keysReady) Wire.OPENHC_KEYS_READY else 0
        val assistant = if (status.assistant) Wire.OPENHC_ASSISTANT_ACTIVE else 0
        send(Wire.OPENHC_STATUS, keys or assistant)
    }

    private fun sendPlayback(playing: Boolean) {
        send(Wire.MUSIC, if (playing) 1 else 0, Bundle().apply { putBoolean("playing", playing) })
    }

    private fun sendPcm(client: Messenger, what: Int, data: ByteArray, offset: Int, length: Int, rate: Int, channels: Int): Boolean {
        if (length <= 0 || length % (channels * 2) != 0) return false
        var start = offset
        val end = offset + length
        while (start < end) {
            val next = (start + Wire.MAX_PCM).coerceAtMost(end)
            val message = Message.obtain(null, what, rate, channels)
            message.data = Bundle().apply {
                putByteArray("pcm", data.copyOfRange(start, next))
                putLong("sentAtMs", SystemClock.elapsedRealtime())
            }
            if (runCatching { client.send(message) }.isFailure) return false
            start = next
        }
        return true
    }

    private fun send(what: Int, value: Int, data: Bundle? = null): Boolean {
        val client = peer ?: return false
        val message = Message.obtain(null, what, value, 0).apply { if (data != null) this.data = data }
        val sent = runCatching { client.send(message) }.isSuccess
        if (!sent) detach()
        return sent
    }

    private fun detach() {
        val client = peer ?: return
        resetTouch()
        peer = null
        death?.let { runCatching { client.binder.unlinkToDeath(it, 0) } }
        death = null
        linked = false
        statusSupported = false
        callAudioActive = false
        audioTaken = null
        HyperCarLink.attached = false
        HyperCarLink.clusterFrame = null
        HyperCarLink.returnToCar = null
        HyperCarLink.assistantPcm = null
        HyperCarLink.callPcm = null
    }

    override fun onUnbind(intent: Intent): Boolean {
        detach()
        return false
    }

    override fun onDestroy() {
        detach()
        scope.cancel()
        super.onDestroy()
    }
}

internal fun hyperCarKey(usage: Int): Int? = when (usage) {
    0x30001 -> KeyEvent.KEYCODE_BACK
    0x30002 -> KeyEvent.KEYCODE_DPAD_CENTER
    0x30003, 0x30007 -> KeyEvent.KEYCODE_DPAD_LEFT
    0x30004, 0x30008 -> KeyEvent.KEYCODE_DPAD_RIGHT
    0x30005 -> KeyEvent.KEYCODE_DPAD_UP
    0x30006 -> KeyEvent.KEYCODE_DPAD_DOWN
    0xb0, 0xb9 -> KeyEvent.KEYCODE_MEDIA_PLAY
    0xb1 -> KeyEvent.KEYCODE_MEDIA_PAUSE
    0xb3 -> KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
    0xb4 -> KeyEvent.KEYCODE_MEDIA_REWIND
    0xb5 -> KeyEvent.KEYCODE_MEDIA_NEXT
    0xb6 -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
    0xb7 -> KeyEvent.KEYCODE_MEDIA_STOP
    0xcd -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
    0xb0020 -> KeyEvent.KEYCODE_CALL
    0xb0026 -> KeyEvent.KEYCODE_ENDCALL
    0xcf -> KeyEvent.KEYCODE_VOICE_ASSIST
    else -> null
}
