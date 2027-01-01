package com.example.dalyoko.harness

import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import android.provider.AlarmClock
import android.provider.CalendarContract
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class ResolvedAppInfo(val label: String, val packageName: String, val launchIntent: Intent?)

data class SaveNoteOutcome(
    val file: File,
    val message: String,
    val sharedExternally: Boolean,
)

data class LocalMemoInfo(val fileName: String, val absolutePath: String, val sizeBytes: Long, val modifiedAt: Long)

open class DeviceBridge(
    private val context: Context,
    private val launcher: (Intent) -> Unit = { intent -> context.startActivity(intent) },
    private val launchIntentForPackage: (String) -> Intent? = { pkg ->
        context.packageManager.getLaunchIntentForPackage(pkg)
    },
    private val canResolve: (Intent) -> Boolean = { intent ->
        intent.resolveActivity(context.packageManager) != null
    },
    private val installedAppsProvider: () -> List<Pair<String, String>> = {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        pm.queryIntentActivities(intent, 0).mapNotNull { ri ->
            val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
            val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg)
            label to pkg
        }
    },
    private val memoDirProvider: () -> File = { File(context.filesDir, "memos") },
    private val clipboardWriter: ((CharSequence, CharSequence) -> Unit)? = null,
) {
    private suspend fun launchOnMain(intent: Intent) {
        withContext(Dispatchers.Main) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                launcher(intent)
            } catch (e: ActivityNotFoundException) {
                throw IOException("手机里没有能处理该操作的应用：${e.message ?: "ActivityNotFound"}", e)
            } catch (e: SecurityException) {
                throw IOException("系统或目标应用拒绝了这次打开操作：${e.message ?: "SecurityException"}", e)
            }
        }
    }

    private suspend fun copyToClipboard(label: String, text: String) {
        withContext(Dispatchers.Main) {
            if (clipboardWriter != null) {
                clipboardWriter.invoke(label, text)
            } else {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText(label, text))
            }
        }
    }

    private suspend fun tryLaunch(intent: Intent): Boolean = try {
        launchOnMain(intent)
        true
    } catch (cancel: kotlinx.coroutines.CancellationException) {
        throw cancel
    } catch (e: Exception) {
        false
    }

    suspend fun listInstalledApps(): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        installedAppsProvider().distinctBy { it.second }.sortedBy { it.first.lowercase() }
    }

    open suspend fun resolvePackage(query: String): ResolvedAppInfo? {
        val q = DeviceActionPlanner.validateAppQuery(query)
        if (DeviceActionPlanner.PACKAGE_REGEX.matches(q)) {
            val intent = launchIntentForPackage(q)
            return ResolvedAppInfo(q, q, intent)
        }
        val aliasPkg = DeviceActionPlanner.aliasPackage(q)
        if (aliasPkg != null) {
            val label = when (aliasPkg) {
                "com.tencent.mm" -> "微信"
                "tv.danmaku.bili" -> "哔哩哔哩"
                "com.twitter.android" -> "X"
                "com.tencent.mobileqq" -> "QQ"
                else -> q
            }
            return ResolvedAppInfo(label, aliasPkg, launchIntentForPackage(aliasPkg))
        }
        val installed = listInstalledApps()
        val match = DeviceActionPlanner.bestLabelMatch(q, installed)
        if (match != null) {
            return ResolvedAppInfo(match.first, match.second, launchIntentForPackage(match.second))
        }
        if (DeviceActionPlanner.normalizeQuery(q) in DeviceActionPlanner.MEMO_KEYWORDS ||
            q in setOf("备忘录", "笔记", "便签")
        ) {
            for (pkg in DeviceActionPlanner.MEMO_PACKAGES) {
                val intent = launchIntentForPackage(pkg)
                if (intent != null) return ResolvedAppInfo("备忘录/笔记", pkg, intent)
            }
            for (kw in listOf("笔记", "备忘录", "便签")) {
                val m = DeviceActionPlanner.bestLabelMatch(kw, installed)
                if (m != null) {
                    val intent = launchIntentForPackage(m.second)
                    if (intent != null) return ResolvedAppInfo(m.first, m.second, intent)
                }
            }
        }
        return null
    }

    open suspend fun openApp(appQuery: String, path: String? = null): String {
        val resolved = resolvePackage(appQuery)
        if (resolved == null) {
            throw IllegalArgumentException("未找到已安装的应用「$appQuery」。请确认手机已安装该 App，或到「跨应用与提醒」页搜索本机应用。")
        }
        val cleanPath = path?.trim()?.takeIf { it.isNotEmpty() }

        var unhandledPathNote = ""
        if (cleanPath != null && (cleanPath.startsWith("https://", ignoreCase = true) || cleanPath.startsWith("http://", ignoreCase = true))) {
            val targeted = Intent(Intent.ACTION_VIEW, cleanPath.toUri()).setPackage(resolved.packageName)
            if (canResolve(targeted)) {
                launchOnMain(targeted)
                return "已在 ${resolved.label} 中打开链接：$cleanPath"
            }
            val fallback = Intent(Intent.ACTION_VIEW, cleanPath.toUri())
            if (canResolve(fallback)) {
                launchOnMain(fallback)
                return "已打开链接 $cleanPath（由系统选择可用应用）"
            }
            unhandledPathNote = "（注意：未能打开链接 $cleanPath——目标应用与系统均无应用可处理该链接，已尝试打开 ${resolved.label} 首页）"
        }

        val wantsMessages = resolved.packageName == "com.twitter.android" && cleanPath != null &&
            (cleanPath.contains("message", ignoreCase = true) || "私信" in cleanPath || "聊天" in cleanPath)
        if (wantsMessages) {
            val candidates = listOf(
                Intent(Intent.ACTION_VIEW, "twitter://messages".toUri()).setPackage(resolved.packageName),
                Intent(Intent.ACTION_VIEW, "https://x.com/messages".toUri()).setPackage(resolved.packageName),
            )
            for (candidate in candidates) {
                if (!canResolve(candidate)) continue
                if (tryLaunch(candidate)) {
                    return "已打开 X，并尝试直达私信/聊天页面（若 X 版本限制未直接跳转，请在 X 内点底部信封图标进入私信）"
                }
            }
        }

        if (unhandledPathNote.isEmpty() && cleanPath != null && !wantsMessages) {
            unhandledPathNote = "（注意：path 参数「$cleanPath」不是可直接打开的 http(s) 链接且未匹配支持的页面参数，未使用该 path 参数，已打开 ${resolved.label} 首页）"
        }
        val launch = resolved.launchIntent
            ?: throw IllegalArgumentException("应用「${resolved.label}」（${resolved.packageName}）未安装或没有桌面启动入口。$unhandledPathNote")
        val xHint = if (wantsMessages) "（X 私信深链未直接可用，已打开 X 首页，请点底部信封图标查看最近聊天）" else ""
        launchOnMain(launch)
        return "已打开 ${resolved.label}$xHint$unhandledPathNote"
    }

    open suspend fun setReminder(request: ReminderRequest): String {
        val targetMillis = DeviceActionPlanner.computeTargetTimeMillis(
            System.currentTimeMillis(), request.hour, request.minute, request.dayOffset,
        )
        val label = DeviceActionPlanner.formatTargetTime(targetMillis)
        if (request.method == "calendar") {
            val intent = Intent(Intent.ACTION_INSERT)
                .setData(CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.Events.TITLE, request.message)
                .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, targetMillis)
                .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, targetMillis + 30L * 60_000L)
                .putExtra(CalendarContract.Events.DESCRIPTION, "DALYOKO 提醒：${request.message}")
            launchOnMain(intent)
            return "已打开日历新建日程：$label「${request.message}」。请在日历页面确认保存后生效。"
        }
        val zone = java.time.ZoneId.systemDefault()
        val alarmTriggerMillis = DeviceActionPlanner.computeTargetTimeMillis(
            System.currentTimeMillis(), request.hour, request.minute, null, zone,
        )
        val alarmLabel = DeviceActionPlanner.formatTargetTime(alarmTriggerMillis, zone)
        val requestedDate = java.time.Instant.ofEpochMilli(targetMillis).atZone(zone).toLocalDate()
        val actualAlarmDate = java.time.Instant.ofEpochMilli(alarmTriggerMillis).atZone(zone).toLocalDate()
        val dateMismatchNote = if (requestedDate != actualAlarmDate) {
            "（注意：系统闹钟接口只支持按下一次时刻定时、不支持指定日期；本次闹钟实际触发日期时间标注为 $alarmLabel，与请求 dayOffset=${request.dayOffset} 对应的 $label 不一致，请在时钟 App 核对。）"
        } else ""
        val alarm = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, request.hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, request.minute)
            .putExtra(AlarmClock.EXTRA_MESSAGE, request.message)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (tryLaunch(alarm)) {
            return "已调用系统时钟设置闹钟：$alarmLabel「${request.message}」（若时钟弹出确认页，请点确认保存；无需保持 DALYOKO 后台运行）$dateMismatchNote"
        }
        val confirmIntent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, request.hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, request.minute)
            .putExtra(AlarmClock.EXTRA_MESSAGE, request.message)
        launchOnMain(confirmIntent)
        return "已打开系统时钟闹钟确认页：$alarmLabel「${request.message}」，请在时钟页面确认保存。$dateMismatchNote"
    }

    private fun safeFileSegment(raw: String): String =
        raw.replace(Regex("[^A-Za-z0-9_\\u4e00-\\u9fa5.-]+"), "_").trim('_').take(32).ifBlank { "note" }

    private fun writeLocalNote(title: String, content: String): File {
        val dir = memoDirProvider()
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("无法创建本地备忘录目录")
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        var file = File(dir, "$stamp-${safeFileSegment(title)}.txt")
        if (file.exists()) file = File(dir, "$stamp-${safeFileSegment(title)}-${UUID.randomUUID().toString().take(4)}.txt")
        file.writeBytes(content.toByteArray(Charsets.UTF_8))
        return file
    }

    open suspend fun listLocalNotes(limit: Int = 10): List<LocalMemoInfo> = withContext(Dispatchers.IO) {
        memoDirProvider().listFiles { f -> f.isFile && f.name.endsWith(".txt") }
            .orEmpty()
            .sortedByDescending { it.lastModified() }
            .take(limit)
            .map { LocalMemoInfo(it.name, it.absolutePath, it.length(), it.lastModified()) }
    }

    suspend fun readLocalNoteText(absolutePath: String): String = withContext(Dispatchers.IO) {
        val dir = memoDirProvider().canonicalFile
        val raw = File(absolutePath)
        require(!java.nio.file.Files.isSymbolicLink(raw.toPath())) { "笔记文件不允许是符号链接" }
        val f = raw.canonicalFile
        require(f.parentFile == dir && f.isFile) { "笔记文件不在本地备忘录目录内" }
        require(f.length() <= MAX_LOCAL_NOTE_BYTES) { "笔记文件过大（超过 ${MAX_LOCAL_NOTE_BYTES / 1024} KiB 读取上限）" }
        f.readText(Charsets.UTF_8)
    }

    open suspend fun saveNote(request: SaveNoteRequest, openExternal: Boolean = true): SaveNoteOutcome {
        val file = withContext(Dispatchers.IO) { writeLocalNote(request.title, request.content) }
        copyToClipboard(request.title, request.content)
        if (!openExternal) {
            return SaveNoteOutcome(
                file = file,
                sharedExternally = false,
                message = "已保存到 DALYOKO 本地备忘录并复制正文到剪贴板：\n${file.absolutePath}",
            )
        }
        val share = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, request.title)
            .putExtra(Intent.EXTRA_TEXT, request.content)

        var openedTarget = false
        var targetDesc = ""
        if (request.targetApp != null) {
            val resolved = resolvePackage(request.targetApp)
            if (resolved != null) {
                val direct = Intent(share).setPackage(resolved.packageName)
                if (canResolve(direct) && tryLaunch(direct)) {
                    openedTarget = true
                    targetDesc = "已直接打开 ${resolved.label} 的新建笔记/接收界面"
                }
            }
        }

        if (!openedTarget) {
            val chooser = Intent.createChooser(share, "选择要存入的备忘录/笔记应用")
            try {
                launchOnMain(chooser)
            } catch (e: Exception) {
                throw IOException("已本地留存笔记到 ${file.absolutePath}，但未能打开分享面板（可手动粘贴剪贴板正文）", e)
            }
        }

        val how = if (openedTarget) targetDesc else "已打开系统「选择备忘录/笔记应用」面板（点选一个备忘录 App 即可进入新建笔记页）"
        return SaveNoteOutcome(
            file = file,
            sharedExternally = true,
            message = "$how，标题与正文已填入。若个别备忘录 App 未自动填入正文，正文已复制到剪贴板，长按粘贴即可。\n注意：请在备忘录页面确认保存（部分应用会自动保存草稿）。\n本地备份：${file.absolutePath}",
        )
    }

    open suspend fun openDial(numberRaw: String): String {
        val clean = DeviceActionPlanner.cleanPhoneNumber(numberRaw) ?: throw IllegalArgumentException("电话号码不能为空")
        val intent = Intent(Intent.ACTION_DIAL, "tel:$clean".toUri())
        launchOnMain(intent)
        return "已打开拨号界面并填入号码 $clean（未自动拨出，请核对后亲手点绿色拨号键）"
    }

    open suspend fun composeSms(request: SmsDraftRequest): String {
        copyToClipboard("sms_body", request.text)
        val address = request.number.orEmpty()
        if (request.number != null) {
            val smsIntent = Intent(Intent.ACTION_SENDTO, "smsto:$address".toUri())
                .putExtra("sms_body", request.text)
            if (canResolve(smsIntent) && tryLaunch(smsIntent)) {
                return "已打开短信编辑页（收件人 $address），代写文案已填入并备份到剪贴板。请核对后亲手点「发送」（未自动发送）。"
            }
        }
        val fallback = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "短信代写")
            .putExtra(Intent.EXTRA_TEXT, request.text)
        val chooser = Intent.createChooser(fallback, if (request.number != null) "未找到直接短信入口，选择发送方式" else "选择发送方式")
        launchOnMain(chooser)
        return "代写文案已复制到剪贴板并打开系统分享/发送面板（${if (request.number != null) "本机未直接打开针对该号码的短信页" else "未指定收件人号码"}）。最后发送由你确认，不会自动发出。"
    }

    open suspend fun composeMessage(request: ComposeMessageRequest): String {
        val resolved = resolvePackage(request.app)
            ?: throw IllegalArgumentException("未找到目标应用「${request.app}」，请确认已安装。")
        copyToClipboard("message", request.text)
        val who = request.recipient?.let { "「$it」" } ?: "目标联系人"

        if (request.mode == "share") {
            val share = Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .setPackage(resolved.packageName)
                .putExtra(Intent.EXTRA_TEXT, request.text)
            if (canResolve(share) && tryLaunch(share)) {
                return "已复制文案并打开 ${resolved.label} 的「选择联系人/分享」页面，消息内容已带入。\n请在该页面点选联系人 $who 并确认发送（微信等不开放第三方自动代发，最后一步由你亲手确认，不会替你发错人）。"
            }
        }

        val launch = resolved.launchIntent
            ?: throw IllegalArgumentException("已复制文案到剪贴板，但 ${resolved.label} 未安装或无法打开。")
        launchOnMain(launch)
        return "文案已复制到剪贴板，并已打开 ${resolved.label} 首页。请找到联系人 $who 进入聊天，长按输入框粘贴并发送。"
    }
}

private const val MAX_LOCAL_NOTE_BYTES = 1024L * 1024L
