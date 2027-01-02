package com.example.dalyoko.harness

import com.example.dalyoko.data.document.DocxCodec
import com.example.dalyoko.data.document.PdfExporter
import java.io.ByteArrayOutputStream
import java.util.Locale

class FileExportTool(
    val workspaceProvider: () -> WorkspaceFiles = { WorkspaceFiles.appWorkspace() },
) : Tool {
    override val spec = ToolSpec(
        name = TOOL_NAME,
        description = "Export Markdown text to a real binary PDF (.pdf) or Word (.docx) file inside the workspace. " +
            "Use this tool instead of files_write whenever the user asks to export or generate a PDF or Word document — " +
            "never write PDF byte syntax or HTML source into a .doc file with files_write. " +
            "Provide either markdown content directly or sourcePath pointing to an existing UTF-8 .md/.txt file in the workspace. " +
            "Output path must end with .pdf or .docx (matching extension is appended automatically if omitted; legacy .doc is rejected).",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "format": {
                  "type": "string",
                  "enum": ["pdf", "docx"],
                  "description": "Output format: pdf for PDF document, docx for real Word OOXML document"
                },
                "path": {
                  "type": "string",
                  "description": "Target file path relative to workspace root, ending with .pdf or .docx matching format. Must stay inside workspace."
                },
                "markdown": {
                  "type": "string",
                  "description": "Markdown text to render. Provide either markdown or sourcePath."
                },
                "sourcePath": {
                  "type": "string",
                  "description": "Optional existing UTF-8 workspace file path to read as Markdown source when markdown is omitted."
                },
                "title": {
                  "type": "string",
                  "description": "Document title for PDF header/metadata; defaults to the output file base name."
                }
              },
              "required": ["format", "path"],
              "additionalProperties": false
            }
        """.trimIndent(),
        risk = ToolRisk.WRITE,
    )

    override suspend fun execute(argumentsJson: String): String {
        val args = ToolArguments.parseObject(argumentsJson)
        val format = (args.string("format") ?: "").trim().lowercase(Locale.US)
        if (format != "pdf" && format != "docx") {
            throw IllegalArgumentException("files_export format 必须是 pdf 或 docx")
        }
        val rawPath = (args.string("path") ?: "").trim()
        if (rawPath.isEmpty()) throw IllegalArgumentException("files_export 缺少 path 参数")
        if (rawPath.endsWith(".doc", ignoreCase = true)) {
            throw IllegalArgumentException("不支持旧版 .doc 伪扩展名：请把 path 改为 .docx 并使用 format=docx 导出真实 Word 文档")
        }
        val outRel = normalizedOutputPath(format, rawPath)
            ?: throw IllegalArgumentException("files_export 无法规范化输出路径")

        val ws = workspaceProvider()
        val markdownArg = args.string("markdown")
        val sourcePath = (args.string("sourcePath") ?: "").trim()
        val markdown = when {
            !markdownArg.isNullOrBlank() -> markdownArg
            sourcePath.isNotEmpty() -> {
                val srcBytes = ws.readBytesIfExists(sourcePath, MAX_SOURCE_BYTES)
                    ?: throw IllegalArgumentException("files_export 找不到 sourcePath 指定的文件：$sourcePath")
                String(srcBytes, Charsets.UTF_8)
            }
            else -> throw IllegalArgumentException("files_export 需要提供 markdown 正文或已存在的 sourcePath 文件路径之一")
        }
        if (markdown.isBlank()) throw IllegalArgumentException("files_export 的 Markdown 内容为空，未导出空文档")

        val defaultTitle = outRel.substringAfterLast('/').substringBeforeLast('.').ifBlank { "document" }
        val title = (args.string("title") ?: "").trim().ifBlank { defaultTitle }
        val baos = ByteArrayOutputStream()
        if (format == "pdf") {
            PdfExporter.exportMarkdownToPdf(markdown, title, baos)
        } else {
            DocxCodec.markdownToDocx(markdown, baos, null)
        }
        val bytes = baos.toByteArray()
        if (bytes.size < 32 || bytes.size > MAX_OUTPUT_BYTES) {
            throw IllegalStateException("files_export 生成的文件大小异常（${bytes.size} 字节）")
        }
        val entry = ws.restoreBytes(outRel, bytes)
        val kindLabel = if (format == "pdf") "PDF (.pdf)" else "Word (.docx)"
        return "已生成真实 $kindLabel 文件（${bytes.size} 字节），工作区相对路径：${entry.relativePath}。" +
            "打开与导出方式：在 App 左侧抽屉「工作区文件」或消息里的产物文件卡片点该文件即可打开预览，" +
            "点「分享」或「另存为」可把真实文件导出到手机 Download 目录或发送到微信；不要引导用户去系统文件管理器直接翻 /data/data 应用私有目录。"
    }

    companion object {
        const val TOOL_NAME = "files_export"

        fun normalizedOutputPath(format: String, rawPath: String): String? {
            val f = format.trim().lowercase(Locale.US)
            if (f != "pdf" && f != "docx") return null
            val trimmed = rawPath.trim()
            if (trimmed.isEmpty() || trimmed.endsWith(".doc", ignoreCase = true)) return null
            val ext = ".$f"
            return if (trimmed.endsWith(ext, ignoreCase = true)) trimmed else trimmed + ext
        }

        private const val MAX_SOURCE_BYTES = 512L * 1024L
        private const val MAX_OUTPUT_BYTES = 16 * 1024 * 1024
    }
}
