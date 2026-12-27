package com.lagradost.cloudstream3.cast.tvweb

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.lagradost.api.Log
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates foreground execution on the phone when the Samsung/Smart TV Web App
 * triggers a provider action (Home, Search, Details, Links) that requires interactive
 * Cloudflare verification.
 *
 * Instead of spawning a separate WebView, tapping the push notification brings [MainActivity]
 * to the foreground and re-runs the EXACT same real provider call (`APIRepository`), allowing
 * the provider's own native Cloudflare solver to open on the phone, save cookies into its own
 * session, and return the real result directly back to the TV Web App!
 */
object TvWebCfChallengeManager {

    private const val TAG = "TvWebCfChallenge"
    private const val CHANNEL_ID = "cloudstream3.tv_cf_solve"
    private const val NOTIFICATION_ID = 9289

    const val ACTION_RUN_TV_TASK = "com.lagradost.cloudstream3.action.RUN_TV_TASK"
    const val EXTRA_TASK_ID = "extra_tv_task_id"

    enum class Status { PENDING, RUNNING, SOLVED, FAILED, CANCELLED }

    data class PendingTvTask(
        val id: String,
        val label: String,
        val executor: () -> JSONObject,
        @Volatile var status: Status = Status.PENDING,
        @Volatile var result: JSONObject? = null,
        @Volatile var errorMessage: String? = null,
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    private val tasks = ConcurrentHashMap<String, PendingTvTask>()

    fun isCloudflareError(rawError: String?): Boolean {
        if (rawError.isNullOrBlank()) return false
        val l = rawError.lowercase()
        return l.contains("cloudflare") ||
            l.contains("just a moment") ||
            l.contains("cf_chl") ||
            l.contains("turnstile") ||
            l.contains("403") ||
            l.contains("503") ||
            l.contains("unexpected character ('<'")
    }

    /**
     * Enqueues a real provider task to run when the user taps the phone notification
     * and brings CloudStream to the foreground.
     */
    fun enqueueForegroundTask(
        context: Context,
        label: String,
        executor: () -> JSONObject,
    ): PendingTvTask {
        val now = System.currentTimeMillis()
        tasks.entries.removeIf { now - it.value.createdAtMs > 5 * 60 * 1000L }

        val id = UUID.randomUUID().toString().take(8)
        val task = PendingTvTask(id = id, label = label, executor = executor)
        tasks[id] = task
        postTaskNotification(context.applicationContext, task)
        Log.d(TAG, "Enqueued foreground TV task id=$id label=$label")
        return task
    }

    fun getTask(id: String): PendingTvTask? = tasks[id]

    /**
     * Called by [MainActivity] once the user taps the notification and the app is in foreground.
     * Runs the exact real provider call on a background IO thread while the Activity is active
     * so the provider's own Cloudflare WebView/solver can appear normally on screen.
     */
    fun executeForegroundTask(activity: Activity, taskId: String) {
        val task = tasks[taskId]
        if (task == null) {
            Toast.makeText(activity, "TV request expired — try again on TV", Toast.LENGTH_SHORT).show()
            cancelNotification(activity)
            return
        }
        if (task.status == Status.RUNNING || task.status == Status.SOLVED) return

        task.status = Status.RUNNING
        cancelNotification(activity)
        Toast.makeText(activity, "Verifying ${task.label} for TV...", Toast.LENGTH_SHORT).show()

        ioSafe {
            try {
                val res = task.executor.invoke()
                task.result = res
                val ok = res.optBoolean("ok", false)
                task.status = if (ok) Status.SOLVED else Status.FAILED
                if (!ok) {
                    task.errorMessage = res.optString("error", "Verification failed")
                }
                activity.runOnUiThread {
                    val msg = if (ok) {
                        "${task.label} ready — continuing on TV!"
                    } else {
                        "${task.label}: ${task.errorMessage ?: "failed"}"
                    }
                    Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Foreground TV task failed: ${e.message}")
                task.errorMessage = e.message ?: "Failed"
                task.status = Status.FAILED
            }
        }
    }

    private fun postTaskNotification(context: Context, task: PendingTvTask) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "TV Cloudflare Verification",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Notifies when your Smart TV needs Cloudflare verification on your phone"
                }
                nm.createNotificationChannel(channel)
            }

            val intent = Intent(context, MainActivity::class.java).apply {
                action = ACTION_RUN_TV_TASK
                putExtra(EXTRA_TASK_ID, task.id)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
            }

            val pi = PendingIntent.getActivity(
                context,
                task.id.hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_baseline_tv_24)
                .setContentTitle("Cloudflare Check Needed for TV")
                .setContentText("Tap to open ${task.label} and solve Cloudflare — TV will continue automatically")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()

            nm.notify(NOTIFICATION_ID, notif)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to post TV CF notification: ${e.message}")
        }
    }

    private fun cancelNotification(context: Context?) {
        try {
            val nm = context?.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(NOTIFICATION_ID)
        } catch (_: Exception) {}
    }
}
