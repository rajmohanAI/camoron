package com.camoron.domain.model

import kotlin.math.max

/**
 * The free trial as it stands at one moment. Every feature is open for [TRIAL_DAYS] days from the
 * first launch; after that only the Free ones are, until Camoron Plus is bought.
 */
data class TrialStatus(
    val startedAtMillis: Long,
    /** Whole days left, counting today; 0 once the trial is over. */
    val daysLeft: Int,
    /** Camoron Plus has been bought, so the trial no longer matters. */
    val purchased: Boolean = false,
) {
    val endsAtMillis: Long get() = startedAtMillis + TRIAL_DAYS * DAY_MILLIS

    val active: Boolean get() = daysLeft > 0

    val entitlement: Entitlement get() = if (purchased || active) Entitlement.Plus else Entitlement.Free

    companion object {
        const val TRIAL_DAYS = 90
        const val DAY_MILLIS = 24L * 60 * 60 * 1000

        fun at(startedAtMillis: Long, nowMillis: Long, purchased: Boolean = false): TrialStatus {
            val left = startedAtMillis + TRIAL_DAYS * DAY_MILLIS - nowMillis
            // Rounded up, so the last few hours still read "1 day left". A clock set back before
            // the start can't stretch the trial beyond its length.
            val days = if (left <= 0) 0 else ((left + DAY_MILLIS - 1) / DAY_MILLIS).toInt().coerceAtMost(TRIAL_DAYS)
            return TrialStatus(startedAtMillis, max(days, 0), purchased)
        }
    }
}
