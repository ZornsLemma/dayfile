package app.zornslemma.dayfile.ui

import android.net.Uri
import android.provider.DocumentsContract
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.dropUnlessResumed
import app.zornslemma.dayfile.R
import app.zornslemma.dayfile.data.BackupLogEventEntity
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.launch

/**
 * The automated-backup event log: a simple, mildly technical, reverse-chronological list of
 * automatic backup attempts. Each row shows the attempt time, a localized success/failure line, and
 * the attempt's target ("directory · filename"); failed rows also show their stored diagnostics -
 * the localized sentence the worker resolved at write time, and the technical detail beneath it
 * (this screen is where the banner deliberately omits the detail) - and success rows may show the
 * deletion pass's stored cleanup result: the localized summary sentence and the per-file detail
 * beneath it, the same audience split as the failure pair. See docs/BACKUP_V2_NOTES.md, "Event log"
 * and "Log integration".
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupLogScreen(
    viewModel: BackupLogViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val events by viewModel.events.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    // "Any content above the top of the viewport, even a pixel" — exactly the condition for
    // showing the scroll-to-top FAB. A new log row arriving while the screen is open (or the
    // user scrolling down, however far) satisfies it. No auto-scroll is attempted on arrival:
    // the FAB appearing IS the "new content above" signal, and the user chooses when to jump.
    // derivedStateOf keeps the recomposition surface to the boolean, not every scroll frame.
    val showScrollToTop = remember {
        derivedStateOf {
            listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0
        }
    }

    Scaffold(
        floatingActionButton = {
            AnimatedVisibility(
                visible = showScrollToTop.value,
                // Fade only so the FAB neither pops nor abruptly changes size.
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                Column(horizontalAlignment = Alignment.End) {
                    FloatingActionButton(
                        onClick = { scope.launch { listState.animateScrollToItem(0) } }
                    ) {
                        Icon(
                            imageVector = Icons.Filled.ArrowUpward,
                            contentDescription =
                                stringResource(
                                    R.string.backup_log_scroll_to_top_content_description
                                ),
                        )
                    }
                }
            }
        },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.backup_log_title),
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    // dropUnlessResumed on navigation-causing clicks: see HomeScreen.
                    IconButton(onClick = dropUnlessResumed(block = onBack)) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.back_content_description),
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        if (events.isEmpty()) {
            Text(
                text = stringResource(R.string.backup_log_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = modifier.fillMaxSize().padding(innerPadding).padding(16.dp),
            )
        } else {
            // Bottom padding sized to clear the FAB (FloatingActionButton: 56dp + its
            // 16dp resting offset), so the very last row can be scrolled fully into view
            // without the FAB occulting it. contentPadding rather than trailing spacer items:
            // the empty-state geometry is unchanged and no item-composition subtleties arise.
            // The whole log is a selection container: the log is the app's diagnostics
            // surface, and the obvious next step after reading a failure is pasting it into
            // a bug report, chat or e-mail. Selection state is per-composition, so a
            // selection can vanish when LazyColumn recycles a scrolled-out item - copying
            // the row in view, the common case, is unaffected.
            SelectionContainer(modifier = modifier.fillMaxSize().padding(innerPadding)) {
                LazyColumn(state = listState, contentPadding = PaddingValues(bottom = 72.dp)) {
                    items(events, key = { it.id }) { event -> BackupLogItem(event) }
                }
            }
        }
    }
}

@Composable
private fun BackupLogItem(event: BackupLogEventEntity) {
    // Absolute date+time, matching the history screen's timestamp treatment: this is a
    // troubleshooting record where absolute instants matter more than relative age.
    val timestamp =
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)
            .format(Instant.ofEpochMilli(event.timestamp).atZone(ZoneId.systemDefault()))
    // The attempt's target - where it was aimed, what it was writing - as one self-contained
    // line on every row (docs/BACKUP_V2_NOTES.md, "Event log"): failures need it for provider
    // correlation, successes to tie the row to the file in the folder. The directory repeats
    // on every row by design: rows are self-contained, not compressed for style. Rows from
    // before the columns existed (dev devices only) show without the line.
    val target =
        listOfNotNull(
                event.directoryUri?.let { directoryDisplayText(it) }?.takeIf { it.isNotBlank() },
                event.fileName,
            )
            .joinToString(separator = " $middleDot ")
    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(
            text = timestamp,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 4.dp),
        )
        Text(
            text =
                stringResource(
                    if (event.success) R.string.backup_log_event_succeeded
                    else R.string.backup_log_event_failed
                ),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (target.isNotEmpty()) {
            Text(
                text = target,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // The deletion pass's stored result on a success row (phase 4 - docs/BACKUP_V2_NOTES.md,
        // "Log integration"). The summary is the write-time-resolved localized sentence ("Removed
        // 3 old backups" etc.), so it renders like the failure rows' message - the user-facing
        // fact. Null on both columns means "nothing to report": pass skipped, tree-check
        // failure, or never ran.
        if (!event.cleanupSummary.isNullOrBlank()) {
            Text(text = event.cleanupSummary, style = MaterialTheme.typography.bodySmall)
        }
        // The per-file diagnostic beneath its summary, on the failure rows' pattern: this is
        // the second line of the pair the banner never sees. Newline-separated stored lines -
        // bare filenames for confirmed deletions, "name — fragment" for the ones that could not
        // be removed - so one Text renders the whole block. Diagnostics coloring and the
        // screen-wide SelectionContainer make it selectable exactly like the technical detail
        // (the verbatim fragments here are likewise the most informative artifact of the failure).
        if (!event.cleanupDetail.isNullOrBlank()) {
            Text(
                text = event.cleanupDetail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!event.message.isNullOrBlank()) {
            Text(text = event.message, style = MaterialTheme.typography.bodySmall)
        }
        // The write path's one machine-checkable failure fact the log carries as a structured
        // flag (docs/BACKUP_V2_NOTES.md, "Event log"): the attempt's cleanup delete of the
        // partially written document failed, so a partial file remains in the backup folder.
        // Shown as a localized sentence on the failed row, never on the banner (which sees
        // only the localized failure sentence). QA-runnable on demand via the
        // BackupDebugFlags.deleteFailure flag.
        if (event.cleanupFailed) {
            Text(
                text = stringResource(R.string.backup_log_event_cleanup_failed),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        // The technical detail on its own line (October 2026 two-column split - see
        // docs/BACKUP_V2_NOTES.md, "Event log"): the exception's verbatim text, a factual
        // fragment, or a localized fact the user can act on. This screen is where the detail
        // the banner deliberately omits lives.
        if (!event.technicalDetail.isNullOrBlank()) {
            Text(
                text = event.technicalDetail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// The directory as it should display: the tree document id (e.g. "primary:Documents"), with
// the storage-root prefix stripped so a local folder reads like the Settings tile's display
// name; anything unparseable falls back to the raw stored string. Display-only shaping - the
// stored value stays the raw tree URI.
private fun directoryDisplayText(directoryUri: String): String =
    try {
        DocumentsContract.getTreeDocumentId(Uri.parse(directoryUri)).removePrefix("primary:")
    } catch (e: Exception) {
        directoryUri
    }
