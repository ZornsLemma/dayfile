[This document is historical and retained only for reference. It was a working spec and scratchpad during the development of the automatic backup functionality for v0.2. The outline of this work has now been folded into SPEC.md and the actual code implementation provides the fine details. This document is not normative.]

# docs/BACKUP_V2_NOTES.md

# Backup expansion (v0.2): implementation notes

This document collects the design decisions and technical subtleties for the v0.2 backup work:
the "Backup now" action, automated backups, the backup event log, the warning banner and failure
notifications. `SPEC.md` ("Additional backup functionality") owns the requirements; this
document records how we intend to implement them, at the level of detail the SPEC deliberately
does not carry.

It is temporary. Once v0.2 is implemented, the durable parts get folded into `SPEC.md` (or an
existing technical note under `docs/`) and this file is deleted, or kept only if it has stayed
worth reading. The long SAF write-path discussion that preceded the current design was
consolidated into "Backup execution" below; the discarded alternatives and their reasons are
summarised there, and the full blow-by-blow lives only in git history.

## Phases

Phase 1: "Backup now" in the home overflow menu, plus the backup-location tile under a new
"Automated backups" Settings section.

Phase 2: WorkManager scheduling, the frequency tile, the event log (and its screen), and the
warning banner. No notifications yet — the banner is the sole failure signal, so it lands here,
not later.

Phase 3: failure notifications and the permission dance around them. The design was settled
before implementation (November 2026) and lives in "Notifications (phase 3)" below; the jottings
that used to live in this paragraph are absorbed or superseded there. Headlines, since they
corrected an earlier draft's wording: the notification is failure-only (stalls and grant
revocation are not detectable while the process is dead, and are not worth detecting),
swipe-to-dismiss with no "Dismiss" button (swiping dismisses only the notification, never the
banner, which has its own dismissal), and the body tap goes to the home screen so the user can
see the banner — the entry clears the back stack to home rather than pushing home on top of it,
so back from home always means "background the app". (November 2026, from the same device
QA: the frequency tile no longer locks automation on when the location is unusable — it
stays enabled for n ≥ 1 so the interval can be set to 0, the only off switch; an
interval-only change also no longer clears the grant dismissal record. Both recorded under
"Settings: Automated backups section" and "Dismissal and re-arm".)

Phase 4: optional auto-delete of old backups

Each phase is releasable on its own. Phase 1's Settings section contains only the location
tile; that interim shape is accepted, and only worth revisiting if phase 1 ever ships
separately.

Status (October 2026): phase 1 is implemented and was verified on a device — grant selection,
the menu item enabling only with a valid grant, a successful backup to the chosen folder,
same-day overwrite, and external revocation (both the disabled menu item and the tile's "not
currently accessible" state). The "Backup now" failure dialog has not been exercised on a
device yet.

Phase 2 status (October 2026): implemented (checklist items 1–4 below) — the worker and
scheduling, the frequency tile, the event log screen and the warning banner, plus debug-only QA
aids (`BackupDebugFlags`: day compression, simulated SAF write failure, never-register,
simulated delete failure) for
the failure/stalled paths — with JVM tests for the banner logic and an instrumented test
for the log DAO. Device QA (checklist item 5) is under way: the grant banner's automatic
re-appearance after revocation and the no-flash re-selection behaviour were verified on an API
36 emulator via App info → Storage & cache → "Clear access". (October 2026, refinement during
that QA: the banner's staleness condition was pinned and renamed "stalled" — see "Warning banner"
— after manual QA showed the anchor-on-attempts semantics left chronic failures with no
"how long since the last good backup" signal; the failure banner gained the last-success
context line to carry that meaning instead.) (Later in October 2026: the dismissal-records
write path was consolidated behind one atomic repository door, removing a snapshot
read-modify-write race — see "The state machine" — and a logcat audit trail was added;
see "Audit trail".)

Phase 2 banner redesign (October 2026, during that same QA — see "Warning banner" for the settled
model): device QA exposed two defects in the one-banner-at-a-time design — a dismissed stalled
banner stayed hidden forever (its re-arm trigger, "the anchor moves", cannot fire while the
machinery is silent: the very state the banner exists to report), and the banner did not appear
promptly when the grace elapsed mid-session (`now` was sampled only when some flow emitted, so
the banner arrived at the next interaction). The redesign, worked through with the maintainer:
one banner frame showing every currently-undismissed condition as a section (fixed order
failure > grant > stalled — priority as display order, not suppression, so dismissing never
morphs the banner into a different-looking one); one Dismiss that dismisses everything shown,
recorded atomically; each section re-arms by whatever can actually end its condition — a new
failure row (event), the location becoming usable again (user action), or a day of continued silence (time,
a daily reminder cadence); the clock became a first-class flow input (a low-frequency ticker)
so threshold crossings are noticed within a tick rather than at the next interaction. The
decision logic is now framed — and documented — as a small state machine: state is the
dismissal record set, transitions are pure functions shared by production and the JVM
tests, and the banner is a projection re-derived from records and facts.

End-of-phase review (November 2026): the banner's two remaining REVIEW comments were settled.
The "location usable" verdict widened from grant-only to grant + tree responsiveness
(`queryBackupTreeDocument`: the root document must answer a query within an arbitrary
2-second budget; an inconclusive probe changes nothing — see "Settings: Automated backups
section"). This closes the dead-target detection gap (renamed/moved/deleted folder, unmounted
volume, expired cloud session), which previously rendered as a title-alone failure banner and
a confidently-wrong "Available" tile; the grant section gained a body fix line, and the
Settings tile now renders "(not currently accessible)" for the class. The failure-section
Open Settings REVIEW was declined on the evidence (see "The failure section and Open
Settings"), and the grant-action REVIEW was settled as keep-navigating-to-Settings (the
precision target rides the phase 3 Settings restructure). Verdict vocabulary renamed
throughout to match the widened meaning (`Input.locationUsable`, `onLocationVerdict`,
`LocationCheck`; the records audit source is now `location-verdict`). The maintainer verified
  on an emulator (November 2026) that a revoked grant shows failure + grant sections with the
row's "…Choose it again in Settings…" sentence on the banner.

End-of-phase device QA (November 2026) then surfaced two further corners, both settled by
evidence:

* **The blanket config-change clear resurrected a dismissed failure.** Dismissing a
  failure+grant banner and then re-selecting the location un-dismissed the failure section
  immediately, with its stale "…Choose it again in Settings…" sentence pointing at the action
  just completed. Traced to `applyAutomationConfigured` clearing all four records, of which
  the failure-record clearing had exactly one observable effect — resurrecting a dismissed
  failure — and no beneficial one. Fixed with the per-record policy
  (`BackupDismissalRecords.forNewAutomationEpisode`, JVM-tested; see "Dismissal and re-arm").
* **Renaming a granted folder away and back does not restore access.** The scheduled run
  failed with a SecurityException against the combined `tree/<id>/document/<id>` URI; the
  AOSP-source chain and the mechanism are recorded under "Grant lifecycle under SAF renames
  and deletes" ("Backup execution"). The app's behaviour throughout was honest: the grant
  section persisting after rename-back was the truth, "Backup now" stayed correctly disabled,
  and re-selection is the only fix. This also resolved what the copy-selection support in the
  log screen is for: the exception's verbatim text is the single most informative artifact
  of such a failure, and it is now selectable (November 2026: `SelectionContainer` around the
  log list; selection state is per-composition, so a selection can vanish when a scrolled-out
  row is recycled).

Side note: Although it complicates the design, we may want to not just allow the user to specify "keep x days" but also some variant on "keep y backups per day (for x days)". If we end up with an implementation where there can be multiple backups per day due to how we choose to use SAF and how a provider uniquifies filenames to avoid overwriting, there could be multiple backups per day. My personal use preference is to not use auto-delete because I value the predictability and fallback pote3ntial of having "infinite" backups and the space used is small, but I could imagine being willing to want the auto-backup to clean up *mutliple* backups per day, even if I want to keep "infinity days". That say, the UI maybe gets faffier (since we need "infinite" days as an option, rather than just "no automatic backup deletion" which we'd likely represent with 0 days) and corner cases (if only in how to explain/present to the user) start to appear, and maybe given in reality I don't expect to be using the "backup now" feature myself this isn't worth worrying about (I would simply not have any automatic backups enabled on my actual personal phone and there would be sufficiently few duplicate filenames i wouldn't care). (November 2026, superseded by the settled phase 4 design: retention is plain time-window semantics — "delete backups older than x days" — under which same-day duplicates simply age out with everything else, so the per-day axis is moot and was not pursued.)

## Where the new state lives

`SettingsRepository` (the `settings` DataStore) holds the user-configurable pieces:

* backup location: the SAF tree URI, as a string, nullable (none selected)
* backup interval in days: int, default 0 (off)
* (phase 3) failure notifications enabled: boolean, default false
* (phase 4) backup retention in days: int, 0 means keep all backups (no automatic deletion)

`AppStateRepository` (the `app_state` DataStore) holds the derived app state:

* automation-configured-at: epoch millis, nullable. Written on every config change that leaves
  automation configured: interval set to n>0, an interval change n→m>0, or the location
  (re)selected while n>0. Deliberately not "first time ever": a user who disables automation for
  a month and re-enables must not inherit a stalled banner from the old anchor. (October 2026: the
  interval-change case was added during phase 2 planning — lowering n must not instantly re-flag
  the stalled banner for a schedule WorkManager is about to honour. UPDATE preserves the old
  `lastEnqueueTime` and `periodCount` and applies the new interval from it — verified in
  `WorkerUpdater.kt`/`WorkSpec.calculateNextRunTime` — so the next run lands within n days of the
  last run, immediately if already overdue. The rewrite restarts the n+2 grace, which that run
  satisfies.)
* banner-dismissal records (failure / stalled / grant), see the warning banner section: failure
  and stalled store what was dismissed (the failed row's id / the anchor value) so re-arming
  is a comparison; stalled additionally stores when (the dismissal's wall-clock time,
  paired atomically with the anchor) to drive the daily re-show cadence; grant is a plain
  boolean cleared by `BackupBannerLogic.onLocationVerdict` when a fresh check finds the location
  usable (November 2026: the verdict widened from "grant valid" to "location usable" — see
  "Settings: Automated backups section" and "Warning banner").

`SystemDatabase` (`system.db` — renamed from `log.db` in phase 4) holds the event log and,
from phase 4, the tracked-backup-files table; see their sections.

The banner logic needs one more value, the last automatic attempt, which is not stored
separately: it is the timestamp of the newest log row. Successes and failures are both logged,
so the most recent successful attempt is queryable too.

## Backup execution

"Backup now" and the scheduled worker run the same code, shaped like the existing
`BackupRestoreHelper`: plain functions taking a `Context`.

The write path is **B: `createDocument` every time** (settled October 2026, replacing the
original scan-reuse-truncate design — the full discussion is in git history). Every backup
attempt requests a fresh document; there is no directory scanning, no reuse, and no deliberate
overwrite or truncation of any existing backup. Steps:

1. VACUUM INTO a temp file in `cacheDir` (unchanged from the manual backup path), so the slow
   and failure-prone step never touches SAF.
2. `DocumentsContract.createDocument(rootDocUri, "application/octet-stream", fileName)` with
   the hard-coded per-day name `dayfile_YYYY_MM_DD.db` — on every attempt, existing files
   notwithstanding. The returned URI is tree-scoped (valid under the persisted grant) and
   designates the document actually created; its real display name may differ from the
   requested one (providers may uniquify).
3. Query the created document's `DISPLAY_NAME` — a best-effort binder call that must never fail
   the backup; fall back to the requested name. This is the **actual** name, recorded in the
   log; the requested name is never assumed to be what was written.
4. `openOutputStream` → copy → close. Plain stream semantics, no atomicity claimed.
5. On any failure after the document exists — including CancellationException — best-effort
   `deleteDocument` of the exact document URI this call created (never a fresh lookup by
   name), then rethrow. If the delete also fails, a truncated or empty corpse may remain. A
   corpse does **not** self-heal under B (the next attempt creates ` (1)` beside it rather than
   reusing the name); phase 4's tracked-backup-files table is its designed removal path, and
   restore's integrity check refuses a corrupt file later regardless. Cleanup treats
   `deleteDocument` returning `false` exactly like a thrown failure: the fact is recorded,
   the reason is not recoverable through the API.

Cancellation semantics (October 2026): the write path contains no suspension points — open and
copy are blocking calls — so a worker cancelled mid-copy completes the copy and the document
stays, which is correct (it is a full backup); the cancellation then surfaces at the worker's
log insert, so that attempt writes no log row at all. The stalled grace tolerates the silence
and the next scheduled run re-attempts. The `CancellationException` catches in the write path
are consequently unreachable today (commented as such in the code): they exist so that a
future refactor introducing a suspension point cannot silently convert a cancellation into a
failure row.

Why B (the tradeoff, settled): on SAF you cannot have both "one file per day" and "never
destroy an existing backup" — one-file-per-day requires truncate-in-place, which *is* the
destruction window. B gives up one-file-per-day and never deliberately destroys: its worst
case on a hypothetical replace-on-create provider equals the old approach's everyday
behaviour, and on the verified providers (all local/USB storage) it never destroys anything.
Duplicate filenames are visible, loud, and bounded by phase 4 retention; the old approach's
failure mode was silent destruction of a valid backup on a millisecond window.

Rejected options (brief; the full discussion is in git history):

* Write to temp then `renameDocument`: SAF has no atomic create-with-content operation, and
  `renameDocument` uniquifies rather than replaces on local storage (verified — see below), so
  it cannot deliver atomic replacement on any provider that matters.
* Scan + reuse + truncate (the pre-B implementation): enforces one file per day, but
  `openOutputStream("wt")` runs before the copy, so a failed same-day re-backup destroys that
  day's earlier backup — deliberate destruction of a valid backup for the sake of a tidy
  folder.
* Client-side uniquify on collision: the most code with the most rarely-exercised logic,
  duplicating what the provider already does on local storage; discarded.
* Timestamped filenames (`dayfile_YYYYMMDD_hhmmss...`): eliminate overwrite entirely but
  degrade the human-readable day name — the catastrophe-recovery story, where the filename is
  the only metadata left — and make "Backup now" spam spam-productive rather than
  spam-harmless. Rejected for product reasons, not impossibility; do not resurrect casually.

Residual risks accepted under B:

* Same-day re-backups accumulate ` (1)`, ` (2)` files until phase 4 retention prunes them.
  Before phase 4, a heavy "Backup now" user's folder grows without bound.
* Local storage uniquifies up to 32 suffixes and then throws `FileNotFoundException`: after 32
  documents for one date, every further backup fails until files are removed by hand. Loud,
  recoverable, and effectively unreachable before phase 4 exists.
* A failed cleanup delete leaves a corpse that keeps the pretty name; the next attempt does
  not heal it. Phase 4's tracked-backup-files table (recorded at create time) is the designed
  removal path;
  restore validation is the backstop meanwhile.
* A failed `DISPLAY_NAME` query after `createDocument` makes the success row (and
  `BackupWriteException`) fall back to the requested name even when the provider uniquified —
  the logged name can then disagree with the file actually in the folder. Diagnostics-only:
  phase 4's tracked-backup-files table keys on the document URI, not the name.
* Third-party/cloud provider behaviour is not standardised: throwing-on-collision and
  replace-on-create classes are conceivable (the provider contract sanctions altering names
  but does not forbid replacement). A throwing provider turns a same-day automated-after-manual
  collision into one spurious failure row; a replace-on-create provider degrades B exactly to
  the old approach's everyday behaviour. Neither justifies client-side workarounds.

Verified SAF facts (October 2026, from the AOSP sources — `FileSystemProvider`,
`FileUtils`, `ExternalStorageProvider`, `DocumentsProvider`, `DocumentsContract`):

* `ExternalStorageProvider` overrides neither `createDocument` nor `renameDocument`; it
  inherits `FileSystemProvider`'s behaviour, stable since the Android 8 refactor (which
  predates this app's minSdk 30), so it applies on every supported version.
* `createDocument` sanitizes the display name, then uniquifies on collision: `name (1).ext`
  through `name (32).ext`, then throws `FileNotFoundException("Failed to create unique file")`.
  The final creation is `File.createNewFile()` — atomic; a race loser fails cleanly rather
  than clobbering the other file.
* With MIME type `application/octet-stream` (the MIME default), `FileUtils.splitFileName`
  keeps the caller's extension, so the target stays `dayfile_YYYY_MM_DD.db` — no surprise
  re-extension.
* `renameDocument` on local storage uniquifies; it does not replace.
* `openOutputStream(uri, "wt")` maps to `O_TRUNC`.
* The `DocumentsProvider` contract says a provider "may alter" the display name "to meet any
  internal constraints, such as avoiding conflicting names" — uniquify is sanctioned;
  replace-on-create is not normatively forbidden by the contract text, which is why the
  replace class stays conceivable (and accepted).
* Null laundering: `DocumentsContract.createDocument` rethrows only `FileNotFoundException`
  and `RuntimeException`s, and swallows everything else to return null; `deleteDocument`
  likewise returns `false` for swallowed failures. So the technical detail
  "createDocument returned null" means "the client-side wrapper observed a failure it did not
  rethrow" — not "the provider refused the name" and not "the destination exists"; the
  underlying cause reaches logcat only (`DocumentsContract` logs it there).

Grant lifecycle under SAF renames and deletes (November 2026, from the AOSP sources —
`FileSystemProvider`, `ExternalStorageProvider`, `DocumentsProvider`,
`UriGrantsManagerService`/`GrantUri` — plus device QA; this resolved the QA observation that
renaming a granted folder away and back does **not** restore access):

* Renaming (or deleting) a document through the SAF path is contractually required to clean
  up grants for the renamed-away identity: `DocumentsProvider.callUnchecked`'s rename branch
  calls `revokeDocumentPermission(oldDocId)` after `renameDocument` returns, which revokes
  `~0` on **both** the bare document URI (`document/<id>`) and the tree URI
  (`tree/<id>`); `FileSystemProvider.renameDocument` additionally fires its own
  `onDocIdDeleted` hook, which `ExternalStorageProvider` implements as another
  `revokeUriPermission(document/<id>, ~0)`.
* `UriGrantsManagerService.revokeUriPermissionLocked` matches grants by **path prefix** and
  revokes with `FLAG_GRANT_PERSISTABLE_URI_PERMISSION` folded into the modes — it
  deliberately kills *persisted* grants, and the removal is written to the system's grant
  store. The persisted grant an `OpenDocumentTree` pick produces is keyed on the bare tree
  URI (a prefix grant — that prefix flag is what authorizes the combined
  `tree/<id>/document/<id>` requests via `checkUriPermissionLocked`'s prefix fallback), so
  the tree-form revoke matches it exactly.
* Consequence: renaming the granted folder away and renaming it back restores the *path* but
  not the *record* — nothing re-grants, so access stays dead until re-selection. Not
  surveillance: it is the rename operation's contract ("any outstanding URI permission
  grants will be updated to point at the new document"), executed as a cleanup at the rename
  API boundary. Renames performed by actors that bypass the SAF rename path (plain FUSE/
  MediaProvider file operations) were not verified and may leave the grant intact — that,
  plus unmounted volumes and expired cloud sessions, is the class the tree-query half of the
  location check exists for; SAF-path renames/deletes are detected by the grant half alone
  (the record vanishes from `getPersistedUriPermissions`).
* The expected failure signature when a scheduled attempt hits a revoked grant at
  `createDocument` (observed on device, November 2026): `java.lang.SecurityException:
  Permission Denial: writing … uri content://…/tree/<id>/document/<id> from pid=… uid=…
  requires android.permission.MANAGE_DOCUMENTS, or grantUriPermission()` — the check runs
  against the combined URI before the provider's own logic; the write path classifies it as
  the "no longer accessible" sentence.

Concurrency: one lock inside `BackupRestoreHelper` serializes every operation in the object —
the manual document backup, the directory backup ("Backup now" and the worker), and restore.
Nothing stops the manual backup from targeting the same directory and filename the automated
path uses, and a backup's VACUUM INTO holding a read on the live database could disrupt
restore's `db.close()` (turning an otherwise successful restore into a restart-demanding
failure); serializing everything removes both by construction instead of pairwise
reasoning. A queued second attempt simply waits (copies are sub-second). A backup queued
behind a successful restore fails against the old closed instance — honest, harmless, and
usually mooted by the imminent app restart; a phase-2 worker firing in that window would
likewise log one failure that the next scheduled run clears. Because all backup paths are
serialized, the shared cache temp file is safe, and the critical sections use plain
`synchronized` (blocking I/O, nothing suspending inside).

The worker opens `MainDatabase` through the usual `getDatabase` singleton; running in a
background process changes nothing.

## Settings: Automated backups section

Four tiles, in order: location, frequency, notifications (phase 3), event log.

**Location tile.** Launches `OpenDocumentTree`; on result, `takePersistableUriPermission`
(read+write) and store the tree URI; release the previous tree's grant
(`releasePersistableUriPermission`) so re-selection does not leak grant slots. Supporting text
shows the location's display name (query the document's `DISPLAY_NAME`; no DocumentFile
dependency needed) or a "none selected" string.

Location usability is checked, not assumed, in two halves (November 2026 — the second half was
added at the phase 2 review, prompted by the banner's unresolved REVIEW about the failure
section having no fix to offer; see "Warning banner"):

* **Grant half:** `getPersistedUriPermissions()` must still list the stored tree URI with write
  permission (`isBackupGrantValid`, pure and JVM-tested). This alone is not the truth: the
  platform's permission record says nothing about whether the tree's target still exists — an
  unmounted volume or an expired cloud session keeps its grant listed while every write
  against it fails, and so (unverified but plausible) does a rename/delete performed by an
  actor that bypasses the SAF rename path. Renames and deletes performed *through* the SAF
  path are the exception — they revoke the grant outright at the moment of the operation
  (November 2026, verified; see "Grant lifecycle under SAF renames and deletes" in "Backup
  execution") — so for those the grant half alone is the whole truth.
* **Responsiveness half:** the tree's root document must answer a query
  (`queryBackupTreeDocument`, the same DISPLAY_NAME query the tile's subtitle always needed —
  one query, two questions, no new I/O on the tile). Three outcomes, and the distinction is
  load-bearing: `Answered` (conclusive usable), `Failed` — the query threw or returned no row
  (conclusive unusable; a dead path typically throws FileNotFoundException here) — and
  `Inconclusive`: no answer within an arbitrary 2-second budget. The budget is enforced by
  cancelling the query's `CancellationSignal` from a timer, not by coroutine cancellation (the
  query is a blocking call with no suspension points), so a signal-honouring provider aborts
  promptly while a signal-ignoring one keeps the IO thread until the call returns — the same
  accepted blocking-I/O exposure as every other direct call in the helper. `Inconclusive`
  changes nothing: the previous verdict and tile state stand, and no dismissal-records write
  happens, so a slow provider cannot turn a good location into a banner nag. The failure of
  the *exotic* provider class this could mis-flag — answers nothing, still accepts writes —
  is not considered real: the OpenDocumentTree picker displays the folder the user picks by
  querying exactly that document, so any pickable location has already answered this query at
  grant time.

The verdict ("location usable" — `LocationCheck` in HomeViewModel, `Input.locationUsable` in
the banner logic) is a binder/provisioning call, so it is made at well-defined moments rather
than per recomposition: the home screen re-verifies on ViewModel creation, when the overflow
menu opens, and on `ON_RESUME` — the home destination entry's `ON_RESUME` fires both when the
app returns from the background and on back-navigation from a child screen (confirmed on
device, October 2026), which covers the realistic revocation path of fiddling in system
settings; there is no broadcast when a persistable grant is revoked, so nothing more automatic
exists without polling. The banner's grant branch and the menu item hang off that one
session-scoped verdict (single combined verdict everywhere: "Backup now" is disabled when the
location is unusable, exactly as it already was for a missing grant — losing the manual
failure dialog as a dead-target diagnostic is accepted, since the banner now explains the
state and manual backups to a dead folder are impossible anyway), and a verdict older than the
current configuration episode (the anchor rewrites on every config change) is not trusted for
the banner, so a just-fixed location does not flash its old warning when the user returns from
Settings. Cost note: for a cloud provider the probe is one small metadata round-trip per
defined moment (per process launch, per foregrounding/back-nav, per menu-open) — the same
order as the tile's pre-existing per-visit query, and it *is* the detection for the
expired-session class. The Settings tile re-verifies on entry, on selection, and on resume —
the resume check earns its place there because the realistic revocation path is the user
fiddling in system settings while backgrounded, and it is the hook phase 3's
notification-permission re-evaluation needs. A stale stored URI is never auto-cleared; the UI
surfaces an "unavailable" state and re-selecting fixes it.

**Frequency tile.** Dependency-disabled only where the tile's function would be void:
disabled while n == 0 AND the location is not usable (November 2026: the predicate widened
with the location verdict — a dead tree disables the tile exactly as a missing grant always
did). With automation already configured (n ≥ 1) the tile stays enabled whatever the
location's state — November 2026 correction, prompted by a REVIEW noted in
`BackupDebugFlags.kt` during phase 3 device QA and settled with the implementation (see
below). Title varies by state:

* `n == 0` + location usable: "Enable automatic backups", subtitle "Automatic backups are
  disabled".
* `n == 0` + location unusable: "Set automatic backup interval", subtitle "Set a backup location first"
  (tile disabled).
* `n >= 1` + location usable: "Back up every day" / "Back up every %d days" (plurals), no
  subtitle.
* `n >= 1` + location unusable: "Back up every day" / "Back up every %d days" (plurals), subtitle
  "Automatic backups will not run without a valid backup location" (tile enabled — the
  subtitle is now a truthful warning, not an excuse).

The old rule — disabled whenever the location is unusable, regardless of n — removed the
user's only way to switch automation off: there is deliberately no "clear location" option,
so interval 0 is the sole off switch, and the realistic entry into the trap is a user
deleting their backup folder (a SAF-path delete revokes the grant outright) and then finding
the switch locked, with failed attempts — and, since phase 3, failure notifications — that
only stop if they grant a folder they no longer want or mute notifications (which also mutes
future real ones, and never silences the banner). The disable rationale ("an interval
without a usable location would only schedule backups destined to fail") only ever justified
blocking the *enabling* direction; with n ≥ 1 the tile's function is stopping and adjusting,
which never needs a working location. In the unusable state with n ≥ 1, setting 0 is the
designed exit: the work is cancelled, the failure notification is cancelled, and the banner
hides at n = 0 as always.

Dialog as for history retention (digits only, 3-digit cap, OK disabled while empty). A second
line under the dialog title reads "0 turns automatic backups off"; this message lives in the
dialog, not on the tile. 0 means off and is the default. No upper bound beyond the 3-digit
field; WorkManager accepts any period of 15 minutes or more. Confirming the dialog with the
same value still counts as a config change: fresh anchor and cleared dismissals, while UPDATE
leaves the actual schedule untouched.

There is deliberately no "clear location" option in v1. Automation is switched off with
interval 0; the stored location and its grant simply persist.

## "Backup now"

Bottom item of the home overflow menu, visible but disabled when no usable location exists
(re-verified on ViewModel creation and when the menu opens; since November 2026 the predicate
is the combined location verdict, so a dead folder disables it exactly as a missing grant
always did). Tap: run the backup, snackbar on
success, AlertDialog on failure, no confirmation steps. Under the B write path a repeated tap
never overwrites the day's earlier backup — it adds another uniquely-named document — so the
SPEC's old "silent same-day overwrite" rationale is retired along with the old write path; a
failed attempt is cleaned up best-effort and, when the cleanup delete also fails, the failure
dialog's technical detail says so.

It writes no log rows: the log is for troubleshooting the automation. On success it records
the newest log row's id as the dismissed failure — harmless when no failure banner is showing,
since the id only matters while the failure condition holds — and it never touches the stalled
or grant dismissal.

## Scheduling

New dependency: `androidx.work:work-runtime-ktx`. No Application class needed; the default
initializer is fine. Use a `CoroutineWorker`.

Unique periodic work (`"automated-backup"`). Enqueued or updated when configuration changes,
cancelled when the interval is set to 0. `ExistingPeriodicWorkPolicy.UPDATE` on updates so the
cadence is not needlessly reset; the worst case of a schedule reset is one immediate extra
backup, which is harmless. Verified against the WorkManager sources (October 2026): UPDATE
preserves the existing `lastEnqueueTime`/`periodCount` and applies the new interval from it, and
a fresh periodic request with no initial delay runs immediately (`periodCount == 0` branch of
`WorkSpec.calculateNextRunTime`), so the first automated backup after enabling is prompt
(superseded November 2026: fresh registrations now carry an anchor delay — see "Schedule
anchoring" below) and a lowered interval runs as soon as the recomputed time is past.

App start **re-asserts** the desired state rather than trusting persistence (October 2026,
replacing the original "nothing enqueued at app start" rule — see below for what prompted the
change): `AutomatedBackupWorker.reconcile` runs at every launch, enqueuing if automation is
configured (interval > 0 AND a stored location — the same predicate the warning banner's
"configured" uses, one definition of "automation should be running") and cancelling otherwise,
with the `neverRegister` QA flag funnelled through the same decision
(`backupReconcileDecision`, JVM-tested). UPDATE is cadence-neutral for an unchanged interval
(preserved `lastEnqueueTime`/`periodCount` recompute the identical next run time), so a normal
relaunch with a live schedule fires no extra run — pinned by device QA; only a genuinely
missing registration is enqueued fresh, and then runs at the next local 03:30 (the November
2026 anchor — see below), which is the right outcome after a divergence. The divergences this
self-heals: a data-only restore onto a fresh device
(DataStore returns with the settings; WorkManager's database does not), a wiped WorkManager
database, and a leftover QA `neverRegister` session (the trigger for the change: a flag-off
relaunch after a flag-on QA session sat there with a legitimate stalled banner and an empty log
until the frequency tile was touched). Deliberately NOT part of the predicate: grant validity —
the semantics that a broken grant still yields a registered, failing, logging job are
preserved. What reconcile does not fix: Doze/OEM *deferral* — it repairs absence, not
lateness; that accepted platform limit stands. Cost: WorkManager's first touch initializes it,
so the call runs on Dispatchers.IO from `MainActivity.onCreate` (the debug flag's cancel had
already paid this cost in debug builds).

### Registration-loss audit (November 2026)

A QA session observed a stall-only warning banner (valid grant, no failure section, empty log)
that could not be reproduced, prompting an audit of every path that could leave automation
configured (interval > 0 AND a location stored — the shared predicate) without a live
registration. Findings:

* The phase 4 combined automation tile is always enabled, so "set the frequency while no
  location exists, then select the location" is reachable — and safe: the interval change
  enqueues unconditionally (the location is not part of the enqueue decision), and the later
  location selection correctly relies on that registration (the worker reads the location at
  execution time). Both orders register the work. This settles the REVIEW in
  `BackupDebugFlags.kt` — the scenario its author suspected and could not reproduce is not a
  bug.
* The off→on toggle (n → 0 → n) cancels, then re-enqueues with UPDATE against a cancelled
  (finished) WorkSpec. Verified on a device with day compression (November 2026, the
  incident's follow-up): the job exists afterwards and runs proceed. The
  UPDATE-on-finished-work corner is therefore not silently lossy at the verified API level.
* `reconcile` repairs absence at every launch. Phase 4 removed the incidental self-heal of
  touching the frequency tile (a same-everything confirm is now a deliberate no-op), so
  reconcile is the only repair — acceptable, because it runs in `MainActivity.onCreate`,
  i.e. always before any user interaction in a session, and the in-session loss paths are the
  reconcile race documented on `reconcile` itself (a millisecond window at app start,
  essentially unreachable by hand) and a DataStore failure between the settings write and the
  enqueue in `commitBackupConfiguration` (which crashes the coroutine — uncaught in
  `viewModelScope.launch` — rather than continuing silently).

Two hardenings were considered against this audit and deliberately declined:

* Calling `enqueueOrUpdate` from `onBackupLocationSelected` when interval > 0 (UPDATE with an
  unchanged interval is cadence-neutral, so it could only repair a missing registration,
  never disturb a live one). Declined: reconcile has always run before any interaction in a
  session, so the only windows it closes are the millisecond reconcile race and a config-time
  enqueue failure — both self-heal at the next launch — and keeping the location-selection
  path free of scheduling decisions (its current, deliberately simple contract) is worth more
  than closing them earlier.
* Reordering `commitBackupConfiguration` to enqueue before `applyAutomationConfigured`.
  Declined after closer analysis: with the current order, a failure between the two writes
  leaves the OLD anchor and no registration, so the stalled banner fires sooner — the visible
  direction; the proposed order would move the anchor first and hide a missing registration
  for a further n+2 days. And any such failure crashes the coroutine anyway, so neither
  ordering is silent.

The incident itself remains unreproduced — and, after the arithmetic below, unexplained. The
useful fact to record is what a compressed stall banner actually asserts. The grace is
(n+2) compressed days from an anchor that every run resets, and the next run is due n
compressed days after that same anchor, so the margin is exactly 2 compressed days
(30 minutes) for any n: a compressed stall says "a scheduled run was more than 30 minutes
late, or no run has happened at all in the window". Ordinary JobScheduler lateness on a
device in active use (seconds to minutes) cannot produce it; neither can host-side window
occlusion of the emulator, which is invisible to the guest.

The deferral explanation (see "Accepted platform limits" below) therefore only works if the
silent window was spent backgrounded on a device that actually idles into Doze — screen off,
stationary, on battery. The incident's environment does not meet that bar per the
maintainer's recollection: an emulator that does not go screen off (and default emulated
power reports charging, which suspends Doze), and 15-minute scheduling has been rock solid
across every other compressed session, foregrounded or not. If the emulator build does blank
the guest screen after the guest's display timeout when unattended, a long-idle emulator
could screen-off — but Doze still needs battery, so the charging default should keep it out.

What remains, honestly: an unobserved registration loss (the audit above found no path), a
worker failing before its log insert (would be persistent across runs and visible in logcat
as WorkManager worker failures, so it should recur and be catchable), or a ≥30-minute
scheduling lateness with no known mechanism. If it recurs, capture before touching anything:
the periodic job's state from `adb shell dumpsys jobscheduler` (does the job exist? when did
it last run, when is its next run?), `adb logcat -s BackupBanner:V AutomatedBackupWorker:V`,
and whether the preceding hour was foregrounded, backgrounded-but-active, or idle — the
banner is only ever *seen* in the foreground, so that last fact is about the silent window,
not the sighting.

### Schedule anchoring (November 2026)

A fresh registration is anchored at the next local 03:30 rather than at the registration
moment. Two facts motivated it:

* **The periodic grid does not drift.** Runs are scheduled on a grid anchored to the
  registration time (`lastEnqueueTime` + interval multiples — the same machinery the October
  2026 UPDATE verification established), and a run landing late does not shift the grid: the
  next expected run is back on it. Confirmed on a real device — 23:11, 23:08, 23:04, 23:09
  across four days, including a run *earlier* than its predecessor, which cumulative drift
  cannot produce. This refutes an earlier worry (recorded as a REVIEW in BackupDebugFlags.kt,
  now resolved) that 24h-plus-jitter intervals would creep around the clock.
* **The one real wart is a midnight-adjacent anchor plus run lateness.** A 23:55 anchor
  straddles midnight on some nights and not others, so the per-date backup filenames (derived
  from the run's local calendar date) show skipped dates and ` (1)` duplicates even for a user
  who never touches "Backup now". The same shape afflicts any evening anchor — lateness at
  night is the largest, and it is exactly midnight it can cross.

Anchoring at 03:30 fixes both halves of the wart at once: the target plus any plausible
lateness stays inside one calendar date (a run delayed hours at 03:30 lands at 05:00 or 09:00,
same date), and DST was considered and dismissed — transitions land in the 01:00–03:00 local
band everywhere, 03:30 sits outside the common DST gap (02:00–03:00), and a ±1h shift left by
the elapsed-time grid still cannot flip a calendar date. A midday anchor would also have been
date-stable, but the early-morning target keeps the backups out of the user's active hours and
matches the shape of the day-roll boundary the names follow.

Consequences and details:

* The first automated backup after enabling can be up to ~24h away (typically that night's
  03:30), deliberately replacing the earlier "prompt first run" behaviour — the KDoc claim is
  amended, not quietly contradicted.
* The delay is computed by `initialDelayMillisToNextAnchor` (pure, JVM-tested); an enable
  landing exactly on the target anchors immediately. Under the `dayCompression` QA aid the
  delay is zero and fresh registrations run immediately — compressed sessions generate
  filenames every 15 minutes and ` (n)` suffixes there are expected distortion, not a bug.
* The delay is set on every enqueue: UPDATE with an unchanged interval preserves the existing
  anchor and ignores the new delay, so app-start reconciles and no-op config changes never
  re-anchor. Not verified: whether UPDATE honours a new initial delay when the interval
  *changes* (the documented preservation guarantee is scoped to unchanged periodicity); if
  not, a changed interval keeps the previous anchor — acceptable, and deliberate either way.
* The anchor is deliberately not coupled to the "Day starts at" setting: backup filenames use
  the system calendar date regardless of that setting, and coupling would reintroduce the
  midnight problem for a user who sets it to 00:00. If that setting is at its 4am default the
  anchor lands just before the data-day rolls over; this is a naming coincidence, not a
  dependency.

The worker reads interval and location at execution time (`first()` on the settings flows), so
config changes apply to the next run with no extra wiring. It performs the backup, writes the
log row, and (phase 3) posts the failure notification if enabled and permitted. Log and
notification failures must never fail the backup itself: both are best-effort.

Accepted platform limits, to be stated in SPEC: force-stopping the app suspends scheduled work
until the app is next launched; Doze and aggressive OEM battery management can defer runs. At
n-day granularity this is acceptable. (November 2026, from the registration-loss audit above:
under the dayCompression QA aid the grace compresses to (n+2) × 15 minutes, so this limit
could in principle surface as false stalls — but only if the silent window is spent
backgrounded on a device that actually idles into Doze (screen off, stationary, on battery).
The November 2026 QA environment does not meet that bar: an emulator kept screen-on per the
maintainer, host window occlusion invisible to the guest, default emulated charging
suspending Doze — and 15-minute scheduling has been reliable across every compressed session.
The margin arithmetic in the audit section (a compressed stall asserts a run ≥30 minutes
late or a run-free window) shows ordinary lateness cannot trip the compressed banner at all,
so this limit is recorded as the theoretical false-stall route in compressed QA, not as the
explanation for the incident recorded there.)

## Event log

`LogDatabase`, `log.db` (renamed `SystemDatabase`/`system.db` in phase 4 — see the phase 4
section) — a separate tiny Room database (one table at the time, schema exported), not a
second entity in `HistoryDatabase`. Adding to `HistoryDatabase` would have forced the project's
first Room migration (1→2) and would mix the undo safety net with operational telemetry. Three
small databases is slightly unusual, but each has a distinct purpose and lifetime, and the cost
is about fifty boring lines following the established `HistoryDatabase` pattern.

The database name was generic on purpose: a Room database's file name is fixed at build time
and renaming later means a copy-on-open shim, so the container got a name chosen to be
changeable later — which is what phase 4 then exercised, renaming it to `system.db` while
nothing had shipped. The backup specificity lives in the table name (`backup_log_event`) and
the entity/DAO names.

Rows: id, timestamp (epoch millis), success (a boolean — there are exactly two kinds, so a
separate kind column never earned its keep), directory_uri and file_name (the attempt's
target, recorded on every row), and — failures only — three diagnostic columns:
message, technical_detail and cleanup_failed (the first two null for successes;
cleanup_failed a plain false there).

* `file_name` records the **actual** display name of the document written (queried from the
  URI `createDocument` returned), not the name we requested — under the B write path the
  provider may uniquify, so the requested name cannot be assumed. When `createDocument`
  itself failed, no document exists and no actual name is knowable; the row then carries the
  requested name, which is the only true identity the attempt had.
* `cleanup_failed` (a non-null boolean, failures only): true when the attempt created a
  document, then failed, and the best-effort delete of that document also failed — i.e. a
  corpse was left in the backup folder. False on success rows and create-failed rows
  (nothing to clean up); it is display data for the log screen's diagnostics, never a
  state-machine input. Deliberately not nullable: after the B write path the code always
  knows whether cleanup ran, so a "we don't know" state never exists — and the entity takes
  no default for it, because false is not absence but an assertion about the folder's state,
  so every caller states it explicitly.
* `message` is the failure's user-facing status sentence, a UserVisibleException's resId
  resolved to the then-current locale at write time. `technical_detail` is the specific fact
  beneath it: the UserVisibleException's technicalDetail — usually an exception's verbatim
  text or a short factual fragment, and class + message for unclassified throwables. Verbatim
  framework text stays verbatim; a manufactured fragment the user can act on may be localized,
  while a no-information breadcrumb stays English for support. The two columns exist so the
  banner can show the localized sentence only, deferring the technical detail to the log screen
  the banner's action opens, while dialogs on logless paths (manual "Backup now", Settings
  backup/restore) show the technical detail themselves. Resource IDs are deliberately not
  stored: aapt2 renumbers them at build time, and the log is meant to outlive many app
  updates.

The target is row data, not message material (October 2026, resolving the worker's REVIEW about
the hardcoded-English "wrote …" success line — the verb was redundant with the localized status
line, so successes carry no message at all and the target became explicit data instead).
Failures need the target for provider correlation — exceptions rarely name the SAF directory —
and successes to tie the row to the file in the folder. The filename is deliberately not
treated as derivable from the row: the timestamp is taken after the copy while the filename is
derived before it (a run crossing midnight disagrees with its own file's name), and a future
user-configurable filename template (SPEC already allows for one) would make it
configuration-dependent the way the directory already is.

Content policy: automatic attempts only, one row per attempt, success or failure. Manual
backups never log. **Stall detections are deliberately not logged**: the log's contract is one
row per automatic attempt; a stall is a projection (now vs anchor), not an event the backup
machinery emits. A stall row would either move the anchor (defeating the condition it reports)
or require a kind column the design deliberately rejected, and it would be written only when
the app is foregrounded, making the log's timeline depend on app usage rather than on the
automation. Unbounded — no auto-truncation, no cap. WorkManager normally runs at most
one attempt per period, but that is not a hard guarantee (period-boundary runs, schedule
updates), and a cap that could clip exactly the unexpected sequence this log exists to record
is the wrong trade. Unbounded costs Room nothing; at roughly one row per day, ten years is a
few thousand rows a LazyColumn will not notice. A user-facing "clear log" option may come
later, or never.

Row display (settled October 2026; two-column split same month): timestamp, the localized
status line, the target as one
line — "directory · filename" — then the localized sentence and the technical detail when
present (one line each; the detail is the second). The status strings take no
parameters: the target lives on its own line rather than being interpolated into "Automatic
backup succeeded", so no English exception text ever ends up inside a localized sentence and
the directory/filename pair stays on one structural level. The directory renders as the tree
document id with a literal "primary:" prefix stripped (so local folders read like the
Settings tile), raw URI as fallback — display-only shaping; the stored value stays the raw
tree URI. Rows repeat the directory on every row by design: self-contained rows beat eliding
repeats, which would need stateful rendering in a keyed LazyColumn and break the "readable
without context" property. A `cleanup_failed` failure row additionally renders a short
localized diagnostics line ("A partially written file could not be removed" — final wording at
implementation).

Live-update subtlety (found during device QA, October 2026): the log screen DOES update live
when a new row lands — but because `items()` keys the list by row id, LazyColumn's prepend
anchoring keeps the first visible item pinned at the top of the viewport, so a new row lands
just off-screen *above* whenever the list is long enough to scroll (a short list that fits one
screen has no anchor to preserve and shows arrivals immediately — which is why early QA saw
"live" updates and a long-list QA session saw rows "sneak in"). Deliberate resolution: no
auto-scroll (the arrival is rare and a yank mid-read is worse than a hidden row); a
scroll-to-top FAB appears whenever any content is above the viewport —
`firstVisibleItemIndex > 0 || firstVisibleItemScrollOffset > 0` — which both signals "new
content above" to a parked user and gives the standard way back to the top of an unbounded
log.

## Warning banner

Placement: directly under the TopAppBar, above the date toolbar, home screen only.
DataStore-derived, so it survives the 10-minute reset naturally.

Shows only when automation is configured (location stored AND interval > 0). At n = 0 the whole
banner is hidden, deliberately: with the worker cancelled (and execution-time-guarded) no new
log rows arrive, so a failure section there would be a frozen report whose re-arm trigger — a
new failed attempt — can never fire, a permanent nag about a feature the user just switched
off. Grant state at n = 0 is already covered twice (the disabled menu item; the tile's
subtitle), and manual failures surface as dialogs, not the banner. **One banner
frame, several sections** (October 2026 redesign; the pre-redesign design showed one condition
at a time behind a display priority, which made dismissal morph the banner into a
different-looking one — a shell game). The sections, always in this fixed order — fact before
fix before silence —:

1. **Failure** — "Last automatic backup failed": the newest automatic log row is a failure and
   is not the dismissed one. Shows that row's localized sentence as secondary text when the
   row has one (resolved at write time; rows from unclassified throwables carry none and the
   section then shows its title alone) — never the technical detail, which the user reaches
   via the section's log-screen action instead; the banner keeps the techy detail off it
   because the log is the detail's home and is one tap away — plus a
   display-only context line reporting the newest successful automatic attempt ("Last
   successful automatic backup: \<date\>", or "No successful automatic backup yet" when none
   has ever succeeded). The context line is date-only — at most one automatic attempt happens
   per day, exact attempt times live one tap away in the log, and it matches the stalled
   section's "since" date. The context line has no dismissal of its own: it re-appears with
   every re-armed failure section. It counts automatic successes only — manual "Backup now"
   runs write no log row and the wording says "automatic" so the line stays technically
   correct for a user who has been compensating by hand. Action opens the log screen.
2. **Grant** — "Backup folder is not accessible": the stored location is not usable — its
   persistable grant is gone (which a SAF-path rename or delete of the folder causes outright;
   see the verified chain in "Backup execution"), or the tree's root document no longer
   answers a query (unmounted volume, expired cloud session, non-SAF renames) — per the
   session-scoped two-half check (see "Settings: Automated backups section"). A body line in
   the stalled-hint style states the fix: "Choose the backup folder again in Settings, under
   Automated backups." (November 2026; the section was title-only before this line — the
   pre-existing claim that its "wording points at re-selecting the location" was aspirational
   until then.) Action navigates to Settings — settled November 2026, not the SAF re-selection
   launched directly: the selection pipeline (persistable-grant take/release, config-change
   records) lives in SettingsViewModel, and a cold system picker from a banner offers no
   context for a rare case; a more precise target rides the phase 3 Settings restructure
   (below, "Follow-up ideas"). This catches revocation and dead-target cases early; it does
   not catch a tree that answers but refuses writes (the rare post-create SecurityException
   class — expired cloud session at open time), which surfaces as a logged failure carrying
   the "no longer accessible" sentence on the next attempt.
3. **Stalled** — "Automatic backups may have stopped": the machinery has gone silent — no
   automatic attempt of either kind logged for n+2 days: now > anchor + (n+2) days, where
   anchor = max(newest log row's timestamp, configured-at). The anchor is deliberately the
   newest attempt (either kind), not the newest success: attempts happening and failing is the
   failure section's job, and anchoring on success would re-raise the section under an
   dismissed failure — the "last good backup is too old" meaning lives on the failure
   section's context line instead. Action opens the log screen.

When several conditions hold at once, all their sections show (typically failure + grant:
the revoked grant is why the write failed — the user sees the fact and the fix together).
Priority is display order only; it never suppresses a section (a dismissed banner re-shows
later as a re-armed *subset*, never as a different banner).

### The failure section and Open Settings (settled November 2026; corrected the same month)

The banner's failure branch carried a REVIEW asking whether it should also offer Open
Settings. Declined, on evidence gathered while resolving it:

* The transient classes (the coarse "An error occurred while backing up." sentence: out of
  space, provider hiccup, mid-write IO) have nothing for Settings to fix — and they
  self-heal: the next successful attempt unseats the failure condition automatically, so the
  banner shape that would carry the not-actually-useful button is exactly the shape that
  disappears on its own.
* Grant-class failures co-show the grant section (the same session-scoped verdict feeds both
  branches), which already carries the Open Settings action.
* The dead-target class — the case behind the earlier "leaning yes" note — turned out to be
  badly served by the button: before the widened verdict, `isBackupGrantValid` passed for a
  dead path and the Settings tile rendered confidently wrong ("Available" with the fallback
  name), so "Open Settings" would have landed the user somewhere that looks healthy. The
  honest fix was the widened "location usable" verdict, which makes dead-target failures show
  the grant section — fix line and action included — instead. What remains failure-alone is
  the transient classes plus the rare post-create SecurityException class, whose row sentence
  already points at Settings.

The residual duplication is accepted: in the failure+grant shape where the failed row is a
SecurityException row, the banner shows the row's sentence ("…Choose it again in Settings,
under Automated backups.") and, one section below, the grant section's body line saying the
same thing. Rare shape, honest duplication; the alternative (suppressing one based on what
else is showing) would make section content depend on its neighbours — a small version of the
dismissal-morphs-the-banner defect the October redesign removed.

**The correction (November 2026, found in device QA).** The second bullet's premise —
grant-class failures co-show the grant section — is falsified by a shape the corner-case
matrix already pins: once the grant section has been *dismissed*, its record suppresses it
(dismiss-until-fixed) and each new failed attempt re-shows the failure section **alone** —
for a grant-class failure, with only View log as an action. The decline had reasoned from
the section's presence, but the section's own dismissal semantics remove it. The fix is not
to re-open the failure-section question but to reseat it: the Open Settings action is driven
by the **location verdict itself** — a fact of the whole frame, not of any section — so it
shows whenever the banner is up and the verdict says unusable, deduplicated with the grant
section's action (the section can only show while the verdict is unusable, so the two
conditions coincide whenever the section is present). This leaves the decline's analysis
intact for every shape it actually reasoned about: the transient classes and the
post-create SecurityException class both have a *usable* verdict (the probe answered), so
their failure-alone shape keeps View log as its only action; the verdict-driven fact changes
only the dismissed-grant shapes — failure-alone and the rarer stalled-alone (failure and
grant both dismissed, silence past the grace), where Settings is the truthful destination
("Backup now" is already disabled and the Settings tile already renders "(not currently
accessible)" off the same verdict). The fact rides the projection's `Banner` frame as
`locationUnusable`; dismissal touches nothing (the action is not a section), and the
stale/absent-verdict semantics are exactly the grant section's (a not-yet-run or
not-trusted check drives no action).

### The banner frame

Rendered as one card on the `errorContainer` background with `onErrorContainer` text
(October 2026 redesign: the earlier columnar layout — buttons to the right of the text —
squeezed every line of the long section copy into half the card width): the text spans the
full width; the dismiss is a close icon floated over the banner's top right corner, centred
on the first section's title line — only that first title is inset horizontally, so it
cannot wrap beneath the icon. It is
labelled by the localized Dismiss string and dismisses everything currently showing. The
deduplicated actions sit on a trailing row below the text, right-aligned, ordered
log-then-settings when both show — matching the banner's own reading order and trailing
the emphasized (recovery) action, per convention.

### The state machine

Framed (and deliberately named as such after the maintainer and implementer converged on it
during the October 2026 QA) as a small state machine, decomposed three ways, all parts in
`BackupBannerLogic` so production and the JVM tests share the exact same logic:

* **State** is the record set (`BackupDismissalRecords`, persisted in `AppStateRepository`):
  only the dismissal records the machine owns. Everything else the banner depends on —
  interval, anchor, newest log rows, the location verdict, the clock — is derived input, never state.
* **Transitions** are pure functions from records + event context to new records. Only four
  events carry set/clear rules:
* `onDismissed` (Dismiss): dismisses everything the banner is currently showing — the shown
  sections carry the identity to record — in one atomic `AppStateRepository
  .updateDismissalRecords` write (a crash part-way cannot half-dismiss). One transition,
  not several: "the banner was there, now it is gone, and the records say precisely what it
  said".
  * config change (in `applyAutomationConfigured`, atomic with the anchor write): re-derives
    the records for the new episode via `BackupDismissalRecords
    .forNewAutomationEpisode` — stalled records always clear, the grant record clears only
    on a location change, the failure record is preserved (per-record policy; see
    "Dismissal and re-arm").
  * `onLocationVerdict`: a fresh "usable" retires the grant record; unusable or not-yet-run
    verdicts change nothing.
  * `onManualBackupSucceeded` ("Backup now" success): the failure record moves to "the newest
    event is handled" (harmless when no failure is showing — the id only matters while the
    failure condition holds); stalled and grant records untouched — a manual backup is not an
    automatic attempt, so it neither moves the stalled anchor nor proves the grant works for
    scheduled runs.
  Everything else (a new log row, time passing) is not a transition: it is a fresh input
  absorbed by re-evaluating the projection.
* **Projection** is `evaluate(records, facts, now) -> what the banner shows right now`.

The projection's `now` is a first-class flow input (HomeViewModel's low-frequency ticker,
one tick per minute): a threshold crossing — the grace elapsing, a due reminder — is just
another input arrival. There is no push channel for time on Android (any flow of "now" is a
timer in disguise; WorkManager one-shots batch to ~15-minute windows and fire into dead
processes — more machinery for at-best-a-minute promptness in a days-granularity feature), so
this is the honest minimum, and missed ticks lose nothing: state is persisted records,
re-derived on the next observation. The pre-redesign build sampled `now` only when some flow
emitted, which is why the stalled banner appeared exactly when the user next interacted
(observed during device QA, October 2026).

### Audit trail (logcat)

The banner is a projection of several inputs, so "why is the banner showing this?" is not
answerable from a transition alone — it is answerable from the timeline of the writes and
the transitions together. Every banner-related line is tagged `BackupBanner`, so the whole
story filters under one command:

    adb logcat -s BackupBanner:V BackupRestoreHelper:V AutomatedBackupWorker:V

Three layers:

* **Transitions** (the "what"): HomeViewModel logs one line per genuine change of the
  projection — `banner: Banner[stalled(anchor=2026-10-24T10:24:33Z), grant, locationUnusable]` — via a collector
  on the StateFlow, which dedupes re-evaluations to an equal state, so the minute ticker's
  no-op ticks produce nothing. Also covers the time-driven transitions that have no
  mutation behind them (the grace elapsing, a due reminder).
* **Writes** (the "why", at the mutation): `AppStateRepository.updateDismissalRecords` logs
  `Dismissal records (source): before -> after` for every records write, with the source
  naming the event: `dismiss`, `location-verdict`, `manual-ack` (the location-verdict source
  was `grant-verdict` before the November 2026 verdict widening). `applyAutomationConfigured`
  logs `Automation config change (anchor=..., locationChanged=...): stalled dismissal record
  cleared, grant record <cleared|preserved>, failure record preserved: ...` — the line to
  look for when a dismissed banner "comes back" after a settings change.
* **Checks** (the "why", for the location verdict): HomeViewModel's
  `Location check: grantListed=... probe=<answered/failed/inconclusive/not-run>
  persisted=[...]` line fires at every check moment and names which half of the verdict
  answered, failed, or declined, plus the persisted-grant list as the system reported it at
  that moment (November 2026, after the rename-revoke QA needed exactly this to separate a
  revoked grant from a dead tree). The tree query's own failure shapes are logged by
  `BackupRestoreHelper` under its tag (threw / null cursor / no row).
* **Attempts** (the "why", at the source of a new log row): the worker logs
  `Log row written (success=..., target=...)` per attempt and `Reconcile: interval=... -> ...`
  once per
  app start — the reconcile silently repairs or cancels the schedule, and its decision is
  the first thing to look at when the stalled banner says nothing has been attempted.

The lines are deliberately unlocalized English diagnostics; they are logcat-only debug
strings and never user-visible UI (unlike the log rows' localized sentence and technical
detail — see "Event log" above).

### Dismissal and re-arm

Dismiss means "I have seen everything on this banner" — never "never remind me" (a Dismiss
gesture is a low-commitment act; permanently silencing a data-loss signal on one tap was the
pre-redesign defect). Each condition re-arms by whatever can actually end it:

* **failure:** the dismissal records the failed row's id; a new automatic event re-shows
  the section because the newest row's id differs (re-nag cadence: per failed attempt, i.e.
  every n days); a success ends the condition outright.
* **grant:** the dismissal records a plain flag; the section stays hidden while the location
  stays unusable (dismiss-until-fixed — the daily failed attempts keep the situation visible via
  the failure section, which is the more severe fact). `onLocationVerdict` clears the flag when a
  fresh check finds the location usable, so a later re-revocation (or a later dead tree) after a
  healthy period shows fresh.
* **stalled:** the dismissal records the anchor value AND the wall-clock time of the dismissal
  (one atomic pair), so the section re-shows after one more day —
  in `millisPerDay` scale, 24h in production, one compressed day under the QA aid — of continued
  silence, and keeps returning daily until the machinery revives (any attempt moves the anchor
  and ends the condition outright) or automation is switched off. Persists through a manual
  "Backup now" success (which writes no log row and moves nothing). A pre-timestamp record
  (only possible from the pre-redesign build) is treated as NOT dismissed — re-showing a
  true condition once is the safe direction; silencing it forever is the bug this replaced.

Any automation config change (new location or new interval while automation stays configured)
starts a new episode for the banner system as a whole and moves the anchor, so the stalled
grace restarts and the next scheduled run keeps the banner quiet without any prompt attempt.
The records it touches are a per-record policy, not a blanket clear
(`BackupDismissalRecords.forNewAutomationEpisode`, JVM-tested): stalled records clear
(redundant with the anchor comparison, kept for tidiness), the grant record clears only
when the change is a location re-selection (so a dead tree in the new episode shows fresh
even if no usable verdict lands), and the failure record is deliberately PRESERVED. The
grant record's scoping is a November 2026 refinement made alongside the frequency-tile fix:
with the tile now usable while the location is broken, an interval-only change is reachable
in the broken state, and clearing the grant record there would resurrect a dismissed grant
section for the same dead location the user has already dismissed — the failure record's
defect shape. The location is unchanged, so nothing about it is news; the record still ends
by its usual triggers (a fresh usable verdict, or automation switching off). A re-selection
clears it as before — and `onLocationVerdict` would clear it anyway on a usable verdict. That last one is a November 2026 correction found
by device QA: the pre-correction blanket clear had exactly one observable effect on the
failure record — resurrecting a failure the user had already dismissed, immediately after
the re-selection that was the fix for its likeliest cause, complete with a stale sentence
pointing at the action just completed. Preserving the record cannot suppress news (log row
ids are unique and monotonic: a new failed attempt always carries a new id and re-shows), a
still-showing failure is unaffected (its visibility does not read the record until it is
dismissed), and the stale-after-a-fix face of the *undismissed* case (failure section
lingers until the next scheduled run succeeds, ≤ n days; e.g. a provider-side outage with a
usable location) is accepted as before: honest, dismissible, and identical to the
pre-redesign behaviour.

"A successful backup clears the warning banner automatically" (SPEC) falls out of
the conditions: an automatic success moves the anchor and unseats the failure condition.

### Corner-case matrix

The behaviour in the awkward timelines, as the JVM tests pin it (`BackupBannerLogicTest` — the
matrix in executable form; update this table and the tests together):

| Situation | Behaviour |
|---|---|
| location unusable (grant gone or tree silent) + next attempt fails | failure + grant sections both show, failure first |
| failure section dismissed + location unusable | grant section suppressed; each new failed attempt re-shows the failure section alone (daily-ish signal preserved); the frame's unusable-location fact keeps Open Settings on the action row even with the grant section suppressed (November 2026 correction — the fix is still in Settings, and the button is verdict-driven, not section-driven) |
| grant section dismissed, location usable again, then unusable again | grant section shows fresh (the fresh usable verdict retired the record) |
| folder renamed/deleted via the SAF rename/delete path | the grant itself is revoked at rename time (verified chain: "Grant lifecycle under SAF renames and deletes" in "Backup execution"); the grant section shows on the next defined moment — body fix line and Open Settings action included — the Settings tile renders "(not currently accessible)", and "Backup now" disables; renaming the folder back does NOT self-heal (the record is gone, not just the path); re-selection is the fix. The next attempt logs a SecurityException failure row ("no longer accessible" sentence) |
| folder renamed/moved/deleted by a non-SAF actor (plain file operations) | grant survival unverified; if it survives, the tree query fails and the widened verdict shows the grant section exactly as above — the probe's irreplaceable class, alongside unmounted volumes and expired cloud sessions |
| tree answers but refuses writes (rare post-create SecurityException: expired cloud session at open) | grant section silent (the probe was answered); the failure section shows the "no longer accessible" sentence, which already points at Settings |
| tree query inconclusive (no answer within the budget) | no verdict: the previous check stands, no records write — a slow provider cannot nag the banner |
| attempts stop after chronic failures | after n+2 more days the stalled section shows; the dismissed failure section stays hidden (no new row). If the location is also unusable, the stalled-alone frame still carries Open Settings (verdict-driven) |
| dismissed stalled section, silence continues | re-shows one day after the dismissal, daily thereafter |
| machinery revives while stalled (attempt lands) | condition ends outright regardless of records; if the attempt failed, the failure section speaks |
| manual "Backup now" success | failure section dismissed (newest row id); stalled section persists (a user hand-compensating gets the daily stalled reminder — deliberate, the automation really is broken) |
| manual "Backup now" failure | AlertDialog, not the banner; writes no log row, touches nothing banner-related |
| config change while a failure is live | still showing: keeps showing (its visibility does not read the record until dismissed; honest until the next success) — dismissed: stays dismissed (November 2026: the blanket clear resurrected handled news; the record is preserved — see `BackupDismissalRecords.forNewAutomationEpisode`) |
| interval changed while the location is unusable | reachable since the November 2026 frequency-tile correction (the tile must not lock away the off switch): the failing state continues honestly — each attempt logs a row and, if enabled, re-posts the failure notification; the anchor moves (stalled grace restarts); the failure record is preserved and the grant record is too, so a dismissed grant section does not resurrect on a mere interval change (new timeline test in `BackupBannerLogicTest`) |
| interval set to 0 | no banner at all while automation is off; the work and the failure notification are cancelled — the designed exit from the unusable-location trap (November 2026 tile fix) |
| process death / 10-minute reset | nothing changes: records are DataStore-persisted, re-derived on next observation |
| location verdict older than the current episode | not trusted; suppressed until the next check (no flash of a just-fixed problem) |
| location deadens mid-session (folder renamed while foregrounded) | surfaces at the next defined moment (ON_RESUME after backgrounding, menu open, ViewModel creation) — the same accepted staleness class as a mid-session revocation |

Wording (settled during the October 2026 device QA that exposed the ambiguity): the stalled
section's title deliberately avoids both "stale" and "overdue" — each is also true of chronic
failures, which the failure section owns — and reads "Automatic backups may have stopped". The
body text talks about attempts, not backups: "No attempt to run an automatic backup since
\<date\>; expected every n days", pluralized so n=1 reads "expected every day", followed by a
line pointing at the likeliest real-world cause (platform power-saving machinery; an app bug
is also possible but, once the app basically works, not where the smart money lies):
"Some devices restrict background apps to save power, which can stop scheduled backups from
running. Check the device's battery optimization settings." The never-succeeded vs
hasn't-lately distinction is rendered by the failure section's context line (most recent
success row).

The sections are rendered from `BackupBannerLogic.Section` values that carry their Dismiss
identity (the failed row's id, the stalled anchor) alongside display data, so the projection
output is self-contained for the `onDismissed` transition; actions are deduplicated (one
Open Settings whenever the location verdict says unusable — the frame's fact, surviving the
grant section's dismissal; one View log when failure or stalled shows). The stalled
section's action deliberately remains the log screen (it confirms the silence: "no attempts
since \<date\>" against a log that stops at that date); pointing it at Settings — or at a
scrolled-to Automatic backups position — is a recorded follow-up idea (below). Keep the whole
decision as the pure state machine above (inputs: interval, configured-at, newest log row,
newest success row, records, location usability, now); the ViewModel only gathers inputs and runs
transitions. The newest-success row feeds the failure section's context line and nothing else
— the stalled condition deliberately does not read it.

## Notifications (phase 3)

The manifest does not declare any permissions today; phase 3 adds `POST_NOTIFICATIONS` for all
API levels, and the string means different things: on API 33+ it is the runtime (dangerous)
permission the switch manages; on API ≤ 32 it is unknown to the platform, which treats it as an
ordinary install-time permission — granted at install, never requestable at runtime, never
revocable through the permission UI. One declaration serves every version; declaring it early
(in phase 2) buys nothing, and there is no upgrade-compatibility problem either way.

**What the switch means.** Exactly one thing: the setting is on, and where the API level has a
runtime permission, we hold it. Toggling on requests the permission first and only turns the
switch on if it is granted (SPEC's "stays off" wording). On API 33+ the displayed state is
"setting on AND permission granted", re-evaluated on `ON_RESUME` so externally-revoked
permission shows immediately; on API ≤ 32 it is just the setting. Nothing else moves the
switch. Channel toggles, Do Not Disturb, OEM notification hiding and the app-level
notifications switch in system settings are the user's business, managed in the system's own
UI, and are not mirrored into the switch state — one controller per state.

Within the permission case there is a dead end to avoid: after two refusals Android stops
showing the request dialog, so a toggle-on tap would silently do nothing while looking as if
the app is not even trying — and the platform provides no way to observe whether that has
happened. The settled design is deliberately **stateless**: toggle-on (API 33+, permission
missing) always triggers the system permission dialog; on **grant**, the setting turns on; on
**refusal**, the setting stays off (SPEC's "stays off") and the app shows its own small
dialog — vague by necessity, since it cannot know whether the user denied a dialog that was
actually shown or the platform silently auto-denied one it will never show again — with
**Cancel** (nothing changes) and **Open settings** (persist the setting *first*, so the
ON_RESUME re-evaluation shows the switch on if the user grants in system settings, then open
`ACTION_APP_NOTIFICATION_SETTINGS`). Every path ends somewhere reachable; the dead end cannot
exist because nothing depends on knowing the platform's hidden state. On API ≤ 32 there is no
runtime permission; the dance is unreachable and toggle-on simply persists the setting.

The design space here was explored hard (November 2026, with device QA driving out two
earlier schemes). A rationale-flag-based flow — the textbook `shouldShowRequestPermissionRationale()`
pattern — was found on device (API 36) to misfire after an external revocation: the first
in-app refusal following a settings-revoked grant also reads the flag false, sending the user
to system settings after an ordinary first refusal. A refusal-counting scheme was then built
and rejected, but **not on UX grounds**: silently accepting a visible refusal is a perfectly
defensible UX (the user's own action explains the switch), and one can argue either way about
whether an explanation should follow a denial the user just made themselves. The count was
rejected on **reliably-implementable** grounds: distinguishing "the dialog was shown and
refused" from "the dialog was never shown" — which is what any conditional behaviour between
those cases requires — depends on approximating the platform's unobservable refusal tracking,
and cannot be proven correct, only fail to be proven wrong. The stateless design needs no
such distinction to be correct: it treats every refusal the same and is honest in every case
the platform can produce. The one accepted cost: the explanation dialog also follows a
refusal the user visibly made, which is slightly redundant there — accepted because the
trigger is always the user's own explicit toggle-on, the framing is an offer rather than a
nag, and the wording is deliberately true under both readings.

**What we signpost.** Notification *availability* is separate from the permission on every
version, and one piece of it we can detect reliably: `NotificationManager.areNotificationsEnabled()`
reflects the app-level notifications switch in system settings, and is false even on API 33+ if
the user turns notifications off there with the permission still granted. When so, the
notification settings tile's supporting text says so — a hint, not a state change. Anything we
cannot reliably see
(per-channel toggles, DND, OEM hiding) is the user's business in the system's own UI, not
mirrored into the switch. `notify()` is a silent no-op when notifications are disabled, so the
failure path needs no special handling. One consequence to keep straight:
SPEC's "the cases where permission is unavailable cannot occur" (older versions) is true of
the runtime-permission mechanism only — the app-level toggle can still quietly kill
notifications on old versions, which is what the hint covers.

**What fires, and for what.** Exactly one notification: "an automatic backup attempt failed".
Stalls and grant revocation are not detectable while the process is dead — the check-worker
that could nominally detect them lives under the same scheduling regime as the backups
themselves (if the checker fires, the backups fired) — and the banner is the only honest channel
for them. Success notifications are rejected outright, and not offered as a toggle either: a
daily confirmation trains swiping-without-reading and undermines the failure notification's
effectiveness; silence plus no failure notification *is* the success signal, and the event log
is the confirmation surface. No per-condition notification toggles — one boolean, one meaning.
The setting defaults to **off**: on API 33+ a default-on setting would display as off (setting ∧
permission) and do nothing until the permission is granted, so the default cannot be honoured
where it matters most — and the banner (the SPEC's designed fallback) covers the default-off
population in-app. A contextual one-time ask when automation is first enabled was considered
and rejected for now: a dialog, a shown-once flag and a new QA surface for something the banner
already covers; revisit only if device QA suggests the tile's discovery is poor.

**Shape.** One fixed notification id — the shade holds at most one, the latest, and a replace
re-alerts (the per-attempt re-nag cadence survives without notifications piling up).
`setAutoCancel(true)` on the content intent. `IMPORTANCE_DEFAULT` (sound, in shade, no heads-up
— right for a data-loss signal at n-day cadence). The title reuses the log's failure status
string ("Automatic backup failed"), so all surfaces share one vocabulary. The body is the row's
localized sentence, shown in a `BigTextStyle`: the automated path can produce exactly two —
"An error occurred while backing up." and the no-longer-accessible sentence with its fix
included — and a notification read when the banner is not visible should carry the fix, not
just the fact (~105 chars is normal body territory). Unclassified throwables carry no sentence
and the notification degrades to title-only, exactly as the banner does. The technical detail
never appears on the notification; its home is the log. One "View log" action reuses the
banner's existing string — a shortcut to the detail the body cannot show (the transient
sentences are not diagnostic, and the exception's verbatim text is the most informative artifact
of the interesting failures). No second action: the fix-class body already says where to go.
The channel is created lazily in the post path (idempotent, cheap) rather than touching app
startup; `notify()` is a silent no-op when notifications are disabled, and even if the
framework ever threw instead, the post sits in its own best-effort catch — the worker keeps
zero permission logic either way. The small icon is a dedicated `ic_notification` drawable: the
launcher's monochrome glyph copied verbatim, without the adaptive-icon layer's safe-zone
shrink — launcher layers shrink the glyph toward the centre of a 108dp canvas because the
launcher masks them with a shape, but a small icon is drawn full-bleed at 24dp and tinted by
the system, so the launcher resource rendered microscopic on a notification. The new
drawable's group transform is the one tunable (scale to ~20dp of glyph, translate to
re-centre).

**Event-driven, not projected.** The notification is a companion to the banner's failure
condition, driven by the same events, and is never re-derived from state. A projection-derived
notification would re-post old news on every app open and need the dismissal records coupled to
it — reinventing, badly, the dismissal model Android gives notifications for free (swipe). It
participates in the state machine as a side effect of its transitions only: a new failed
attempt posts/replaces at the fixed id (if the setting is on); a successful automatic attempt
cancels it unconditionally (cancelling a never-posted notification is a no-op); automation
switching off (interval → 0) cancels it — the banner's n=0 rationale applies (no frozen report
about a feature the user just switched off). The log row is written before posting, so the
notification never references a row that failed to insert. Log failures, notification failures
and backup failures are each best-effort and none can fail another. Dismissal records never
touch the notification, and swiping never touches the banner: swipe dismisses only the
notification, which has no "Dismiss" button — a button risks being read as "dismiss this
problem" and makes it too easy to silence an important message.

**Entry semantics.** The notification is posted whether or not the app is foregrounded:
suppressing on foreground invites a subtle race (the user mentally leaving the app, backgrounding
it a second after the banner arrives, the notification suppressed on a technicality) that the
rare, harmless double-signal does not justify — and the SPEC already accepts notification+banner
co-showing. The body tap clears the back stack to home: pop to the home destination, discarding
everything above it — deliberately independent of the 10-minute rule, since a notification tap
is a directed entry ("take me to the failure"), not a return from absence, and what it discards
is what the reset would discard anyway. This is not navigate-home-on-top, which would strand
Settings underneath and make back-from-home return to it: after the pop, back from home always
means "background the app". (Where Android's own launch model returns to the previous app when
backing out of a root freshly launched from a notification, that is standard platform behaviour
— neither designed around nor fought.)

**The View log action** consumes its own intent extra: pop to home, then navigate to the
backup log — back from log returns home, never mid-stack, and the notification's two gestures
never strand the user in a half-stack. A duplicate guard stops a second tap from stacking the
log when it is already showing. `setAutoCancel` does not cover action buttons, so the handler
cancels the fixed id when the extra is consumed. Downgrade clause, agreed at design time: if
the two-path intent handling (cold `onCreate` and `onNewIntent`) proves uglier than expected,
the action is dropped without ceremony — the banner's View log is one screen away after a
foreground.

## Error text and i18n

The October 2026 error-reporting principles (revising the v0.1-era behaviour and the first
v0.2 design; they deliberately contradict the older "for logs only, never shown to the user"
contract, which is retired):

* Never leave the user with "an unknown error occurred" where a specific sentence can be
  thrown: every throw site gets a translatable resId describing what the code knows for
  certain (which operation failed). The backup and restore throw sites share coarse strings
  ("An error occurred while backing up." / "An error occurred while restoring."); strings that
  imply a cause require cause knowledge the code actually has (e.g. "The selected backup
  folder is no longer accessible", backed by a SecurityException).
* The specific fact behind a failure is carried separately from the coarse status sentence by
  `UserVisibleException.technicalDetail`, shown beneath the localized sentence. It is usually
  an exception's verbatim text or a short factual fragment. Verbatim framework text stays
  verbatim; a manufactured fragment the user can act on may be localized. Because the field
  is a plain string, the throw site resolves it (where a Context is available) before
  constructing the exception; it is baked in from then on, stored at write time on the log
  path, and simply displayed by a dialog. A no-information breadcrumb stays English for
  support.
* Where a framework wrapper swallows the underlying cause and returns null/false
  (`DocumentsContract.createDocument`, `deleteDocument`), the technical detail states exactly
  what was observed ("returned null"), never an inferred cause; the underlying exception
  reaches logcat only. This is the accepted "null laundering" limitation of the client-side
  SAF wrappers — it is a minor diagnostic gap, not a correctness problem, and bypassing
  `DocumentsContract` to recover it would be disproportionate. The app's own best-effort
  cleanup catch (`deleteDocumentBestEffort`) is held to the same standard (November 2026): it
  reports the fact as a Boolean through the settled `cleanup_failed` channel and forwards any
  caught cause to logcat via its own `Log.w`, rather than erasing it silently.
* Classification is earned by information gain (reaffirmed November 2026, when failure
  notifications arrived and briefly made the unclassified path look like a defect): a catch
  site wraps an exception as a `UserVisibleException` only when it has learned something
  specific and actionable — a `SecurityException` is "the folder is no longer accessible";
  a null-return observation is "the operation failed". A generic failure surfacing mid-copy
  (the `writeFailure` QA aid's injected IOException, and the real classes it simulates)
  teaches nothing beyond what every surface's title already says, so it stays unclassified —
  title-only banner, title-only notification — with the verbatim text in the log's technical
  detail. Never manufacture a cause by matching exception message text; a wrong sentence is
  worse than no sentence.
* Two display routes, one rule each: on the automated-log path the banner shows the localized
  sentence only, and the technical detail lives in the log db (the log screen is the detail's
  home); on the logless dialog paths (manual "Backup now", Settings backup/restore) the dialog
  shows the technical detail itself. Logcat gets everything for debuggability.

User-facing strings (menu item, tiles, dialogs, banner frames, notification, log-screen chrome)
follow the usual three-locale rule: US English source, British overrides, Spanish. Log rows
carry the localized sentence (resolved at write time — see "Event log") and technical detail.

Working arrangement for the v0.2 phases: new strings land in US English only during
implementation, and the Spanish (and British-divergence) translations are added in the
maintainer's pre-release translation pass. A missing key falls back to English at runtime, so
nothing can silently diverge.

### Where each failure text appears (the surfaces map)

The classification/resolution pipeline is the piece of this design most often re-derived from
scratch (and most often misremembered), so here is the whole map in one table. The rule that
generates it: **classification happens at attempt time, where the exception class is knowable;
the sentence is resolved to plain text at write time (resIds cannot be stored — aapt2
renumbers them); every surface then reads stored text or its own resId, and nothing ever
re-derives a cause at display time.**

| Text | Carrier | Surfaces | Resolution time |
|---|---|---|---|
| Localized failure sentence (e.g. "An error occurred while backing up."; "The selected backup folder is no longer accessible. Choose it again in Settings, under Automated backups.") | log row's `message` column (plain text) | banner failure section (only when the row is the newest automatic attempt); log screen | resId → text in the worker, at write time |
| Technical detail (exception verbatim, a factual fragment, or a localized fact the user can act on) | log row's `technical_detail` column (plain text) | log screen only, on the automated path; **never the banner** | throw time (the exception carries the string; the row stores it at write time) |
| Same two, for logless paths ("Backup now", Settings backup/restore) | `UserVisibleException` carried live | dialog: sentence as message + technical detail beneath | message resolved at display time; detail already resolved when the exception was constructed |
| Banner section titles/fix lines (`backup_banner_*_title`, `backup_banner_grant_body`, stalled text/hint) | composable `stringResource` | banner only | display time (composable string) |
| Log-screen status line ("Automatic backup succeeded/failed"), target line, cleanup-failed diagnostics line | composable `stringResource` over row data (`success` boolean, `directory_uri`/`file_name`, `cleanup_failed`) | log screen only | display time |

Two consequences worth keeping in one's head: the banner's failure text is the row's stored
sentence, so a SecurityException-class row really does show "…Choose it again in Settings…"
on the banner (verified on an emulator, November 2026) — the exception object is long gone by
then and is never consulted; and the banner shows *no* technical detail by design — the
technical text's home is the log, one tap away via the section's action.

## Reuse

The other-app reuse goal in SPEC is a shape constraint, not a feature: keep the backup
plumbing as plain functions/objects parameterised by `Context` (`BackupRestoreHelper`'s
existing shape), avoid entangling it with Dayfile's settings and repositories beyond what is
needed, and extract nothing into a library until something actually needs it.

## Testing

* The banner decision as a pure state machine, JVM-tested (`BackupBannerLogicTest`): the
  corner-case matrix table (in "Warning banner") in executable form — all three conditions
  singly and in combination with the fixed display order, the transition functions
  (`onDismissed`/`onLocationVerdict`/`onManualBackupSucceeded`), the re-arm rules per condition
  (new failure row / location usable again / one day of continued silence), and the anchor semantics
  (never-attempted, re-enable-after-disable, manual success does not clear the stalled
  section), plus event-sequence tests walking the headline timelines end to end.
* The log DAO: JVM or instrumented round-trip, as convenient. The `cleanup_failed` column
  rides the existing instrumented DAO round-trip test once added.
* `BackupRestoreHelperTest` already covers VACUUM INTO + restore validation; the directory
  write itself stays thin framework plumbing left to device QA (phase 1 decision, unchanged:
  the SAF path needs a real tree URI — picker-driving rabbit hole — and the QA aid below
  exercises the failure class that cannot be produced on demand).
* Device verification during implementation: `createDocument` with an existing name (under B:
  expect the provider to uniquify and the log row to carry the actual name); grant
  revocation (clear-data at minimum; on an API 36 emulator the cleanest path is App info →
  Storage & cache → the external-storage entry's "Clear access", which releases the
  persistable grant without touching app data); one real scheduled run. (Phase 1 covered
  grant revocation and same-day overwrite on a device; the other two arrive with phase 2.) A
  debug-only aid makes the scheduled run quick to observe — see the debug flags below.

### Debug-only QA aids (BackupDebugFlags)

All automated-backup failure/stalled QA runs through `BackupDebugFlags` (data package): a
plain object whose public values are gated on `BuildConfig.DEBUG` inside the object itself, so
a release build ignores them entirely regardless of the source constants. Each flag is flipped
in source for a QA session (build, run the flow, revert); a canary JVM test
(`BackupDebugFlagsTest`) fails if a flag is still flipped when the suite runs, and when any
flag is active the home top-bar title gains a "HACK!!!" suffix so a distorted build is
unmistakable. The flags are committed `false`; flipping one is expected to break parts of the
JVM suite until reverted, which is accepted during a QA window.

* `dayCompression`: a "day" lasts 15 minutes everywhere — the scheduling period becomes
  n × 15 min (WorkManager's minimum, for any n ≥ 1) and the stalled grace uses the
  compressed scale (`BackupBannerLogic` takes `millisPerDay` as a defaulted `Input` field; the
  pure function stays pure and the JVM tests always see the production scale). The dismissed
  stalled section's one-day re-show cadence rides the same scale, so the full
  dismiss → one compressed day → re-show cycle is observable in a QA session. The frequency
  tile still speaks days. Note that with runs firing, every attempt moves the anchor, so the
  stalled section cannot appear with this flag alone — by design, the failure section and its
  last-success line are the signal then; combined with `neverRegister`, the stalled section
  appears (n+2) compressed minutes after configuring. Manual alternative with no flag:
  force-stop the app and wait real days.
* `writeFailure`: the SAF write fails mid-copy — after `openOutputStream("wt")` has opened the
  freshly created destination — with an IOException, at the single injection point in
  `writeSnapshotToDirectory`. This is the failure class that cannot be produced on demand for
  real (provider dies mid-write, out of space), and the maximum of real code runs underneath:
  the best-effort delete of the created document (and the cleanup-failed path when that delete
  is also blocked), the failure log row, the failure banner, and — because "Backup now" shares
  the code — the manual failure dialog, which has no other on-demand route. The
  SecurityException → "location no longer accessible" message path needs no fake: revoke the
  grant for real and let a scheduled run log it.   Rebuild with the flag off and the next
  scheduled run succeeds, clearing the banner deterministically (no state anywhere — nothing
  to reset, and process death cannot make "fail once" fail twice).
* `deleteFailure`: the best-effort delete of the created document fails, leaving a corpse.
  Only observable in combination with a failed write (`writeFailure`, or a real failure such
  as a revoked grant mid-session) — the cleanup only runs on failure paths, so the flag alone
  changes nothing. It exercises the `cleanup_failed` log column, the log screen's corpse
  diagnostics line, and the cleanup-failed fact "Backup now" appends to its dialog's technical
  detail: the failure class that cannot be produced for real on local storage, where
  `deleteDocument` of an existing file essentially never fails.
* `neverRegister`: this build never registers the periodic work. `enqueueOrUpdate` cancels
  instead of enqueuing (the one production choke point, so callers stay unaware), and
  WorkManager's schedule survives same-signature reinstalls, so a previous build's registration
  must be wiped. The app-start reconcile (see "Scheduling") funnels the flag through the same
  decision, so the flag-on build is self-cleaning from first launch with no config touch
  needed: reconcile cancels, no attempt ever fires while everything else works normally, so
  the stalled banner is driven purely by the anchor's age — deterministic, without force-stop's
  lifecycle ambiguity (was it stopped? is tapping the icon a cold start?). The old
  config-time-only scheduling turned this into a QA gotcha — a flag-off relaunch after a
  flag-on QA session stayed silent until the frequency tile was touched (found October 2026)
  — but the reconcile made that self-healing: the flag-off build re-registers at its next
  launch and the first backup lands within seconds, no tile dance needed. (Historical
  recovery, for builds without reconcile: touch the frequency tile — the only path that
  called `enqueueOrUpdate`; re-selecting the location deliberately did not resurrect the
  work.)
* `testNotification` (phase 3): every app launch posts the failure notification immediately,
  with the automated path's longest localized sentence as the body, so its presentation and
  gestures — icon, BigText layout, the View log action, tap-to-home, auto-cancel — can be
  exercised on demand instead of once per compressed attempt. Deliberately not backed by a
  log row: the warning banner stays quiet and the log shows nothing — the aid tests the
  notification alone, never the machinery behind it (`writeFailure` and `dayCompression`
  cover that). Each relaunch re-posts at the fixed id, replacing the previous one, so
  multi-gesture QA never needs a keep-alive mode that would mask the auto-cancel behaviour
  under test. (November 2026, added during phase-3 QA after the maintainer found
  once-per-attempt testing too slow for the gesture matrix.)
* `retentionSweepFailure`: the retention warning's read-only existence sweep returns
  `RetentionSweepResult.Failed`, so the settings warning dialog shows the unknown-count
  message (fail-closed) instead of a count. The deletion pass itself is unaffected.

Cost summary: the two ~2-minute sequences (write failure then recovery; prompt first run
after configuring — the latter only under `dayCompression` since the November 2026 anchor:
on a production schedule a fresh registration runs at the next local 03:30, see "Schedule
anchoring") are active; the periodic re-firing check (run 2 exists, not wedged) and
the stalled pass are single passive waits of 15 and n+2 compressed minutes respectively.
Everything else stays covered by the JVM tests. Not automated in instrumented tests
deliberately: the SAF path needs a real tree URI (picker-driving rabbit hole, declined in
phase 1) and would freeze plumbing rather than decisions; revisit only on substantial rework.

## Pending SPEC amendments

Fold in when SPEC is next touched (it prefers describing what exists, so this happens after
implementation):

* One sentence on force-stop/Doze deferral as accepted platform behaviour.
* The backup write path now **creates a new document per attempt** (the B design): SPEC's
  "backups are allowed to silently overwrite earlier backups" permission goes deliberately
  unexercised — repeated backups for one day add uniquely-named documents instead of replacing
  the day's earlier copy, a failed attempt never destroys an earlier backup, and providers may
  uniquify the requested filename. Phase 4's retention prunes the accumulation later.
* The warning banner paragraph should use the implementation's settled vocabulary: the
  "has not taken place for n+2 days" condition is the stalled banner — no automatic attempt
  (success or failure) logged for n+2 days, the machinery having gone silent — and the failure
  banner additionally shows when the last successful *automatic* backup landed ("never" if none
  has). The stalled banner's copy deliberately avoids "stale"/"overdue" and points at the
  device's battery optimization settings.
* The banner is one frame that can show several sections at once (failure, grant, stalled —
  always in that order); SPEC's "dismissal is permanent" needs qualifying: one Dismiss
  dismisses everything currently shown, and each section re-arms by whatever can actually end
  its condition — a new failure row (per SPEC's "if another automated backup error occurs then
  the banner is re-enabled"), the location becoming usable again (user action), or one further
  day of continued silence for the stalled section (a daily reminder cadence).
* The "requested notification permissions at install time" sentence should be reworded: before
  API 33 there is no runtime notification permission at all (the manifest string is simply an
  unknown, install-granted permission), and the app-level notifications toggle can still
  quietly kill notifications on every version — hence the availability hint.
* The warning banner's grant section covers "the stored location is not usable": the
  persistable grant gone OR the tree's root document not answering a query (renamed/moved/
  deleted folder, unmounted volume, expired cloud session), detected by the session-scoped
  two-half check; the section carries a body fix line ("Choose the backup folder again in
  Settings, under Automated backups."), and "Backup now" is disabled while the location is
  unusable. The banner's Open Settings action is likewise verdict-driven: it shows whenever
  the banner is up and the location is unusable, including the shapes where the grant section
  itself is suppressed by its dismissal record. One platform-behaviour sentence worth stating there: renaming or deleting the
  backup folder through a file manager that uses the SAF rename/delete path revokes the
  grant outright, so restoring the folder's name afterwards does not restore access —
  re-selecting the location is the fix.

## Follow-up ideas (recorded, not scheduled)

* Settings is growing (four backup tiles plus the rest); sub-pages — e.g. an "Automatic
  backups" page — may soon be worth the restructuring. That would also give the warning
  banner's Settings action a precise target. A lighter intermediate: the banner action
  navigates to Settings auto-scrolled (and perhaps briefly highlighted) to the Automatic
  backups section via a nav argument — standard pattern, and back from Settings still returns
  home, so nothing about back semantics changes. Sub-pages need their own session (session/
  state lifetime rules are carefully reasoned in this app); the auto-scroll variant needs the
  nav-argument plumbing either way. Deferred (settled November 2026, resolving the banner's
  grant-action REVIEW): the grant section's Open Settings action keeps navigating to Settings
  rather than launching the SAF re-selection directly — the selection pipeline lives in
  SettingsViewModel and a cold system picker from a banner offers no context for a rare case
  — and its precision target (auto-scroll, later the sub-page) rides this restructure;
  revisit only if phase 3 touches Settings navigation anyway (it adds the notifications
  tile, so it will).
* `animateContentSize` on the banner (a HomeScreen REVIEW): optional polish, zero correctness
  weight; decide during device QA.
* A user-facing "clear log" option for the event log: may come later, or never.

## Phase 2 sub-task breakdown (working plan)

Temporary session checklist; ticked off as chunks land and retired with the rest of this file
when v0.2 ships.

- [x] 1. Data groundwork: `LogDatabase` (`log.db`, exported schema, kept at schema version 1
  throughout phase 2 — the schema was revised in place (the two-column split, then
  `cleanup_failed`) while nothing was released, the sole dev database was deleted by
  uninstalling, and an erroneous version bump that slipped into the tree was manually reverted
  along with its exported schema file) with one `backup_log_event` table (id, timestamp epoch
  millis, success,
  directory_uri, file_name; failures carry localized_message and technical_detail) and
  `BackupLogEventDao` (insert; observe newest event; observe all reverse-chronological),
  following the `HistoryDatabase` pattern. New settings key `backup_interval_days`
  (int, default 0); new app-state keys: `automation_configured_at` (epoch millis, nullable)
  and the banner-dismissal records — failure and stalled store WHAT was dismissed (the failed
  row's id / the anchor value) so re-arming is a comparison, grant is a plain flag cleared by
  a fresh valid verdict. Instrumented DAO round-trip test; repository tests deliberately not
  extended for these pass-through keys (see `SettingsRepositoryTest`'s header comment).
- [x] 2. Automation end to end: `work-runtime-ktx` dependency; `AutomatedBackupWorker`
  (CoroutineWorker) reading interval and location at execution time, running the existing
  `backupToDirectory`, writing the log row best-effort (never fails the backup); scheduling
  helpers (unique periodic work `"automated-backup"`, `UPDATE` policy, cancel at interval 0,
  no prompt attempt on re-configuration; superseded by the app-start reconcile — see
  "Scheduling"). Frequency tile + retention-style dialog (digits only, 3-digit cap, OK
  disabled while empty; 0 = off and default). Config wiring: any change that leaves automation
  configured writes the anchor and re-derives the dismissal records for the new episode,
  atomically (per-record policy — originally a blanket clear, corrected November 2026; see
  "Dismissal and re-arm"). Event-log tile always enabled.
- [x] 3. Event log screen: route, screen + ViewModel, Settings tile, strings in US English
  only. Live-update + scroll-to-top FAB behaviour as described in "Event log".
- [x] 4. Warning banner: the decision as a pure state machine (state = the dismissal record
  set; transitions = the four events above; projection = evaluate over inputs), redesigned
  October 2026 during device QA into the multi-section banner with dismiss-all dismissal and
  the stalled daily re-show (see "Warning banner"); JVM tests cover the corner-case matrix,
  the transitions and the headline timelines; the failure section additionally carries the
  last-success context line. `HomeViewModel` wiring gathers inputs only (including the
  minute-ticker clock flow) and runs transitions; all dismissal-records writes go through one
  atomic repository door. Logcat audit trail per "Audit trail".
- [ ] 5. Device QA + notes update: `createDocument` with an existing name (under the B write
  path: expect the provider to uniquify and the log row to carry the actual name — see
  checklist item 6); revoke-while-configured → grant + failure sections + logged scheduled
  failure; one real scheduled run; device confirmation that lowering the interval triggers the
  overdue run promptly (UPDATE semantics already source-verified: preserved
  `lastEnqueueTime`/`periodCount` recompute the identical next run time); device confirmation
  that the app-start reconcile is cadence-neutral — a relaunch with a live schedule fires NO
  extra run; the banner redesign's QA expectations: under `neverRegister` + `dayCompression`
  the stalled section appears (n+2) compressed minutes after configuring,   Dismiss silences it
  for one compressed day then it re-shows; a revoked grant shows failure + grant sections
  together (failure first). November 2026 additions to this item: the dead-target QA —
  rename/move/delete the backup folder via a SAF file app and confirm the grant section appears
  with its body fix line at the next defined moment, the tile flips to "(not currently
  accessible)", and "Backup now" disables; renaming the folder back does NOT self-heal —
  the grant record was revoked at rename time (verified chain: "Grant lifecycle under SAF
  renames and deletes") — so confirm the grant section persists after rename-back and that
  re-selection is the fix, and (settled by the November QA, recorded there) that the
  scheduled run fails with the SecurityException signature; re-selecting the folder restores
  access; and (November 2026 correction) dismiss the failure+grant banner, let the next
  scheduled run fail, and confirm the failure-alone banner now carries the Open Settings
  action — the verdict-driven action surviving the grant section's dismissal. Still open if it ever matters: whether renames by non-SAF actors (plain file
  operations) leave the grant intact. The probe's 2-second budget is arbitrary, tune only
  if a real provider needs it. Also ride-along QA: long-press copy of a log row into another
   app (the SelectionContainer change). Status: code for chunks 1–4 delivered October 2026;
   the maintainer has since tested the phase 2 machinery on device and is broadly satisfied it
   works. The fine-grained corner-case QA this item lists (dismissal/re-arm wording and
   behaviour matrices, the dead-target rename dance, the createDocument-with-existing-name
   check) is deliberately deferred to the pre-release QA pass against the otherwise-final
   product — phases 3–4 will touch the same machinery, and testing the corner cases now would
   have to be redone afterwards anyway. The list above is retained as the pre-release QA
   checklist. November 2026 addition to that checklist: with automation configured and the
   location unusable, confirm the frequency tile is enabled, that setting 0 cancels the work
   and the failure notification (banner hides with it), and that an interval-only change does
   not resurrect a dismissed grant section.
- [x] 6. Write path B (settled October 2026; design in "Backup execution"): rework
  `writeSnapshotToDirectory` — always `createDocument` with the requested name (no children
  scan, no reuse, no `created`/`opened` flags); query the created document's `DISPLAY_NAME`
  best-effort (fall back to the requested name) and return it from `backupToDirectory`;
  best-effort `deleteDocument` of the exact created URI on any failure — including
  CancellationException, cleaned up then rethrown bare (structured concurrency; no log row
  exists on that path) — then rethrow. Carrying the facts out: a small internal
  `BackupWriteException(actualFileName, cleanupSucceeded, cause)` thrown only when a document
  exists (so the fields are always meaningful), unwrapped at the two catch sites — the worker
  logs failure rows with the actual name (requested name only when `createDocument` itself
  failed) and a new `cleanup_failed` boolean column (non-null; schema revised in place at
  version 1 — see item 1 for why there is no bump); "Backup now" unwraps to preserve its
  dialog classification
  and appends the cleanup-failed fact to the technical detail. Success rows already record the
  actual name (it differs from the requested one whenever the provider uniquified). The REVIEW
  comment blocks in the function (stream close semantics, the post-create SecurityException
  class, the best-effort display-name query) were replaced with settled comments per the
  verdicts reached in the October 2026 review. Strings US English only (the log screen's
   cleanup-failed diagnostics line). Device QA
   for this rides the pre-release QA pass (see item 5's status note).
   [Ticked November 2026: implemented — the worker and helper carry the
   `BackupWriteException`/`cleanup_failed` machinery and no REVIEW comments remain.]

## Phase 3 sub-task breakdown (working plan)

Temporary session checklist like phase 2's, ticked off as chunks land. The design is settled
(see "Notifications (phase 3)") and none of the chunks below should be re-deriving it. Sub-page
and auto-scroll restructuring for Settings are deliberately out of scope (parked, maybe a
phase 3b); the View log action is in, with its recorded downgrade clause.

- [x] 1. Groundwork and plumbing. Manifest gains `POST_NOTIFICATIONS` (the app's only
  permission) for all API levels. `SettingsRepository` gains
  `backup_failure_notifications_enabled` (boolean, default false). A small
  `BackupNotifications` helper following the established plain-`Context` shape: the channel id
  and the fixed notification id as constants, a lazy idempotent channel-create
  (`IMPORTANCE_DEFAULT`), `postFailure(context, sentenceOrNull)` (title reuses the log's
  failure string; `BigTextStyle` body when a sentence is present), and `cancel(context)`.
  Worker wiring per "Event-driven, not projected": the log row is written first, then on the
  failure path — if the setting is on — the notification posts (best-effort, own catch); on
  the success path it cancels unconditionally. The automation-off cancel (interval → 0) lives
  at the config-change site in `SettingsViewModel`, also best-effort. All notification
  plumbing is device-QA territory per the project's testing philosophy; the only pure logic
  here is trivial and not worth a dedicated function. (Code delivered November 2026: the
  small icon is the launcher's monochrome vector, and there is no UI to toggle the setting
  yet — that rides item 2 — so the notification cannot be exercised end to end until then.)
- [x] 2. Settings tile and the permission dance. Tile in the Automated backups section
  between frequency and log, always enabled (preferences stay enabled; only acting tiles get
  dependency-disabled — precedent: the frequency tile, not this one). Displayed state =
  setting ∧ permission on API 33+, re-evaluated on `ON_RESUME` (the hook reserved since
  phase 2); just the setting on API ≤ 32. Toggle-on: request → grant turns the switch on;
  first denial leaves it off (no custom rationale dialog); permanent denial persists the
  setting first, then opens `ACTION_APP_NOTIFICATION_SETTINGS` directly. Supporting text
  carries the feature's one-line description ("Get a notification when an automatic backup
  fails") and, when `areNotificationsEnabled()` is false, the availability hint — a hint, not
  a state change. Strings US English only. (Code delivered November 2026: the permission
  check is version-neutral — on API ≤ 32 the manifest-declared permission reads granted, so
  the displayed state reduces to the setting without an API-level branch; the version branch
  exists only where the request itself differs. The switch reads the setting directly on API
   ≤ 32 and launches the request otherwise; when the supporting text hints, it replaces the
   description rather than appending — the hint is the more informative sentence exactly when
   the system is silently eating the notifications. (Two November 2026 QA corrections
   superseded intermediate designs — rationale-flag flow, then refusal-counting — both
   recorded in the permission-flow paragraphs above; the settled design is the stateless one
   with the explanation dialog after every refusal.)
- [x] 3. Entry semantics. The intent extra consumed in `MainActivity` at both lifecycle
  points (cold `onCreate`, `onNewIntent`): pop the back stack to home (back from home is
  thereafter "background the app"), duplicate-guard so an already-showing log is not stacked
  again. Body tap: content intent with `setAutoCancel(true)`; the extra still pops to home.
  View log action (reusing `backup_banner_open_log`): the extra pops to home, then navigates
  to the log, and cancels the fixed id on consume. Downgrade clause active: drop the action
  without ceremony if the two-path handling turns ugly. Device-verify the back story,
  including back-out-to-previous-app when the task is freshly created by the notification.
  (Code delivered November 2026. Details worth having in one place: both gestures launch
  through the launcher intent carrying `EXTRA_NOTIFICATION_ENTRY`, values HOME/LOG, with
  `NEW_TASK | SINGLE_TOP` — MainActivity is always its task's top activity, so a warm app
  gets `onNewIntent` and no duplicate instance; the two PendingIntents differ by request code
  because PI matching ignores extras. The seed is skipped when `savedInstanceState != null`,
  so an already-handled entry is not re-applied when the system replays the intent on
  recreation. Two consumers of the entry — the composition's effect for the foreground-tap
  case (no ON_RESUME fires when the shade is pulled over a resumed app), and the ON_RESUME
  handler for the usual backgrounded tap — win one claim apiece by clearing the flow on the
  main thread, so the application never happens twice. The ON_RESUME race with the 10-minute
  reset is closed by ordering, not suppression: the reset runs first, then the entry's
  pop-to-home + navigation supersedes it; if the entry effect already applied before
  ON_RESUME, a since-last-pause flag makes the reset's own navigation yield. A plain launcher
  launch carries no extra, so ordinary foregrounding is untouched.)
- [ ] 4. Device QA and notes update. Status: **phase 3 code is complete** (chunks 1–3, plus
  the notification-icon rider — the dedicated `ic_notification` drawable's group transform was
  corrected during a first device look to the glyph's true raw bbox, 0–108 × 11–97, which the
  launcher's safe-zone transform had been assuming all along; the launcher icon itself is
  fine). The QA below is the maintainer's to run; it is retained as the checklist. Under
  `dayCompression` + `writeFailure`: the failure notification appears, replaces itself on a
  second failed attempt, and disappears on the next success; the unclassified-throwable shape
  (title only — by settled design, see "Error text and i18n"); the classified shape (full
  sentence body — revoke the grant and let a scheduled run fail); notification posted while
  foregrounded (accepted double-signal). Permission flows end to end: grant → switch on;
  a refused dialog → explanation dialog (Cancel leaves everything unchanged; Open settings →
  persist then the system notification settings page); grant there → return shows the switch
  on (persist-first semantics); the silent-auto-denial shape (revoke via system settings,
  deny twice so the platform goes permanent, toggle on again → no platform dialog, the
  explanation dialog appears anyway — the path it cannot distinguish); API ≤ 32 direct
  persist. Automation-off cancels a
  showing notification. Tile hint reflects the app-level toggle. Entry semantics: body tap →
  home, warm and cold, with back-from-home backgrounding the app; View log action →
  pop-then-log, no duplicate stack, notification cancelled on consume; back-out-to-previous-
  app when the notification freshly created the task; the View log tap after a ≥10-minute
  absence (the reset race). Swipe dismisses the notification only; banner unaffected.
  The `testNotification` aid (see "Debug-only QA aids") makes the presentation/gesture parts
  of this list runnable on demand; the machinery parts still ride `dayCompression` +
  `writeFailure` + a revoked grant.
  Status update in this file when done.
  User note: I have done most of this manual QA. It's been a bit informal (as probably noted elsewhere I plan to do "final" QA once we are code complete, since I am sure subtle things are going to change at every phase) but I have been relatively thorough and it generally seems fine on both API 30 and API 36 emulators.

# Phase 4

This is not in SPEC.md, it is a later addition. The design below is the settled outcome of the
November 2026 design session, with further refinements settled during implementation planning
(later the same month): retention is duration-based (below), the new table is
`tracked_backup_file` in `SystemDatabase` (`system.db` — the container renamed from `log.db`),
and the settings UI is a combined tile and dialog replacing the separate frequency and
retention tiles. Strings are drafts pending the maintainer's wording pass against the running
app. The section replaces an earlier sketch, whose core proposal — a registry of created
documents, recorded at create time, keyed on the document URI — survives intact.

## Retention semantics

"Keep backups for x days" means exactly what it says, in elapsed time: a tracked backup file
whose recorded creation timestamp is more than x days old is deleted at the next deletion pass
(age = (now − createdAt) / day length; delete when age > x; the > vs ≥ boundary is a
wording-pass detail). "Keep all" means no cutoff and no deletions. There is no day-budget, no
count of kept files, and no interpretation gap to manage: the setting's natural reading is the
semantics, which is why the session's entire wording problem (see "Discarded alternatives")
evaporated when the time-window reading replaced the distinct-days sketch.

The comparison is **duration-based**, decided November 2026 during implementation planning
(superseding this section's original day-granularity wording): age is computed from the
recorded creation timestamp (epoch millis) against a day length supplied as a defaulted input —
the `BackupBannerLogic.millisPerDay` precedent. Reasons: one time representation (the earlier
design recorded both a local calendar date and the timestamp; the date column is dropped), no
timezone interpretation anywhere (timezones only enter when converting instants to calendar
dates, which the comparison never does), uniform lifetimes (a file created at 23:00 and one
created at 01:00 both live exactly x days, instead of sharing a recorded date and being
deleted in the same pass), one code path shared by production and QA (a QA aid that substituted
different decision logic would test the aid, not the product), and consistency with the
settings family — the frequency setting and the stalled grace are already duration-based. The
production day length is 24h; under `dayCompression` the same flag reaches the deletion
decision through this parameter, with no separate retention flag. If the device clock is set
backwards, ages shrink or go negative and nothing is deleted until the clock catches up —
fail-safe, and gross clock wrongness breaks every time-based surface equally.

Two consequences worth stating up front:

* **The kept set is exact only as of the last pass.** Deletion happens only after successful
  automatic backups, so files age past the cutoff between passes and are removed in a batch
  then. Any pass gap — automation off, stalled schedules, a long absence from a previously used
  location — therefore produces a **catch-up batch** at the next pass: bounded by the gap's
  worth of backups, policy-honouring (every deleted file is older than the promised window
  under any reading), and logged file-by-file. Accepted deliberately; see the corner-case
  matrix.
* **Every backup is kept at least x days**, plus at most one interval of slack — the
  guarantee is direct (the comparison is against the recorded creation timestamp), not derived.

## The tracked-backup-files table

A new table in `SystemDatabase` records every document the app **created**: the tree URI, the
document URI, the actual display name (queried best-effort after `createDocument`, falling back
to the requested name), and the **creation timestamp** (epoch millis — the table's single time
representation; the earlier design also recorded a local calendar date, dropped when retention
went duration-based: nothing re-derives a date, and durations are timezone-free). Entity
`TrackedBackupFileEntity`, table `tracked_backup_file`, DAO `TrackedBackupFileDao`.

The name is a content-name chosen over purpose-names (settled November 2026, replacing the
"recorded-documents table" working label): rows are backup files the app **tracks** — it knows
it created them, knows when, and retains the URI needed to act. "Tracked" carries the mutable
registry semantics (rows arrive at create and leave on confirmed removal) without claiming
anything about deletion policy, which has changed shape twice in this design alone. "File"
rather than SAF's "document": on every provider that matters these are files in a folder, and
a cleanup-failure corpse is a file, not a backup. Rejected: "ledger" (an accounting ledger is
append-mostly history; this is an inventory — and the word is opaque in code),
"auto_deletion_candidates" (a purpose-name that rots with the policy, and untrue of inert rows
for other trees), "auto_backups_created" (not append-only, and manual backups are included —
see below).

* Recorded at create time — the moment `createDocument` returns — for every directory backup,
  manual "Backup now" included: the choke point is the shared write path, opting manual backups
  out would take extra code, and it would strand them from retention. The v0.1 Settings
  backup-to-file path is a different mechanism with a different lifetime and stays out.
* **One clock observation**: the caller passes a single instant (epoch millis) and the helper
  derives both the per-day filename and the recorded creation timestamp from it — filename and
  record cannot disagree, by construction, and the caller's injected clock governs everything
  time-related in the call. The residual disagreement with the file's on-disk mtime is
  filesystem-order noise (the copy lands a fraction of a second after the observation).
* **Upsert on document URI**: a `createDocument` returning a URI already in the table updates
  that row's timestamps rather than adding a duplicate — reachable when the user deletes a
  backup and the same day is re-backed-up into the same path, since local-storage document ids
  are path-derived.
* **Keep-rows lifecycle**: rows are dropped only when the document is confirmed gone (a
  complete children listing that omits it, or a `FileNotFoundException` from a delete) or
  confirmed deleted (`deleteDocument` returning true). A `false` return or any other throw keeps
  the row. Rows are never forgotten
  at a location change: the table is a record of what the app created, not a lease on the
  current location. Forgetting rows would strand the files they describe permanently (the
  wildcard-model user's "island"); and every purge variant examined degenerated to plain
  keep-rows anyway, because in steady state the table *is* the window (see "Discarded
  alternatives").
* Rows for trees other than the currently stored location are inert in steady state: never
  counted by the retention warning and never deleted. (The one query of a non-stored tree is
  the location-change warning, which sweeps the newly selected folder before it becomes the
  stored location — see "The combined settings tile and dialog".) They exist so a re-selection
  of the same folder — the same tree URI string, path-derived on local storage — resumes
  management of the files it still tracks.
* The table grows without bounds in general, like the log — one small row per created
  document. The provider's 32-suffix uniquify limit caps same-day creates at ~33 rows/day, and
  with retention on, rows leave the table as documents are deleted, so the active table tracks
  the live window.
* **Recording failures are best-effort, in both directions fail-safe**: if the insert fails
  the backup proceeds and the file becomes untracked (never deleted); if a row-drop after a
  successful cleanup delete fails, the row claims a file exists that may not — the next pass
  self-heals via the FNF-drop.
* The app's own backup copies `main.db` only, so a data-only restore onto a fresh device starts
  with an empty table: files already in the folder are then untracked and are never deleted —
  the fail-safe direction. Android's cloud auto-backup may carry `system.db` and the settings
  together: restored tree-URI strings without grants fall under the dead-tree rule (rows kept),
  and re-selecting the same folder reactivates them.

## The deletion pass

Runs only after a **successful automatic backup**. Manual "Backup now" records documents but
never triggers a pass: deletion is a property of the automatic machinery, and "Backup now" is
disproportionately used when something has already gone wrong, which is the worst possible
moment for a side effect that deletes older backups. With automation off, no pass ever runs and
nothing is ever deleted.

**Ordering (settled November 2026, superseding the original "same moment as the success row"
wording): the success log row is inserted immediately after the backup succeeds; the failure
notification is cancelled; the pass then runs; and the row is updated in place with the cleanup
summary and detail columns.** The pass must not hold the success fact hostage: a large
catch-up batch could run long, and a process death mid-pass would otherwise leave a successful
backup with no row — the anchor unmoved and a stale failure notification still showing. With
the insert first, a death loses only the annotation, and the pass's own per-file bookkeeping
self-heals on the next pass. (The summary update happens only when the pass did something:
null columns mean "nothing to report" — pass skipped, tree-check failure, or never ran.)

The pass runs **lock-free** (November 2026, deliberately deviating from the original "runs
inside BackupRestoreHelper's existing lock" wording): the lock protects live-database
mechanics — the shared temp file, the VACUUM INTO read against restore's close — none of which
the pass touches, and a pass deleting recorded documents older than the cutoff cannot collide
with a backup creating documents whose age is approximately zero (never eligible). The one
shared resource — the tracked table itself — is serialized by Room. Folder-level serialization
was tidiness, not correctness, and one big catch-up batch holding the lock would queue manual
backups and restores behind it. Steps:

1. **Tree check first.** The stored tree's root document must answer a probe. Dead → keep every
   row, skip the pass: on a dead tree the children listing is unavailable and delete attempts
   would only produce failures, and the safe direction is to keep rows until access is restored.
   The probe is a plain blocking query without the 2-second budget: the Failed/Inconclusive
   distinction is load-bearing for the banner's verdict (a slow provider must not nag the
   banner) but not here — any non-answer means skip. A signal-honouring provider aborts promptly
   on its own; a hanging call is the same accepted blocking-I/O exposure as every other direct
   call in the helper.
2. **One children listing classifies the rows.** Query the tree's immediate children
   (`DocumentsContract.buildChildDocumentsUriUsingTree` + `COLUMN_DOCUMENT_ID`). A **complete**
   listing — no `EXTRA_LOADING`, no `EXTRA_ERROR` — proves an absent document gone: the row is
   dropped as `AlreadyGone` without calling delete and without counting it. A document present in
   the listing is deleted via `deleteDocument` on its exact recorded URI. An **incomplete**
   listing (provider still loading, or reported an error) or an **unavailable** listing is
   "unknown": those rows are still attempted, so a provider that never completes a listing
   cannot stop deletion. This replaces the original "no separate pre-sweep / FNF from the
   delete is the gone-confirmation" design: on a tree-scoped document URI a missing file makes
   `DocumentsProvider.query` throw `IllegalArgumentException` (from its `isChildDocument`
   wrapper), not `FileNotFoundException`, and the wrapper has no cause, so per-document probes
   and delete exceptions cannot reliably distinguish "gone" from "failed".
3. **Per-file outcomes, carried programmatically** (the November 2026 code-review seed,
   settled): a successful delete is `Deleted` and feeds the summary; a direct
   `FileNotFoundException` from the delete (a provider that does not wrap it) is `AlreadyGone`
   — quiet, row dropped, and **not counted as a deletion**; a `false` return means the provider
   refused, cause unrecoverable through the API (logcat only) — the row stays and the failure is
   reported with its own localized sentence; any other exception carries its verbatim text and
   keeps the row (the next pass retries; if the file is gone, the listing drops it as
   `AlreadyGone`). `BackupRestoreHelper.deleteDocumentBestEffort` is deliberately
   not reused: it is scoped to post-write-failure cleanup (never-throw, Boolean result, called
   from inside catch blocks where a throw would mask the primary failure) and hides reasons by
   contract.
4. **Best-effort, never fails the backup** — same contract as the log write and the
   notification. A whole pass failing (provider dies mid-loop) leaves rows intact for the next
   pass; process death mid-pass self-heals (a delete that landed without its row update is
   re-attempted and dropped as already gone next time).

**Deletion failures never push**: no banner section, no notification — a stuck old file is a
tidiness problem in the safe direction, and the push machinery's vocabulary is data-loss. The
outcome lives in the log only. (If a real device ever shows chronic deletion failures, the
sketched shape for a future surface exists: parallel to the failure section, re-arming on a
*new distinct failing file* rather than on the chronic same-file failure — recorded here so it
is not re-derived.)

## Log integration

Success rows gain two new nullable columns, written by **updating the row in place after the
pass** (insert first — see "The deletion pass"):

* `cleanup_summary` — localized text resolved at write time (like `message`), plural resources
  as usual: "Removed 3 old backups" / "Removed 3 old backups; could not remove 1". Null when
  nothing was deleted and nothing failed.
* `cleanup_detail` — newline-separated lines: bare filenames for confirmed deletions;
  `name — <fragment>` for failures, where the fragment is either the provider-refusal sentence
  or the exception's verbatim text. No manufactured English anywhere in the column.

Files that were already gone before the pass are recorded nowhere — no names, no count: the
tracked table is an implementation tool and its bookkeeping is not user news. (The pass
distinguishes `Deleted` — this pass's `deleteDocument` returned true — from `AlreadyGone` —
either a complete children listing proved the document absent, or the delete threw
`FileNotFoundException`; both drop the row, but only `Deleted` feeds the summary and detail.)
Logcat carries the swallowed causes per the established pattern.

The **i18n principle is generalized** (correcting the "technical detail is always English"
stance, November 2026): verbatim framework text stays verbatim — it is not ours to translate;
manufactured fragments that say something a user could comprehend get resIds resolved (the
same resource machinery as `message`): the status sentence at write time, and a localized
`technical_detail` string at throw time (where a Context is available), after which it is
baked in. True no-information breadcrumbs ("createDocument returned null") stay English as
support-request breadcrumbs. Existing write-path fragments are left as they are; the rule
applies going forward.

In the same schema revision (the container is unshipped and freely revisable — no version bump,
no migration), `localized_message` is renamed **`message`**: "localized" stopped being the
distinctive property once technical details could also be localized; the durable axis is the
coarse status sentence (`message`) versus the specific fact beneath it (`technical_detail`).
The cleanup pair (`cleanup_summary`/`cleanup_detail`) mirrors it.

The container itself is renamed in the same revision: `LogDatabase`/`log.db` becomes
**`SystemDatabase`/`system.db`** (as its own mechanical commit, kept clear of conceptual
changes). Rationale, settled November 2026: the container was named generically for
anticipated log-like growth; the anticipated table arrived, and it is not a log — it is a
tracked-file registry; both tables it holds are backup machinery. Keeping them out of
`HistoryDatabase` avoids coupling machinery schema evolution to a released user-data schema (a
merge would need a migration) and keeps machinery problems away from the undo safety net's
container, whose possible future includes a deliberate privacy annihilation. Where "log" means
the act of logging or the event-log table itself, the name survives.

The banner is untouched: cleanup produces no new rows and reads no records; the failure
section, the stalled anchor and the dismissal records are unaffected. The notification
likewise: a success cancels it as before, and cleanup results are log-only.

## The combined settings tile and dialog

The Automated backups section stays four tiles, in order: location, **Automated backups** (the
combined frequency-and-retention tile described here), notifications, event log. The frequency
and retention tiles are merged: retention interacts with automation itself (a deletion
policy is meaningless while automation is off, and the two interact through the warning flow),
and the merge removes the sequencing trap — with separate tiles, a user could re-enable
automation while a stale retention value applies, and the first, prompt backup would delete
against it before they could express their intent; with one dialog, the deletion policy is
confirmed in the same gesture that activates the machinery.

* **Tile**: always enabled, no dependency gating (with no location the tracked table is empty
  and the dialog is harmless; the old frequency tile's four-state title matrix dies with the
  merge). Title draft: "Configure automatic backups". Subtitle drafts: "Off · keeping every
  backup" / "Off · not deleting old backups" / "Back up every week · keeping backups for a
  month" / "Back up every week · keeping every backup". The Off-with-retention variant
  suggests "not deleting old backups" rather than echoing the stored day count (November
  2026, alongside the in-dialog disable rule below): with automation off the stored retention
  value is inert, so the subtitle describes the operative state and the disabled dropdown in
  the dialog is where the stored value stays visible. Draft — wording pass to confirm.
* **Dialog**: two dropdowns, no switches (settled November 2026 on the maintainer's feedback,
  replacing the two-switch draft that briefly lived here): an automation **frequency dropdown**
  — "Off" first, then "Every day", "Every week", "Every 2 weeks", "Every month" — and a deletion **retention dropdown** —
  "Keep all" first, then "7 days", "14 days", …, possibly with month- and year-flavoured
  labels. Off and Keep all are as explicit selected from a dropdown as behind a switch, which
  removes both the switch machinery and the redundancy the switch draft had (an "All backups"
  option *and* a deletion switch expressing the same state). Dropdowns beat text fields — no
  keyboard interstitial, no digits-only validation, no 3-digit cap (that machinery is
  *deleted*, and the freedom had no user) — and dropdown option length is nearly free. Fixed
  options beat free numbers for the same reason. Whether the retention labels read "180 days"
  or "6 months" is a wording-pass question: under duration semantics both would be true, and
  the draft keeps raw day counts for precision.
* **Labels and spacing in the dialog** (post-implementation amendment, November 2026, on the
  QA pass's reaction to the bare, unspaced stacked fields): both dropdowns carry M3 floating
  labels — drafts "Back up" and "Keep old backups" — per the documented exposed-dropdown
  pattern, with 16 dp between the two fields. The no-label draft in the previous bullet
  ("options are self-describing") is superseded; the label also reads better on the disabled
  state, where a bare grey "Keep all" was the weakest part of the dialog. The label permits
  shorter option strings ("Daily") but nothing was shortened: standalone "Every week" reads
  well, and shortening would start to duplicate the tile subtitle's phrasing.
* **Dependency-disable inside the dialog** (settled November 2026, after the chunk 1 notes
  consolidation, while reviewing the presentation-vs-semantics gap): the retention dropdown is
  disabled while the frequency dropdown reads Off — the in-dialog selection, not the stored
  value — because retention's function is genuinely void then: no pass ever runs while
  automation is off, so an enabled control that silently does nothing on OK would be the
  misleading rendering of that state. This is not the sequencing trap the merge removed: that
  trap lived between two separate commit boundaries (two tile OKs, each committing its own
  setting); within the dialog nothing reaches DataStore until OK, so both values land
  atomically and a disable rule cannot reintroduce it. A user who wants to change retention
  turns the frequency on and adjusts it in the same dialog, before the system sees either
  change. The stored retention value persists and is shown disabled — not cleared — and
  re-enabling re-enables the dropdown with the stored value.
* A stored value not in the option set (dev devices only; nothing shipped) leaves no option
  preselected, and OK commits only a real choice. If the *history* retention setting is ever
  converted to fixed options against shipped v0.1 values, the rule there must instead be
  coerce-to-safer (keep longer), not treat-as-missing — recorded now so the pattern is not
  blindly copied. (November 2026 amendment: it has now happened. The history retention
  dialog is one fixed-option dropdown — Briefly / 1 day / 3 days / 1 week / 1 month, where
  Briefly is the 0 value and 1 month is 31 days for label sharing with the backup retention
  dropdown — and the preselection rule is exactly the prescribed coerce-to-safer: the
  smallest option at or above the stored value, clamping to 1 month above it. The one
  down-coercion is the clamp itself, unavoidable once the option set is capped. Shipped
  v0.1 values keep working untouched — the coercion lives only in the dialog's
  preselection, so nothing changes until the user commits a dialog choice. The dropdown is
  shared with the backup dialog via `OptionDropdownField`, and the duration labels are
  shared feature-neutral `option_N_days` strings, renamed from their backup-prefixed draft
  names while still unpublished.)
* Helper line drafts: the frequency section needs none (its label names the field and the
  options are self-describing); the retention section: "Old backups are deleted automatically
  after a successful automatic backup." With the disable rule above, this line doubles as the
  explanation of the disabled state; whether it stays always-on or appears only while the
  dropdown is disabled is a wording-pass question. Nothing else explains the semantics in-UI —
  see "Wording". (November 2026: it lives in the retention dropdown's `supportingText` —
  attached to the field it describes, not a standalone line under both — and is always
  rendered, which answers that wording-pass question.)
* **Warning dialog on OK, before anything is persisted.** The existence sweep over current-tree
  rows starts when the dialog opens (it is independent of the chosen values, so the latency
  hides behind the user's interaction), and the count is computed from the swept set at OK. The
  rule: **warn iff the change leaves automation on AND deletion on AND the prospective count is
  greater than zero AND something changed.** This unifies every case: lowering retention,
  enabling automation over a backlog (the off→on transition is itself the change), or both at
  once — each warns with a fresh, present-tense count, and Cancel discards the whole change.
  Retention changes while automation *stays* off warn of nothing, correctly: nothing will
  happen until enablement, and enablement warns then, with a count computed at that moment.
  The sweep decides existence from one children listing of the tree
  (`buildChildDocumentsUriUsingTree` + `COLUMN_DOCUMENT_ID`), not per-document queries: a
  tree-scoped document URI for a missing file makes `DocumentsProvider.query` throw
  `IllegalArgumentException` (its `isChildDocument` wrapper), not `FileNotFoundException` or
  null, so per-document probes cannot reliably tell "gone" from "failed". A **complete** listing
  (no `EXTRA_LOADING`, no `EXTRA_ERROR`) makes an absent document ID conclusive; an incomplete or
  unavailable listing counts every row as present (never undercount a destructive dialog), so the
  count is inflated but truthful, and harmless — the deletion waits for a successful backup that
  cannot happen until the location works. The in-dialog disable
  does not weaken this: going Off→On with a stale stored retention value and an existing
  backlog still warns at OK, since the off→on transition is itself the change.
* **Commit semantics**: the anchor and dismissal-record machinery keys on interval and location
  changes exactly as before; retention changes touch neither. Same-everything confirms are a
  silent no-op — a deliberate change to the frequency dialog's settled behaviour (same-value
  confirm used to refresh the anchor and re-derive the records); with nothing changed there is
  nothing to re-derive, and a no-op no longer restarts the stalled grace. Recorded here so it
  is a decision, not an accident.
* **Location-change warning (B').** Selecting a new backup folder runs the same read-only sweep
  over the *new* tree (before it becomes the stored location). If automation is on, deletion is
  on, and the prospective count is positive (or the sweep failed, so the count is unknown —
  fail-closed), the change is held and a dialog warns: "This folder contains N old backups
  which will be deleted automatically under your current settings." **Continue** commits the
  new location (releasing the old grant, storing the URI, starting a new automation episode);
  **Cancel** releases the new grant and keeps the old location. Because the location is not
  stored until Continue, the worker — which reads the stored location at execution time —
  cannot run a deletion pass on the new folder behind the dialog, so no grace period is needed.
  Re-selecting the same folder is not a new exposure (no warning) but still re-anchors,
  preserving the pre-B' behaviour. A stale-grant sweep (`releaseStaleBackupGrants`) runs at the
  start of every selection: the app only persists the backup-tree grant, so any other persisted
  grant is left over from a selection that never committed (for example process death while
  the dialog was up).

## Wording (drafts and principles)

The duration semantics needs no interpretation guardrails, which is the point of it. The
drafts: option labels are bare ("Keep all", "7 days", …) — the days unit is stated, the
value is not argued; the retention helper line is the mechanism sentence above; the tile
subtitle carries the state. The session's hard-won negative results are recorded as principles:
no absence-framed sentences in-UI (they plant "does the backup sometimes not happen?" doubt);
no computed consequence lines (they err unsafe once manual backups accelerate the cadence); no
lower-bound guarantee lines (true but bewildering — the user reads "what else would it mean?");
no wildcard/"keep n backups" phrasings. The full two-sentence explanation lives in the user
documentation, the one surface where eyes-glazing costs nothing.

## Discarded alternatives

Recorded with their reasons, so the map survives even though the destination changed:

* **Files-count retention** ("keep the newest n backups"): the safety-first user who spams
  "Backup now" eats their own retention margin — 30 near-identical copies of Tuesday displace
  the last month of distinct-day snapshots. Day-diversity is the valuable property; a count of
  files degrades it under exactly the usage that feels most cautious.
* **Distinct-days retention** ("the newest n days that have backups"): superseded by
  time-window. It was reached by contrast with files-count and never compared against the plain
  time-window reading; under daily backups the two coincide, and the session's wording
  impasse — every explanation attempt failing differently — was the symptom. Its one genuine
  advantage (a returning user's old files age out one-per-new-backup rather than in a catch-up
  batch) did not outweigh a semantic the product's own language contradicts.
* **The UI "lie"** (files wording over a days implementation): visibly breaks a countable
  promise ("keep at most 30") in a sanctioned scenario (same-day "Backup now" accumulation).
* **Forget-on-location-change** (purge tracked-file rows when the stored location changes):
  converts a temporary outage into a permanent untracked island — files the wildcard-model
  user expects to be managed simply never go away. Its variants (purge the surplus and keep
  the window; the inverted sketches; purge after "a significant time") all degenerate to plain
  keep-rows in every constructible case, because in steady state the tracked table *is* the
  window, and time-based demotion is explainability poison — a hidden clock whose effects
  cannot be reasoned about.
* **Warning modals in the re-selection flow**: interrupt a flow whose mental context is future
  backups with news about old files, and their Cancel cannot express the real choice (the only
  escape is a cancel-detour-return dance). Under time-window the case is weaker still: the
  catch-up batch is promise-honouring, not a semantic surprise.
* **Snackbar notices** for deletion warnings: transient and swipe-prone — the wrong carrier
  for a destructive signal.
* **A per-pass deletion cap** (gentle catch-up): structurally eliminates every batch, but adds
  a magic constant, a "why so slow?" question and a QA surface, for machinery whose
  steady-state benefit is nil.
* **Wildcard/name-pattern matching** instead of the tracked-file table: it would delete a user-renamed
  "dayfile-2026-10-08.db.absolutelydonotdeleteever", and it breaks under filename-template
  changes. The table's exact-URI rule is what makes deletion safe.
* **Arbitrary numeric text fields**: inherited from the history-retention dialog, not required
  by anyone; validation, keyboard interstitials and cap logic for a freedom nobody uses.

## Corner-case matrix additions

| Situation | Behaviour |
|---|---|
| pass gap (automation off, stalls, long absence from a used location) | expired files accumulate and are removed in one batch at the next pass — policy-honouring, bounded by the gap, logged file-by-file |
| automation off with retention on | no pass ever runs and nothing is ever deleted — deletion is a property of the automatic machinery, and the dialog renders the state honestly (retention dropdown disabled); manual "Backup now" files accumulate in the tracked table; re-enabling later warns at OK with a fresh count and the first successful automatic backup produces the catch-up batch |
| location re-selected, same folder, steady state | same tree URI → tracked table unchanged, management resumes, nothing surprising |
| return to a previously used location after a long absence | catch-up batch: files that aged past the cutoff during the absence are deleted at the first successful automatic backup; the docs state this |
| automation off→on after a long off period | same catch-up shape at the first pass; warned, because the re-enablement goes through the combined dialog and the warning rule fires on count > 0 |
| user deletes a backup; same day re-backed-up | `createDocument` returns the same path-derived URI; the row is upserted — self-healing |
| user deletes backups outside the app; warning opened later | the current tree's complete children listing omits their document IDs → they are not counted in the warning; the pass drops their stale rows as `AlreadyGone` without counting them as deleted |
| children listing incomplete (`EXTRA_LOADING`/`EXTRA_ERROR`, cloud providers) | warning counts every expired tracked row (fail-safe); pass deletes rows present in the partial listing and still attempts absent rows (unknown), so deletion keeps progressing; no row is dropped on absent evidence |
| children listing unavailable (dead tree) | warning counts every row; pass skips at the tree probe (rows kept) |
| user renames a backup to protect it | the doc id changes; the row goes stale; the file escapes deletion permanently — the "absolutelydonotdeleteever" case working as intended |
| tree dies mid-pass | per-file failures keep rows; the next pass retries |
| retention change while automation on, count > 0 | warning dialog with a present-tense count; deletion deferred to the next pass (the revert window: set it back before then and nothing is deleted) |
| no location ever configured | empty tracked table; the dialog is harmless; count 0 |

## Debug QA aids (sketch)

Following the `BackupDebugFlags` pattern, details at implementation:

* `dayCompression` needs **no separate retention counterpart**: the deletion decision's day
  length is the same defaulted input the production path uses, so the existing flag alone
  compresses scheduling and retention coherently. Retention 5 with compression on: backups
  every 15 minutes, each followed by a pass, files expiring at 75 minutes old, the newest ~5
  surviving.
* A **backdating flag** backdates the *recorded creation timestamp* at record time by a
  K-day constant flipped in source, so real files created via "Backup now" (or scheduled runs)
  become genuinely old to the machinery — exercising the warning count, the catch-up batch and
  real deletes end to end. Filenames are deliberately NOT fudged (the file was really created
  now; its name says so): expect `dayfile_YYYY_MM_DD (n).db` names in the folder during QA.
  The earlier "seed the table with fake aged rows" idea is dead: fake rows point at documents
  that do not exist and get silently FNF-dropped, exercising nothing.
* A **pass delete-failure flag** makes the deletion pass's per-file deletes fail — separate
  from `deleteFailure`, whose contract is post-write cleanup — exercising the refusal and
  exception paths and the log annotation.

The canary test rule and the "HACK!!!" title suffix apply to all of these unchanged.

Pending SPEC amendments: a phase 4 section describing the retention feature as it will exist
(duration-based semantics — "delete backups older than x days", keyed on the
tracked-backup-files table's creation timestamps; the combined tile and dialog replacing the
frequency tile; the automatic-only trigger; deletion outcomes in the event log), and a
statement that the frequency/retention tile merge is a deliberate change to the phase 2
Settings shape.

Still open: exact strings, per the drafts above (deliberately left to the maintainer's wording
pass against the running app); the QA flags' names and the backdating constant's magnitude,
decided at implementation. Settled since the last draft of this section: the table is
`tracked_backup_file` (`TrackedBackupFileEntity`, `TrackedBackupFileDao`), and the container is
renamed `SystemDatabase`/`system.db`.

## Phase 4 sub-task breakdown (working plan)

Temporary session checklist like phase 2's and 3's, ticked off as chunks land and retired with
the rest of this file when v0.2 ships. Each chunk is committed separately; the rename is its
own commit so it never bloats a conceptual diff.

- [x] 1. Notes consolidation: this edit — the settled duration semantics (single
  creation-timestamp comparison, day length as a defaulted input, date column dropped),
  the tracked-backup-files table and its naming rationale, the write-then-update pass
  ordering, the lock-free pass, the single-observation lockstep, the read-only existence
  sweep implied by the warning rule, the flattened two-dropdown dialog, the QA aid sketches,
  the `SystemDatabase` rename decision, and this checklist. (November 2026.) Amended the
  same day after review: the in-dialog dependency-disable rule (retention dropdown disabled
  while frequency reads Off, superseding the presentation-gap discussion's
  presentation-only fix), the Off-state tile-subtitle draft, and the automation-off-with-
  retention-on corner case (matrix row + QA item).
- [x] 2. Mechanical rename: `LogDatabase`/`log.db` → `SystemDatabase`/`system.db`, all
  references; container comment updated with the new rationale. Where "log" means the act of
  logging or the event-log table, the name survives. No conceptual changes ride along.
  (Done November 2026: class, file and db name renamed; MainActivity's local renamed
  `systemDatabase` to match; the stale unshipped exported schema directory
  `app/schemas/app.zornslemma.dayfile.data.LogDatabase/` was removed — the class never shipped,
  and the build will export a fresh `...data.SystemDatabase/1.json`.)
- [x] 3. Schema groundwork: in-place revision at version 1 (unshipped) — `localized_message`
  renamed `message`, success rows gain nullable `cleanup_summary`/`cleanup_detail`, new
  `tracked_backup_file` table (tree URI, document URI as the unique upsert key, actual
  display name, creation timestamp) with its DAO (upsert, drop, query rows for a tree URI);
  instrumented round-trip test extended to the new table.
  [Done November 2026: the document URI is the table's primary key (the upsert resolves on
  it, so no synthetic id and no separate unique index); the DAO is `upsert`/`drop`/
  `rowsForTreeUri`, one-shot suspends for the deletion pass and warning sweep. The Kotlin
  property is `message` to match, renamed at every read site; the worker's local
  `localizedMessage` and its `localizedMessageFor` helper keep their names — they name the
  resolved localized sentence, not the column. The new-table instrumented test is a separate
  `TrackedBackupFileDaoTest` (upsert-updates, exact-URI drop, per-tree query). The exported
  `app/schemas/...SystemDatabase/1.json` regenerates on the next build — still version 1.]
- [x] 4. Recording at create time: `backupToDirectory` takes a single clock observation
  (epoch millis) instead of a pre-built filename, derives the name internally and records the
  same instant; the DAO passed in as a parameter; upsert at create, row-drop on
  cleanup-delete success (failure and CancellationException paths); the backdating QA flag
  distorts the recorded timestamp only. Worker and "Backup now" call sites updated.
  [Done November 2026: implemented. Decisions worth having in one place: `backupToDirectory`
  is now `(context, db, treeUri, trackedFiles, nowMillis)`, and the filename is derived
  internally via a new `backupFileNameForInstant(nowMillis, zone = ZoneId.systemDefault())` —
  the zone is a defaulted parameter so the JVM suite can pin the conversion; the worker reuses
  the same function for its create-phase-failure fallback name, from the same observation the
  attempt used. The tracked row is recorded AFTER the actual-display-name query (so the row
  carries the real name, falling back to the requested one) and BEFORE the write attempt —
  the row's existence is what makes a write-failure corpse visible to the retention pass.
  Row-drop happens on every failure path where the cleanup delete returned true, the
  CancellationException path included. Both registry touches are best-effort and bridge the
  suspend DAO with `runBlocking` — the path is deliberately blocking inside the helper's lock,
  so a suspension point there is not an option, and a Room one-shot is sub-millisecond
  bookkeeping. The backdating flag is named `backdate`, with a 365-day constant applied on the
  `millisPerDay` scale (it exceeds every retention option the dialog drafts offer; bump it if
  an option at or above a year ever exists) — its canary-test line and "HACK!!!" banner
  inclusion landed in this chunk rather than waiting for chunk 8, which retains the
  pass-delete-failure flag's wiring. HomeViewModel receives the DAO by constructor injection
  (matching `backupLogEventDao`; MainActivity and the instrumented `buildHomeViewModel` fixture
  updated), and its manual path passes `nowMillis()` — the existing injected-clock conversion —
  as the single observation. A small JVM test pins the instant→filename conversion.]
- [x] 5. The deletion pass: pure decision logic JVM-tested (age-over-window with the day
  length as a defaulted input; per-file outcome classification); the pass in
  `BackupRestoreHelper` (lock-free, blocking tree probe, per-file deletes on exact recorded
  URIs, best-effort); worker ordering backup → success row insert → notification cancel →
  pass → row update with summary/detail; the pass delete-failure QA flag.
  [Done November 2026 (not compiled — the working environment has no toolchain; the
  maintainer builds and runs the suite): the pure logic lives in a new
  `data/BackupRetentionLogic.kt` — `isTrackedBackupFileExpired` (strictly-greater window
  comparison; retention 0 and a backwards clock both select nothing) and
  `expiredTrackedBackupFiles`, plus `RetentionDeleteAttempt`→`RetentionDeleteOutcome`
  classification (Deleted → Deleted; NotFound → AlreadyGone; Refused → Refused; other throw →
  Failed with the verbatim text) — with `BackupRetentionLogicTest` pinning the boundaries, the
  compressed-day scale and the classification. `MILLIS_PER_DAY` is declared in that file (`data`) and
  `BackupBannerLogic` (in `ui`) imports it; `ui` may depend on `data`, so there is one constant. The pass is `BackupRestoreHelper.runRetentionDeletionPass` — suspend, lock-free,
  plain-budget tree probe (deliberately not `queryBackupTreeDocument`: the Failed/Inconclusive
  distinction is not load-bearing here and the budget would only add a stall before the same
  skip), per-file deletes on exact recorded URIs classified by the pure function, returning
  `BackupRetentionPassResult` (deleted names + failed name/outcome pairs) or null for
  skipped. Worker: `logAttempt` now returns the inserted row id; the pass runs on the success
  path whenever retention is on — even when the row insert failed (deletion is not hostage to
  the log; only the annotation is skipped) — and `updateCleanupResult` (new DAO method)
  annotates the row in place, only when the pass did something. The worker resolves the
  summary/detail strings at write time; three summary shapes are needed, so beyond the
  drafts there is a standalone "Could not remove %d old backup(s)" plural for the
  everything-failed case. `SettingsRepository` gained `backup_retention_days` (default 0)
  in this chunk because the worker needs the value; the combined tile/dialog and config
  semantics remain chunk 6. The `passDeleteFailure` QA flag is fully wired (flag,
  bannerActive, canary line), so chunk 8's remaining scope is verification.]
- [x] 6. Settings: `backup_retention_days` (0 = keep all) — the DataStore key and flow
  already landed with chunk 5 (the worker needs the value); this chunk is the settings side:
  `applyBackupConfiguration` with
  diff/no-op semantics (same-everything confirm is a silent no-op; anchor and dismissal-record
  machinery keyed on interval and location exactly as before); the warning flow (read-only
  existence sweep at dialog open, count computed at OK, warn iff automation-stays-on ∧
  deletion-on ∧ count > 0 ∧ something changed — the pure warn decision JVM-tested, ambiguity
  counts as present); the combined tile and two-dropdown dialog replaces the frequency tile
  and its digits dialog; instrumented screen-basics test updated.
  [Done November 2026 (not compiled — the working environment has no toolchain; the
  maintainer builds and runs the suite). Decisions worth having in one place: the commit path
  is `SettingsViewModel.commitBackupConfiguration` — one atomic `SettingsRepository
  .setBackupAutomationConfig(interval, retention)` edit (a crash cannot leave the interval
  changed while the old retention governs its first pass), then the anchor/records/WorkManager
  machinery only when the INTERVAL actually changed (retention-only changes touch none of
  it, pinned by an instrumented test asserting the anchor is untouched); the same-everything
  no-op check re-reads the store, so a confirm that races a concurrent change still lands
  the real diff. The warning flow: the read-only existence sweep
  (`BackupRestoreHelper.sweepTrackedFilesForRetentionWarning` over
  `rowsForTreeUri`, one children listing) starts as a `Deferred` when the tile opens the dialog;
  OK awaits it and computes the count via `prospectiveRetentionDeletionCount`, then the pure
  `shouldWarnAboutRetentionChange` (both in `BackupRetentionLogic.kt`, JVM-tested in
  `BackupRetentionWarningLogicTest`) decides warn-or-commit; a warn holds the change in
  `PendingBackupAutomationChange` (interval, retention, count) until the warning dialog's
  Continue commits it or Cancel discards it. The sweep decides existence from one children
  listing (`buildChildDocumentsUriUsingTree` + `COLUMN_DOCUMENT_ID`): a **complete** listing
  (no `EXTRA_LOADING`, no `EXTRA_ERROR`) makes an absent document ID conclusive; an incomplete
  or unavailable listing keeps every row as present (never undercount on a destructive dialog).
  The count uses
  `BackupDebugFlags.millisPerDay` as its day length, so under `dayCompression` the backdated
  rows look expired to the warning and the pass alike. A failed sweep warns with an unknown
  count (fail-closed): the dialog asks the user to Continue or Cancel. No location is a
  legitimate zero (nothing to delete), not a failure. The location-change warning (B') is the
  same sweep over the newly selected tree: it holds the change in
  `PendingBackupLocationChange` and commits on Continue, with a stale-grant sweep at the start
  of each selection. The automation form and the warning are
  two content states of one `AlertDialog` (one window/scrim), so switching between them does
  not flash the background. The dialog is a
  private composable with two fixed-option `ExposedDropdownMenuBox`   dropdowns — frequency
  options 0/1/2/3/7/14/30 ("Off", "Every day", …), retention options 0/7/14/30/90/180
  ("Keep all", "7 days", …) — the option sets are the implementation decision the notes left
  open; the retention set deliberately tops out below the backdating aid's 365-day offset,
  whose contract requires every option to be strictly smaller (a year option would need the
  constant bumped with it); (November 2026: the retention set is now 0/7/14/31/93/183/366,
  labelled as friendly durations — "1 week", "1 month", "1 year" — with the resource names
  keyed to the day counts; the month/year counts are deliberately generous, covering any run
  of whole calendar months or years so backups outlive the label a user would assume rather
  than dying early. The tile's retention fragment got its own per-option strings in the
  subtitle's phrasing, and both mappings fall back to a plain days rendering rather than
  crashing if a stored or shipped count ever loses its label branch; the old 90-day option
  was dropped, and the backdating aid's offset was bumped to 400 days to stay ahead of the
  366-day option.) The frequency set is now 0/1/7/14/31 (2 and 3 dropped as low-value; 31
  matches the 31-day month convention used by the retention labels and is labelled "Every
  month"), and
  the history retention set is 0/1/3/7/31 (3 replacing 2). A stored value not in the set
  leaves no option preselected and OK stays disabled
  until both dropdowns hold a real choice. The in-dialog dependency-disable is the
  frequency-selection rule (retention dropdown disabled while the in-dialog frequency reads
  Off). The tile subtitle is composed from localized fragments joined with a bare " · " (the
  worker's cleanup-summary join precedent — same known compromise, same wording-pass
  destination); the subtitle reuses the existing `settings_backup_frequency_title` plural,
  and the dead frequency-tile/dialog strings were deleted. The dialog selections use
  `rememberSaveable` (DEVELOPMENT.md's state-ownership policy: the dialog stays open across
  rotation, so a half-made selection is half-typed dialog input and must restore rather than
  resetting to the stored values; November 2026, matching the same fix in the history-retention
  dialog); the ok/cancel button labels reuse the platform strings, and the warning
  confirm is a new "Continue" string. SettingsViewModel gained the `TrackedBackupFileDao` by
  constructor injection (MainActivity and the instrumented fixture updated). Instrumented
  additions to `SettingsScreenBasicsTest`: subtitle operative-state rendering, the disabled
  retention dropdown, the silent no-op (anchor untouched), the warning-dialog count against
  a seeded backlog (old + young + inert other-tree rows) with retention-only commit, and the
  no-warning-when-count-0 path. The tests deliberately avoid the interval-change commit
  path (it enqueues WorkManager work in the shared test process — device-QA territory), so
  the interval machinery rides the no-op and QA checks.]
- [x] 7. Log screen: render the cleanup summary and detail lines on success rows (US English
  drafts; detail selectable like the technical detail).
  [Done November 2026 (not compiled — the working environment has no toolchain): the summary
  renders on the failure rows' message pattern (bodySmall, default colour — it is the
  user-facing fact, resolved at write time), the detail beneath it on the technical-detail
  pattern (bodySmall, onSurfaceVariant — the diagnostic half), each as one Text; the detail's
  stored newlines render as its line breaks, so no per-line parsing exists on the display
  side. Both come after the target line, so a success row reads: timestamp, status line,
  target, summary, detail — the failure rows' shape with the cleanup pair in place of the
  message pair. No new strings: the summaries were resolved to text by the worker (chunk 5)
  and the detail stores names plus fragments only. Selectability needed no work: the
  screen-wide SelectionContainer (the November 2026 change) already covers every line — the
  "like the technical detail" clause is satisfied by construction. Rows from before the
  columns existed render unchanged (both columns null).]
- [x] 8. QA aid plumbing and canary: flag wiring for the backdating and pass-delete-failure
  aids, canary test and "HACK!!!" banner inclusion updated for the new flags.
  [Done November 2026 — verification only: both aids landed with the chunks that needed them,
  as that chunk's status note said. Verified complete: `backdate` is consumed in
  `BackupRestoreHelper.recordedCreatedAt` (timestamp distortion only, filenames honest) with
  `backdateOffsetMillis = 365 × millisPerDay` so compression coheres and the offset exceeds
  every retention option; `passDeleteFailure` is consumed in
  `BackupRestoreHelper.deleteDocument` returning the provider-refusal shape (`Refused`),
  keeping the pass's own classification and reporting path downstream unchanged; both ride
  `bannerActive` ("HACK!!!" suffix) and have canary lines in `BackupDebugFlagsTest`, which
  asserts all seven flags plus `bannerActive` at their committed defaults.]
- [ ] 9. Device QA checklist + SPEC amendments: QA items recorded (backdated manual backups
  under compression, warning-dialog counts, catch-up batch, per-file failure shapes via the
  pass delete-failure flag, one real scheduled run with retention on, automation off with
  retention on — no deletions, accumulating manual backups, the inert rendered state, and the
  re-enable warning); pending SPEC
  amendments folded in per the usual rule (after implementation). [User feedback: now done]
  Status (November 2026): the QA checklist below is recorded; the SPEC fold-in is deliberately
  deferred until the phase 4 REVIEW comments are settled and device QA has had its say — QA
  outcomes may force revisions to the design recorded here, and folding a not-yet-true
  description into SPEC.md would then need doing twice. The checklist item stays open until
  both halves complete.

  The phase 4 QA checklist (the maintainer's to run at the code-complete QA pass):

  * **Backdated manual backups under compression** (`backdate` + `dayCompression`, automation
    off): "Backup now" a few times; confirm the folder shows the honest same-day names with
    uniquified " (n)" suffixes (the recorded timestamp is backdated, the filename is not) and
    the tracked table gains one row per document. Enable automation via the combined dialog:
    the warning dialog must appear at OK with a fresh count that includes the backdated files;
    Cancel discards everything. Continue: the first successful automatic backup produces the
    catch-up batch — the backdated files (and only them) are deleted, the success row gains the
    summary/detail annotation in place, and the log screen renders both lines. Rebuild with
    `backdate` off: nothing further is deleted and the next run annotates nothing.
  * **Warning-dialog counts**: seed a backlog of old (backdated) rows, young rows, and rows
    for a location other than the stored one; confirm the retention warning counts only the
    current tree's rows (inert rows never counted), that Cancel discards the whole change, and
    that a retention-only change with count > 0 warns while the same change with an empty
    backlog does not.
  * **Location-change warning (B')**: with automation on and retention on, seed old rows for a
    second tree, select that tree as the backup location, and confirm the warning shows the
    count and that Continue commits the new location while Cancel keeps the old one. Confirm a
    folder with no eligible rows commits directly with no dialog, and that a scheduled run
    cannot delete the new folder's files while the warning is up (the location is not stored
    until Continue).
  * **Warning count after manual deletion**: seed a backlog, delete some of the files outside
    the app, then open the combined dialog and confirm the warning counts only the files that
    still exist (the children listing omits the deleted ones), not the deleted ones; continue
    and confirm the cleanup summary counts only the files the pass actually deletes, not the
    already-gone ones.
  * **Incomplete children listing** (cloud providers; not reproducible on local storage):
    confirm the warning counts all expired rows, the pass still deletes rows present in the
    partial listing, and no row is dropped on absent evidence. This is a code-level fail-safe,
    not a local-storage QA item.
  * **Per-file failure shapes** (`passDeleteFailure`): the summary reads the
    everything-failed plural, each detail line carries its "name — could not be removed"
    fragment, and the rows are kept — rebuilding with the flag off and running once deletes
    them, confirming the self-heal.
  * **One real scheduled run with retention on**: the pass runs only after the success row is
    inserted and the failure notification cancelled; a process death mid-pass (or a
    `runRetentionDeletionPass` crash under the debugger) loses at most the annotation, not the
    success fact.
  * **Automation off with retention on**: no pass ever runs and nothing is ever deleted while
    automation is off — manual "Backup now" files accumulate in the folder; the tile subtitle
    renders the operative state ("Off · not deleting old backups") with the stored retention
    value visible only as the disabled dropdown in the dialog; re-enabling later warns at OK
    with a fresh count, and the first successful automatic backup produces the catch-up batch.
  * **Dead-tree skip**: delete the backup folder via the SAF path (grant revoked outright) and
    let a scheduled run fail; confirm the pass skips (no deletion, rows intact) and the next
    successful backup after re-selection produces the batch.
  * **The "absolutelydonotdeleteever" case**: rename a backup file to protect it; confirm it
    escapes deletion permanently (the row goes stale; the pass's delete at the old identity
    fails harmlessly and the row drops via the FNF) and that every other file is still managed.
  * **Log screen rendering**: a success row with a cleanup result shows the summary and detail
    lines after the target line (summary in the message style, detail in the technical-detail
    style), the detail is selectable via the screen-wide SelectionContainer, and rows with
    null columns (pass skipped, never ran, pre-phase-4 rows) render unchanged.
  * **Schedule anchoring** (November 2026): on a real device (dayCompression off), enable
    automation in the late evening; the first run lands near 03:30 local, and with daily
    backups the filenames advance one calendar date per run — no skipped dates, no ` (1)`
    duplicates. Also check the retention pass's cutoff line in logcat (raw epoch + local
    wall-clock time) against the files the pass deletes. Under `dayCompression` the anchor is
    disabled and filenames are generated every 15 minutes, so ` (n)` suffixes there are
    expected distortion, not a bug.
  * The mechanical rename and schema groundwork ride the existing pre-release QA pass (phase 2
    item 5's list): confirm `system.db` exists on device with both tables and that the event
    log screen and banner behave identically after the rename.
  * **Config-change state preservation, settings dialogs** (November 2026): with the
    history-retention dialog open, rotate (and toggle dark mode) mid-selection; the dialog
    must stay open and the half-made selection must survive, not reset to the stored value,
    and OK must commit what is on screen. Repeat with the combined automation dialog, both
    dropdowns (give the retention dropdown its disabled state a pass too: rotate with
    frequency Off, the retention dropdown stays disabled showing the stored value).
  * **Snackbar redelivery contract** (November 2026, the `navigateAway` consume-on-exit
    rule): run a "Backup now" success and, while the snackbar is up, rotate — the message
    reappears after the rotation (it reads as surviving). With the snackbar up, navigate
    forward (Home menu → Settings, or Settings → Backup log), wait past the snackbar's
    timeout, then return — nothing reappears (a stale success resurrecting would read as a
    new backup having run). Timeout/dismissal then rotation shows nothing. An error dialog
    cannot be navigated away from at all (scrim); Back from it consumes it.
User note: I have not yet done a formal QA pass (I am a man, not a machine). I have played with the cope, it mostly appears to work. I used QA day compression mode. Backups are crated, if I enable auto-deletion they are auto-deleted after a plausoble number of backups exist. If I force backup deletio failure temporarily, backups can't be deleted but accumulate, and then when I remove the forced failure, things "self-heal". As I say, I have not tested every corner case, but things do broadly seem to work. And the log screen appears to show what is happening.
