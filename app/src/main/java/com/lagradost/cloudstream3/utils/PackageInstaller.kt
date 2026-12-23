package com.lagradost.cloudstream3.utils

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.services.PackageInstallerService
import com.lagradost.cloudstream3.utils.Coroutines.main
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

const val INSTALL_ACTION = "ApkInstaller.INSTALL_ACTION"

class ApkInstaller(
    private val service: PackageInstallerService,
    private val onInstallFinished: ((Boolean) -> Unit)? = null,
) {

    companion object {
        /**
         * Used for postponed installations
         **/
        var delayedInstaller: DelayedInstaller? = null
        private const val TAG = "ApkInstaller"
    }

    private val receiverRegistered = AtomicBoolean(false)
    private var statusCallback: ((InstallProgressStatus) -> Unit)? = null

    inner class DelayedInstaller(
        private val session: PackageInstaller.Session,
        private val intent: IntentSender
    ) {
        fun startInstallation(): Boolean {
            return try {
                session.commit(intent)
                true
            } catch (e: Exception) {
                logError(e)
                false
            }.also { delayedInstaller = null }
        }
    }

    private val packageInstaller = service.packageManager.packageInstaller

    enum class InstallProgressStatus {
        Preparing,
        Downloading,
        Installing,
        Failed,
    }

    private val installActionReceiver = object : BroadcastReceiver() {
        @SuppressLint("UnsafeIntentLaunch")
        override fun onReceive(context: Context, intent: Intent) {
            val status = intent.getIntExtra(
                PackageInstaller.EXTRA_STATUS,
                PackageInstaller.STATUS_FAILURE
            )
            val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
            Log.d(TAG, "Install status=$status message=$message")
            when (status) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val userAction = intent.getSafeParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    if (userAction != null) {
                        userAction.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        try {
                            context.startActivity(userAction)
                        } catch (e: Exception) {
                            logError(e)
                            statusCallback?.invoke(InstallProgressStatus.Failed)
                            onInstallFinished?.invoke(false)
                        }
                    } else {
                        statusCallback?.invoke(InstallProgressStatus.Failed)
                        onInstallFinished?.invoke(false)
                    }
                }
                PackageInstaller.STATUS_SUCCESS -> {
                    onInstallFinished?.invoke(true)
                }
                PackageInstaller.STATUS_FAILURE_ABORTED -> {
                    onInstallFinished?.invoke(false)
                }
                PackageInstaller.STATUS_FAILURE_CONFLICT -> {
                    main {
                        showToast(
                            "Update failed: APK signature conflict (reinstall required)",
                            Toast.LENGTH_LONG
                        )
                    }
                    statusCallback?.invoke(InstallProgressStatus.Failed)
                    onInstallFinished?.invoke(false)
                }
                PackageInstaller.STATUS_FAILURE_STORAGE -> {
                    main {
                        showToast("Update failed: not enough storage space", Toast.LENGTH_LONG)
                    }
                    statusCallback?.invoke(InstallProgressStatus.Failed)
                    onInstallFinished?.invoke(false)
                }
                PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> {
                    main {
                        showToast("Update failed: incompatible APK", Toast.LENGTH_LONG)
                    }
                    statusCallback?.invoke(InstallProgressStatus.Failed)
                    onInstallFinished?.invoke(false)
                }
                else -> {
                    main {
                        showToast(
                            "Update failed${if (!message.isNullOrBlank()) ": $message" else ""}",
                            Toast.LENGTH_LONG
                        )
                    }
                    statusCallback?.invoke(InstallProgressStatus.Failed)
                    onInstallFinished?.invoke(false)
                }
            }
        }
    }

    fun installApk(
        context: Context,
        inputStream: InputStream,
        size: Long,
        installProgress: (bytesRead: Int) -> Unit,
        installProgressStatus: (InstallProgressStatus) -> Unit
    ) {
        statusCallback = installProgressStatus
        installProgressStatus.invoke(InstallProgressStatus.Preparing)
        var activeSession: Int? = null

        try {
            val installParams =
                PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)

            if (size > 0L) {
                installParams.setSize(size)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                installParams.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }

            activeSession = packageInstaller.createSession(installParams)

            val session = packageInstaller.openSession(activeSession)
            installProgressStatus.invoke(InstallProgressStatus.Downloading)

            val writeLength = if (size > 0L) size else -1L
            session.openWrite(context.packageName, 0, writeLength)
                .use { outputStream ->
                    val buffer = ByteArray(16 * 1024)
                    var bytesRead = inputStream.read(buffer)

                    while (bytesRead >= 0) {
                        if (bytesRead > 0) {
                            outputStream.write(buffer, 0, bytesRead)
                            installProgress.invoke(bytesRead)
                        }
                        bytesRead = inputStream.read(buffer)
                    }

                    session.fsync(outputStream)
                    inputStream.close()
                }

            // Explicit package target + FLAG_MUTABLE on Android 12+ (API 31+) is required so
            // PackageInstaller can populate EXTRA_STATUS and EXTRA_INTENT in the callback.
            val installIntent = Intent(INSTALL_ACTION).setPackage(context.packageName)

            val installFlags = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                else -> PendingIntent.FLAG_UPDATE_CURRENT
            }

            val intentSender = PendingIntent.getBroadcast(
                service, activeSession, installIntent, installFlags
            ).intentSender

            // Always commit immediately so the install prompt appears right away
            installProgressStatus.invoke(InstallProgressStatus.Installing)
            session.commit(intentSender)
        } catch (e: Exception) {
            logError(e)

            unregisterInstallActionReceiver()
            installProgressStatus.invoke(InstallProgressStatus.Failed)
            onInstallFinished?.invoke(false)

            activeSession?.let { sessionId ->
                try {
                    packageInstaller.abandonSession(sessionId)
                } catch (_: Exception) {}
            }
        }
    }

    init {
        registerInstallActionReceiver()
    }

    private fun registerInstallActionReceiver() {
        if (receiverRegistered.compareAndSet(false, true)) {
            val intentFilter = IntentFilter().apply {
                addAction(INSTALL_ACTION)
            }
            Log.d(TAG, "Registering install action event receiver")
            service.registerBroadcastReceiver(installActionReceiver, intentFilter)
        }
    }

    fun unregisterInstallActionReceiver() {
        if (receiverRegistered.compareAndSet(true, false)) {
            Log.d(TAG, "Unregistering install action event receiver")
            try {
                service.unregisterReceiver(installActionReceiver)
            } catch (e: Exception) {
                logError(e)
            }
        }
    }
}
