package com.nodal.app.domain.messaging

/** A send can authorize a new deletion only on the same boot and within both clocks' window. */
internal data class SendTime(val wall: Long, val elapsed: Long, val boot: Int?)

internal object DeletionWindow {
    const val MILLIS = 120_000L

    fun eligible(created: Long, elapsed: Long?, boot: Int?, now: SendTime): Boolean =
        elapsed != null && boot != null && now.boot == boot &&
            created >= 0 && now.wall >= created && now.wall - created < MILLIS &&
            elapsed >= 0 && now.elapsed >= elapsed && now.elapsed - elapsed < MILLIS
}
