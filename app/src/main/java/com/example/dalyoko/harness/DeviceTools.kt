package com.example.dalyoko.harness

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import com.example.dalyoko.AppContextHolder
import java.io.IOException

class DeviceOpenUrlTool : Tool {
    override val spec = ToolSpec(
        name = "device_open_url",
        description = "Open an HTTP or HTTPS URL in the phone's browser or an installed app.",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "url": {"type": "string", "description": "Absolute HTTP or HTTPS URL"}
              },
              "required": ["url"],
              "additionalProperties": false
            }
        """.trimIndent(),
        risk = ToolRisk.DEVICE,
    )

    override suspend fun execute(argumentsJson: String): String {
        val url = ToolArguments.parseObject(argumentsJson)
            .string("url")
            ?.trim()
            .orEmpty()
        if (url.isBlank()) throw IllegalArgumentException("device_open_url requires a url")
        val uri = Uri.parse(url)
        val scheme = uri.scheme?.lowercase(java.util.Locale.US)
        if (scheme != "http" && scheme != "https") {
            throw IllegalArgumentException("Only HTTP and HTTPS URLs are allowed")
        }
        if (uri.host.isNullOrBlank()) {
            throw IllegalArgumentException("URL 必须包含有效主机名（host）")
        }
        val intent = Intent(Intent.ACTION_VIEW, uri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            AppContextHolder.require().startActivity(intent)
        } catch (failure: ActivityNotFoundException) {
            throw IOException("没有可打开这个 URL 的应用", failure)
        }
        return "已打开 $url"
    }
}

class DeviceShareTextTool : Tool {
    override val spec = ToolSpec(
        name = "device_share_text",
        description = "Open the Android share sheet with text for the user to send to another app.",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "text": {"type": "string", "description": "Text to share"}
              },
              "required": ["text"],
              "additionalProperties": false
            }
        """.trimIndent(),
        risk = ToolRisk.DEVICE,
    )

    override suspend fun execute(argumentsJson: String): String {
        val text = ToolArguments.parseObject(argumentsJson).string("text").orEmpty()
        if (text.isBlank()) throw IllegalArgumentException("device_share_text requires text")
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        val chooser = Intent.createChooser(share, "分享")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            AppContextHolder.require().startActivity(chooser)
        } catch (failure: ActivityNotFoundException) {
            throw IOException("没有可用的分享目标", failure)
        }
        return "已打开分享面板"
    }
}
