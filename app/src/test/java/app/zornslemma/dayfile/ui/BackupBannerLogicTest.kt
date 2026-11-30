package app.zornslemma.dayfile.ui

import app.zornslemma.dayfile.data.BackupDismissalRecords
import app.zornslemma.dayfile.data.BackupLogEventEntity
import app.zornslemma.dayfile.ui.BackupBannerLogic.BackupBannerState
import app.zornslemma.dayfile.ui.BackupBannerLogic.Input
import app.zornslemma.dayfile.ui.BackupBannerLogic.Section
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Test

// Pins the warning banner's behaviour: which sections show and in what order, what a dismissal
// records, when each section comes back (a new failure / the location becoming usable again / a
// day of silence), and the stalled anchor rules. This is the executable version of the corner-case
// matrix in docs/BACKUP_V2_NOTES.md ("Warning banner"); the timelines at the bottom walk the
// main stories end to end.
class BackupBannerLogicTest {

    private val day = TimeUnit.DAYS.toMillis(1)

    private val now = 1_800_000_000_000L

    // A fully healthy configured state: usable location, last attempt a success half an interval
    // ago (so the newest attempt and the newest success are the same row), anchor accordingly,
    // nothing dismissed. Individual tests perturb one field at a time.
    private fun healthyInput(
        intervalDays: Int = 7,
        lastAttemptAgeDays: Long = 1,
        records: BackupDismissalRecords = BackupDismissalRecords(),
    ): Input {
        val lastAttempt = successRow(now - lastAttemptAgeDays * day)
        return Input(
            automationConfigured = true,
            intervalDays = intervalDays,
            automationConfiguredAt = now - (lastAttemptAgeDays + 30) * day,
            newestLogEvent = lastAttempt,
            newestSuccessfulLogEvent = lastAttempt,
            locationUsable = true,
            locationCheckedAtMillis = now,
            records = records,
            now = now,
        )
    }

    // Successes carry no diagnostics (docs/BACKUP_V2_NOTES.md, "Event log"): the row's target
    // is its data and the localized status line says the rest. Not read by the banner either
    // way; pinned here only so the fixtures stay honest to what production rows look like.
    private fun successRow(timestamp: Long) =
        BackupLogEventEntity(id = 1, timestamp = timestamp, success = true, cleanupFailed = false)

    // id 2 to contrast with the success row (id 1): a dismissal of id 2 must hide the
    // section while row 2 is newest, and not hide it once a different row is newest.
    // id 2 to contrast with the success row (id 1): a dismissal of id 2 must hide the
    // section while row 2 is newest, and not hide it once a different row is newest.
    // [id] lets timelines name a genuinely NEW failed attempt (id 3): the re-arm
    // comparison is by row id, so "the same failure again" and "a new failure" are
    // distinguished by nothing else.
    private fun failedRow(timestamp: Long, id: Long = 2) =
        BackupLogEventEntity(
            id = id,
            timestamp = timestamp,
            success = false,
            message = "boom",
            cleanupFailed = false,
        )

    private fun sectionsOf(input: Input): List<Section> =
        when (val state = BackupBannerLogic.evaluate(input)) {
            is BackupBannerState.Banner -> state.sections
            BackupBannerState.Hidden -> emptyList()
        }

    // The Open Settings action is verdict-driven, not section-driven (November 2026 correction
    // of the earlier settled decline, whose "grant-class failures co-show the grant section"
    // premise fails once the grant section itself is dismissed): the action shows whenever the
    // banner shows and the location verdict says unusable, deduplicated with the grant section's
    // own action in the UI. Read the fact off the frame, not the sections list - the whole point
    // is that the sections list alone cannot see it.
    private fun locationUnusableOf(input: Input): Boolean =
        when (val state = BackupBannerLogic.evaluate(input)) {
            is BackupBannerState.Banner -> state.locationUnusable
            BackupBannerState.Hidden -> false
        }

    // --- Projection: single conditions -------------------------------------------------------

    @Test
    fun `healthy configured state hides the banner`() {
        assertEquals(BackupBannerState.Hidden, BackupBannerLogic.evaluate(healthyInput()))
    }

    @Test
    fun `not configured hides the banner regardless of everything else`() {
        val input =
            healthyInput()
                .copy(
                    automationConfigured = false,
                    automationConfiguredAt = null,
                    newestLogEvent = null,
                    locationUsable = false,
                )
        assertEquals(BackupBannerState.Hidden, BackupBannerLogic.evaluate(input))
    }

    @Test
    fun `newest event being a failure shows that failure`() {
        val input =
            healthyInput()
                .copy(
                    newestLogEvent =
                        BackupLogEventEntity(
                            id = 2,
                            timestamp = now - day,
                            success = false,
                            message = "SecurityException",
                            cleanupFailed = false,
                        )
                )
        assertEquals(
            listOf(
                Section.Failure(
                    eventId = 2,
                    error = "SecurityException",
                    lastSuccessMillis = now - day,
                )
            ),
            sectionsOf(input),
        )
    }

    @Test
    fun `failure without a localized sentence shows the section with error null`() {
        // A failure from an unclassified throwable carries only its technical detail (the
        // row's localized message is null): the section still shows - with its title alone -
        // rather than silently dropping the fact, and the log screen holds the detail.
        val input =
            healthyInput()
                .copy(
                    newestLogEvent =
                        BackupLogEventEntity(
                            id = 2,
                            timestamp = now - day,
                            success = false,
                            message = null,
                            technicalDetail = "IOException: simulated",
                            cleanupFailed = false,
                        )
                )
        assertEquals(
            listOf(Section.Failure(eventId = 2, error = null, lastSuccessMillis = now - day)),
            sectionsOf(input),
        )
    }

    @Test
    fun `older failure after newer success does not show`() {
        // The failure condition is about the NEWEST row; a success after a failure ends it.
        val input =
            healthyInput()
                .copy(
                    newestLogEvent =
                        BackupLogEventEntity(
                            id = 2,
                            timestamp = now - day,
                            success = true,
                            cleanupFailed = false,
                        )
                )
        assertEquals(emptyList<Section>(), sectionsOf(input))
    }

    @Test
    fun `stalled section fires only past anchor plus n plus 2 days`() {
        // Anchor = newest attempt, 6 days ago; n = 7 → grace 9 days: not stalled.
        val notYet = healthyInput(lastAttemptAgeDays = 6)
        assertEquals(emptyList<Section>(), sectionsOf(notYet))

        // Just past the boundary: 10 days ago with a 9-day grace is stalled.
        val stalled = healthyInput(lastAttemptAgeDays = 10)
        assertEquals(
            listOf(Section.Stalled(anchorMillis = now - 10 * day, intervalDays = 7)),
            sectionsOf(stalled),
        )
    }

    @Test
    fun `stalled boundary is inclusive at exactly anchor plus grace`() {
        // now > anchor + grace is the rule; exactly AT the boundary is not yet stalled.
        val atBoundary = healthyInput(lastAttemptAgeDays = 9)
        assertEquals(emptyList<Section>(), sectionsOf(atBoundary))
    }

    // --- Projection: the location verdict's freshness ----------------------------------------

    @Test
    fun `a location verdict older than the current settings is not trusted`() {
        // The user re-selected the location at now - 2 days (rewriting the anchor); the newest
        // location verdict is from now - 5 days, when the location was unusable. The stale
        // "unusable" must not flash on return: the re-selection itself could only happen with
        // a usable location, so the banner stays quiet until the next check lands.
        val staleInvalid =
            healthyInput()
                .copy(
                    locationUsable = false,
                    locationCheckedAtMillis = now - 5 * day,
                    automationConfiguredAt = now - 2 * day,
                )
        assertEquals(emptyList<Section>(), sectionsOf(staleInvalid))

        // Same verdict but no config change since: the anchor is 31 days old, the verdict is
        // newer, and the section shows.
        val freshEnough =
            healthyInput().copy(locationUsable = false, locationCheckedAtMillis = now - 5 * day)
        assertEquals(listOf<Section>(Section.Grant), sectionsOf(freshEnough))
    }

    // --- Projection: co-occurring conditions and the fixed order -----------------------------

    @Test
    fun `failure leads grant leads stalled when several hold`() {
        // All three at once: the newest row is a failure older than the n+2 grace, the grant
        // verdict is fresh and invalid. Order is fact (failure), fix (grant), silence
        // (stalled) - priority as display order, never suppression.
        val allThree =
            healthyInput(lastAttemptAgeDays = 10)
                .copy(
                    newestLogEvent = failedRow(now - 10 * day),
                    locationUsable = false,
                    locationCheckedAtMillis = now,
                )
        assertEquals(
            listOf(
                Section.Failure(eventId = 2, error = "boom", lastSuccessMillis = now - 10 * day),
                Section.Grant,
                Section.Stalled(anchorMillis = now - 10 * day, intervalDays = 7),
            ),
            sectionsOf(allThree),
        )
    }

    @Test
    fun `failure and grant co-show with failure first`() {
        // The typical revoked-grant picture: the last attempt failed with the location
        // unavailable. The user sees the fact and the fix together, fact first.
        val both =
            healthyInput(lastAttemptAgeDays = 1)
                .copy(
                    newestLogEvent = failedRow(now - day),
                    locationUsable = false,
                    locationCheckedAtMillis = now,
                )
        assertEquals(
            listOf(
                Section.Failure(eventId = 2, error = "boom", lastSuccessMillis = now - day),
                Section.Grant,
            ),
            sectionsOf(both),
        )
    }

    // --- Projection: dismissal and re-arm, per condition --------------------------------

    @Test
    fun `dismissed failure stays hidden while the same failure is newest`() {
        val input =
            healthyInput()
                .copy(
                    newestLogEvent = failedRow(now - day),
                    records = BackupDismissalRecords(failureEventId = 2),
                )
        assertEquals(emptyList<Section>(), sectionsOf(input))
    }

    @Test
    fun `new failure after dismissal re-shows the section`() {
        // A different failure row is a different failure: the dismissal recorded the OLD
        // row's id, so the new row re-shows the banner by comparison - including after process
        // death.
        val input =
            healthyInput()
                .copy(
                    newestLogEvent = failedRow(now),
                    records = BackupDismissalRecords(failureEventId = 1),
                )
        assertEquals(
            listOf(Section.Failure(eventId = 2, error = "boom", lastSuccessMillis = now - day)),
            sectionsOf(input),
        )
    }

    @Test
    fun `dismissed grant stays hidden while the grant is gone but a failure still speaks`() {
        // The grant section is dismissed, the grant is still broken, and an attempt failed:
        // the grant line stays suppressed (dismiss-until-fixed), the failure line still shows -
        // the actual failure is the more severe fact, and it re-arms per new event. The frame's
        // unusable-location fact survives the section's dismissal, so this shape still carries
        // the Open Settings action (the earlier settled decline assumed this shape could not
        // happen - see "The failure section and Open Settings" in docs/BACKUP_V2_NOTES.md).
        val input =
            healthyInput()
                .copy(
                    newestLogEvent = failedRow(now),
                    locationUsable = false,
                    locationCheckedAtMillis = now,
                    records = BackupDismissalRecords(grantDismissed = true),
                )
        assertEquals(
            listOf(Section.Failure(eventId = 2, error = "boom", lastSuccessMillis = now - day)),
            sectionsOf(input),
        )
        assertEquals(true, locationUnusableOf(input))
    }

    @Test
    fun `open settings fact tracks the verdict, not the sections`() {
        // The fact is the frame's, not any section's. Healthy: no fact. Failure with a usable
        // location (the transient classes, and the post-create SecurityException class whose
        // probe was answered): no fact - View log stays the failure-alone shape's only action.
        assertEquals(false, locationUnusableOf(healthyInput()))
        val failureUsableLocation = healthyInput().copy(newestLogEvent = failedRow(now - day))
        assertEquals(false, locationUnusableOf(failureUsableLocation))

        // Not-yet-run and stale verdicts are treated as "no problem" by the projection and
        // drive the action no more than they drive the grant section.
        val notYetRun =
            healthyInput()
                .copy(
                    newestLogEvent = failedRow(now - day),
                    locationUsable = null,
                    locationCheckedAtMillis = null,
                )
        assertEquals(false, locationUnusableOf(notYetRun))
        val stale =
            healthyInput()
                .copy(
                    newestLogEvent = failedRow(now - day),
                    locationUsable = false,
                    locationCheckedAtMillis = now - 5 * day,
                    automationConfiguredAt = now - 2 * day,
                )
        assertEquals(false, locationUnusableOf(stale))
    }

    @Test
    fun `open settings fact survives the grant section's dismissal with stalled alone`() {
        // Failure and grant both dismissed, silence past the grace, location still unusable:
        // the stalled section shows alone and the frame still carries the fact - the fix is
        // still in Settings, and the menu item is already disabled by the same verdict.
        val input =
            healthyInput(lastAttemptAgeDays = 10)
                .copy(
                    newestLogEvent = failedRow(now - 10 * day),
                    locationUsable = false,
                    locationCheckedAtMillis = now,
                    records = BackupDismissalRecords(failureEventId = 2, grantDismissed = true),
                )
        assertEquals(
            listOf(Section.Stalled(anchorMillis = now - 10 * day, intervalDays = 7)),
            sectionsOf(input),
        )
        assertEquals(true, locationUnusableOf(input))
    }

    @Test
    fun `dismissed stalled section re-shows after one day of continued silence`() {
        // Dismiss means "not now", not "never": dismissed at the anchor, the section hides
        // for one day-scale, then returns while the silence persists.
        val ackAt = now - 6 * 60 * 60 * 1000 // half a day ago
        val silenced =
            healthyInput(lastAttemptAgeDays = 10)
                .copy(
                    records =
                        BackupDismissalRecords(
                            stalledAnchorMillis = now - 10 * day,
                            stalledDismissedAtMillis = ackAt,
                        )
                )
        assertEquals(emptyList<Section>(), sectionsOf(silenced))

        val dueAgain =
            healthyInput(lastAttemptAgeDays = 10)
                .copy(
                    now = now + day,
                    records =
                        BackupDismissalRecords(
                            stalledAnchorMillis = now - 10 * day,
                            stalledDismissedAtMillis = ackAt,
                        ),
                )
        // now + day is one day past the dismissal and 11 days past the anchor: still stalled.
        assertEquals(
            listOf(Section.Stalled(anchorMillis = now - 10 * day, intervalDays = 7)),
            sectionsOf(dueAgain),
        )
    }

    @Test
    fun `stalled dismissal does not survive a moved anchor`() {
        // A new attempt (or a config change) moves the anchor and ends the condition outright;
        // a stale dismissal value can never silence a different anchor.
        val movedAndStillHealthy =
            healthyInput(lastAttemptAgeDays = 4)
                .copy(
                    records =
                        BackupDismissalRecords(
                            stalledAnchorMillis = now - 10 * day,
                            stalledDismissedAtMillis = now - 6 * 60 * 60 * 1000,
                        )
                )
        assertEquals(emptyList<Section>(), sectionsOf(movedAndStillHealthy))

        val movedAndStalled =
            healthyInput(lastAttemptAgeDays = 12)
                .copy(
                    records =
                        BackupDismissalRecords(
                            stalledAnchorMillis = now - 10 * day,
                            stalledDismissedAtMillis = now - 6 * 60 * 60 * 1000,
                        )
                )
        assertEquals(
            listOf(Section.Stalled(anchorMillis = now - 12 * day, intervalDays = 7)),
            sectionsOf(movedAndStalled),
        )
    }

    @Test
    fun `stalled dismissal without a timestamp does not silence`() {
        // Only possible from the pre-timestamp build's records: re-show the true condition
        // once (the safe direction) rather than inherit a silence with no expiry.
        val input =
            healthyInput(lastAttemptAgeDays = 10)
                .copy(records = BackupDismissalRecords(stalledAnchorMillis = now - 10 * day))
        assertEquals(
            listOf(Section.Stalled(anchorMillis = now - 10 * day, intervalDays = 7)),
            sectionsOf(input),
        )
    }

    // --- Projection: anchor semantics ---------------------------------------------------------

    @Test
    fun `anchor uses the newest of log row and configured-at`() {
        // Re-enable after disable: config change 2 days ago, but the last ATTEMPT was 10 days
        // ago under the old (since-disabled) schedule. The anchor is the newer configured-at, so no
        // stalled section yet - the fresh n+2 grace is running.
        val reEnabled =
            healthyInput(lastAttemptAgeDays = 10).copy(automationConfiguredAt = now - 2 * day)
        assertEquals(emptyList<Section>(), sectionsOf(reEnabled))

        // Inverted: an attempt newer than configured-at anchors from the attempt (a normal
        // working system whose anchor write predates the last run).
        val attemptNewer =
            healthyInput(lastAttemptAgeDays = 1).copy(automationConfiguredAt = now - 20 * day)
        assertEquals(emptyList<Section>(), sectionsOf(attemptNewer))
    }

    @Test
    fun `never-attempted anchors the stalled section on configured-at alone`() {
        // Configured 12 days ago with n=7 and not a single attempt ever logged: stalled (12 > 9).
        val neverAttempted =
            healthyInput().copy(automationConfiguredAt = now - 12 * day, newestLogEvent = null)
        assertEquals(
            listOf(Section.Stalled(anchorMillis = now - 12 * day, intervalDays = 7)),
            sectionsOf(neverAttempted),
        )

        // Same but only 8 days since configuration: still within the grace.
        val withinGrace =
            healthyInput().copy(automationConfiguredAt = now - 8 * day, newestLogEvent = null)
        assertEquals(emptyList<Section>(), sectionsOf(withinGrace))
    }

    @Test
    fun `lowering the interval right after configuring does not re-flag the stalled section`() {
        // The config change rewrote configured-at to the change moment; the n+2 grace restarts
        // there even though the last attempt is older than the new n.
        val input =
            healthyInput(lastAttemptAgeDays = 10, intervalDays = 1)
                .copy(automationConfiguredAt = now - day / 2)
        assertEquals(emptyList<Section>(), sectionsOf(input))
    }

    @Test
    fun `a manual success does not clear the stalled section`() {
        // Manual "Backup now" writes no log rows, so the newest event is still the old
        // automatic attempt and the anchor does not move: the stalled section persists.
        // (Pins the notes' "manual-success does not clear the stalled banner" case.)
        val input = healthyInput(lastAttemptAgeDays = 10)
        assertEquals(
            listOf(Section.Stalled(anchorMillis = now - 10 * day, intervalDays = 7)),
            sectionsOf(input),
        )
    }

    @Test
    fun `failed attempts anchor the stalled condition like successes`() {
        // Attempts happening and failing is the failure section's job; the stalled anchor is
        // the newest ATTEMPT (either kind), so a recent failure keeps the stalled section quiet
        // and the failure section speaks instead. (Pinned intent: the machinery invoking at all
        // means it has not stalled.)
        val input =
            healthyInput(lastAttemptAgeDays = 10).copy(newestLogEvent = failedRow(now - day))
        assertEquals(
            listOf(
                Section.Failure(eventId = 2, error = "boom", lastSuccessMillis = now - 10 * day)
            ),
            sectionsOf(input),
        )
    }

    // --- Projection: the failure section's last-success context -------------------------------

    @Test
    fun `failure section carries the newest successful backup as context`() {
        // The newest row is a failure; the newest SUCCESS is the helper's older row. The banner
        // shows the error plus that success's timestamp - display-only context with no
        // dismissal of its own.
        val input = healthyInput(lastAttemptAgeDays = 5).copy(newestLogEvent = failedRow(now - day))
        assertEquals(
            listOf(Section.Failure(eventId = 2, error = "boom", lastSuccessMillis = now - 5 * day)),
            sectionsOf(input),
        )
    }

    @Test
    fun `failure section reports never-succeeded when no success has ever landed`() {
        val input =
            healthyInput().copy(newestLogEvent = failedRow(now), newestSuccessfulLogEvent = null)
        assertEquals(
            listOf(Section.Failure(eventId = 2, error = "boom", lastSuccessMillis = null)),
            sectionsOf(input),
        )
    }

    // --- Transitions: the on* functions (shared with production) ------------------------------

    @Test
    fun `dismiss records exactly what was shown`() {
        // Dismiss-all in one transition: the failed row's id, the grant flag, the stalled
        // anchor paired with the dismissal's wall-clock time.
        val records =
            BackupBannerLogic.onDismissed(
                records = BackupDismissalRecords(),
                shown =
                    listOf(
                        Section.Failure(eventId = 2, error = "boom", lastSuccessMillis = null),
                        Section.Grant,
                        Section.Stalled(anchorMillis = now - 10 * day, intervalDays = 7),
                    ),
                nowMillis = now,
            )
        assertEquals(
            BackupDismissalRecords(
                failureEventId = 2,
                stalledAnchorMillis = now - 10 * day,
                stalledDismissedAtMillis = now,
                grantDismissed = true,
            ),
            records,
        )

        // A subset dismisses only what was shown: sections not on the banner keep their
        // records untouched.
        val partial =
            BackupBannerLogic.onDismissed(
                records =
                    BackupDismissalRecords(
                        failureEventId = 9,
                        stalledAnchorMillis = now - 3 * day,
                        stalledDismissedAtMillis = now - day,
                        grantDismissed = true,
                    ),
                shown = listOf(Section.Grant),
                nowMillis = now,
            )
        assertEquals(
            BackupDismissalRecords(
                failureEventId = 9,
                stalledAnchorMillis = now - 3 * day,
                stalledDismissedAtMillis = now - day,
                grantDismissed = true,
            ),
            partial,
        )
    }

    @Test
    fun `a fresh usable location verdict clears the grant dismissal`() {
        val grantDismissedRecords = BackupDismissalRecords(grantDismissed = true)
        assertEquals(
            BackupDismissalRecords(grantDismissed = false),
            BackupBannerLogic.onLocationVerdict(grantDismissedRecords, usable = true),
        )
        // An unusable or not-yet-run verdict changes nothing.
        assertEquals(
            grantDismissedRecords,
            BackupBannerLogic.onLocationVerdict(grantDismissedRecords, usable = false),
        )
        assertEquals(
            grantDismissedRecords,
            BackupBannerLogic.onLocationVerdict(grantDismissedRecords, usable = null),
        )
    }

    // --- Transitions: the config change (forNewAutomationEpisode) -----------------------------

    @Test
    fun `config change from a location re-selection clears stalled and grant records and preserves the failure record`() {
        val records =
            BackupDismissalRecords(
                failureEventId = 2,
                stalledAnchorMillis = now - day,
                stalledDismissedAtMillis = now,
                grantDismissed = true,
            )
        assertEquals(
            BackupDismissalRecords(failureEventId = 2),
            records.forNewAutomationEpisode(locationChanged = true),
        )
    }

    @Test
    fun `interval-only config change preserves the grant record too`() {
        // The location did not change, so nothing about it is news: the grant record's
        // episode-clear would resurrect a dismissed grant section for the same dead
        // location the user already dismissed (the failure record's defect shape). The
        // section still ends by the usual triggers - a fresh usable verdict, or automation
        // switching off.
        val records =
            BackupDismissalRecords(
                failureEventId = 2,
                stalledAnchorMillis = now - day,
                stalledDismissedAtMillis = now,
                grantDismissed = true,
            )
        assertEquals(
            BackupDismissalRecords(failureEventId = 2, grantDismissed = true),
            records.forNewAutomationEpisode(locationChanged = false),
        )
    }

    @Test
    fun `timeline - dismiss the failure, re-select the location, banner stays quiet until a new failure`() {
        // The November 2026 QA find behind the per-record policy. The user dismissed the
        // failure, then re-selected the location - the fix for the likeliest failure cause
        // (a broken or revoked location). The blanket clear-everything version resurrected
        // the dismissed failure immediately: misleading, because it reported the last
        // failure whose cause had just been fixed, with a stale sentence pointing at the
        // action the user had just completed.
        var input = healthyInput(lastAttemptAgeDays = 1).copy(newestLogEvent = failedRow(now - day))
        assertEquals(
            listOf(Section.Failure(eventId = 2, error = "boom", lastSuccessMillis = now - day)),
            sectionsOf(input),
        )
        var records =
            BackupBannerLogic.onDismissed(input.records, sectionsOf(input), nowMillis = now)
        input = input.copy(records = records)
        assertEquals(emptyList<Section>(), sectionsOf(input))

        // The re-selection: a config change applies forNewAutomationEpisode (stalled and
        // grant records clear - it is a location change - the failure record is preserved)
        // and rewrites the anchor.
        records = records.forNewAutomationEpisode(locationChanged = true)
        input =
            healthyInput(lastAttemptAgeDays = 4)
                .copy(records = records, automationConfiguredAt = now)
        assertEquals(emptyList<Section>(), sectionsOf(input))

        // A genuinely new failed attempt is news again: a new row id against the
        // preserved dismissal of the old one.
        input =
            healthyInput(lastAttemptAgeDays = 1)
                .copy(newestLogEvent = failedRow(now, id = 3), records = records)
        assertEquals(
            listOf(Section.Failure(eventId = 3, error = "boom", lastSuccessMillis = now - day)),
            sectionsOf(input),
        )
    }

    @Test
    fun `a manual success dismisses the newest failure and nothing else`() {
        val records =
            BackupBannerLogic.onManualBackupSucceeded(
                BackupDismissalRecords(
                    stalledAnchorMillis = now - 10 * day,
                    stalledDismissedAtMillis = now - day,
                    grantDismissed = true,
                ),
                newestEventId = 2,
            )
        assertEquals(
            BackupDismissalRecords(
                failureEventId = 2,
                stalledAnchorMillis = now - 10 * day,
                stalledDismissedAtMillis = now - day,
                grantDismissed = true,
            ),
            records,
        )
        // No rows at all (nothing to point at): the failure record clears rather than guessing.
        assertEquals(
            BackupDismissalRecords(failureEventId = null, grantDismissed = true),
            BackupBannerLogic.onManualBackupSucceeded(
                BackupDismissalRecords(failureEventId = 1, grantDismissed = true),
                newestEventId = null,
            ),
        )
    }

    // --- Event sequences: the headline timelines, end to end ----------------------------------

    @Test
    fun `timeline - dismissed stalled section returns the next day and keeps returning`() {
        // The original complaint: machinery silent from configuration, dismissed once, silent
        // forever. The machine's answer: dismiss is "not now", the section returns daily.
        var records = BackupDismissalRecords()
        var input = healthyInput(lastAttemptAgeDays = 10) // stalled: 10 > 9

        val shown = sectionsOf(input)
        assertEquals(
            listOf(Section.Stalled(anchorMillis = now - 10 * day, intervalDays = 7)),
            shown,
        )

        records = BackupBannerLogic.onDismissed(records, shown, nowMillis = now)
        input = input.copy(records = records)
        assertEquals(emptyList<Section>(), sectionsOf(input))

        // Half a day later: still silenced.
        input = input.copy(now = now + day / 2)
        assertEquals(emptyList<Section>(), sectionsOf(input))

        // Exactly one day past the dismissal is still within the day-scale (the grace uses
        // the same strict >); just past it, the section is back - same anchor - and keeps
        // returning until the machinery revives or automation is switched off.
        input = input.copy(now = now + day)
        assertEquals(emptyList<Section>(), sectionsOf(input))
        input = input.copy(now = now + day + 1)
        assertEquals(
            listOf(Section.Stalled(anchorMillis = now - 10 * day, intervalDays = 7)),
            sectionsOf(input),
        )
    }

    @Test
    fun `timeline - revoked grant, failed run, fix, healthy period, re-revocation`() {
        // T2/T3: the grant is revoked, the next run fails, the user dismisses the banner, later
        // re-selects the location (a config change applies forNewAutomationEpisode - stalled
        // and grant records clear, the failure record is preserved - and restarts the grace),
        // backups run healthy, and a much later re-revocation shows the grant section fresh -
        // not suppressed by the long-gone dismissal.
        var records = BackupDismissalRecords()
        // Revoked; fresh check; the next scheduled run failed.
        var input =
            healthyInput(lastAttemptAgeDays = 1)
                .copy(
                    newestLogEvent = failedRow(now - day),
                    locationUsable = false,
                    locationCheckedAtMillis = now,
                )
        assertEquals(
            listOf(
                Section.Failure(eventId = 2, error = "boom", lastSuccessMillis = now - day),
                Section.Grant,
            ),
            sectionsOf(input),
        )
        records = BackupBannerLogic.onDismissed(records, sectionsOf(input), nowMillis = now)
        input = input.copy(records = records)
        assertEquals(emptyList<Section>(), sectionsOf(input))

        // Before any fix, the next scheduled run fails again: the failure section re-shows
        // alone (the grant section stays suppressed by its record) - and the frame still
        // carries the unusable-location fact, so the recovery action survives the dismissal.
        input =
            healthyInput(lastAttemptAgeDays = 1)
                .copy(
                    newestLogEvent = failedRow(now, id = 3),
                    locationUsable = false,
                    locationCheckedAtMillis = now,
                    records = records,
                )
        assertEquals(
            listOf(Section.Failure(eventId = 3, error = "boom", lastSuccessMillis = now - day)),
            sectionsOf(input),
        )
        assertEquals(true, locationUnusableOf(input))
        // Dismissing this failure-alone shape records the failure alone; the grant record
        // is untouched (the grant section was not showing) and the action is not a section.
        records = BackupBannerLogic.onDismissed(records, sectionsOf(input), nowMillis = now)
        assertEquals(BackupDismissalRecords(failureEventId = 3, grantDismissed = true), records)

        // The fix: re-selection is a config change - one atomic write applies
        // forNewAutomationEpisode (stalled and grant records clear - it is a location
        // change; the failure record is preserved - the user saw that failure, and the
        // re-selection was its fix) and moves the anchor.
        records = records.forNewAutomationEpisode(locationChanged = true)
        input =
            healthyInput(lastAttemptAgeDays = 4)
                .copy(records = records, automationConfiguredAt = now)
        assertEquals(emptyList<Section>(), sectionsOf(input))

        // Weeks of healthy runs, then re-revocation: the section shows fresh.
        input =
            healthyInput(lastAttemptAgeDays = 1)
                .copy(
                    records = records,
                    automationConfiguredAt = now - 30 * day,
                    locationUsable = false,
                )
        assertEquals(listOf<Section>(Section.Grant), sectionsOf(input))
    }

    @Test
    fun `timeline - unusable location, dismissed banner, interval change stays quiet, switching off ends it`() {
        // The November 2026 frequency-tile REVIEW (BackupDebugFlags.kt): with automation
        // configured and the location unusable, the tile is now the user's way OUT (it used
        // to be disabled, trapping them with failing attempts and failure notifications).
        // An interval change must not resurrect a dismissed grant section (the location did
        // not change - nothing about it is news), and switching off (n = 0) hides the banner
        // outright.
        var records = BackupDismissalRecords()
        var input =
            healthyInput(lastAttemptAgeDays = 1)
                .copy(
                    newestLogEvent = failedRow(now - day),
                    locationUsable = false,
                    locationCheckedAtMillis = now,
                )
        assertEquals(
            listOf(
                Section.Failure(eventId = 2, error = "boom", lastSuccessMillis = now - day),
                Section.Grant,
            ),
            sectionsOf(input),
        )
        records = BackupBannerLogic.onDismissed(records, sectionsOf(input), nowMillis = now)
        input = input.copy(records = records)
        assertEquals(emptyList<Section>(), sectionsOf(input))

        // The user adjusts the interval instead of fixing the location (the tile is enabled
        // for exactly this). The config change moves the anchor and re-derives the records
        // for a new episode - but it is NOT a location change, so the grant record survives.
        records = records.forNewAutomationEpisode(locationChanged = false)
        // No new attempt has landed yet (the next scheduled run is up to n days away), so
        // the newest row is still the dismissed failure: the banner must stay quiet - the
        // dismissed failure stays dismissed, and the grant section is NOT resurrected by
        // the interval change.
        input =
            healthyInput(lastAttemptAgeDays = 1)
                .copy(
                    intervalDays = 3,
                    newestLogEvent = failedRow(now - day),
                    records = records,
                    automationConfiguredAt = now,
                    locationUsable = false,
                    locationCheckedAtMillis = now,
                )
        assertEquals(emptyList<Section>(), sectionsOf(input))

        // A new failed attempt re-shows the failure alone, as ever; the grant section stays
        // suppressed by its preserved record.
        input =
            healthyInput(intervalDays = 3, lastAttemptAgeDays = 1)
                .copy(
                    newestLogEvent = failedRow(now, id = 3),
                    locationUsable = false,
                    locationCheckedAtMillis = now,
                    records = records,
                )
        assertEquals(
            listOf(Section.Failure(eventId = 3, error = "boom", lastSuccessMillis = now - day)),
            sectionsOf(input),
        )

        // Switching off (n = 0): automation is not configured, the banner hides regardless
        // of records, verdict or log - the work is cancelled and the failure notification
        // cancelled with it (the worker side is pinned elsewhere; the banner's half is the
        // Hidden state).
        input = input.copy(automationConfigured = false, automationConfiguredAt = null)
        assertEquals(BackupBannerState.Hidden, BackupBannerLogic.evaluate(input))
    }

    @Test
    fun `timeline - chronic failure goes truly silent, then the stalled section takes over`() {
        // T4: attempts failing and being dismissed daily, then attempts stop entirely; after
        // n+2 more days the stalled section appears while the dismissed failure stays
        // hidden (no new row came).
        var records = BackupDismissalRecords(failureEventId = 2)
        var input =
            healthyInput(lastAttemptAgeDays = 10)
                .copy(newestLogEvent = failedRow(now - 10 * day), records = records)
        // The failed row is old but still newest AND already dismissed: only the stall
        // condition has anything to say, and 10 days with a 9-day grace is stalled.
        assertEquals(
            listOf(Section.Stalled(anchorMillis = now - 10 * day, intervalDays = 7)),
            sectionsOf(input),
        )
        records = BackupBannerLogic.onDismissed(records, sectionsOf(input), nowMillis = now)
        input = input.copy(records = records, now = now + day / 2)
        assertEquals(emptyList<Section>(), sectionsOf(input))
        input = input.copy(now = now + day + 1)
        assertEquals(
            listOf(Section.Stalled(anchorMillis = now - 10 * day, intervalDays = 7)),
            sectionsOf(input),
        )
    }
}
