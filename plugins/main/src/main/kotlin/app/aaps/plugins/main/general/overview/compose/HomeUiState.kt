package app.aaps.plugins.main.general.overview.compose

import androidx.compose.runtime.Immutable
import app.aaps.core.compose.theme.AapsTone

/**
 * Presentation state for the redesigned Home (Overview) screen. Pure display data — no View
 * references, no domain objects — mapped from the existing Overview providers in
 * [app.aaps.plugins.main.general.overview.HomeStateBuilder].
 *
 * Status is carried as an [AapsTone] — the *meaning* — not a resolved [androidx.compose.ui.graphics.Color]:
 * the fragment runs outside composition and cannot read the theme, and baking a literal here would
 * pin the screen to one palette. The composable resolves the tone against the live theme. `null`
 * means "nothing to report yet" (no refresh has run), which each call site renders in its own
 * neutral.
 */
@Immutable
data class HomeUiState(
    // Loop
    val loopStateLabel: String = "",
    val loopSubLabel: String = "",         // last calculation age / suspension countdown
    val loopTone: AapsTone? = null,
    val looping: Boolean = false,

    // Hero glucose
    val bg: String = "--",
    val bgTone: AapsTone? = null,
    val bgStale: Boolean = false,
    val units: String = "mmol/L",
    val trendArrow: String = "",           // unicode arrow
    val delta: String = "",
    val timeAgo: String = "",
    val bgTimestamp: Long? = null,         // when the shown reading was taken

    // Eventual (bound to APSResult.eventualBG; blank = hide, e.g. open loop / no run yet)
    val eventualBg: String = "",

    // State line — describes the CURRENT reading only: "1.8 above target" / "In target range"
    val stateLine: String = "",
    val targetRange: String = "",          // e.g. "6.5–7.5 mmol/L"

    // Stat row (absorbed into the hero card)
    val iob: String = "",
    val iobSub: String = "",               // reason IOB is unavailable; blank when calculated
    val cob: String = "",
    val cobSub: String = "",
    val basal: String = "",
    val basalSub: String = "",
    val basalDetail: BasalDetail = BasalDetail(),

    // Supplies strip
    val supplies: List<Supply> = emptyList(),

    // Recent carb entries (last few hours) — shown in the COB-tap "undo carbs" sheet
    val recentCarbs: List<CarbEntry> = emptyList(),

    // Recent insulin doses (last few hours) — shown in the IOB-tap sheet, with the IOB split below.
    val recentInsulin: List<InsulinEntry> = emptyList(),
    val iobBolus: String = "",
    val iobBasal: String = "",

    // Graph range control (hours shown) — mirrors overviewData.rangeToDisplay
    val graphRangeHours: Int = 6,

    // Active temporary target, displayed in the hero and the treatment menu.
    val tempTarget: String? = null,

    val ready: Boolean = false,            // becomes true once first real refresh has run

    // Treatment actions: which primaries sit on the bar, and what the "+" menu holds.
    val actions: HomeActionLayout = HomeActionLayout(),
    val calculatorEnabled: Boolean = true,  // false without a profile: there is nothing to calculate with
    val targetEditable: Boolean = false,    // the target line opens the temporary-target sheet

    // Active notifications (pump unreachable, NS alarms, profile failures...). The legacy overview
    // showed these in a RecyclerView under the graph; nothing displayed them after that hierarchy
    // was hidden, so the hero now counts them in a pill that opens a sheet listing them (HomeAlerts).
    val notifications: List<Alert> = emptyList()
) {

    /** One active notification, already resolved to presentation strings. */
    @Immutable
    data class Alert(
        val id: Int,
        val text: String,
        val time: String,
        val level: Int,          // Notification.URGENT / NORMAL / LOW / INFO / ANNOUNCEMENT
        val buttonText: String
    )


    @Immutable
    data class Supply(
        val label: String,
        val value: String,
        val dotTone: AapsTone,
        // When set (0f..1f) the pill draws a depleting countdown RING instead of a plain dot — used by
        // the sensor to show life remaining at a glance. null = plain dot (cannula/reservoir/battery).
        val fraction: Float? = null
    )

    /**
     * One recent bolus or extended bolus — presentation strings plus the id/timestamp/amount the undo needs.
     *
     * The undo exists because a dose the pump never delivered still lands in the database (a dropped
     * BLE ack is recorded as delivered on purpose, so IOB is over- rather than under-stated). When the
     * pump turns out to have been stopped or empty, this is how that phantom insulin comes back out.
     */
    @Immutable
    data class InsulinEntry(
        val id: Long,
        val time: String,      // "10:32"
        val units: String,     // "1.20 U"
        val kind: String,      // "" for a normal bolus, "SMB" / "Extended · 60 min" otherwise
        val timestamp: Long,   // for the removal confirmation + audit log
        val amount: Double,    // units, for the audit log
        val type: InsulinType = InsulinType.BOLUS,
        /** Extended bolus only: recorded duration in ms, for the audit log. */
        val durationMs: Long = 0L,
        /**
         * False while an extended bolus is still running. Removing its record would not stop the pump
         * but would hide the delivery from IOB, lift the closed-loop block and drop the cancel action.
         */
        val removable: Boolean = true
    )

    enum class InsulinType { BOLUS, EXTENDED }

    /** One recent carb record — presentation strings plus the id/timestamp/amount the undo needs. */
    @Immutable
    data class CarbEntry(
        val id: Long,
        val time: String,      // "10:32"
        val grams: String,     // "20 g"
        val timestamp: Long,   // for the removal confirmation + audit log
        val amount: Int        // grams, for the audit log
    )
}
