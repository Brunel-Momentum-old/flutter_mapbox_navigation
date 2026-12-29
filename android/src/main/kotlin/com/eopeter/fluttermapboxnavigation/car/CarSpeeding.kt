package com.eopeter.fluttermapboxnavigation.car

import kotlin.math.roundToInt

/** The posted limit, in the unit on the sign. */
internal data class SpeedLimit(val value: Int, val metric: Boolean) {
    val kmph: Double get() = if (metric) value.toDouble() else value * KMPH_PER_MPH

    companion object {
        private const val KMPH_PER_MPH = 1.609344

        /** Null where the map has none. Signs in mph go in fives. */
        fun of(kmph: Int?, metric: Boolean): SpeedLimit? {
            if (kmph == null || kmph <= 0) return null
            return SpeedLimit(if (metric) kmph else (kmph / KMPH_PER_MPH / 5).roundToInt() * 5, metric)
        }
    }
}

/**
 * When the driver is over the limit: the sign goes red a little over it,
 * and three high beeps play once when they are well over and stay there.
 * iOS has the same rules in `CarSpeeding.swift`; change them together.
 */
internal class CarSpeeding(var settings: Settings = Settings()) {
    /** The driver's own choices, made on the phone. */
    data class Settings(
        val on: Boolean = true,
        /** In km/h over the limit. GPS is a few out either way. */
        val redOver: Double = 3.0,
        val beep: Boolean = true,
        val beepOver: Double = 10.0,
        /** Well over for this many seconds, before the beep. */
        val beepAfter: Double = 3.0,
        /** Never two beeps closer than this. */
        val beepEvery: Double = 60.0,
    ) {
        companion object {
            fun from(values: Map<*, *>?): Settings {
                val usual = Settings()
                fun number(key: String, otherwise: Double) = (values?.get(key) as? Number)?.toDouble() ?: otherwise
                return Settings(
                    on = values?.get("on") as? Boolean ?: usual.on,
                    redOver = number("redOver", usual.redOver),
                    beep = values?.get("beep") as? Boolean ?: usual.beep,
                    beepOver = number("beepOver", usual.beepOver),
                    beepAfter = number("beepAfter", usual.beepAfter),
                    beepEvery = number("beepEvery", usual.beepEvery),
                )
            }
        }
    }

    var isOver = false
        private set
    private var limit: SpeedLimit? = null
    private var limitDroppedAt: Double? = null
    private var fastSince: Double? = null
    private var warned = false
    private var beepedAt: Double? = null

    /**
     * True when the beep should play. [speed] in metres a second, null when
     * not known; [now] in seconds. While the directions are [talking] it
     * waits for them.
     */
    fun update(speed: Double?, limit: SpeedLimit?, talking: Boolean, now: Double): Boolean {
        if (limit != this.limit) {
            // Not the first one of a trip, which the driver is already in.
            val old = this.limit
            if (old != null && limit != null && limit.value < old.value) limitDroppedAt = now
            this.limit = limit
        }
        if (!settings.on || limit == null || speed == null || speed < 0) {
            isOver = false
            fastSince = null
            return false
        }
        val over = speed * 3.6 - limit.kmph
        isOver = over > if (isOver) 0.0 else settings.redOver
        if (over <= 0) warned = false
        if (!settings.beep || over < settings.beepOver) {
            fastSince = null
            return false
        }
        val since = fastSince ?: now.also { fastSince = it }
        if (warned || talking || now - since < settings.beepAfter) return false
        if (limitDroppedAt?.let { now - it < GRACE } == true) return false
        if (beepedAt?.let { now - it < settings.beepEvery } == true) return false
        warned = true
        beepedAt = now
        return true
    }

    companion object {
        /** The limit has just dropped: time to slow down first. */
        const val GRACE = 8.0
    }
}
