package com.camoron.domain.model

/** Whether Camoron Plus, the one-time purchase that keeps every feature after the trial, is owned. */
enum class PlusOwnership {
    NOT_OWNED,

    /** Bought, but the payment hasn't cleared yet (cash or some UPI and bank payments). Not unlocked. */
    PENDING,

    /** Bought and paid: every feature stays open for good. */
    OWNED,
}

/** What the buy button can offer right now. */
sealed interface PlusOffer {
    /** Still asking Google Play. */
    data object Loading : PlusOffer

    /** On sale, at Google Play's price for the buyer's country, ready to show (for example "₹299.00"). */
    data class Available(val price: String) : PlusOffer

    /** Can't be bought just now. */
    data class Unavailable(val reason: Reason) : PlusOffer

    enum class Reason {
        /** No Google Play Store on the phone, or it is blocked or signed out. */
        NO_PLAY_STORE,

        /** Google Play doesn't list Camoron Plus (not set up in Play Console yet, or not for this install). */
        NOT_LISTED,

        /** Google Play couldn't be reached (offline, or a Play error); trying again may work. */
        ERROR,
    }
}

/** How a tap on Buy ended. */
enum class BuyResult {
    BOUGHT,

    /** Bought, but waiting for the payment to clear. */
    PENDING,
    CANCELLED,
    UNAVAILABLE,
    FAILED,
}

/** How a Restore purchase ended. */
enum class RestoreResult {
    OWNED,
    PENDING,
    NOT_OWNED,
    FAILED,
}
