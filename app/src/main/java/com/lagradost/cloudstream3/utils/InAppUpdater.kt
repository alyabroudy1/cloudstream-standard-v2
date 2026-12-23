package com.lagradost.cloudstream3.utils

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.preference.PreferenceManager
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.BufferedSink
import okio.buffer
import okio.sink
import java.io.File
import android.text.TextUtils
import com.lagradost.cloudstream3.MainActivity.Companion.deleteFileOnExit
import com.lagradost.cloudstream3.services.PackageInstallerService
import com.lagradost.cloudstream3.utils.AppContextUtils.setDefaultFocus
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader


class InAppUpdater {
    companion object {
        private const val GITHUB_USER_NAME = "alyabroudy1"
        private const val GITHUB_REPO = "cloudstream-standard-v2"

        private const val LOG_TAG = "InAppUpdater"

        // === IN APP UPDATER ===
        data class GithubAsset(
            @JsonProperty("name") val name: String,
            @JsonProperty("size") val size: Int, // Size bytes
            @JsonProperty("browser_download_url") val browserDownloadUrl: String, // download link
            @JsonProperty("content_type") val contentType: String, // application/vnd.android.package-archive
        )

        data class GithubRelease(
            @JsonProperty("tag_name") val tagName: String, // Version code
            @JsonProperty("body") val body: String, // Desc
            @JsonProperty("assets") val assets: List<GithubAsset>,
            @JsonProperty("target_commitish") val targetCommitish: String, // branch
            @JsonProperty("prerelease") val prerelease: Boolean,
            @JsonProperty("node_id") val nodeId: String //Node Id
        )

        data class GithubObject(
            @JsonProperty("sha") val sha: String, // sha 256 hash
            @JsonProperty("type") val type: String, // object type
            @JsonProperty("url") val url: String,
        )

        data class GithubTag(
            @JsonProperty("object") val githubObject: GithubObject,
        )

        data class Update(
            @JsonProperty("shouldUpdate") val shouldUpdate: Boolean,
            @JsonProperty("updateURL") val updateURL: String?,
            @JsonProperty("updateVersion") val updateVersion: String?,
            @JsonProperty("changelog") val changelog: String?,
            @JsonProperty("updateNodeId") val updateNodeId: String?
        )

        private suspend fun Activity.getAppUpdate(): Update {
            return try {
                val settingsManager = PreferenceManager.getDefaultSharedPreferences(this)
                if (settingsManager.getBoolean(
                        getString(R.string.prerelease_update_key),
                        resources.getBoolean(R.bool.is_prerelease)
                    )
                ) {
                    getPreReleaseUpdate()
                } else {
                    getReleaseUpdate()
                }
            } catch (e: Exception) {
                Log.e(LOG_TAG, Log.getStackTraceString(e))
                Update(false, null, null, null, null)
            }
        }

        private fun parseSemVer(raw: String?): Pair<String, Long>? {
            if (raw.isNullOrBlank()) return null
            val match = Regex("""(\d+)\.(\d+)\.(\d+)""").find(raw) ?: return null
            val major = match.groupValues[1].toLongOrNull() ?: return null
            val minor = match.groupValues[2].toLongOrNull() ?: return null
            val patch = match.groupValues[3].toLongOrNull() ?: return null
            return match.groupValues[0] to (major * 100_000_000L + minor * 10_000L + patch)
        }

        private fun GithubRelease.findApkAsset(): GithubAsset? {
            return assets.firstOrNull {
                it.contentType.equals("application/vnd.android.package-archive", ignoreCase = true) ||
                    it.name.endsWith(".apk", ignoreCase = true)
            }
        }

        private suspend fun Activity.getReleaseUpdate(): Update {
            val url = "https://api.github.com/repos/$GITHUB_USER_NAME/$GITHUB_REPO/releases"
            val headers = mapOf("Accept" to "application/vnd.github.v3+json")
            val response =
                parseJson<List<GithubRelease>>(
                    app.get(
                        url,
                        headers = headers
                    ).text
                )

            val candidateReleases = response
                .filter { !it.prerelease && it.findApkAsset() != null }
                .mapNotNull { release ->
                    val apkAsset = release.findApkAsset() ?: return@mapNotNull null
                    // Prefer version from APK filename, fall back to GitHub tag_name (e.g. v4.6.3)
                    val versionInfo = parseSemVer(apkAsset.name) ?: parseSemVer(release.tagName)
                        ?: return@mapNotNull null
                    Triple(release, apkAsset, versionInfo)
                }
                .sortedBy { it.third.second }

            val latest = candidateReleases.lastOrNull() ?: return Update(false, null, null, null, null)
            val (foundRelease, foundAsset, remoteVersion) = latest
            if (foundAsset.browserDownloadUrl.isBlank()) {
                return Update(false, null, null, null, null)
            }

            val currentVersion = packageName?.let {
                packageManager.getPackageInfo(it, 0)
            }
            val localScore = parseSemVer(currentVersion?.versionName)?.second
            val shouldUpdate = localScore != null && localScore < remoteVersion.second

            return Update(
                shouldUpdate = shouldUpdate,
                updateURL = foundAsset.browserDownloadUrl,
                updateVersion = remoteVersion.first,
                changelog = foundRelease.body,
                updateNodeId = foundRelease.nodeId
            )
        }

        private suspend fun Activity.getPreReleaseUpdate(): Update {
            val tagUrl =
                "https://api.github.com/repos/$GITHUB_USER_NAME/$GITHUB_REPO/git/ref/tags/pre-release"
            val releaseUrl = "https://api.github.com/repos/$GITHUB_USER_NAME/$GITHUB_REPO/releases"
            val headers = mapOf("Accept" to "application/vnd.github.v3+json")
            val response =
                parseJson<List<GithubRelease>>(app.get(releaseUrl, headers = headers).text)

            // GitHub returns releases newest-first, so pick firstOrNull (not lastOrNull).
            val found =
                response.firstOrNull { rel ->
                    (rel.prerelease || rel.tagName == "pre-release") && rel.findApkAsset() != null
                }
            val foundAsset = found?.findApkAsset()

            val tagResponse =
                parseJson<GithubTag>(app.get(tagUrl, headers = headers).text)

            Log.d(LOG_TAG, "Fetched GitHub tag: ${tagResponse.githubObject.sha.take(7)}")

            val shouldUpdate =
                (getString(R.string.commit_hash)
                    .trim { c -> c.isWhitespace() }
                    .take(7)
                        !=
                        tagResponse.githubObject.sha
                            .trim { c -> c.isWhitespace() }
                            .take(7))

            return if (foundAsset != null) {
                Update(
                    shouldUpdate,
                    foundAsset.browserDownloadUrl,
                    tagResponse.githubObject.sha.take(10),
                    found.body,
                    found.nodeId
                )
            } else {
                Update(false, null, null, null, null)
            }
        }


        private val updateLock = Mutex()

        private suspend fun Activity.downloadUpdate(url: String): Boolean {
            try {
                Log.d(LOG_TAG, "Downloading update: $url")
                val appUpdateName = "CloudStream"
                val appUpdateSuffix = "apk"

                // Delete all old updates
                this.cacheDir.listFiles()?.filter {
                    it.name.startsWith(appUpdateName) && it.extension == appUpdateSuffix
                }?.forEach {
                    deleteFileOnExit(it)
                }

                val downloadedFile = File.createTempFile(appUpdateName, ".$appUpdateSuffix", this.cacheDir)
                val sink: BufferedSink = downloadedFile.sink().buffer()

                updateLock.withLock {
                    sink.writeAll(app.get(url).body.source())
                    sink.close()
                    openApk(this, Uri.fromFile(downloadedFile))
                }
                return true
            } catch (e: Exception) {
                logError(e)
                return false
            }
        }

        private fun openApk(context: Context, uri: Uri) {
            try {
                uri.path?.let {
                    val contentUri = FileProvider.getUriForFile(
                        context,
                        BuildConfig.APPLICATION_ID + ".provider",
                        File(it)
                    )
                    val installIntent = Intent(Intent.ACTION_VIEW).apply {
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
                        setDataAndType(contentUri, "application/vnd.android.package-archive")
                    }
                    context.startActivity(installIntent)
                }
            } catch (e: Exception) {
                logError(e)
            }
        }

        /**
         * @param checkAutoUpdate if the update check was launched automatically
         **/
        suspend fun Activity.runAutoUpdate(checkAutoUpdate: Boolean = true): Boolean {
            val settingsManager = PreferenceManager.getDefaultSharedPreferences(this)

            if (!checkAutoUpdate || settingsManager.getBoolean(
                    getString(R.string.auto_update_key),
                    true
                )
            ) {
                val update = getAppUpdate()
                if (
                    update.shouldUpdate &&
                        update.updateURL != null) {

                    // Check if update should be skipped
                    val updateNodeId =
                        settingsManager.getString(getString(R.string.skip_update_key), "")

                    // Skips the update if its an automatic update and the update is skipped
                    // This allows updating manually
                    if (update.updateNodeId.equals(updateNodeId) && checkAutoUpdate) {
                        return false
                    }

                    runOnUiThread {
                        try {
                            val currentVersion = packageName?.let {
                                packageManager.getPackageInfo(
                                    it,
                                    0
                                )
                            }

                            val builder = AlertDialog.Builder(this, R.style.AlertDialogCustom)
                            builder.setTitle(
                                getString(R.string.new_update_format).format(
                                    currentVersion?.versionName,
                                    update.updateVersion
                                )
                            )

                            val logRegex = Regex("\\[(.*?)\\]\\((.*?)\\)")
                            val sanitizedChangelog = update.changelog?.replace(logRegex) { matchResult ->
                                matchResult.groupValues[1]
                            } // Sanitized because it looks cluttered

                            builder.setMessage(sanitizedChangelog)

                            val context = this
                            builder.apply {
                                setPositiveButton(R.string.update) { _, _ ->
                                    // On Android 8+, guide user to "Install unknown apps" permission if disabled
                                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                                        !context.packageManager.canRequestPackageInstalls()
                                    ) {
                                        showToast("Please allow installing unknown apps, then tap Update again", Toast.LENGTH_LONG)
                                        try {
                                            val permIntent = Intent(
                                                android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                                Uri.parse("package:${context.packageName}")
                                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            context.startActivity(permIntent)
                                        } catch (e: Exception) {
                                            logError(e)
                                        }
                                        return@setPositiveButton
                                    }

                                    // Forcefully start any delayed installations
                                    if (ApkInstaller.delayedInstaller?.startInstallation() == true) return@setPositiveButton

                                    showToast(R.string.download_started, Toast.LENGTH_LONG)

                                    // Check if the setting hasn't been changed
                                    if (settingsManager.getInt(
                                            getString(R.string.apk_installer_key),
                                            -1
                                        ) == -1
                                    ) {
                                        if (isMiUi()) // Set to legacy if using miui
                                            settingsManager.edit()
                                                .putInt(getString(R.string.apk_installer_key), 1)
                                                .apply()
                                    }

                                    val currentInstaller =
                                        settingsManager.getInt(
                                            getString(R.string.apk_installer_key),
                                            0
                                        )

                                    when (currentInstaller) {
                                        // New method
                                        0 -> {
                                            val intent = PackageInstallerService.Companion.getIntent(
                                                context,
                                                update.updateURL
                                            )
                                            ContextCompat.startForegroundService(context, intent)
                                        }
                                        // Legacy
                                        1 -> {
                                            ioSafe {
                                                if (!downloadUpdate(update.updateURL))
                                                    runOnUiThread {
                                                        showToast(
                                                            R.string.download_failed,
                                                            Toast.LENGTH_LONG
                                                        )
                                                    }
                                            }
                                        }
                                    }
                                }

                                setNegativeButton(R.string.cancel) { _, _ -> }

                                if (checkAutoUpdate) {
                                    setNeutralButton(R.string.skip_update) { _, _ ->
                                        settingsManager.edit().putString(
                                            getString(R.string.skip_update_key),
                                            update.updateNodeId ?: ""
                                        ).apply()
                                    }
                                }
                            }
                            builder.show().setDefaultFocus()
                        } catch (e: Exception) {
                            logError(e)
                        }
                    }
                    return true
                }
                return false
            }
            return false
        }

        private fun isMiUi(): Boolean {
            return !TextUtils.isEmpty(getSystemProperty("ro.miui.ui.version.name"))
        }

        private fun getSystemProperty(propName: String): String? {
            return try {
                val p = Runtime.getRuntime().exec("getprop $propName")
                BufferedReader(InputStreamReader(p.inputStream), 1024).use {
                    it.readLine()
                }
            } catch (ex: IOException) {
                null
            }
        }
    }
}
