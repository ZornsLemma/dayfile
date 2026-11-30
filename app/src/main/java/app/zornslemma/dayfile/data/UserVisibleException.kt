package app.zornslemma.dayfile.data

import androidx.annotation.StringRes

/**
 * Exception used to signal a failure that is safe to surface directly to the user. Carries an
 * Android string resource ID and optional format arguments so the UI can present a localised
 * message without the data layer needing access to UI strings.
 *
 * Error-display contract (October 2026, see docs/BACKUP_V2_NOTES.md, "Event log" and "Error text
 * and i18n"):
 * * [resId] (with [args]) is the user-facing failure text: a translatable sentence describing what
 *   failed. Where the code knows the operation that failed it names that; it never claims a cause
 *   it does not know for certain.
 * * [technicalDetail] is the specific fact behind the failure, shown beneath the coarse localized
 *   [resId] sentence. It is usually an exception's verbatim text, or a short factual fragment where
 *   there is no exception (e.g. "createDocument returned null"). Verbatim framework text stays
 *   verbatim - it is not ours to translate. A manufactured fragment that says something the user
 *   can act on may be localized. Because this field is a plain string, it is resolved before the
 *   exception is constructed (at a throw site that has a Context) and is baked in from then on: a
 *   dialog simply displays it, and the log path stores it at write time. A no-information
 *   breadcrumb stays English for support. It reaches the user through two deliberate routes - shown
 *   beneath the localized sentence in one-shot error dialogs (there is no log row to defer to, and
 *   the details must not be forced into logcat), and stored in the automated backup log's technical
 *   detail column (where the banner defers to the log screen instead of showing it). The
 *   exception-supertype message is [technicalDetail] verbatim, so logcat keeps working.
 *
 * When to classify (and when not to) - the rule is information gain, not politeness. Wrapping an
 * exception as a UserVisibleException is earned only when the catching site has learned something
 * specific the display does not already say: the SecurityException catch reports "the backup folder
 * is no longer accessible" because that is a different, actionable fact than "the backup failed". A
 * generic failure that surfaces mid-copy (an IOException from a provider dying during the stream)
 * teaches nothing beyond what the surrounding title or status line already states - "the backup
 * failed" - so it is deliberately left unclassified: the surfaces that show a sentence show their
 * title alone, and the truth lives in the technical detail. Never manufacture a sentence by
 * pattern-matching an exception's message text; a wrong cause is worse than no cause. If the
 * platform ever offers a genuinely typed exception for a class worth naming (say, a real
 * out-of-space type), classify it at that catch site - the banner, log and notification all inherit
 * the better sentence.
 */
class UserVisibleException(
    @StringRes val resId: Int,
    val args: List<Any> = emptyList(),
    val technicalDetail: String? = null,
) : Exception(technicalDetail)

/**
 * The technical diagnostic for a caught throwable that is not a [UserVisibleException]: its class
 * name plus message ("IOException: Permission denied"). Used for error dialogs and the automated
 * backup log's technical detail column, so unclassified failures still carry something googleable
 * without pretending to be a classified failure.
 */
fun Throwable.unclassifiedTechnicalDetail(): String =
    javaClass.simpleName + (message?.let { ": $it" } ?: "")
