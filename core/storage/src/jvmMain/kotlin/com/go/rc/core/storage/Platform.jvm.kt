package com.go.rc.core.storage

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual val storageIoDispatcher: CoroutineDispatcher = Dispatchers.IO

internal actual fun browserDocumentStore(): DocumentStore = throw IllegalArgumentException("桌面端必须提供 AppDirectories")
