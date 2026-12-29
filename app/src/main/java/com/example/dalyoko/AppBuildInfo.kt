package com.example.dalyoko

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import com.example.dalyoko.data.local.DALYOKO_DATABASE_VERSION
import java.security.MessageDigest

data class AppVersionInfo(
    val versionName: String,
    val versionCode: Long,
    val gitSha: String,
    val buildDate: String,
    val channelLabel: String,
    val roomDbVersion: Int,
    val isDebuggable: Boolean,
    val signatureLabel: String,
)

fun versionDisplayLines(info: AppVersionInfo): List<String> = listOf(
    "DALЁKO ${info.versionName} ${info.channelLabel}",
    "Build ${info.versionCode} · ${info.gitSha}",
    "Database ${info.roomDbVersion}",
    "更新日期 ${info.buildDate}",
)

object AppBuildInfo {
    fun fromContext(context: Context): AppVersionInfo {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        val vc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
        val isDebuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        return AppVersionInfo(
            versionName = pi.versionName ?: "unknown",
            versionCode = vc,
            gitSha = BuildConfig.GIT_SHA,
            buildDate = BuildConfig.BUILD_DATE,
            channelLabel = if (isDebuggable) "Debug" else "Beta",
            roomDbVersion = DALYOKO_DATABASE_VERSION,
            isDebuggable = isDebuggable,
            signatureLabel = signatureLabelOf(context),
        )
    }

    private fun signatureLabelOf(context: Context): String {
        val certSha = runCatching {
            val pm = context.packageManager
            val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION") pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            }
            val sig = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pi.signingInfo?.apkContentsSigners?.firstOrNull()
            } else {
                @Suppress("DEPRECATION") pi.signatures?.firstOrNull()
            } ?: return@runCatching null
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.getOrNull()
        return when {
            certSha == null -> "签名信息读取失败"
            certSha.equals("96e067ed08f14026a36adafe8be0566cf33cd66777f0827171b7b02aa720e011", ignoreCase = true) ->
                "Debug 签名证书（覆盖安装需与已装包签名一致）"
            else -> "自定义签名证书（SHA-256 前缀 ${certSha.take(12)}）"
        }
    }
}
