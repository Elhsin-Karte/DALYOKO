package com.example.dalyoko.harness.trial

import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.TrialBranchEntity
import com.example.dalyoko.data.local.TrialResultCardEntity
import com.example.dalyoko.data.local.TrialResultFormats
import com.example.dalyoko.data.document.PdfExporter
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object TrialResultVerifier {
    const val MAX_NON_PDF_CHECK_BYTES: Long = 4L * 1024L * 1024L

    fun computeStatusLabel(exists: Boolean, readable: Boolean, formatValid: Boolean): String =
        if (exists && readable && formatValid) "已生成" else "未生成"

    data class CheckOutcome(val exists: Boolean, val readable: Boolean, val formatValid: Boolean, val detail: String)

    fun checkFile(file: File, format: String): CheckOutcome {
        val exists = runCatching { file.isFile && file.length() > 0L }.getOrDefault(false)
        if (!exists) return CheckOutcome(false, false, false, "文件不存在或为空")
        val readProbe = runCatching { file.inputStream().use { it.read() } >= 0 }.getOrDefault(false)
        val readable = file.canRead() && readProbe
        if (!readable) return CheckOutcome(true, false, false, "文件不可读")
        if (format == TrialResultFormats.PDF || file.name.endsWith(".pdf", true)) {
            val headerOk = runCatching {
                file.inputStream().use { s -> val b = ByteArray(5); val n = s.read(b); n == 5 && String(b, Charsets.US_ASCII) == "%PDF-" }
            }.getOrDefault(false)
            if (!headerOk) return CheckOutcome(true, readable, false, "PDF 文件头缺失（非有效 PDF）")
            val pfd = runCatching { ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) }.getOrNull()
                ?: return CheckOutcome(true, readable, false, "无法以只读方式打开 PDF")
            var renderer: PdfRenderer? = null
            return try {
                renderer = PdfRenderer(pfd)
                val pages = renderer.pageCount
                if (pages >= 1) CheckOutcome(true, readable, true, "PDF 格式检查通过（共 $pages 页）")
                else CheckOutcome(true, readable, false, "PDF 无页面")
            } catch (e: Exception) {
                CheckOutcome(true, readable, false, "PDF 解析失败：${e.message?.take(60) ?: "损坏"}")
            } finally {
                runCatching { renderer?.close() }
                runCatching { pfd.close() }
            }
        }
        if (file.length() > MAX_NON_PDF_CHECK_BYTES) {
            return CheckOutcome(true, readable, false, "非 PDF 文件超过格式检查上限（4MB，实测 " + file.length() + " 字节），已拒绝全量读入内存检查")
        }
        val (ok, detail) = TrialFormatChecks.verifyNonPdf(format, file.readBytes())
        return CheckOutcome(true, readable, ok, detail)
    }

    fun liveStatusLabel(entity: TrialResultCardEntity): String {
        val c = checkFile(File(entity.filePath), entity.format)
        return computeStatusLabel(c.exists, c.readable, c.formatValid)
    }
}

class TrialResultCardGenerator(
    private val db: AppDatabase,
    private val resultRootProvider: () -> File,
) {
    suspend fun generateCard(
        branch: TrialBranchEntity,
        format: String,
        customMarkdown: String? = null,
        customCsvContent: String? = null,
    ): TrialResultCardEntity = withContext(Dispatchers.IO) {
        require(format in listOf(TrialResultFormats.MD, TrialResultFormats.TXT, TrialResultFormats.CSV, TrialResultFormats.PDF)) {
            "不支持的结果卡格式：$format"
        }
        val dir = File(resultRootProvider(), branch.id).apply { mkdirs() }
        val ext = when (format) {
            TrialResultFormats.MD -> "md"
            TrialResultFormats.TXT -> "txt"
            TrialResultFormats.CSV -> "csv"
            else -> "pdf"
        }
        val title = "${branch.side}试做结果-${branch.id.take(6)}"
        val file = File(dir, "result-${format.lowercase()}-${UUID.randomUUID().toString().take(8)}.$ext")
        val md = customMarkdown ?: branch.resultSummary.ifBlank { "（该试做分支暂无文本结果）" }

        when (format) {
            TrialResultFormats.MD -> file.writeBytes(md.toByteArray(Charsets.UTF_8))
            TrialResultFormats.TXT -> file.writeBytes(TrialFormatChecks.markdownToPlainText(md).toByteArray(Charsets.UTF_8))
            TrialResultFormats.CSV -> {
                val csv = customCsvContent ?: TrialFormatChecks.markdownToCsv(md)
                file.writeBytes(csv.toByteArray(Charsets.UTF_8))
            }
            TrialResultFormats.PDF -> file.outputStream().use { out -> PdfExporter.exportMarkdownToPdf(md, title, out) }
        }

        val check = TrialResultVerifier.checkFile(file, format)
        val entity = TrialResultCardEntity(
            id = UUID.randomUUID().toString(),
            branchId = branch.id,
            format = format,
            filePath = file.absolutePath,
            fileExists = check.exists,
            readable = check.readable,
            formatValid = check.formatValid,
            checkDetail = check.detail,
            statusLabel = TrialResultVerifier.computeStatusLabel(check.exists, check.readable, check.formatValid),
            sourceConversationId = branch.trialConversationId,
            sourceMessageId = branch.resultMessageId,
            createdAt = System.currentTimeMillis(),
        )
        db.trialResultCardDao().upsert(entity)
        entity
    }
}
