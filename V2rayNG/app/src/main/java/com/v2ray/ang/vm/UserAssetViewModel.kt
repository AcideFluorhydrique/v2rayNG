package com.v2ray.ang.vm

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.GitHubRelease
import com.v2ray.ang.dto.UrlContentRequest
import com.v2ray.ang.dto.entities.AssetUrlCache
import com.v2ray.ang.dto.entities.AssetUrlItem
import com.v2ray.ang.extension.concatUrl
import com.v2ray.ang.handler.FetchRoutePolicy
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.HttpUtil.DownloadResult
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

internal data class AssetFileMetadata(val length: Long, val lastModified: Long)

internal data class UserAssetUiState(
    val assets: List<AssetUrlCache> = emptyList(),
    val fileMetadata: Map<String, AssetFileMetadata> = emptyMap(),
    val downloadingItem: String? = null
)

class UserAssetViewModel(application: Application) : BaseViewModel(application) {
    private val builtInGeoFiles = listOf(AppConfig.GEOSITE_DAT, AppConfig.GEOIP_DAT, AppConfig.GEOIP_ONLY_CN_PRIVATE_DAT)

    private val _uiState = MutableStateFlow(UserAssetUiState())
    internal val uiState: StateFlow<UserAssetUiState> = _uiState.asStateFlow()

    private val _geoFilesSource = MutableStateFlow(loadGeoFilesSource())
    val geoFilesSource: StateFlow<String> = _geoFilesSource.asStateFlow()

    // Assets that failed through the proxy, offered for a direct retry. Kept outside
    // uiState, which reload() replaces.
    private val _directRetryGuids = MutableStateFlow<List<String>>(emptyList())
    internal val directRetryGuids: StateFlow<List<String>> = _directRetryGuids.asStateFlow()

    private var reloadJob: Job? = null

    private fun loadGeoFilesSource(): String {
        return MmkvManager.decodeSettingsString(AppConfig.PREF_GEO_FILES_SOURCES) ?: AppConfig.GEO_FILES_SOURCES.first()
    }

    fun setGeoFilesSource(source: String, extDir: File) {
        MmkvManager.encodeSettings(AppConfig.PREF_GEO_FILES_SOURCES, source)
        _geoFilesSource.value = source
        reload(source, extDir)
    }

    fun reload(extDir: File): Job {
        return reload(_geoFilesSource.value, extDir)
    }

    fun reload(geoFilesSource: String, extDir: File): Job {
        reloadJob?.cancel()
        return viewModelScope.launch(Dispatchers.IO) {
            val snapshot = buildAssetList(MmkvManager.decodeAssetUrls(), geoFilesSource)
            val files = extDir.listFiles().orEmpty().associateBy { it.name }
            val metadata = snapshot.mapNotNull { asset ->
                files[asset.assetUrl.remarks]?.let { file ->
                    asset.guid to AssetFileMetadata(file.length(), file.lastModified())
                }
            }.toMap()
            ensureActive()
            _uiState.value = UserAssetUiState(snapshot, metadata)
        }.also { reloadJob = it }
    }

    fun initAssets(extDir: File): Job {
        return viewModelScope.launch(Dispatchers.IO) {
            SettingsManager.initAssets(app, app.assets)
            reload(_geoFilesSource.value, extDir).join()
        }
    }

    fun removeAsset(guid: String, name: String, extDir: File): Job {
        return viewModelScope.launch(Dispatchers.IO) {
            extDir.listFiles()?.find { it.name == name }?.delete()
            MmkvManager.removeAssetUrl(guid)
            initAssets(extDir).join()
        }
    }

    fun importLocalAsset(uri: Uri, extDir: File) {
        if (isLoading.value) return
        launchLoading {
            val error = withContext(Dispatchers.IO) {
                try {
                    val resolver = app.contentResolver
                    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    }?.takeIf(::isLocalAssetFileName) ?: return@withContext R.string.toast_asset_copy_failed
                    if (MmkvManager.decodeAssetUrls().any { it.assetUrl.remarks == name }) {
                        return@withContext R.string.msg_remark_is_duplicate
                    }

                    val temp = File.createTempFile("asset-", ".tmp", extDir)
                    try {
                        val input = resolver.openInputStream(uri) ?: throw IOException("No asset input stream")
                        input.use { stream -> temp.outputStream().use { stream.copyTo(it) } }
                        ensureActive()

                        val id = Utils.getUuid()
                        val item = AssetUrlItem(name, "file")
                        var installed = false
                        try {
                            MmkvManager.encodeAsset(id, item)
                            installed = MmkvManager.decodeAsset(id) == item && replaceAssetFile(temp, extDir.resolve(name))
                            if (!installed) throw IOException("Unable to install local asset")
                        } finally {
                            if (!installed) MmkvManager.removeAssetUrl(id)
                        }
                    } finally {
                        temp.delete()
                    }
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Failed to import local asset", e)
                    R.string.toast_asset_copy_failed
                }
            }
            when (error) {
                null -> {
                    reload(extDir).join()
                    toastSuccess(R.string.toast_success)
                }
                R.string.msg_remark_is_duplicate -> toast(error)
                else -> toastError(error)
            }
        }
    }

    /**
     * @param trigger Who started the download, which decides whether it may go direct.
     * @param onlyGuids Download only these assets, e.g. the ones offered for a direct retry.
     */
    fun downloadGeoFilesAndRefresh(
        extDir: File,
        trigger: FetchRoutePolicy.Trigger = FetchRoutePolicy.Trigger.USER,
        onlyGuids: List<String>? = null
    ) {
        if (onlyGuids != null && onlyGuids.isEmpty()) return
        toast(R.string.msg_downloading_content)
        launchLoading {
            val currentSource = _geoFilesSource.value
            reload(currentSource, extDir).join()

            val proxyUsername = SettingsManager.getSocksUsername()
            val proxyPassword = SettingsManager.getSocksPassword()

            val result = withContext(Dispatchers.IO) {
                downloadGeoFiles(extDir, proxyUsername, proxyPassword, trigger, onlyGuids)
            }

            if (result.successCount > 0) {
                toast(
                    getQuantityString(
                        R.plurals.title_update_asset_count,
                        result.successCount,
                        result.successCount
                    )
                )
            } else {
                toastError(R.string.toast_failure)
            }

            reload(currentSource, extDir).join()
        }
    }

    internal fun buildAssetList(
        decodedAssets: List<AssetUrlCache>?,
        geoFilesSource: String
    ): List<AssetUrlCache> {
        val savedAssets = decodedAssets ?: emptyList()
        val builtInItems = builtInGeoFiles
            .filter { geoFile -> savedAssets.none { it.assetUrl.remarks == geoFile } }
            .map {
                AssetUrlCache(
                    // Built-in rows have no persisted GUID; keep their UI identity across reloads.
                    "builtin:$it",
                    AssetUrlItem(
                        it,
                        String.format(AppConfig.GITHUB_DOWNLOAD_URL, geoFilesSource).concatUrl(it),
                        locked = true
                    )
                )
            }
        // Force update URL for geoip-only-cn-private.dat
        return (builtInItems + savedAssets).map { cache ->
            if (cache.assetUrl.remarks == AppConfig.GEOIP_ONLY_CN_PRIVATE_DAT) {
                cache.copy(
                    assetUrl = cache.assetUrl.copy(
                        url = AppConfig.GEOIP_ONLY_CN_PRIVATE_URL
                    )
                )
            } else {
                cache
            }
        }
    }

    /**
     * @param trigger Who started the download, which decides whether it may go direct.
     * @param onlyGuids Download only these assets, e.g. the ones offered for a direct retry.
     */
    suspend fun downloadGeoFiles(
        extDir: File,
        proxyUsername: String? = null,
        proxyPassword: String? = null,
        trigger: FetchRoutePolicy.Trigger = FetchRoutePolicy.Trigger.USER,
        onlyGuids: Collection<String>? = null,
        onProgress: (suspend (String) -> Unit)? = null
    ): GeoDownloadResult {
        val snapshot = uiState.value.assets.filter { onlyGuids == null || it.guid in onlyGuids }
        val source = geoFilesSource.value
        val latest = String.format(AppConfig.GITHUB_DOWNLOAD_URL, source)
        // Upstream's order: through the proxy, then directly.
        val legacyOrder = listOf(FetchRoutePolicy.Route.PROXY, FetchRoutePolicy.Route.DIRECT)
        fun request(url: String, httpPort: Int) =
            UrlContentRequest(url, httpPort = httpPort, proxyUsername = proxyUsername, proxyPassword = proxyPassword)

        // A published release can be missing its assets. Look up the previous release only once per update.
        val previousRelease by lazy(LazyThreadSafetyMode.NONE) {
            val api = "https://api.github.com/repos/$source/releases?per_page=5"
            val outcome = FetchRoutePolicy.fetch(trigger, legacyOrder) { httpPort ->
                HttpUtil.getUrlContent(request(api, httpPort))
                    ?.let { JsonUtil.fromJsonSafe(it, Array<GitHubRelease>::class.java) }
            }
            (outcome as? FetchRoutePolicy.Outcome.Fetched)?.value?.filterNot { it.prerelease }?.getOrNull(1)
        }
        var successCount = 0
        val failures = mutableListOf<String>()
        val directRetry = mutableListOf<String>()

        try {
            snapshot.forEach { cache ->
                val item = cache.assetUrl
                _uiState.value = _uiState.value.copy(downloadingItem = item.remarks)
                onProgress?.invoke(item.remarks)
                var notFound = false
                fun download(url: String) = FetchRoutePolicy.fetch(trigger, legacyOrder) { httpPort ->
                    when (tryDownload(item.remarks, extDir, request(url, httpPort))) {
                        DownloadResult.Success -> Unit
                        DownloadResult.NotFound -> {
                            notFound = true
                            null
                        }
                        DownloadResult.Failure -> null
                    }
                }

                var outcome = download(item.url)
                if (outcome !is FetchRoutePolicy.Outcome.Fetched && notFound && item.locked == true &&
                    item.url == latest.concatUrl(item.remarks)
                ) {
                    val url = previousRelease?.assets?.firstOrNull { it.name == item.remarks }?.browserDownloadUrl
                    if (url != null) outcome = download(url)
                }
                if (outcome is FetchRoutePolicy.Outcome.Fetched) {
                    successCount++
                } else {
                    failures.add(item.remarks)
                    if (outcome is FetchRoutePolicy.Outcome.Failed && outcome.canRetryDirect) {
                        directRetry.add(cache.guid)
                    }
                }
            }
        } finally {
            _uiState.value = _uiState.value.copy(downloadingItem = null)
        }

        _directRetryGuids.value = directRetry
        return GeoDownloadResult(successCount, failures.size, failures)
    }

    /** The user chose to download directly the assets that failed through the proxy. */
    internal fun retryGeoFilesDirect(extDir: File) {
        val guids = _directRetryGuids.value
        _directRetryGuids.value = emptyList()
        downloadGeoFilesAndRefresh(extDir, FetchRoutePolicy.Trigger.USER_CONFIRMED_DIRECT, guids)
    }

    internal fun dismissDirectRetry() {
        _directRetryGuids.value = emptyList()
    }

    private fun tryDownload(name: String, extDir: File, request: UrlContentRequest): DownloadResult {
        val temp = File(extDir, name + "_temp")
        try {
            val result = HttpUtil.downloadToFile(request, temp)
            if (result != DownloadResult.Success || replaceAssetFile(temp, File(extDir, name))) return result
            LogUtil.e(AppConfig.TAG, "Failed to replace geo file: $name")
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to download geo file: $name", e)
        }
        return DownloadResult.Failure
    }

    internal fun replaceAssetFile(temp: File, target: File): Boolean {
        if (!temp.renameTo(target)) {
            temp.delete()
            return false
        }
        return true
    }

    data class GeoDownloadResult(
        val successCount: Int,
        val failureCount: Int,
        val failedAssets: List<String>
    )
}

internal fun isLocalAssetFileName(name: String): Boolean =
    name.isNotBlank() && name != "." && name != ".." && name.none { it == '/' || it == '\\' || it == '\u0000' }
