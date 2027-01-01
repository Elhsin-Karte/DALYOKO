package com.example.dalyoko.ui.studio

import androidx.lifecycle.ViewModel
import java.util.UUID

/**
 * Keeps in-memory session caches for DocumentStudioScreen across configuration changes.
 * Large draft text lives in temporary session files and PDF sources stay on disk; SavedState only
 * persists paths and small metadata (never full PDF/DOCX byte arrays or draft bodies).
 */
class DocumentStudioViewModel : ViewModel() {
    val sessionId: String = UUID.randomUUID().toString()
    var templateDocxCache: ByteArray? = null
    var lastEncodedState: String? = null
}
