package com.shixu.minibrowser

/** API 29 infers IME insets from the visible frame, including transient navigation bars. */
internal fun keyboardInset(visible: Boolean, bottom: Int, legacyBarLimit: Int): Int =
    if (visible && bottom > legacyBarLimit) bottom else 0

/** Track pointer IDs, not indices: either finger can lift first. */
internal class TwoFingerTap(private val slop: Float) {
    private var first = -1
    private var second = -1
    private var x1 = 0f
    private var y1 = 0f
    private var x2 = 0f
    private var y2 = 0f
    private var started = 0L

    fun start(time: Long, id: Int, x: Float, y: Float) {
        started = time
        first = id
        second = -1
        x1 = x
        y1 = y
    }

    fun add(time: Long, id: Int, x: Float, y: Float) {
        if (first < 0 || second >= 0 || time - started > 160) return cancel()
        second = id
        x2 = x
        y2 = y
    }

    fun track(id: Int, x: Float, y: Float) {
        if (first < 0) return
        if (id != first && id != second) return cancel()
        val dx = x - if (id == first) x1 else x2
        val dy = y - if (id == first) y1 else y2
        if (dx * dx + dy * dy > slop * slop) cancel()
    }

    fun finish(time: Long): Boolean {
        val tap = first >= 0 && second >= 0 && time - started in 0L..300L
        cancel()
        return tap
    }

    fun cancel() {
        first = -1
        second = -1
    }
}
