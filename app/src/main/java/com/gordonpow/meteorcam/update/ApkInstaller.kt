package com.gordonpow.meteorcam.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.security.MessageDigest

/** 安裝前檢查的結果。 */
enum class InstallCheck { OK, NEED_PERMISSION, SIGNATURE_MISMATCH }

/** 簽章預檢、「安裝不明應用程式」權限與開啟系統安裝畫面。 */
object ApkInstaller {

    fun authority(context: Context) = "${context.packageName}.updates"

    /** 簽章不同 → SIGNATURE_MISMATCH（讀不到簽章時不阻擋）；未允許安裝不明應用程式 → NEED_PERMISSION。 */
    fun check(context: Context, file: File): InstallCheck {
        val pm = context.packageManager
        val installed = certHashes(getPackageInfo(pm, context.packageName))
        val archive = certHashes(getArchiveInfo(pm, file.absolutePath))
        if (installed != null && archive != null && installed.intersect(archive).isEmpty()) {
            return InstallCheck.SIGNATURE_MISMATCH
        }
        if (!pm.canRequestPackageInstalls()) return InstallCheck.NEED_PERMISSION
        return InstallCheck.OK
    }

    /** 開啟系統安裝畫面；找不到可處理的 Activity 時回傳 false。 */
    fun launchInstall(context: Context, file: File): Boolean {
        val uri = FileProvider.getUriForFile(context, authority(context), file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }

    /** 開啟本 APP 的「安裝不明應用程式」設定頁。 */
    fun openUnknownSourcesSettings(context: Context) {
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    /** 憑證 SHA-256 集合：單一簽署者取憑證歷史，多簽署者取目前簽署者；讀不到回傳 null。 */
    private fun certHashes(info: PackageInfo?): Set<String>? {
        val si = info?.signingInfo ?: return null
        val sigs = (if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory)
        if (sigs.isNullOrEmpty()) return null
        return sigs.map { s ->
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private fun getPackageInfo(pm: PackageManager, pkg: String): PackageInfo? = runCatching {
        if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        }
    }.getOrNull()

    private fun getArchiveInfo(pm: PackageManager, path: String): PackageInfo? = runCatching {
        if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNING_CERTIFICATES)
        }
    }.getOrNull()
}
