package app.zornslemma.dayfile.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.maxLength
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.then
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Category
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.dropUnlessResumed
import app.zornslemma.dayfile.R
import app.zornslemma.dayfile.data.BackupDebugFlags
import app.zornslemma.dayfile.data.CategoryEntity
import app.zornslemma.dayfile.data.EntryEntity
import app.zornslemma.dayfile.ui.BackupBannerLogic.BackupBannerState
import app.zornslemma.dayfile.ui.components.ErrorDialog
import app.zornslemma.dayfile.ui.components.MyDropdownMenuItem
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    homeViewModel: HomeViewModel,
    onCategories: () -> Unit,
    onSettings: () -> Unit,
    onHistory: (LocalDate) -> Unit,
    onBackupLog: () -> Unit = {},
    homeSessionResetToken: Int = 0,
    modifier: Modifier = Modifier,
) {
    val uiState = homeViewModel.uiStateFlow.collectAsStateWithLifecycle().value
    val backupAvailable by homeViewModel.backupAvailable.collectAsStateWithLifecycle()
    val backupOpState by homeViewModel.backupOpState.collectAsStateWithLifecycle()
    val backupBannerState by homeViewModel.backupBannerState.collectAsStateWithLifecycle()
    // If uiState is null, we really don't have anything to render at all - just leave the home
    // screen completely blank for the few ms on initial load.
    if (uiState != null) {
        val categories = uiState.categories
        val selectedDate = uiState.date
        val isProtected = uiState.isProtected

        // Dialog visibility is rememberSaveable (DEVELOPMENT.md's state-ownership policy): the
        // date picker must stay open across rotation. rememberDatePickerState is itself
        // saveable, so the in-dialog date selection survives too.
        var showDatePicker by rememberSaveable { mutableStateOf(false) }
        var focusedCategoryId by rememberSaveable { mutableStateOf<Long?>(null) }

        // A long background reset retains the current home back-stack entry so that its
        // ViewModel, field states, and scroll position need not be needlessly discarded. A
        // rememberSaveable date picker is the one piece of that retained state which must be
        // closed: its in-dialog date belongs to the previous session, and leaving it open would
        // let a confirmation move the selection back to that stale date. MainActivity increments
        // this token only for that retained-home reset case; when the reset starts from a child
        // route, the back stack is replaced and a fresh HomeScreen already starts closed.
        LaunchedEffect(homeSessionResetToken) {
            if (homeSessionResetToken > 0) {
                showDatePicker = false
            }
        }

        // Focus restoration gate (design and case-by-case rationale in HOME_SCREEN_NOTES.md §6).
        // focusedCategoryId alone cannot tell us WHY the composition was rebuilt: rotation,
        // returning from a child screen, process death and LazyColumn item recycling all produce
        // the same fresh composition. The orientation token separates them: restoredOrientation
        // is saved with the rest of the UI state, so on the first fresh composition after an
        // actual configuration change it still holds the pre-change orientation, while every
        // other cause of a fresh composition (child-screen return, recycling, process death
        // without rotation) restores it already equal to the live one. The mismatch between the
        // two is therefore the gate: open across exactly one configuration change, then closed -
        // the effects below call this "consuming the token", though no queue or channel is
        // involved - simply by writing the live orientation back into the saved state once the
        // restore pass has handled or declined the restore. Focused fields are restored after a
        // rotation and never re-grabbed on any other fresh composition: focus exists only where
        // the user put it or a configuration change restored it. An Int needs no custom Saver;
        // width/height were deliberately left out (IME show/hide can perturb them on some API
        // levels for no benefit here), so size-only changes such as split-screen entry do not
        // restore - accepted.
        //
        // The gate check is deliberately performed inside the LaunchedEffects below (which read
        // these state variables live when they run), not eagerly here: whether one effect's
        // write has already closed the gate must be visible to the other effects' reads
        // regardless of the order in which this pass's effects happen to execute.
        val currentOrientation = LocalConfiguration.current.orientation
        var restoredOrientation by rememberSaveable { mutableStateOf<Int?>(null) }

        // When the display rotates, we get re-composed and lose focus and have to go out of our way
        // to preserve it. When the current date changes, we don't get re-composed and a TextField
        // with focus retains it by default and we have to go out of our way to remove it.
        val focusManager = LocalFocusManager.current
        fun clearFocus() {
            focusedCategoryId =
                null // stop the focus retention logic undoing our focusManager.clearFocus()
            focusManager.clearFocus()
        }

        // Clearing focus when the app leaves the foreground (HOME_SCREEN_NOTES §7.6). The home
        // screen is both a viewer and the app's primary editor, so focus is a liability rather than
        // a help once the user is done with it: a field that kept focus across a backgrounding
        // would have the OSK re-popped on return, eating the screen they wanted to browse. The text
        // is already persisted immediately, so clearing focus loses nothing - resuming is a tap on
        // the field.
        //
        // Rotation is the one exception and is excluded by isChangingConfigurations(): while the
        // app stays on screen and the phone rotates, the user is still actively typing (or just
        // was) and losing focus there would break the §6 restore path. That guard is the standard
        // discriminator for exactly this distinction, and it is reliable here.
        //
        // Note the placement: this observer is scoped to the home screen's lifecycle owner, so it
        // only fires when HOME is the resumed destination. Pushing Settings/History/Categories
        // keeps the app RESUMED (no ON_PAUSE), so intra-app navigation is untouched, and the
        // observer is disposed when the home screen is navigated away from - child screens cannot
        // accidentally trigger it. Dialogs are separate windows and do not fire ON_PAUSE either.
        // The decision itself lives in shouldClearFocusOnPause below, so the rotation/background
        // distinction is unit-testable on the JVM without composing the screen.
        //
        // LocalActivity.current and LocalLifecycleOwner.current are @Composable reads, so they are
        // taken in the composition body here rather than inside the DisposableEffect lambda below
        // - a composable read inside a non-composable lambda is a compile error.
        val lifecycleOwner = LocalLifecycleOwner.current
        val activity = LocalActivity.current
        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                if (
                    activity != null &&
                        event == Lifecycle.Event.ON_PAUSE &&
                        shouldClearFocusOnPause(activity.isChangingConfigurations())
                ) {
                    clearFocus()
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }

        // The toolbar date is deliberately split across two lines and two formatters rather than
        // one locale-aware call, because no single standard call reliably yields "weekday on its
        // own line, then the date". ofLocalizedDate(FULL) - the previous value here - puts the
        // weekday wherever the locale wants it (first in en-GB/en-US, LAST in ja-JP, sometimes
        // absent), so its shape varies across devices and that is the whole source of the
        // inconsistent wrapping. We instead ask the platform for the two pieces separately and
        // decide the line break ourselves:
        //
        //   "EEEE"  - full standalone weekday name, in the device locale (Saturday, or the
        //             locale's own word for it, e.g. Japanese 土曜日). This is the piece the user
        //             actually came to see: it is what makes "yesterday" and "three days ago"
        //             legible without counting.
        //   LONG   - full date without the weekday (15 August 2026 / August 15, 2026, or the
        //             locale's own form, e.g. Japanese 2026年8月15日). LONG is used rather than
        //             FULL because FULL would duplicate the weekday we already drew above;
        //             MEDIUM/SHORT abbreviate the month and are exactly the "2026/08/15" style
        //             being avoided.
        //
        // Both pull from the same CLDR data the OS already has, so this is locale-aware with
        // zero string resources and zero locale detection - only the line break and the
        // weekday-first ordering are our own presentation choices. The year is kept: on a daily
        // home screen it is the only thing that disambiguates a date the user may have navigated
        // back through.
        val weekdayFormatter = DateTimeFormatter.ofPattern("EEEE")
        val dateLabel =
            selectedDate.format(weekdayFormatter) to
                selectedDate.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG))

        val enabledCategories = categories.filter { it.enabled }

        // This seems to give half-reasonable scroll position preservation as the user moves between
        // dates. I am not entirely sure what the ideal behaviour would be, never mind how to
        // implement it, so let's just go with this for now.
        val listState = rememberLazyListState()

        // Index of the currently focused category within the LazyColumn's items
        // (enabledCategories is exactly that item list), or -1 when there is no restore target.
        // -1 rather than null is deliberate: indexOfFirst already answers "not found" with -1,
        // so a remembered id that no longer matches an enabled category collapses into the same
        // -1 as "nothing remembered", and every consumer can test both cases with a single
        // comparison (focusedItemIndex < 0). A nullable Int would keep the two cases apart
        // (null vs -1) without any consumer wanting to distinguish them.
        val focusedItemIndex =
            focusedCategoryId?.let { id -> enabledCategories.indexOfFirst { it.id == id } } ?: -1

        // Restore pass, screen-level half. Runs while the gate is open - i.e. only on the first
        // fresh composition after a genuine configuration change. Two outcomes:
        //
        // - Nothing to restore: no remembered focus, a remembered id matching no enabled
        //   category, or a protected day (nobody benefits from focusing a read-only field).
        //   Close the gate by writing the live orientation back into the saved state. That
        //   write is all "consuming the token" (§3/§6) ever means - no queue, channel or
        //   flow, just this one comparison going false, so every later fresh composition is
        //   a no-op.
        // - A real target on an editable day: scroll it into view but do NOT close the gate.
        //   The target may lie outside the viewport and compose only after the scroll; if
        //   this effect closed the gate first, the target's own effect would find it closed
        //   and never take focus. The target field closes the gate when it handles the
        //   restore (see the per-field effect below).
        LaunchedEffect(Unit) {
            if (restoredOrientation != currentOrientation) {
                if (focusedItemIndex < 0 || isProtected) {
                    restoredOrientation = currentOrientation
                } else {
                    listState.scrollToItem(focusedItemIndex)
                }
            }
        }

        // Re-verify the backup grant on resume. The banner's grant branch and the "Backup now"
        // menu item hang off this one session-scoped check, and nothing else is reactive to a
        // revocation: SAF persistable grants emit no broadcast when revoked, so without this
        // the banner could stay absent after the user removes the grant in system settings and
        // returns. This mirrors the Settings tile's ON_RESUME check; returning from
        // system settings DOES fire ON_RESUME here (intra-app navigation like returning from
        // Settings does not - that gap is covered by the menu-open check).
        val backupLifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(backupLifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    homeViewModel.refreshBackupAvailability()
                }
            }
            backupLifecycleOwner.lifecycle.addObserver(observer)
            onDispose { backupLifecycleOwner.lifecycle.removeObserver(observer) }
        }

        // "Backup now" feedback: a snackbar on success (missing one is harmless) and an
        // AlertDialog on failure (news the user must act on should not auto-dismiss; its
        // scrim blocks navigation away and every acknowledgment path consumes the state,
        // so an Error cannot be left behind a deliberate exit). Same ViewModel-owned
        // FileOpState pattern as SettingsScreen.
        //
        // Success-redelivery contract: the state is consumed only after the snackbar has
        // finished displaying, so a configuration change mid-display (rotation, dark-mode
        // toggle) re-runs this effect and the message reappears - it reads as the message
        // surviving the rotation. A deliberate exit consumes the state first (navigateAway
        // below), so returning later cannot resurrect a stale success, which would read as
        // a new backup having run. A popped entry destroys the ViewModel together with the
        // state, and process death loses it - both silent, both deliberate (ViewModel
        // ownership rather than rememberSaveable, per the DEVELOPMENT.md state-ownership
        // policy: a saved success would revive a stale message after process death).
        val snackbarHostState = remember { SnackbarHostState() }
        val context = LocalContext.current
        LaunchedEffect(backupOpState) {
            when (val state = backupOpState) {
                is FileOpState.Success -> {
                    snackbarHostState.showSnackbar(
                        message = context.getString(state.messageResId),
                        withDismissAction = true,
                    )
                    homeViewModel.consumeBackupOpState()
                }
                else -> {}
            }
        }

        // Deliberate exits consume an unconsumed Success first (see the redelivery contract
        // above). Only Success: Error is sticky until acknowledged, and an Error landing
        // moments after the exit tap must still be delivered on return. Every
        // navigation-causing exit on this screen routes through this helper, so a future
        // exit cannot forget the rule.
        val navigateAway: (exit: () -> Unit) -> Unit = { exit ->
            if (backupOpState is FileOpState.Success) {
                homeViewModel.consumeBackupOpState()
            }
            exit()
        }

        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                var showMenu by remember { mutableStateOf(false) }
                TopAppBar(
                    title = {
                        Text(
                            text =
                                stringResource(R.string.app_name) +
                                    // Debug-only QA banner (BackupDebugFlags.bannerActive): makes
                                    // a distorted QA build unmistakable at a glance - both so the
                                    // QA flows are visibly active and as a failsafe against a
                                    // distorted build being mistaken for a clean one.
                                    if (BackupDebugFlags.bannerActive) " HACK!!!" else ""
                        )
                    },
                    actions = {
                        IconButton(
                            onClick = {
                                // Re-verify the grant as the menu opens. Returning from a
                                // child screen already re-verifies via the destination
                                // entry's ON_RESUME; this covers the case where the grant
                                // was revoked while the app stayed foregrounded and no
                                // resume has happened since. A stale disabled item here
                                // would be exactly the confusion the refresh exists to
                                // avoid.
                                homeViewModel.refreshBackupAvailability()
                                showMenu = true
                            }
                        ) {
                            Icon(
                                Icons.Filled.MoreVert,
                                contentDescription =
                                    stringResource(R.string.menu_content_description),
                            )
                        }
                        // Clearing focus when a menu ITEM is clicked (not when the menu opens)
                        // ends the "OSK dance" (HOME_SCREEN_NOTES §4.5/§7.3): the OSK briefly
                        // re-emerged while a child screen slid in because the field still held
                        // focus when the popup dismissed. Opening and dismissing the menu alone
                        // keeps focus, so type-peek-dismiss-resume keeps the OSK up - standard
                        // behaviour, deliberately preserved.
                        DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                            MyDropdownMenuItem(
                                text = { Text(stringResource(R.string.categories_title)) },
                                onClick = {
                                    showMenu = false
                                    clearFocus()
                                    navigateAway(onCategories)
                                },
                            )
                            MyDropdownMenuItem(
                                text = { Text(stringResource(R.string.history)) },
                                onClick = {
                                    showMenu = false
                                    clearFocus()
                                    navigateAway { onHistory(selectedDate) }
                                },
                            )
                            MyDropdownMenuItem(
                                text = { Text(stringResource(R.string.menu_backup_now)) },
                                onClick = {
                                    showMenu = false
                                    clearFocus()
                                    homeViewModel.backupNow()
                                },
                                // Visible but disabled without a usable grant: discoverability
                                // over silence. The user can then find the location setting
                                // rather than wonder where the item went.
                                enabled = backupAvailable == true,
                            )
                            MyDropdownMenuItem(
                                text = { Text(stringResource(R.string.settings)) },
                                onClick = {
                                    showMenu = false
                                    clearFocus()
                                    navigateAway(onSettings)
                                },
                            )
                        }
                    },
                )
            },
        ) { innerPadding ->
            Column(modifier = modifier.fillMaxSize().padding(innerPadding)) {
                (backupBannerState as? BackupBannerState.Banner)?.let { banner ->
                    // Directly under the TopAppBar, above the date toolbar, home screen only
                    // (docs/BACKUP_V2_NOTES.md, "Warning banner"). DataStore-derived state, so
                    // it survives the 10-minute reset naturally.
                    //
                    // dropUnlessResumed on navigation-causing clicks (first use in the app; the
                    // pattern is repeated on every screen): a rapid double tap must not stack
                    // two copies of the destination. dropUnlessResumed is @Composable, so the
                    // wrapped callback is created here in composition and passed down; the
                    // wrapper checks the destination entry's lifecycle at invocation time, and
                    // that lifecycle drops below RESUMED as soon as navigation away begins, so
                    // the second tap is dropped while a later, deliberate tap still works.
                    // Transient menu items are deliberately NOT wrapped: the menu dismisses on
                    // the first tap, so the second tap cannot reach them. See the REVIEW
                    // resolution in BackupDebugFlags.kt.
                    BackupWarningBanner(
                        state = banner,
                        onDismiss = { homeViewModel.dismissBackupBanner() },
                        onOpenSettings =
                            dropUnlessResumed {
                                clearFocus()
                                navigateAway(onSettings)
                            },
                        onOpenLog =
                            dropUnlessResumed {
                                clearFocus()
                                navigateAway(onBackupLog)
                            },
                    )
                }
                Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                    Row(
                        modifier =
                            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        IconButton(
                            onClick = {
                                clearFocus()
                                homeViewModel.setSelectedDate(selectedDate.minusDays(1))
                            }
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription =
                                    stringResource(R.string.previous_day_content_description),
                            )
                        }
                        // The date label fades between values rather than sliding: a slide
                        // implies direction and motion across a gap ("I left the date on last
                        // January, it's August 26th, it slid right once and we skipped months"),
                        // which is showier and forces a direction decision we don't need. A
                        // fade just says "this value changed." Animating here covers both
                        // user navigation and the 10-minute background reset with one
                        // mechanism, so the reset's date change is legible as a date change
                        // rather than a glitch - the reset's *effect* (home on today, ready to
                        // type) is self-evident regardless.
                        //
                        // Crossfade rather than AnimatedContent: AnimatedContent's default
                        // transitionSpec can animate from nothing to the new value (a "flash
                        // in"), which is what made the first attempt look terrible. Crossfade
                        // is purpose-built for fading old->new, so it cannot flash in from
                        // nothing.
                        //
                        // The date is wrapped in a Box so the tappable area stays the full
                        // middle slot regardless of text width or line count - the picker
                        // must open from anywhere in the middle, and a shrinking hit target
                        // would be a regression. The label is left-aligned inside it, like
                        // the app bar title and the category headings elsewhere in the app.
                        //
                        // Crossfade sizes its own animation container to the *target* state's
                        // intrinsic width, so when fading a short date in over a long one the
                        // short text fills a narrow container (effectively left-aligned) and
                        // only snaps to centre when the animation finishes - a visible "leap".
                        // fillMaxWidth makes the container equal to the Box's fixed slot for
                        // both states, so the position is stable across the whole transition
                        // and there is nothing to leap from. The same applies to the height:
                        // both lines are always present, so the slot never resizes mid-fade.
                        Box(
                            modifier =
                                Modifier.weight(1f).testTag("home_date_label").clickable {
                                    showDatePicker = true
                                },
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Crossfade(
                                targetState = dateLabel,
                                modifier = Modifier.fillMaxWidth(),
                                animationSpec = tween(durationMillis = 300),
                                label = "date_label_animation",
                            ) { (weekday, date) ->
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.Center,
                                    horizontalAlignment = Alignment.Start,
                                ) {
                                    Text(
                                        text = weekday,
                                        style = MaterialTheme.typography.titleMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Text(
                                        text = date,
                                        style = MaterialTheme.typography.titleMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }
                        // Right group: padlock + forward, pinned to the right end by the
                        // SpaceBetween arrangement. The fixed width is the point: it makes the
                        // padlock's horizontal position independent of the date text, which is
                        // what removes the jump seen with long month names (September) - the
                        // date's intrinsic width varies, and without a fixed width the group's
                        // measured size could shift as the date settles, nudging the padlock.
                        // No hardcoded dp widths: IntrinsicSize.Min sizes the group to its
                        // widest child, which is constant across icon glyphs.
                        Row(
                            modifier = Modifier.width(IntrinsicSize.Min),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(onClick = { homeViewModel.setProtection(!isProtected) }) {
                                Icon(
                                    imageVector =
                                        if (isProtected) Icons.Filled.Lock
                                        else Icons.Filled.LockOpen,
                                    contentDescription =
                                        stringResource(
                                            if (isProtected) R.string.protected_content_description
                                            else R.string.unprotected_content_description
                                        ),
                                )
                            }
                            IconButton(
                                onClick = {
                                    clearFocus()
                                    homeViewModel.setSelectedDate(selectedDate.plusDays(1))
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                    contentDescription =
                                        stringResource(R.string.next_day_content_description),
                                )
                            }
                        }
                    }
                }

                if (enabledCategories.isEmpty()) {
                    EmptyCategoriesState(
                        hasAnyCategories = categories.isNotEmpty(),
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                        items(items = enabledCategories, key = { it.id }) { category ->
                            val state =
                                rememberEntryFieldState(
                                    entries = uiState.entries,
                                    categoryId = category.id,
                                    date = selectedDate,
                                )
                            val focusRequester = remember { FocusRequester() }

                            // Restore pass, per-field half. After a genuine configuration
                            // change, the field that held focus takes it back (unless the day
                            // is protected) and closes the gate. This - not the screen-level
                            // effect - is the designated gate-closer in the real-restore case,
                            // which is exactly what lets an offscreen target still restore:
                            // the scroll brings this item into composition on a later pass,
                            // when the screen-level effect is long done, and this item's
                            // effect finds the gate still open. Any other fresh composition
                            // of this item - child-screen return, category enable/disable,
                            // viewport recycling - finds the gate closed (or never open) and
                            // does nothing.
                            //
                            // The two effects cannot fight over restoredOrientation: in a
                            // real restore exactly one of them closes the gate by design
                            // (the screen half scrolls and deliberately defers; the field
                            // half closes when it grabs focus), and where both halves'
                            // conditions hold at once - a protected day with the target
                            // already composed - both write the same value, which is
                            // harmless. Both effects re-read the state live when their
                            // coroutines run, so neither can act on a stale snapshot of the
                            // gate; that is why the check lives inside the effects rather
                            // than in the composition body.
                            //
                            // focusRequester in a LaunchedEffect is the standard
                            // focus-restore pattern: the requester is created once per item
                            // (remember, above) and attached to the field via its modifier,
                            // so by the time this effect runs the field node exists and
                            // requestFocus() is safe; calling it from the composition body
                            // itself would be a side effect during composition. The effect
                            // key matches the requester merely for self-documentation - the
                            // instance never changes within an item's lifetime.
                            LaunchedEffect(focusRequester) {
                                if (
                                    focusedCategoryId == category.id &&
                                        restoredOrientation != currentOrientation
                                ) {
                                    if (!isProtected) {
                                        focusRequester.requestFocus()
                                    }
                                    restoredOrientation = currentOrientation
                                }
                            }

                            val keyboardOptions = buildKeyboardOptions(category)

                            CategoryEntrySection(
                                category = category,
                                state = state,
                                readOnly = isProtected,
                                keyboardOptions = keyboardOptions,
                                focusRequester = focusRequester,
                                onTextChanged = {
                                    homeViewModel.onUserTyped(category.id, selectedDate, it)
                                },
                                onFocusChanged = { isFocused ->
                                    if (isFocused) {
                                        focusedCategoryId = category.id
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }

        if (showDatePicker) {
            val datePickerState =
                rememberDatePickerState(
                    initialSelectedDateMillis = HomeLogic.localDateToDatePickerMillis(selectedDate)
                )
            DatePickerDialog(
                onDismissRequest = { showDatePicker = false },
                confirmButton = {
                    TextButton(
                        onClick = {
                            datePickerState.selectedDateMillis?.let { millis ->
                                clearFocus()
                                val newDate = HomeLogic.datePickerMillisToLocalDate(millis)
                                homeViewModel.setSelectedDate(newDate)
                            }
                            showDatePicker = false
                        }
                    ) {
                        Text(text = stringResource(android.R.string.ok))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showDatePicker = false }) {
                        Text(text = stringResource(android.R.string.cancel))
                    }
                },
            ) {
                DatePicker(state = datePickerState)
            }
        }

        when (val state = backupOpState) {
            is FileOpState.Error ->
                ErrorDialog(
                    titleResId = state.titleResId,
                    messageResId = state.messageResId,
                    technicalDetail = state.technicalDetail,
                    onDismiss = homeViewModel::consumeBackupOpState,
                    formatArgs = state.formatArgs,
                )
            else -> {}
        }
    }
}

/**
 * Returns the entry "scratchpad" [TextFieldState] for one (category, date) pair.
 *
 * This function is the heart of the field/database contract on this screen: the field is seeded
 * from the database exactly once, on first composition for the (category, date) pair, and every
 * later re-emission of the UI state - including ones carrying back the very text just typed - is
 * deliberately ignored. TextFieldState is the master; the database is a durability sink, not a
 * display driver. That is only sound because HomeViewModel.saveEntry persists immediately, so
 * whenever this state is recreated (date change, category re-enabled, viewport recycling) the
 * database row already holds what the user last saw.
 *
 * See docs/HOME_SCREEN_NOTES.md §2; pinned by the field-state tests in HomeScreenPinningTest.
 */
@Composable
private fun rememberEntryFieldState(
    entries: List<EntryEntity>,
    categoryId: Long,
    date: LocalDate,
): TextFieldState {
    // Linear search over a handful of entries per fresh field creation is fine at this scale.
    val initialText = entries.firstOrNull { it.categoryId == categoryId }?.text ?: ""
    // The date in the key ensures a fresh state (re-seeded from the database) when the selected
    // date changes; remember keeps the state across recompositions and rotation.
    return key(categoryId, date) { rememberTextFieldState(initialText) }
}

@Composable
private fun EmptyCategoriesState(hasAnyCategories: Boolean, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = Icons.Outlined.Category,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 16.dp),
        )
        Text(
            text =
                if (hasAnyCategories) stringResource(R.string.home_empty_no_enabled_categories)
                else stringResource(R.string.home_empty_no_categories),
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
fun CategoryEntrySection(
    category: CategoryEntity,
    state: TextFieldState,
    readOnly: Boolean,
    keyboardOptions: KeyboardOptions,
    focusRequester: FocusRequester,
    onTextChanged: (String) -> Unit,
    onFocusChanged: (Boolean) -> Unit,
) {
    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(
            text = category.name,
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(bottom = 4.dp),
        )
        EntryTextField(
            state = state,
            readOnly = readOnly,
            keyboardOptions = keyboardOptions,
            focusRequester = focusRequester,
            onTextChanged = onTextChanged,
            onFocusChanged = onFocusChanged,
            modifier = Modifier.fillMaxWidth().testTag("entry_textfield_${category.id}"),
        )
    }
}

@Composable
private fun EntryTextField(
    state: TextFieldState,
    readOnly: Boolean,
    keyboardOptions: KeyboardOptions,
    focusRequester: FocusRequester,
    onTextChanged: (String) -> Unit,
    onFocusChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    TextField(
        state = state,
        readOnly = readOnly,
        keyboardOptions = keyboardOptions,

        // We use inputTransformation as a way to be notified when Compose commits an input or
        // selection change. This is much more reliable than trying to hack this via a snapshotFlow
        // observing the TextFieldState's text. Initial population from the database does not invoke
        // it, but selection-only changes (such as moving the cursor) and focus teardown can. This
        // is a ChatGPT suggestion. HomeViewModel.saveEntry() filters selection-only text no-ops,
        // and onUserTyped() ignores callbacks after the ViewModel has been cleared.
        //
        // If maxLength() causes the user's input to be an effective no-op, onTextChanged() is still
        // called. It's probably possible to avoid this, but we want to avoid unnecessary complexity
        // and corner case bugs, and it isn't really harmful, so just accept it.
        inputTransformation =
            InputTransformation.maxLength(maxEntryLength).then {
                onTextChanged(asCharSequence().toString())
            },
        modifier =
            modifier.focusRequester(focusRequester).onFocusChanged { onFocusChanged(it.isFocused) },
    )
}

/**
 * Builds the per-category IME hints handed to the home screen's text fields. Declared as a
 * top-level function rather than inline in [HomeScreen] so the mapping can be unit-tested directly
 * on the JVM without composing the screen (same rationale as selectExportData in
 * SettingsViewModel.kt).
 *
 * Only capitalization and autocorrect vary per category; other keyboard options are left at their
 * defaults. These are hints to the keyboard - which may ignore them (see the editor disclaimer
 * string) - never enforcement.
 */
internal fun buildKeyboardOptions(category: CategoryEntity): KeyboardOptions =
    KeyboardOptions(
        capitalization = category.capitalization.toKeyboardCapitalization(),
        autoCorrectEnabled = category.autoCorrect,
    )

/**
 * Decides whether the home screen should clear focus when the app pauses.
 *
 * The home screen is both a viewer and the app's primary editor, so focus is a help while the user
 * is editing and a hindrance while they are browsing. A field that kept focus across a
 * backgrounding would have the OSK re-popped on return, eating the screen they wanted to browse.
 * Clearing focus on pause therefore leaves the screen clean on return, and since edits are
 * persisted immediately, resuming is simply a tap on the field.
 *
 * The one exception is a rotation: `isChangingConfigurations()` is true while the phone is turning,
 * because the app stays on screen and the user is still actively typing (or just was). Losing focus
 * there would break the §6 restore path, so rotation is excluded. This is the standard
 * discriminator for exactly this distinction, and it is reliable here.
 *
 * Deliberately NOT tied to the IME state: dismissing the on-screen keyboard with back while staying
 * in the app does not clear focus, so a user who dismisses the OSK in order to type on a physical
 * or Bluetooth keyboard can keep typing without re-tapping the field.
 *
 * Pinned by [HomeFocusPolicyTest].
 */
internal fun shouldClearFocusOnPause(isChangingConfigurations: Boolean): Boolean =
    !isChangingConfigurations

/**
 * The automated-backup warning banner (decision logic in [BackupBannerLogic]). One banner that can
 * show several sections at once - failure, grant, stalled, in that order - with one dismiss (the
 * close icon, floated over the banner's top right corner and centred on the first section's title
 * line) that dismisses everything currently showing. The text takes the full width; only the first
 * title is inset horizontally so it cannot wrap beneath the icon, and later text flows under it.
 * The deduplicated actions sit on a trailing row below the text, ordered as the sections they serve
 * read on the banner: View log (failure or stalled), then Open Settings - driven by the frame's
 * unusable-location fact, which the grant section shows whenever its dismissal record is not
 * suppressing it (November 2026; see docs/BACKUP_V2_NOTES.md).
 */
// Shared date formatting for the banner's two dates (the stalled section's "since" date and the
// failure section's last-success date).
@Composable
private fun localizedBannerDate(epochMillis: Long): String =
    DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
        .format(Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()))

@Composable
private fun BackupWarningBanner(
    state: BackupBannerState.Banner,
    onDismiss: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenLog: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = modifier.fillMaxWidth().animateContentSize(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, bottom = 4.dp)
        ) {
            // The X floats over the banner's corner rather than sharing the first title's
            // row: an inline 48dp touch box would stretch that title's spacing while the
            // other titles stayed tight. The top padding therefore lives on the sections
            // column, so the overlay below is positioned from the banner's very top edge.
            Box(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(top = 16.dp)) {
                    state.sections.forEachIndexed { index, section ->
                        if (index > 0) {
                            Spacer(modifier = Modifier.height(12.dp))
                        }
                        // Only the first title shares its line with the X, so only it is
                        // inset horizontally; body text flows beneath the icon freely.
                        // Every title carries the same bottom spacing, so the icon's box
                        // never makes one title's gap to its body look different from
                        // another's.
                        val titleModifier =
                            if (index == 0) {
                                Modifier.padding(end = 40.dp, bottom = 4.dp)
                            } else {
                                Modifier.padding(bottom = 4.dp)
                            }
                        when (section) {
                            is BackupBannerLogic.Section.Failure -> {
                                // Settled November 2026, corrected the same month (device QA
                                // found the dismissed-grant shape): no Open Settings action
                                // *of this section's own* - the transient classes (the coarse
                                // "An error occurred while backing up." sentence) have nothing
                                // for Settings to fix and self-heal, and the post-create
                                // SecurityException class's row sentence already points at
                                // Settings. The action row below shows Open Settings whenever
                                // the location verdict says unusable - a fact of the frame,
                                // not of any section - so it survives the grant section's
                                // dismissal, which the earlier decline's co-show premise had
                                // assumed away. See docs/BACKUP_V2_NOTES.md, "Warning banner".
                                Text(
                                    text = stringResource(R.string.backup_banner_failure_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = titleModifier,
                                )
                                // The row's localized sentence only, when it has one - the
                                // technical detail stays in the log, which the section's
                                // action opens (October 2026; see docs/BACKUP_V2_NOTES.md).
                                section.error?.let {
                                    Text(
                                        text = it,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                }
                                // Display-only context: how long since the automatic machinery
                                // last delivered a good copy (never, if it never has). Not a
                                // separately dismissable thing - it re-appears with every re-shown
                                // failure section. Automatic successes only: manual "Backup now"
                                // runs write no log row, and the wording says "automatic" so the
                                // line stays correct for a user who has been compensating by hand.
                                val lastSuccess = section.lastSuccessMillis
                                if (lastSuccess == null) {
                                    Text(
                                        text =
                                            stringResource(
                                                R.string.backup_banner_failure_never_succeeded
                                            ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                } else {
                                    Text(
                                        text =
                                            stringResource(
                                                R.string.backup_banner_failure_last_success,
                                                localizedBannerDate(lastSuccess),
                                            ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                }
                            }
                            is BackupBannerLogic.Section.Grant -> {
                                Text(
                                    text = stringResource(R.string.backup_banner_grant_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = titleModifier,
                                )
                                // The fix line, in the stalled hint's style. The section's
                                // condition covers both a lost grant and a tree that no
                                // longer answers (renamed/moved/deleted folder, unmounted
                                // volume, expired cloud session) - see the widened
                                // "location usable" verdict in docs/BACKUP_V2_NOTES.md.
                                Text(
                                    text = stringResource(R.string.backup_banner_grant_body),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            }
                            is BackupBannerLogic.Section.Stalled -> {
                                // Stalled ("the machinery has gone silent"): no automatic attempt
                                // of either kind for n+2 days. The wording deliberately talks
                                // about attempts rather than backups, so it cannot be read as
                                // covering failing attempts (the failure section's job), and the
                                // title avoids both "stale" and "overdue" for the same reason.
                                Text(
                                    text = stringResource(R.string.backup_banner_stalled_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = titleModifier,
                                )
                                Text(
                                    text =
                                        pluralStringResource(
                                            R.plurals.backup_banner_stalled_text,
                                            section.intervalDays,
                                            localizedBannerDate(section.anchorMillis),
                                            section.intervalDays,
                                        ),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                // The likeliest real-world cause once the app itself works:
                                // platform power-saving machinery. An app bug is also possible;
                                // the hint points at what the user can actually check.
                                Text(
                                    text =
                                        stringResource(R.string.backup_banner_stalled_power_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            }
                        }
                    }
                }
                // The banner's one close control, floated over the corner rather than
                // sharing the first title's row, so its 48dp touch box cannot stretch any
                // title's spacing. The +2dp offset centres the 24dp glyph on the first
                // title's line: that line box sits 16dp down (the sections column's top
                // padding) and is 20sp tall at the default font scale, centring at 26dp -
                // 2dp below the icon box's own centre. The 16dp top inset also matches the
                // content's horizontal rhythm, so the glyph is not vertically cramped the
                // way a smaller inset would leave it, and the touch box stays fully inside
                // the card (a negative offset here would push the ripple past the Surface).
                // At larger font scales the centre drifts a couple of dp, imperceptibly.
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.align(Alignment.TopEnd).offset(y = 2.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = stringResource(R.string.backup_banner_dismiss),
                    )
                }
            }
            // Deduplicated actions on their own trailing row below the text, right-aligned,
            // ordered as the sections they serve read on the banner: the log (failure, stalled)
            // first, then the recovery action trailing as the emphasized one (Open Settings,
            // verdict-driven - see below).
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                if (
                    state.sections.any {
                        it is BackupBannerLogic.Section.Failure ||
                            it is BackupBannerLogic.Section.Stalled
                    }
                ) {
                    TextButton(
                        onClick = onOpenLog,
                        colors =
                            ButtonDefaults.textButtonColors(
                                contentColor = MaterialTheme.colorScheme.onErrorContainer
                            ),
                    ) {
                        Text(stringResource(R.string.backup_banner_open_log))
                    }
                }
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
                if (state.locationUnusable) {
                    TextButton(
                        onClick = onOpenSettings,
                        colors =
                            ButtonDefaults.textButtonColors(
                                contentColor = MaterialTheme.colorScheme.onErrorContainer
                            ),
                    ) {
                        Text(stringResource(R.string.backup_banner_open_settings))
                    }
                }
            }
        }
    }
}
