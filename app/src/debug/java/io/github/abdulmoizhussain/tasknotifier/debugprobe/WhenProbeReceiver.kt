package io.github.abdulmoizhussain.tasknotifier.debugprobe

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import io.github.abdulmoizhussain.tasknotifier.R
import io.github.abdulmoizhussain.tasknotifier.common.Constants
import io.github.abdulmoizhussain.tasknotifier.diagnostics.DiagnosticLog

/**
 * TEMPORARY MEASUREMENT TOOL - debug builds only.
 *
 * Measures the age at which Android starts silently rejecting a notification
 * because its `when` timestamp is too far in the past. See
 * docs/NOTIFICATION_LOSS_INVESTIGATION.md - the platform logs
 * "Ignored enqueue for old <when> notification" and drops the post, and the
 * threshold is documented nowhere.
 *
 * It posts one notification per age in [AGE_LADDER_DAYS], waits, then reports
 * which survived, as a table in logcat under the tag [TAG] and as a
 * `WHEN_PROBE_RESULT` diagnostic event.
 *
 * It deliberately calls NotificationManager.notify directly rather than going
 * through MyNotificationManager, because MyNotificationManager.safeWhen would
 * clamp the very values being measured.
 *
 * Run it with:
 *
 *   adb shell am broadcast -n io.github.abdulmoizhussain.tasknotifier/.debugprobe.WhenProbeReceiver
 *
 * Optional extras:
 *   --es channel silent     post on the silent channel (default: default channel)
 *   --ez ongoing true       post as ongoing (default: false)
 *
 * Notification ids live in a reserved range far above any task id, and every
 * one is cancelled before the probe finishes, so it cannot disturb real
 * reminders. Delete this file and app/src/debug/AndroidManifest.xml when done.
 */
class WhenProbeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val applicationContext = context.applicationContext
        val useSilentChannel = intent.getStringExtra("channel") == "silent"
        val ongoing = intent.getBooleanExtra("ongoing", false)
        // setShowWhen only controls whether the timestamp is rendered. Pass
        // --ez showWhen false to check whether hiding it also exempts the
        // notification from the age check. It does not.
        val showWhen = intent.getBooleanExtra("showWhen", true)
        val pendingResult = goAsync()

        Thread {
            try {
                runProbe(applicationContext, useSilentChannel, ongoing, showWhen)
            } catch (exception: Exception) {
                Log.e(TAG, "probe failed", exception)
            } finally {
                pendingResult.finish()
            }
        }.start()
    }

    private fun runProbe(
        context: Context,
        useSilentChannel: Boolean,
        ongoing: Boolean,
        showWhen: Boolean,
    ) {
        val notificationManager = context
            .getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelId = if (useSilentChannel) {
            Constants.NOTIFICATION_CHANNEL_SILENT
        } else {
            Constants.NOTIFICATION_CHANNEL_DEFAULT
        }
        val now = System.currentTimeMillis()

        Log.i(
            TAG,
            "=== when-age probe: channel=$channelId ongoing=$ongoing showWhen=$showWhen now=$now ===",
        )

        // Post one notification per age, spaced slightly. Spacing is not the
        // variable under test (see doc section 7); the gap only keeps posting
        // rate out of the picture entirely.
        AGE_LADDER_DAYS.forEachIndexed { index, ageDays ->
            val notificationId = FIRST_PROBE_ID + index
            val whenMillis = now - (ageDays * MILLIS_PER_DAY).toLong()

            val builder = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_stat_notification)
                .setContentTitle("when-probe ${formatAge(ageDays)}")
                .setContentText("id=$notificationId when=$whenMillis")
                .setWhen(whenMillis)
                .setShowWhen(showWhen)
                .setOngoing(ongoing)

            try {
                notificationManager.notify(notificationId, builder.build())
            } catch (exception: Exception) {
                Log.e(TAG, "notify threw for age=$ageDays", exception)
            }
            Thread.sleep(POST_GAP_MILLIS)
        }

        // Control: when = 0 means "no timestamp at all". Shows whether opting out
        // of the timestamp is a way around the age check.
        try {
            notificationManager.notify(
                ZERO_WHEN_ID,
                NotificationCompat.Builder(context, channelId)
                    .setSmallIcon(R.drawable.ic_stat_notification)
                    .setContentTitle("when-probe when=0")
                    .setContentText("id=$ZERO_WHEN_ID when=0")
                    .setWhen(0L)
                    .setShowWhen(showWhen)
                    .setOngoing(ongoing)
                    .build(),
            )
        } catch (exception: Exception) {
            Log.e(TAG, "notify threw for when=0", exception)
        }

        Thread.sleep(SETTLE_MILLIS)

        val activeIds: Set<Int> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            notificationManager.activeNotifications.map { it.id }.toSet()
        } else {
            emptySet()
        }

        val rows = AGE_LADDER_DAYS.mapIndexed { index, ageDays ->
            ProbeRow(ageDays, FIRST_PROBE_ID + index, activeIds.contains(FIRST_PROBE_ID + index))
        }

        val zeroWhenAccepted = activeIds.contains(ZERO_WHEN_ID)
        report(context, rows, channelId, ongoing, showWhen, zeroWhenAccepted)

        rows.forEach { notificationManager.cancel(it.notificationId) }
        notificationManager.cancel(ZERO_WHEN_ID)
        Log.i(TAG, "=== probe finished; probe notifications cancelled ===")
    }

    private fun report(
        context: Context,
        rows: List<ProbeRow>,
        channelId: String,
        ongoing: Boolean,
        showWhen: Boolean,
        zeroWhenAccepted: Boolean,
    ) {
        Log.i(TAG, "| age of `when`  |     id | accepted |")
        Log.i(TAG, "| -------------- | ------ | -------- |")
        rows.forEach { row ->
            Log.i(
                TAG,
                "| %-14s | %6d | %-8s |".format(
                    formatAge(row.ageDays),
                    row.notificationId,
                    if (row.accepted) "YES" else "no",
                ),
            )
        }

        val lastAccepted = rows.lastOrNull { it.accepted }?.ageDays
        val firstRejected = rows.firstOrNull { !it.accepted }?.ageDays
        val boundary = when {
            firstRejected == null -> "no rejection up to ${formatAge(rows.last().ageDays)}"
            lastAccepted == null -> "everything rejected, even ${formatAge(rows.first().ageDays)}"
            else -> "between ${formatAge(lastAccepted)} and ${formatAge(firstRejected)}"
        }
        Log.i(
            TAG,
            "| %-14s | %6d | %-8s |".format("when=0", ZERO_WHEN_ID, if (zeroWhenAccepted) "YES" else "no"),
        )
        Log.i(TAG, "THRESHOLD: $boundary  (showWhen=$showWhen)")

        DiagnosticLog.record(
            context,
            "WHEN_PROBE_RESULT",
            attributes = mapOf(
                "channelId" to channelId,
                "ongoing" to ongoing,
                "showWhen" to showWhen,
                "threshold" to boundary,
                "zeroWhenAccepted" to zeroWhenAccepted,
                "accepted" to rows.filter { it.accepted }.map { formatAge(it.ageDays) },
                "rejected" to rows.filterNot { it.accepted }.map { formatAge(it.ageDays) },
            ),
        )
    }

    private fun formatAge(ageDays: Double): String {
        return if (ageDays == 0.0) "now" else "%.2f d".format(ageDays)
    }

    private data class ProbeRow(
        val ageDays: Double,
        val notificationId: Int,
        val accepted: Boolean,
    )

    companion object {
        private const val TAG = "WhenProbe"

        /** Well above any Room task id, so the probe cannot collide with a real reminder. */
        private const val FIRST_PROBE_ID = 900_001

        /** Control notification posted with `when = 0` (no timestamp). */
        private const val ZERO_WHEN_ID = 900_999

        private const val MILLIS_PER_DAY = 86_400_000.0
        private const val POST_GAP_MILLIS = 150L
        private const val SETTLE_MILLIS = 3_000L

        /**
         * Ages to test, in days. Dense around 14 days because that is the figure
         * reported publicly, and extended past 20-24 days because the Samsung
         * export put the real boundary there (doc section 10).
         */
        private val AGE_LADDER_DAYS = listOf(
            0.0, 1.0, 7.0, 12.0,
            13.0, 13.50, 13.90, 14.00, 14.10, 14.50, 15.0,
            16.0, 18.0, 20.0, 21.0, 22.0, 23.0, 24.0, 25.0,
            28.0, 30.0, 45.0,
        )
    }
}
