package com.go.rc.core.storage

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

internal actual val storageIoDispatcher: CoroutineDispatcher = Dispatchers.IO

internal actual fun browserDocumentStore(): DocumentStore = throw IllegalArgumentException("原生平台必须提供 AppDirectories")
