package com.mlbd.tv.data

/**
 * AUTO QUALITY ENGINE (v1.2.0) — pure decision core.
 *
 * Two factors decide the tier, exactly per spec:
 *   1. SCREEN resolution (DisplayMetrics / WindowManager) — a 1080p/4K panel
 *      is REQUIRED before the engine ever picks 1080p.
 *   2. REALTIME bandwidth (DefaultBandwidthMeter) — 3.5 Mbps threshold.
 *
 * Rules:
 *   - INITIAL pick: screen < 1080p OR bandwidth < 3.5 Mbps → 720p;
 *     screen ≥ 1080p AND bandwidth ≥ 3.5 Mbps → 1080p.
 *     (Unknown / cold bandwidth counts as below threshold → conservative 720p
 *     start; the dynamic engine upshifts as soon as real samples arrive.)
 *   - MID-PLAY DOWNSHIFT: playing 1080p and bandwidth drops below the
 *     threshold with a 720p rendition available → switch to 720p and seek to
 *     (currentPosition − 1500 ms), WITHOUT closing the player.
 *   - MID-PLAY UPSHIFT: bandwidth recovers (≥ threshold × 1.2 hysteresis) on
 *     a 1080p+ screen with a 1080p rendition available → back to 1080p.
 *   - A user manual lock disables the engine entirely.
 *
 * The switch application (track constraint + seek) lives in
 * PlayerActivity.onPlayerThread — everything here is side-effect free and
 * unit-tested on the JVM.
 */
object AutoQuality {

    /** Spec bandwidth threshold: 3.5 Mbps. */
    const val BANDWIDTH_THRESHOLD_BPS = 3_500_000L

    /** Upshift hysteresis margin (anti flip-flop): 3.5 × 1.2 = 4.2 Mbps. */
    const val UPSCALE_MARGIN = 1.2

    /** Resume position back-off for engine tier switches (≠ the 2s URL-expiry delta). */
    const val TIER_SWITCH_RESUME_BACK_MS = 1_500L

    /** Minimum time between two engine switches (debounce). */
    const val MIN_SWITCH_INTERVAL_MS = 8_000L

    // Screen classes (by the panel's SHORT side, landscape TV panels included)
    const val SCREEN_HD = 1    // < 1080p (720p panels and smaller)
    const val SCREEN_FHD = 2   // exactly 1080p class
    const val SCREEN_UHD = 3   // 4K / 2160p class

    /** Tier names used by the Quality pill: "720p" / "1080p". */
    const val TIER_720 = "720p"
    const val TIER_1080 = "1080p"

    /** Classify a screen: [width]/[height] in real pixels (order irrelevant). */
    fun screenClass(width: Int, height: Int): Int {
        val shortSide = minOf(width.coerceAtLeast(0), height.coerceAtLeast(0))
        return when {
            shortSide >= 2160 -> SCREEN_UHD
            shortSide >= 1080 -> SCREEN_FHD
            else -> SCREEN_HD
        }
    }

    /** True when [screen] can benefit from a 1080p rendition. */
    fun isFhdOrBetter(screen: Int): Boolean = screen >= SCREEN_FHD

    /**
     * Initial tier per spec. [bandwidthBps] ≤ 0 (no sample yet) is treated as
     * below threshold: a cold start always opens 720p, the engine upgrades
     * dynamically once real throughput arrives.
     */
    fun initialTier(screen: Int, bandwidthBps: Long): String = when {
        !isFhdOrBetter(screen) -> TIER_720
        bandwidthBps <= 0 -> TIER_720
        bandwidthBps < BANDWIDTH_THRESHOLD_BPS -> TIER_720
        else -> TIER_1080
    }

    /** One engine decision. [switch]=false means "keep playing". */
    data class Decision(
        val switch: Boolean,
        val target: String?,        // tier to apply when switch=true
        val resumeBackMs: Long,     // seek back-off for the switch (1500 ms)
        val reason: String?         // log-only reason
    )

    /**
     * Evaluate one bandwidth sample against the current state.
     *
     * @param currentTier   the tier the engine currently renders
     * @param screen        screenClass() of the panel
     * @param bandwidthBps  latest DefaultBandwidthMeter estimate
     * @param has720        a ≤720p video rendition is selectable
     * @param has1080       a 1080p video rendition is selectable
     * @param intervalOk    at least MIN_SWITCH_INTERVAL_MS since the last switch
     * @param userLocked    user pinned a tier manually → engine NEVER intervenes
     */
    fun decide(
        currentTier: String,
        screen: Int,
        bandwidthBps: Long,
        has720: Boolean,
        has1080: Boolean,
        intervalOk: Boolean,
        userLocked: Boolean
    ): Decision {
        if (userLocked || !intervalOk) return Decision(false, null, 0L, null)
        return when (currentTier) {
            TIER_1080 -> {
                // Downshift: bandwidth collapsed below the threshold.
                if (bandwidthBps in 1 until BANDWIDTH_THRESHOLD_BPS && has720) {
                    Decision(true, TIER_720, TIER_SWITCH_RESUME_BACK_MS,
                        "bandwidth ${(bandwidthBps / 1_000_000.0).format1()} Mbps < 3.5 Mbps")
                } else Decision(false, null, 0L, null)
            }
            TIER_720 -> {
                // Upshift: recovered bandwidth on a 1080p+ screen (hysteresis).
                val upTarget = (BANDWIDTH_THRESHOLD_BPS * UPSCALE_MARGIN).toLong()
                if (bandwidthBps >= upTarget && isFhdOrBetter(screen) && has1080) {
                    Decision(true, TIER_1080, TIER_SWITCH_RESUME_BACK_MS,
                        "bandwidth ${(bandwidthBps / 1_000_000.0).format1()} Mbps ≥ 4.2 Mbps on 1080p+ screen")
                } else Decision(false, null, 0L, null)
            }
            else -> Decision(false, null, 0L, null)
        }
    }

    /** Pill text: "Auto (1080p)" while the engine drives, plain tier when locked. */
    fun pillText(tier: String, userLocked: Boolean): String =
        if (userLocked) tier else "Auto ($tier)"

    private fun Double.format1(): String = "%.1f".format(this)
}
