This document is intended to help teach AIs how to write comments like a human. Constructive feedback is welcome. This document is experimental, a work in progress and nothing here is binding. This should influence future comment writing and updates; unless explicitly directed otherwise, do not attempt to retroactively apply this advice to existing comments.

Comments are *not* generally present to support code archaelogy. If anyone is interested, the git history is there for this.

Comments should make sense to a human or AI reader who is looking at the code and trying to understand it. They provide:
* A high level overview where relevant, because humans (especially) will not read the 5000 line accumulation of cruft in AI-maintained design documentation..
* An explanation of anything which is subtle, particularly if it appears obvious when it isn't.
* A warning where there is a tempting and apparently obvious optimisation or improvement which is actually a bad idea for non-obvious reasons.

Both humans and AIs may want to use comments to carry reminders or temporary notes between sessions. This is fine. Nothing in this document disallows this, provided those comments are clearly temporary and can be cleanly and near-automatically removed before release. This document proposes that a comment market "// TEMPNOTE:" may contain anything its creator feels is helpful with no justification needed. Such comments will not be deleted without warning, but it should be expected that they will be deleted prior to any public release of code.

Just because confusion occurred during development or code got written and then changed as the situation became clearer does not in itself merit a comment in the final code. The question is *is the final code clear on its own*, not "by the way, look at all the rabbit holes and wrong turns we went down before we arrived at this current code".

Comments are not there to prove you did your work correctly. They are there to help someone else understand your work. If a competent developer can read the code without needing comments, you don't write comments. Trivial comments are a distraction and lose the reader's attention. Larger design considerfations ("we can always operate on the foobler because its implementation is inherently thread safe") belong *on the foobler* or in some top level design document. Every invocation of a foobler method doesn't need to point this out. Areas where clasically one would need to take care because they're notorious safety issues might deserve a brief comment about the foobler's guarantees. But we must be sparing with our comments - code size is *not* a scarce resource, but the reader's attention *is*. Even in the context of an LLM "reading" the code, tokens are not free. They cost money and the context window has a finite size even if our budget is infinite.

Here are some examples of bad comments with commentary and rewriting suggestions.



=== Example

``` strings.xml
    <!-- Phase 4: the combined automation tile and two-dropdown dialog (US English drafts
         pending the maintainer's wording pass). Both dropdowns carry M3 floating labels
         (the documented exposed-dropdown pattern) with 16 dp between the fields, superseding
         the earlier no-label draft; the retention helper line is the retention field's
         supportingText, attached to the field it describes. -->
    <string name="settings_backup_automation_title">Backup schedule</string>
    <string name="settings_backup_automation_state_off">No automatic backups</string>
    <string name="settings_backup_automation_not_deleting">not deleting old backups</string>
```

Problems:

* In the long term, no one reading the code cares about "phase 4". This is a temporarily relevant implementation phase. Long-term comments should not be polluted with this transient nonsense.
* Similarly, in the long term no one cares about the maintainer's wording pass. This is likely mentioned in some phase-specific document anyway, and even if it's not, the missing translation strings will be flagged by automated tools later on anyway.
* If the dialog layout needs to be commented, the commentary belongs there. Not on some strings which merely happen to be used on the dialog.
* The historical chronicle showing what the dialog used to look like at some earlier transitory stage of development is not needed, here or on the dialog.

Recommended comment: None. We just don't need a comment.



=== Example

``` strings.xml
    <!-- %1$d is the number of tracked backup files the prospective policy would delete,
         computed at OK from the existence sweep taken when the dialog opened. -->
    <plurals name="backup_retention_warning_message">
        <item quantity="one">There is one old backup which will be deleted after the next automatic backup with these settings.</item>
        <item quantity="other">There are %1$d old backups which will be deleted after the next automatic backup with these settings.</item>
    </plurals>
```

Problems:

* The comment is not terrible; documenting what the substitution parameter *is* isn't a terrible idea. But it's also largely unnecessary - isn't it clear from the wording of the message? If that isn't clear, the message itself is likely bad as it's not explaining to the user what's happening.
* There's no need to mention "the existence sweep". If we want to see what's going on, we can easily search the code for the string's name and see what it's doing. The code might change the way the number is derived but this message might remain unaltered - it would be easy for this to get out of sync.

Recommended comment: None. We just don't need this.



=== Example

```
                // Open Settings is verdict-driven (November 2026 correction): whenever the
                // location verdict says unusable, whatever sections are showing, the fix is in
                // Settings. The fact subsumes the grant section's own presence (the section can
                // only show while the verdict is unusable), and survives that section's
                // dismissal - the earlier settled decline had assumed the two always co-show.
                // Navigation to Settings rather than the
                // SAF re-selection directly: the selection pipeline (persistable-grant
                // take/release, config-change records) lives in SettingsViewModel, and a cold
                // system picker from a banner would offer no context for a rare case. A more
                // precise target (auto-scroll, later a sub-page) rides the phase 3 Settings
                // restructure; the grant section's body line tells the user what to do once
                // there. See docs/BACKUP_V2_NOTES.md, "Follow-up ideas".
```

This comment is not necessarily bad; it's documenting the rationale for a behaviour (whether a settings tile is enabled or not) which may not be obvious, is worth recording (somewhere - at the moment we're not concerned with whether this is a good place or not).

Problems:
* It references a random document.
* It is written in a hybrid of LLMese and ultra-bureaucratic corporatese.
* It references a transitory coding phase and a random later decided to be undesirable decision which is now superseded.

Suggested rewrite:
```
    // If something is broken, the user's likely means of fixing it is to
    // change something in settings, so we give them a link to it as a hint. We
    // could try directing them directly to the location picker if there's a
    // problem with the grant, but it's a raw system dialog with no context so
    // it's probably better to nudge them into settings.
```

Even the location picker detail is perhaps excessive, but this is maybe worth mentioning - it heads off (without getting involved in spec lawyering) the idea that maybe we should offer direct access to the location picker (which is accessible inside settings via one of the tiles there) to be helpful and shows we've considered this and documents our reason.



=== Example

```
                navigationIcon = {
                    // dropUnlessResumed on navigation-causing clicks: see HomeScreen.
                    IconButton(onClick = lifecycleOwner.dropUnlessResumed(onBack)) {
```

Problems:
* This comment adds virtually nothing and distracts attention.
* An experienced Compose developer is going to look at a comment-free version and say (at worst) "why dropUnlessResumed()? oh yes, that's the standard pattern for de-bouncing, totally normal". More likely they are going to notice it and silently consider it totally normal. (If we had some special reason for *not* using dropUnlessResumed() somewhere it might be expected, that would be worthy of a comment, to counter the default expert expectation.)
* A novice developer can easily look up dropUnlessResumed() and acquire the knowledge of this standard pattern once, without the comment being particularly helpful in doing so.

Recommended comment: None. We just don't need this.



=== Exmaple

```
    /**
     * Derives the hard-coded automated backup filename from a clock observation (epoch millis),
     * converting through [zone] - the system zone in production. This is the derivation the
     * write path itself uses from [backupToDirectory]'s single observation, so a caller that
     * needs the requested name for a failure log row (the worker's create-phase fallback)
     * computes exactly what the attempt used.
     */
         fun backupFileNameForInstant(nowMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        backupFileNameFor(Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate())

``

The function is included in the example for context. This is insane.

Recommended comment: "Generate a backup filename for a specific instant. We don't call clock() ourselves so the caller can ensure all timestamp-derived values are consistent." Even this is probably excessive. Maybe we don't need a comment. Since the zone appears to be for unit tests only (and may add negligible value even there), it maybe shoukdn't even exist, but descrivbing it as "the system zone in production" is hardly helpful.


