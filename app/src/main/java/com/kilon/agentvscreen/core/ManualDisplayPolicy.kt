package com.kilon.agentvscreen.core

/** Local human creation never needs an AI task or changes its stopped flag. */
internal object ManualDisplayPolicy {
    enum class Decision { REUSE, CREATE, SERVICE_OFF, NOT_CONNECTED }
    fun open(enabled: Boolean, ready: Boolean, liveDisplay: Boolean): Decision = when {
        !enabled -> Decision.SERVICE_OFF
        !ready -> Decision.NOT_CONNECTED
        liveDisplay -> Decision.REUSE
        else -> Decision.CREATE
    }
    fun canOffer(same: Boolean, stopped: Boolean, takeover: Boolean, held: Boolean,
                 running: Boolean, quiet: Boolean): Boolean =
        same && !stopped && !takeover && !held && !running && quiet
    fun mayManage(manual: Boolean, currentGeneration: Boolean, activeAi: Boolean, takeover: Boolean): Boolean =
        manual && currentGeneration && !activeAi && !takeover
    fun showExisting(liveDisplay: Boolean, ownerChanged: Boolean): Boolean = liveDisplay && !ownerChanged
    fun maySwitch(manual: Boolean, owner: String?, takeover: String?): Boolean = manual || (owner != null && owner == takeover)
    fun matchesPicker(expected: Int?, generation: Long, current: Int?, currentGeneration: Long): Boolean =
        expected == current && generation == currentGeneration
}
