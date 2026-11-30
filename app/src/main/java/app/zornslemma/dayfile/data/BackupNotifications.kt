package app.zornslemma.dayfile.data

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.zornslemma.dayfile.MainActivity
import app.zornslemma.dayfile.R
import kotlinx.coroutines.CancellationException

/**
 * The one notification this app posts: an automatic backup attempt failed.
 *
 * Failure only. A success notification every day would train people to swipe without reading, and
 * the event log already gives them the confirmation. Stalled backups and lost grants are not
 * notified because neither can be detected while the process is dead.
 *
 * There is one fixed id, so the shade only ever holds the latest and a re-post re-alerts instead of
 * piling up. Cancelling when the failure ends (a successful automatic attempt, or automation
 * switched off) is a no-op when nothing is showing, so the worker needs no notification-permission
 * logic of its own. Posting is best-effort: the platform silently drops notifications when they are
 * disabled, and even if it threw, nothing here can fail the backup or its log row.
 */
object BackupNotifications {
    private const val TAG = "BackupNotifications"

    const val CHANNEL_ID = "backup_problems"

    private const val FAILURE_NOTIFICATION_ID = 1

    // Both gestures (body tap, View log action) launch the app carrying this extra, and the
    // value tells MainActivity which one. A normal launcher tap carries no extra, so ordinary
    // entry is never mistaken for a notification entry.
    const val EXTRA_NOTIFICATION_ENTRY = "app.zornslemma.dayfile.extra.NOTIFICATION_ENTRY"
    const val ENTRY_OPEN_HOME = 0
    const val ENTRY_OPEN_LOG = 1

    // Distinct request codes: PendingIntent matching ignores extras, so the tap and the
    // action intents must differ by request code to coexist.
    private const val REQUEST_OPEN_HOME = 1
    private const val REQUEST_OPEN_LOG = 2

    /**
     * Posts (or replaces) the failure notification. [localizedSentence] is the failed attempt's
     * sentence, already resolved to text by the worker; it is the same one the failure banner
     * shows. If it is null (an unclassified throwable) the notification is title-only, matching the
     * banner. The technical detail is not shown here - it belongs in the log.
     */
    fun postFailure(context: Context, localizedSentence: String?) {
        try {
            val appContext = context.applicationContext
            val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
            ensureChannel(appContext, manager)

            val builder =
                NotificationCompat.Builder(appContext, CHANNEL_ID)
                    // The dedicated notification icon: the launcher's monochrome glyph without
                    // its safe-zone shrink, which was microscopic at notification size.
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(appContext.getString(R.string.backup_log_event_failed))
                    .setContentIntent(
                        openAppPendingIntent(appContext, ENTRY_OPEN_HOME, REQUEST_OPEN_HOME)
                    )
                    .setAutoCancel(true)
            if (localizedSentence != null) {
                builder
                    .setContentText(localizedSentence)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(localizedSentence))
            }
            // The View log action opens the technical detail the body cannot show.
            // setAutoCancel only covers the content intent, so MainActivity cancels the
            // notification itself when it consumes the action's extra.
            builder.addAction(
                0,
                appContext.getString(R.string.backup_banner_open_log),
                openAppPendingIntent(appContext, ENTRY_OPEN_LOG, REQUEST_OPEN_LOG),
            )
            NotificationManagerCompat.from(appContext)
                .notify(FAILURE_NOTIFICATION_ID, builder.build())
        } catch (e: Exception) {
            // Nothing above suspends, so this cannot throw CancellationException today. Rethrow
            // it anyway so a future refactor that adds a suspension point cannot quietly swallow
            // a cancellation.
            if (e is CancellationException) throw e
            Log.w(TAG, "Posting the failure notification failed", e)
        }
    }

    /** Removes the failure notification if it is still showing. */
    fun cancel(context: Context) {
        try {
            NotificationManagerCompat.from(context.applicationContext)
                .cancel(FAILURE_NOTIFICATION_ID)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Cancelling the failure notification failed", e)
        }
    }

    /**
     * The PendingIntent for a notification gesture: the launcher intent plus the entry extra.
     * NEW_TASK because the launch starts outside any task; SINGLE_TOP so a warm app gets
     * onNewIntent instead of a second MainActivity (MainActivity is always its task's top
     * activity - every screen is a destination inside its nav graph).
     */
    private fun openAppPendingIntent(
        context: Context,
        entry: Int,
        requestCode: Int,
    ): PendingIntent {
        val launch =
            context.packageManager.getLaunchIntentForPackage(context.packageName)
                ?: Intent(context, MainActivity::class.java)
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        launch.putExtra(EXTRA_NOTIFICATION_ENTRY, entry)
        return PendingIntent.getActivity(
            context,
            requestCode,
            launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    // Created lazily on the first post: it is idempotent and cheap, and there is nothing to
    // gain from creating a channel before anything can post to it.
    private fun ensureChannel(context: Context, manager: NotificationManager) {
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel =
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.backup_notification_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            )
        manager.createNotificationChannel(channel)
    }
}
