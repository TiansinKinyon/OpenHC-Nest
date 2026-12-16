package io.github.gcbond.openhc.bridge

/** Android MotionEvent timestamps use uptime on both sides of the local Binder. */
internal class BridgeTouchGate {
    private var since = 0L
    private var gesture: Long? = null

    fun reset(now: Long) {
        since = now
        gesture = null
    }

    fun accept(down: Long, time: Long, now: Long, start: Boolean, end: Boolean): Boolean {
        if (down < since || time < down || time !in (now - 500)..now) return false
        if (start) gesture = down
        if (gesture != down) return false
        if (end) gesture = null
        return true
    }
}
