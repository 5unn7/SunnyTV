package com.sunnytv.app

/**
 * Free vs Pro. v1 stub: always free.
 * TODO: wire to Play Billing one-time product "sunnytv_pro".
 */
object ProStatus {
    @Volatile var isPro: Boolean = false

    /** Free sessions end after this many minutes. */
    const val FREE_SESSION_MINUTES = 15L

    /** Longest side of the streamed video. */
    val maxVideoSide: Int get() = if (isPro) 1920 else 1280
}
