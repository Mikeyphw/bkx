package com.mikeyphw.bkx.android.root

import com.mikeyphw.bkx.android.core.files.AndroidPathPolicy
import com.mikeyphw.bkx.android.core.settings.RootAccessMode

enum class RootExecutionRoute {
    Root,
    Local,
    Blocked,
}

data class RootExecutionRequest(
    val operation: String,
    val candidatePaths: List<String> = emptyList(),
    // Only the runtime supplies this exact app-owned directory; never read it from a request.
    val appProviderStagingRoot: String? = null,
) {
    val rootSensitivePaths: List<String> = candidatePaths.filter { path ->
        AndroidPathPolicy.rootSensitiveReason(path) != null && !isOwnedProviderStagingPath(path, appProviderStagingRoot)
    }
}

internal fun isOwnedProviderStagingPath(path: String, stagingRoot: String?): Boolean {
    if (stagingRoot == null || !path.startsWith('/') || !stagingRoot.startsWith('/') || AndroidPathPolicy.containsTraversal(path)) return false
    return runCatching {
        val root = java.io.File(stagingRoot).canonicalFile
        val source = java.io.File(path).canonicalFile
        root.isDirectory && source.path.startsWith(root.path + java.io.File.separator) && source.exists()
    }.getOrDefault(false)
}

object RootExecutionPolicy {
    fun select(mode: RootAccessMode, rootAvailable: Boolean): RootExecutionRoute = when (mode) {
        RootAccessMode.Preferred -> if (rootAvailable) RootExecutionRoute.Root else RootExecutionRoute.Local
        RootAccessMode.Required -> if (rootAvailable) RootExecutionRoute.Root else RootExecutionRoute.Blocked
        RootAccessMode.Disabled -> RootExecutionRoute.Local
    }

    fun select(mode: RootAccessMode, rootAvailable: Boolean, request: RootExecutionRequest): RootExecutionRoute {
        val rootSensitive = request.rootSensitivePaths.isNotEmpty()
        return when (mode) {
            RootAccessMode.Disabled -> if (rootSensitive) RootExecutionRoute.Blocked else RootExecutionRoute.Local
            RootAccessMode.Required -> if (rootAvailable) RootExecutionRoute.Root else RootExecutionRoute.Blocked
            RootAccessMode.Preferred -> when {
                rootSensitive && rootAvailable -> RootExecutionRoute.Root
                rootSensitive -> RootExecutionRoute.Blocked
                else -> RootExecutionRoute.Local
            }
        }
    }
}
