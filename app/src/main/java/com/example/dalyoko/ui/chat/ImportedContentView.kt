package com.example.dalyoko.ui.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.BrokenImage
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.dalyoko.data.local.AttachmentEntity
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import androidx.compose.material3.minimumInteractiveComponentSize

private val fragmentsParser = Json { ignoreUnknownKeys = true }

/** Longest edge used for inline image thumbnails. */
private const val THUMBNAIL_MAX_EDGE_PX = 512

/** Longest edge used for the full-screen image preview; images are downsampled, never loaded raw. */
private const val PREVIEW_MAX_EDGE_PX = 1600

@Composable
fun ImportedFragmentsBlock(fragmentsJson: String?) {
    val blocks = remember(fragmentsJson) { parseImportedFragments(fragmentsJson) }
    if (blocks.isEmpty()) return

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        blocks.forEach { block ->
            when (block) {
                is ImportedFragmentBlock.Search -> SearchResultCard(block)
                is ImportedFragmentBlock.Open -> OpenPageCard(block)
                is ImportedFragmentBlock.Generic -> GenericFragmentCard(block)
            }
        }
    }
}

@Composable
fun ImportedAttachments(attachments: List<AttachmentEntity>) {
    if (attachments.isEmpty()) return

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        attachments.forEach { attachment ->
            if (attachment.isImage) {
                ImageAttachmentCard(attachment)
            } else {
                FileAttachmentCard(attachment)
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Imported fragments (tool records, search results, unknown fragments)
// ---------------------------------------------------------------------------

@Composable
private fun SearchResultCard(block: ImportedFragmentBlock.Search) {
    var showAll by remember(block) { mutableStateOf(false) }
    val visibleResults = if (showAll) block.results else block.results.take(3)
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "网页搜索",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.weight(1f),
                )
                if (block.results.isNotEmpty()) {
                    Text(
                        text = "${block.results.size} 条结果",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            block.queries.forEach { query ->
                Text(
                    text = "查询：$query",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            visibleResults.forEachIndexed { index, result ->
                if (index > 0) {
                    Spacer(Modifier.height(4.dp))
                }
                Text(
                    text = result.title.ifBlank { result.url.ifBlank { "未命名结果" } },
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (result.url.isNotBlank()) {
                    FragmentUrl(result.url)
                }
                val meta = listOfNotNull(
                    result.siteName.takeIf { it.isNotBlank() },
                    result.publishedAt.takeIf { it.isNotBlank() },
                ).joinToString(" · ")
                if (meta.isNotBlank()) {
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (result.snippet.isNotBlank()) {
                    Text(
                        text = result.snippet,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (block.results.size > 3) {
                TextButton(
                    onClick = { showAll = !showAll },
                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp),
                    modifier = Modifier.height(28.dp),
                ) {
                    Text(
                        text = if (showAll) "收起搜索结果" else "展开其余 ${block.results.size - 3} 条",
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun OpenPageCard(block: ImportedFragmentBlock.Open) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("打开的网页", style = MaterialTheme.typography.labelLarge)
            Text(
                text = block.title.ifBlank { block.url.ifBlank { "未命名页面" } },
                style = MaterialTheme.typography.bodyMedium,
            )
            if (block.url.isNotBlank()) {
                FragmentUrl(block.url)
            }
            val meta = listOfNotNull(
                block.siteName.takeIf { it.isNotBlank() },
                block.publishedAt.takeIf { it.isNotBlank() },
            ).joinToString(" · ")
            if (meta.isNotBlank()) {
                Text(
                    text = meta,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (block.snippet.isNotBlank()) {
                FragmentExpandableText(block.snippet)
            }
        }
    }
}

@Composable
private fun GenericFragmentCard(block: ImportedFragmentBlock.Generic) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = fragmentTypeLabel(block.type),
                style = MaterialTheme.typography.labelLarge,
            )
            FragmentExpandableText(block.text)
        }
    }
}

@Composable
private fun FragmentUrl(url: String) {
    val uriHandler = LocalUriHandler.current
    Text(
        text = url,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.primary,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.minimumInteractiveComponentSize().clickable {
            // Opening arbitrary imported links is user-initiated; a missing browser must not crash.
            runCatching { uriHandler.openUri(url) }
        },
    )
}

@Composable
private fun FragmentExpandableText(text: String) {
    var expanded by remember(text) { mutableStateOf(false) }
    val isLong = text.length > 520
    Text(
        text = if (expanded || !isLong) text else text.take(520).trimEnd() + "…",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (isLong) {
        TextButton(
            onClick = { expanded = !expanded },
            contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp),
            modifier = Modifier.height(28.dp),
        ) {
            Text(
                text = if (expanded) "收起" else "展开全部",
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

private fun fragmentTypeLabel(type: String): String = when (type.uppercase()) {
    "TOOL_SEARCH" -> "网页搜索"
    "TOOL_OPEN" -> "打开的网页"
    "TOOL_EXEC" -> "工具执行"
    "TOOL_FILE" -> "文件操作"
    "TOOL_RESULT" -> "工具结果"
    "" -> "其他内容"
    else -> type
}

// ---------------------------------------------------------------------------
// Attachments: BitmapFactory + bounded downsampling, no image library dependency
// ---------------------------------------------------------------------------

internal sealed interface ImageLoadState {
    data object Loading : ImageLoadState
    data class Loaded(val bitmap: ImageBitmap) : ImageLoadState
    data class Failed(val reason: String) : ImageLoadState
}

/**
 * Decodes a local image with bounds detection first, then downsamples so the longest edge never
 * exceeds [maxEdge] pixels. Corrupt, unsupported, missing or oversized images return [Failed]
 * instead of throwing or allocating the full bitmap.
 */
private fun loadAttachmentImage(path: String?, maxEdge: Int): ImageLoadState {
    if (path.isNullOrBlank()) return ImageLoadState.Failed("图片没有本地文件")
    val file = File(path)
    if (!file.isFile) return ImageLoadState.Failed("图片文件已不存在")

    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) {
            return@runCatching ImageLoadState.Failed("无法识别的图片格式")
        }

        var sampleSize = 1
        while (sampleSize < (1 shl 20) &&
            (width / sampleSize > maxEdge || height / sampleSize > maxEdge)
        ) {
            sampleSize *= 2
        }

        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = BitmapFactory.decodeFile(path, options)
            ?: return@runCatching ImageLoadState.Failed("图片解码失败（文件可能已损坏或不支持该格式）")
        ImageLoadState.Loaded(bitmap.asImageBitmap())
    }.getOrElse { failure ->
        ImageLoadState.Failed("图片读取失败：${failure.message ?: "未知错误"}")
    }
}

/** Bounded byte-weighted thumbnail cache (max 8 MiB): scroll-back reuses decoded thumbnails without holding unbounded RAM. */
internal object AttachmentThumbnailCache {
    private const val MAX_CACHE_BYTES = 8 * 1024 * 1024
    private val cache = object : android.util.LruCache<String, androidx.compose.ui.graphics.ImageBitmap>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: String, value: androidx.compose.ui.graphics.ImageBitmap): Int =
            (value.width * value.height * 4).coerceAtLeast(1)
    }
    private var hits = 0L

    fun loadThumbnail(path: String?, maxEdge: Int): ImageLoadState {
        if (path.isNullOrBlank()) return loadAttachmentImage(path, maxEdge)
        val f = File(path)
        if (!f.isFile) return loadAttachmentImage(path, maxEdge)
        val key = "${f.absolutePath}|${f.length()}|${f.lastModified()}|$maxEdge"
        synchronized(cache) {
            cache.get(key)?.let {
                hits++
                return ImageLoadState.Loaded(it)
            }
        }
        val state = loadAttachmentImage(path, maxEdge)
        if (state is ImageLoadState.Loaded) {
            synchronized(cache) { cache.put(key, state.bitmap) }
        }
        return state
    }

    fun cacheSizeBytes(): Int = synchronized(cache) { cache.size() }
    fun maxCacheBytes(): Int = MAX_CACHE_BYTES
    fun hitsCount(): Long = synchronized(cache) { hits }
    fun clearCache() = synchronized(cache) { cache.evictAll(); hits = 0L }
}

@Composable
private fun ImageAttachmentCard(attachment: AttachmentEntity) {
    var showPreview by remember(attachment.id) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Surface(
        color = colors.surfaceVariant.copy(alpha = 0.55f),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            AttachmentImageThumbnail(
                attachment = attachment,
                onOpenPreview = { showPreview = true },
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    Icons.Outlined.AttachFile,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    text = attachment.fileName,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                val meta = attachmentMeta(attachment)
                if (meta.isNotBlank()) {
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
    }
    if (showPreview) {
        ImagePreviewDialog(
            path = attachment.localPath,
            fileName = attachment.fileName,
            onDismiss = { showPreview = false },
        )
    }
}

@Composable
private fun AttachmentImageThumbnail(
    attachment: AttachmentEntity,
    onOpenPreview: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val state by produceState<ImageLoadState>(
        initialValue = ImageLoadState.Loading,
        key1 = attachment.localPath,
        key2 = attachment.sizeBytes,
    ) {
        value = withContext(Dispatchers.IO) {
            AttachmentThumbnailCache.loadThumbnail(attachment.localPath, THUMBNAIL_MAX_EDGE_PX)
        }
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(200.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(colors.surface)
            // The description is available even while loading or after a failure, so assistive
            // technology and tests always have a stable target; tapping still opens the preview,
            // which reports loading / decode errors itself.
            .semantics { contentDescription = attachment.fileName }
            .clickable(onClick = onOpenPreview),
        contentAlignment = Alignment.Center,
    ) {
        when (val current = state) {
            is ImageLoadState.Loading -> Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                Text(
                    text = "正在加载图片…",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }

            is ImageLoadState.Loaded -> Image(
                bitmap = current.bitmap,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )

            is ImageLoadState.Failed -> Column(
                modifier = Modifier.padding(horizontal = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    Icons.Outlined.BrokenImage,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(28.dp),
                )
                Text(
                    text = "图片无法显示",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurface,
                )
                Text(
                    text = current.reason,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun FileAttachmentCard(attachment: AttachmentEntity) {
    val colors = MaterialTheme.colorScheme
    val localFile = remember(attachment.localPath) {
        attachment.localPath?.let { path -> File(path).takeIf { it.isFile } }
    }
    Surface(
        color = colors.surfaceVariant.copy(alpha = 0.55f),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                Icons.Outlined.InsertDriveFile,
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = attachment.fileName,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val meta = attachmentMeta(attachment)
                if (meta.isNotBlank()) {
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
            if (localFile == null) {
                Text(
                    text = "文件缺失",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.error,
                )
            }
        }
    }
}

@Composable
private fun ImagePreviewDialog(
    path: String?,
    fileName: String,
    onDismiss: () -> Unit,
) {
    val state by produceState<ImageLoadState>(
        initialValue = ImageLoadState.Loading,
        key1 = path,
    ) {
        value = withContext(Dispatchers.IO) {
            loadAttachmentImage(path, PREVIEW_MAX_EDGE_PX)
        }
    }
    var scale by remember(path) { mutableFloatStateOf(1f) }
    var offset by remember(path) { mutableStateOf(Offset.Zero) }
    var layoutSize by remember(path) { mutableStateOf(IntSize.Zero) }
    val transformState = rememberTransformableState { zoomChange, panChange, _ ->
        val nextScale = (scale * zoomChange).coerceIn(1f, 4f)
        val maxX = layoutSize.width * (nextScale - 1f) / 2f
        val maxY = layoutSize.height * (nextScale - 1f) / 2f
        scale = nextScale
        offset = if (nextScale <= 1f) {
            Offset.Zero
        } else {
            Offset(
                (offset.x + panChange.x).coerceIn(-maxX, maxX),
                (offset.y + panChange.y).coerceIn(-maxY, maxY),
            )
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .semantics { contentDescription = "预览 $fileName" }
                    .onSizeChanged { layoutSize = it },
            ) {
                when (val current = state) {
                    is ImageLoadState.Loading -> Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(
                            color = Color.White,
                            modifier = Modifier.size(28.dp),
                            strokeWidth = 2.dp,
                        )
                        Text(
                            text = "正在加载图片…",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.8f),
                        )
                    }

                    is ImageLoadState.Failed -> Column(
                        modifier = Modifier.align(Alignment.Center).padding(horizontal = 32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            Icons.Outlined.BrokenImage,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.85f),
                            modifier = Modifier.size(40.dp),
                        )
                        Text(
                            text = "图片无法显示",
                            style = MaterialTheme.typography.titleSmall,
                            color = Color.White,
                        )
                        Text(
                            text = current.reason,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.72f),
                        )
                    }

                    is ImageLoadState.Loaded -> Box(
                        modifier = Modifier.fillMaxSize().transformable(state = transformState),
                        contentAlignment = Alignment.Center,
                    ) {
                        Image(
                            bitmap = current.bitmap,
                            contentDescription = null,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    scaleX = scale
                                    scaleY = scale
                                    translationX = offset.x
                                    translationY = offset.y
                                },
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = fileName,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(start = 8.dp),
                    )
                    if (scale > 1f) {
                        TextButton(
                            onClick = {
                                scale = 1f
                                offset = Offset.Zero
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Text("重置", color = Color.White, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .size(40.dp)
                            .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(20.dp)),
                    ) {
                        Icon(
                            Icons.Outlined.Close,
                            contentDescription = "关闭图片预览",
                            tint = Color.White,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                if (state is ImageLoadState.Loaded) {
                    Text(
                        text = if (scale > 1f) "双指缩放，拖动平移" else "双指放大查看细节",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White.copy(alpha = 0.65f),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 28.dp),
                    )
                }
            }
        }
    }
}

private fun attachmentMeta(attachment: AttachmentEntity): String = listOfNotNull(
    attachment.sizeBytes.takeIf { it > 0 }?.let(::formatFileSize),
    attachment.mimeType?.takeIf { it.isNotBlank() },
).joinToString(" · ")

private fun formatFileSize(size: Long): String = when {
    size >= 1024L * 1024L -> "%.1f MB".format(size / 1024.0 / 1024.0)
    size >= 1024L -> "${(size + 1023L) / 1024L} KB"
    else -> "${size} B"
}

// ---------------------------------------------------------------------------
// Fragment parsing
// ---------------------------------------------------------------------------

private fun parseImportedFragments(fragmentsJson: String?): List<ImportedFragmentBlock> {
    if (fragmentsJson.isNullOrBlank()) return emptyList()
    val array = runCatching {
        fragmentsParser.parseToJsonElement(fragmentsJson).jsonArray
    }.getOrNull() ?: return emptyList()

    return array.mapNotNull { element ->
        val fragment = element as? JsonObject ?: return@mapNotNull null
        val type = fragment.text("type").orEmpty()
        when (type) {
            // Text fragments are already shown as the message body / reasoning.
            "REQUEST", "RESPONSE", "THINK", "FILE" -> null
            "TOOL_SEARCH" -> {
                val queries = fragment.stringArray("queries")
                val results = fragment.objectArray("results").map { result ->
                    ImportedSearchResult(
                        title = result.text("title").orEmpty(),
                        url = result.text("url").orEmpty(),
                        snippet = result.text("snippet").orEmpty(),
                        siteName = result.text("site_name").orEmpty(),
                        publishedAt = result.text("published_at").orEmpty(),
                    )
                }
                ImportedFragmentBlock.Search(queries, results)
            }

            "TOOL_OPEN" -> ImportedFragmentBlock.Open(
                title = fragment.text("title").orEmpty(),
                url = fragment.text("url").orEmpty(),
                snippet = fragment.text("snippet").orEmpty(),
                siteName = fragment.text("site_name").orEmpty(),
                publishedAt = fragment.text("published_at").orEmpty(),
            )

            else -> {
                val content = fragment.text("content").orEmpty()
                if (content.isBlank()) null else ImportedFragmentBlock.Generic(type, content)
            }
        }
    }
}

private sealed interface ImportedFragmentBlock {
    data class Search(
        val queries: List<String>,
        val results: List<ImportedSearchResult>,
    ) : ImportedFragmentBlock

    data class Open(
        val title: String,
        val url: String,
        val snippet: String,
        val siteName: String,
        val publishedAt: String,
    ) : ImportedFragmentBlock

    data class Generic(
        val type: String,
        val text: String,
    ) : ImportedFragmentBlock
}

private data class ImportedSearchResult(
    val title: String,
    val url: String,
    val snippet: String,
    val siteName: String,
    val publishedAt: String,
)

private fun JsonObject.text(name: String): String? =
    this[name]?.let { element ->
        runCatching { element.jsonPrimitive.contentOrNull }.getOrNull()
    }

private fun JsonObject.stringArray(name: String): List<String> {
    val array = this[name] as? JsonArray ?: return emptyList()
    return array.mapNotNull { element ->
        runCatching { element.jsonPrimitive.contentOrNull }.getOrNull()
    }
}

private fun JsonObject.objectArray(name: String): List<JsonObject> {
    val array = this[name] as? JsonArray ?: return emptyList()
    return array.mapNotNull { it as? JsonObject }
}
