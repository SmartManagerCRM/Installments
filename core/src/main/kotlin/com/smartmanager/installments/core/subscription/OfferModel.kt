package com.smartmanager.installments.core.subscription

/** ISO-8601 billing period as Play reports it ("P7D", "P1W", "P1M", "P3M", "P1Y"). */
data class IsoPeriod(val years: Int = 0, val months: Int = 0, val weeks: Int = 0, val days: Int = 0) {
    /** Whole days for display purposes only (a month is 30 days, a year 365). */
    val approxDays: Int get() = years * 365 + months * 30 + weeks * 7 + days

    companion object {
        private val re = Regex("^P(?:(\\d+)Y)?(?:(\\d+)M)?(?:(\\d+)W)?(?:(\\d+)D)?$")
        fun parse(text: String): IsoPeriod? {
            val m = re.matchEntire(text.trim()) ?: return null
            if (text.trim() == "P") return null
            fun g(i: Int) = m.groupValues[i].ifEmpty { "0" }.toInt()
            return IsoPeriod(g(1), g(2), g(3), g(4))
        }
    }
}

/** One pricing phase of an offer as Google Play describes it (formatted price is already localised by Play: show it verbatim). */
data class OfferPhase(
    val formattedPrice: String,
    val priceMicros: Long,
    val currency: String,
    val period: IsoPeriod,
    /** Number of billing cycles this phase lasts; 0 for the open-ended recurring phase. */
    val cycles: Int,
    val recurring: Boolean,
) {
    val isFree: Boolean get() = priceMicros == 0L
}

data class SubscriptionOffer(
    val productId: String,
    val basePlanId: String,
    val offerId: String?,
    val offerToken: String,
    val phases: List<OfferPhase>,
) {
    /** The free-trial phase, if this offer has one (only offers the customer is eligible for are returned by Play). */
    val trial: OfferPhase? get() = phases.firstOrNull { it.isFree && !it.recurring }
    /** The price the customer pays every period after any trial / introductory phase. */
    val recurring: OfferPhase? get() = phases.lastOrNull { it.recurring } ?: phases.lastOrNull()
}

object OfferSelector {
    /** One offer per base plan (the best one for this customer: free-trial first), shortest billing period first (monthly before annual). */
    fun choosePerPlan(offers: List<SubscriptionOffer>): List<SubscriptionOffer> =
        offers.filter { it.phases.isNotEmpty() && it.recurring != null }
            .groupBy { it.basePlanId }
            .mapNotNull { (_, l) -> choose(l) }
            .sortedBy { it.recurring!!.period.approxDays }

    /** Prefers an offer that starts with a free trial (Play only lists offers the customer is eligible for), else the cheapest-to-start plain base plan. */
    fun choose(offers: List<SubscriptionOffer>): SubscriptionOffer? =
        offers.filter { it.phases.isNotEmpty() && it.recurring != null }
            .sortedWith(compareByDescending<SubscriptionOffer> { it.trial != null }.thenBy { it.phases.first().priceMicros })
            .firstOrNull()
}
