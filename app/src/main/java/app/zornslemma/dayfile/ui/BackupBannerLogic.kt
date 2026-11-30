package app.zornslemma.dayfile.ui

import app.zornslemma.dayfile.data.BackupDismissalRecords
import app.zornslemma.dayfile.data.BackupLogEventEntity
import app.zornslemma.dayfile.data.MILLIS_PER_DAY
import java.time.Instant
import java.time.format.DateTimeFormatter

/**
 * Decides what the automated-backup warning banner on the home screen shows, and records what the
 * user dismisses. Pure logic (no Android dependencies), shared by the app and the JVM tests;
 * BackupBannerLogicTest is the behaviour spec, and docs/BACKUP_V2_NOTES.md ("Warning banner") has
 * the full reasoning and the corner-case matrix.
 *
 * The banner shows a section for each problem that currently exists and hasn't been dismissed: the
 * newest automatic backup failed; the backup folder is no longer accessible; or nothing has been
 * attempted for n+2 days ("stalled"). Sections appear in that order, several can show at once, and
 * one Dismiss dismisses the whole banner.
 *
 * Dismissal is "not now", never "never" - each section comes back by its own rule:
 * - failure: a new failed attempt is news again, so the banner re-shows for each one.
 * - grant: dismissed until the location is usable again (a fresh check says so); a later
 *   re-revocation, or a later dead tree, shows fresh.
 * - stalled: comes back a day later if the machinery is still silent - only time fixes that one, so
 *   only time re-arms it.
 */
object BackupBannerLogic {

    /** What the banner should currently show, or [BackupBannerState.Hidden] for no banner. */
    fun evaluate(input: Input): BackupBannerState {
        if (!input.automationConfigured) {
            return BackupBannerState.Hidden
        }

        // A location verdict is only trusted if it is at least as new as the current settings
        // (a config change rewrites automationConfiguredAt). A check that hasn't run yet
        // counts as "no problem" so the banner can't flash before the first check lands.
        val locationUnusable =
            input.locationUsable == false &&
                input.locationCheckedAtMillis != null &&
                (input.automationConfiguredAt == null ||
                    input.locationCheckedAtMillis >= input.automationConfiguredAt)

        val sections = buildList {
            if (
                input.newestLogEvent?.success == false &&
                    input.records.failureEventId != input.newestLogEvent.id
            ) {
                add(
                    Section.Failure(
                        eventId = input.newestLogEvent.id,
                        // The banner shows the row's localized sentence only - the technical
                        // detail stays in the log, which the section's action opens. Null
                        // when the failure came from an unclassified throwable (the log row
                        // carries only its technical detail).
                        error = input.newestLogEvent.message,
                        lastSuccessMillis = input.newestSuccessfulLogEvent?.timestamp,
                    )
                )
            }
            if (locationUnusable && !input.records.grantDismissed) {
                add(Section.Grant)
            }
            // "Stalled" = nothing has been attempted (successfully or not) for n+2 days past
            // the anchor: the newest attempt of either kind, or the moment automation was
            // configured if nothing has ever been attempted. Attempts happening and failing
            // is the failure section's business; a success would end that condition anyway.
            val anchor =
                maxOf(
                    input.newestLogEvent?.timestamp ?: Long.MIN_VALUE,
                    input.automationConfiguredAt ?: Long.MIN_VALUE,
                )
            if (anchor != Long.MIN_VALUE) {
                val graceMillis =
                    (input.intervalDays + GRACE_EXTRA_DAYS).toLong() * input.millisPerDay
                if (
                    input.now > anchor + graceMillis &&
                        !stalledDismissed(input.records, anchor, input)
                ) {
                    add(Section.Stalled(anchorMillis = anchor, intervalDays = input.intervalDays))
                }
            }
        }
        return if (sections.isEmpty()) {
            BackupBannerState.Hidden
        } else {
            BackupBannerState.Banner(sections, locationUnusable = locationUnusable)
        }
    }

    /**
     * The user dismissed the banner: dismiss everything it was showing. The sections carry the
     * identity to record (the failed row's id, the stalled anchor), so what gets recorded is
     * exactly what the user saw.
     */
    fun onDismissed(
        records: BackupDismissalRecords,
        shown: List<Section>,
        nowMillis: Long,
    ): BackupDismissalRecords {
        var out = records
        for (section in shown) {
            out =
                when (section) {
                    is Section.Failure -> out.copy(failureEventId = section.eventId)
                    is Section.Grant -> out.copy(grantDismissed = true)
                    is Section.Stalled ->
                        out.copy(
                            stalledAnchorMillis = section.anchorMillis,
                            stalledDismissedAtMillis = nowMillis,
                        )
                }
        }
        return out
    }

    /**
     * A fresh location check came back usable: forget any old dismissal of the grant section, so a
     * later re-revocation (or a later dead tree) shows the banner fresh. An unusable or not-yet-run
     * check changes nothing.
     */
    fun onLocationVerdict(
        records: BackupDismissalRecords,
        usable: Boolean?,
    ): BackupDismissalRecords =
        if (usable == true && records.grantDismissed) {
            records.copy(grantDismissed = false)
        } else {
            records
        }

    /**
     * A manual "Backup now" success doesn't write a log row, but it does mean the failure the
     * banner was complaining about has been dealt with manually, so dismiss it. We record the id of
     * the row the user saw (there is no new row of our own); a NEW failed attempt later re-shows
     * the banner. Deliberately touches nothing else: a manual backup neither moves the stalled
     * anchor nor proves the grant works for scheduled runs.
     */
    fun onManualBackupSucceeded(
        records: BackupDismissalRecords,
        newestEventId: Long?,
    ): BackupDismissalRecords = records.copy(failureEventId = newestEventId)

    // True while a dismissed stalled section should stay hidden: same anchor, and less than
    // one day (in the current day scale) since the dismissal. A record without a timestamp
    // comes from the pre-redesign build; treat it as not dismissed and re-show the banner -
    // the safe direction, and it re-arms properly on the next dismissal.
    private fun stalledDismissed(
        records: BackupDismissalRecords,
        anchor: Long,
        input: Input,
    ): Boolean =
        records.stalledAnchorMillis == anchor &&
            records.stalledDismissedAtMillis != null &&
            input.now <= records.stalledDismissedAtMillis + input.millisPerDay

    /**
     * Renders a banner state for logcat. The ViewModel logs one line per genuine transition (the
     * pipeline's distinctUntilChanged drops re-evaluations to an equal state, so the minute
     * ticker's no-op ticks produce nothing), annotated with the [Input] snapshot rendered by
     * [inputToLogString]; these lines are the audit trail's "what" layer, and the repository's
     * per-write "Dismissal records (source)" lines are the "why". Deliberately in the same file as
     * the state it renders: it must know the sections' fields, and keeping it there keeps them in
     * sync.
     */
    fun stateToLogString(state: BackupBannerState): String =
        when (state) {
            BackupBannerState.Hidden -> "Hidden"
            is BackupBannerState.Banner ->
                "Banner[" +
                    state.sections.joinToString(", ") { section ->
                        when (section) {
                            is Section.Failure -> "failure#id=${section.eventId}"
                            Section.Grant -> "grant"
                            is Section.Stalled ->
                                "stalled(anchor=${logInstant(section.anchorMillis)})"
                        }
                    } +
                    (if (state.locationUnusable) ", locationUnusable" else "") +
                    "]"
        }

    /**
     * Renders the decision's inputs for logcat - the "why" that rides along with each transition
     * line: when the banner changes, this snapshot says which facts produced the new state, so "why
     * is it showing this?" is answerable from the log line alone. Deliberately next to
     * [stateToLogString] and [Input] for the same keep-in-sync reason.
     */
    fun inputToLogString(input: Input): String =
        "configured=${input.automationConfigured}" +
            " interval=${input.intervalDays}d" +
            " configuredAt=${input.automationConfiguredAt?.let { logInstant(it) } ?: "never"}" +
            " newest=${eventToLogString(input.newestLogEvent)}" +
            " newestSuccess=${eventToLogString(input.newestSuccessfulLogEvent)}" +
            " location=${locationToLogString(input.locationUsable, input.locationCheckedAtMillis)}" +
            " now=${logInstant(input.now)}" +
            (if (input.millisPerDay != MILLIS_PER_DAY) {
                " compressedDay=${input.millisPerDay}ms"
            } else {
                ""
            }) +
            " records=${recordsToLogString(input.records)}"

    // One attempt row: verdict, id, when, and the stored diagnostics (the localized sentence
    // and the technical detail - see "Event log" in the notes), so a failure's cause is
    // readable straight from the audit line. Success rows carry neither and render as "-".
    private fun eventToLogString(event: BackupLogEventEntity?): String =
        if (event == null) {
            "none"
        } else {
            "${if (event.success) "ok" else "fail"}#${event.id}@${logInstant(event.timestamp)}" +
                " \"${event.message ?: "-"}\"" +
                " tech=\"${event.technicalDetail ?: "-"}\""
        }

    private fun locationToLogString(usable: Boolean?, checkedAtMillis: Long?): String =
        when {
            usable == null || checkedAtMillis == null -> "unchecked"
            usable -> "usable@${logInstant(checkedAtMillis)}"
            else -> "unusable@${logInstant(checkedAtMillis)}"
        }

    // The persisted dismissal records, compactly. Rendered field-by-field rather than via
    // the data-class toString so the audit line reads the same way the corner-case matrix
    // names the fields.
    private fun recordsToLogString(records: BackupDismissalRecords): String {
        val parts = buildList {
            records.failureEventId?.let { add("failure=$it") }
            records.stalledAnchorMillis?.let { add("stalledAnchor=${logInstant(it)}") }
            records.stalledDismissedAtMillis?.let { add("stalledDismissedAt=${logInstant(it)}") }
            if (records.grantDismissed) add("grantDismissed")
        }
        return if (parts.isEmpty()) "none" else "{${parts.joinToString(", ")}}"
    }

    private fun logInstant(epochMillis: Long): String =
        DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(epochMillis))

    /**
     * Everything the decision depends on.
     *
     * @param automationConfigured location stored AND interval > 0
     * @param newestSuccessfulLogEvent feeds the failure section's context line only; the stalled
     *   condition deliberately ignores it
     * @param locationUsable the session location check's verdict - the stored location holds a
     *   persisted write grant AND the tree's root document answers a query - or null before the
     *   first check. A verdict older than [automationConfiguredAt] predates the current settings
     *   and is not trusted (see the comment in [evaluate])
     * @param millisPerDay length of a "day": 24h normally, 15 minutes under the dayCompression QA
     *   flag (only HomeViewModel supplies a non-default value; the JVM tests always see the
     *   production scale)
     */
    data class Input(
        val automationConfigured: Boolean,
        val intervalDays: Int,
        val automationConfiguredAt: Long?,
        val newestLogEvent: BackupLogEventEntity?,
        val newestSuccessfulLogEvent: BackupLogEventEntity?,
        val locationUsable: Boolean?,
        val locationCheckedAtMillis: Long?,
        val records: BackupDismissalRecords,
        val now: Long,
        val millisPerDay: Long = MILLIS_PER_DAY,
    )

    sealed interface BackupBannerState {
        data object Hidden : BackupBannerState

        /**
         * The banner is showing these sections, in this order. [locationUnusable] is the session
         * location check's verdict as a fact of the whole frame, not of any one section: it drives
         * the Open Settings action (which the grant section's presence would previously have gated,
         * but which must survive that section's dismissal - see "The failure section and Open
         * Settings" in docs/BACKUP_V2_NOTES.md).
         */
        data class Banner(val sections: List<Section>, val locationUnusable: Boolean) :
            BackupBannerState
    }

    /**
     * One line of the banner. Each variant carries the identity its dismissal needs (the failed
     * row's id, the stalled anchor) alongside its display data.
     */
    sealed interface Section {
        /**
         * [error] is the failed row's localized sentence from the log (resolved at write time; see
         * "Event log" in the notes), or null when the failure came from an unclassified throwable -
         * the section then shows its title alone and the log screen is the only place the technical
         * detail appears. [lastSuccessMillis] is the newest successful automatic attempt, or null
         * if none has ever succeeded.
         */
        data class Failure(val eventId: Long, val error: String?, val lastSuccessMillis: Long?) :
            Section

        /**
         * The stored location is not usable: its persistable grant is gone, or the tree's root
         * document no longer answers a query (renamed/moved/deleted folder, unmounted volume,
         * expired cloud session). The name is the section's established vocabulary ("grant
         * section", docs/BACKUP_V2_NOTES.md) even though the widened verdict covers more than the
         * grant itself.
         */
        data object Grant : Section

        /** [anchorMillis] is the "since" date in the stalled text. */
        data class Stalled(val anchorMillis: Long, val intervalDays: Int) : Section
    }

    // The "+2" slack in the n+2 grace before the stalled section fires.
    private const val GRACE_EXTRA_DAYS = 2
}
