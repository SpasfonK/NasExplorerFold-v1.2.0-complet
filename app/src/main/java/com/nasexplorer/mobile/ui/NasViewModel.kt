package com.nasexplorer.mobile.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.nasexplorer.mobile.data.*
import com.nasexplorer.mobile.proxy.LocalSmbProxyServer
import com.nasexplorer.mobile.proxy.LocalSmbProxyService
import com.nasexplorer.mobile.smb.NasDiscovery
import com.nasexplorer.mobile.smb.SmbRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

data class BreadcrumbNode(
    val label: String,
    val smbUrl: String
)

data class NasUiState(
    val savedServers: List<NasServer> = emptyList(),
    val discoveredServers: List<NasServer> = emptyList(),
    val favorites: List<FavoriteFolder> = emptyList(),
    val activeServer: NasServer? = null,
    val currentUrl: String = "",
    val breadcrumbs: List<BreadcrumbNode> = emptyList(),
    val rawEntries: List<NasEntry> = emptyList(),
    val filteredEntries: List<NasEntry> = emptyList(),
    val selectedCategory: MediaCategory = MediaCategory.ALL,
    val searchQuery: String = "",
    val isDiscovering: Boolean = false,
    val isLoadingDir: Boolean = false,
    val errorMessage: String? = null,
    val isGridView: Boolean = true,
    val sortMode: SortMode = SortMode.NAME_ASC,
    val preferredVideoPlayer: PreferredPlayer = PreferredPlayer.SYSTEM_CHOOSER,
    val preferredAudioPlayer: PreferredPlayer = PreferredPlayer.SYSTEM_CHOOSER,
    val themeMode: AppThemeMode = AppThemeMode.MIDNIGHT,
    val showHiddenFiles: Boolean = false,
    val enableImageThumbnails: Boolean = true,
    val overwriteOnUpload: Boolean = false,
    val transferProgress: Float? = null,
    val transferLabel: String? = null,
    val isUploading: Boolean = false,
    val pendingSharedUris: List<Uri> = emptyList(),
    val viewerImageIndex: Int? = null,
    val proxyPort: Int = 0
) {
    val allServers: List<NasServer>
        get() {
            val byHost = linkedMapOf<String, NasServer>()
            savedServers.forEach { byHost[it.host] = it }
            discoveredServers.forEach { d ->
                if (d.host !in byHost) byHost[d.host] = d
            }
            return byHost.values.toList()
        }

    val imageEntriesInCurrentDir: List<NasEntry>
        get() = filteredEntries.filter { !it.isDirectory && it.category == MediaCategory.IMAGE }

    val isCurrentFolderFavorite: Boolean
        get() = currentUrl.isNotBlank() && favorites.any { it.smbUrl == currentUrl }

    // L'écriture SMB nécessite d'être à l'intérieur d'un partage (ex: smb://host/Share/), pas à la racine smb://host/
    val canWriteInCurrentFolder: Boolean
        get() = activeServer != null && breadcrumbs.size >= 2
}

class NasViewModel(application: Application) : AndroidViewModel(application) {
    private val appContext = application.applicationContext
    val prefs = NasPrefs(appContext)

    private val _uiState = MutableStateFlow(
        NasUiState(
            savedServers = prefs.getSavedServers(),
            favorites = prefs.getFavorites(),
            isGridView = prefs.isGridView,
            sortMode = prefs.sortMode,
            preferredVideoPlayer = prefs.preferredVideoPlayer,
            preferredAudioPlayer = prefs.preferredAudioPlayer,
            themeMode = prefs.themeMode,
            showHiddenFiles = prefs.showHiddenFiles,
            enableImageThumbnails = prefs.enableImageThumbnails,
            overwriteOnUpload = prefs.overwriteOnUpload
        )
    )
    val uiState: StateFlow<NasUiState> = _uiState.asStateFlow()

    private val cancelUploadFlag = AtomicBoolean(false)
    private var uploadJob: Job? = null

    init {
        val port = LocalSmbProxyServer.ensureStarted()
        _uiState.value = _uiState.value.copy(proxyPort = port)
        scanNetwork()
    }

    fun scanNetwork() {
        if (_uiState.value.isDiscovering) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isDiscovering = true, errorMessage = null)
            val found = runCatching { NasDiscovery.discoverAll(appContext) }.getOrDefault(emptyList())
            _uiState.value = _uiState.value.copy(
                discoveredServers = found,
                isDiscovering = false
            )
            if (_uiState.value.activeServer == null && _uiState.value.allServers.size == 1) {
                openServer(_uiState.value.allServers.first())
            }
        }
    }

    fun addOrUpdateServer(
        name: String,
        host: String,
        username: String,
        password: String,
        domain: String
    ) {
        val cleanHost = host.trim().removePrefix("smb://").trimEnd('/')
        if (cleanHost.isBlank()) return
        val cleanName = name.trim().ifBlank { cleanHost }
        val newServer = NasServer(
            id = cleanHost,
            name = cleanName,
            host = cleanHost,
            username = username.trim(),
            password = password,
            domain = domain.trim(),
            discoveredMethod = "Enregistré",
            isSaved = true
        )
        val list = _uiState.value.savedServers.filterNot { it.host.equals(cleanHost, ignoreCase = true) } + newServer
        prefs.saveServers(list)
        SmbRepository.clearContextCache()
        _uiState.value = _uiState.value.copy(savedServers = list)
        openServer(newServer)
    }

    fun deleteSavedServer(server: NasServer) {
        val list = _uiState.value.savedServers.filterNot { it.host == server.host }
        prefs.saveServers(list)
        val closeActive = _uiState.value.activeServer?.host == server.host
        _uiState.value = _uiState.value.copy(
            savedServers = list,
            activeServer = if (closeActive) null else _uiState.value.activeServer,
            currentUrl = if (closeActive) "" else _uiState.value.currentUrl,
            breadcrumbs = if (closeActive) emptyList() else _uiState.value.breadcrumbs,
            rawEntries = if (closeActive) emptyList() else _uiState.value.rawEntries,
            filteredEntries = if (closeActive) emptyList() else _uiState.value.filteredEntries
        )
    }

    fun openServer(server: NasServer) {
        val rootUrl = SmbRepository.rootUrlFor(server.host)
        navigateTo(server, rootUrl, forceRefresh = false)
    }

    fun openFavorite(fav: FavoriteFolder) {
        val server = _uiState.value.allServers.firstOrNull { it.host == fav.serverHost }
            ?: NasServer(id = fav.serverHost, name = fav.serverHost, host = fav.serverHost)
        navigateTo(server, fav.smbUrl, forceRefresh = false)
    }

    fun navigateTo(server: NasServer, smbUrl: String, forceRefresh: Boolean = false) {
        val normalized = if (smbUrl.endsWith("/")) smbUrl else "$smbUrl/"
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                activeServer = server,
                currentUrl = normalized,
                breadcrumbs = buildBreadcrumbs(server, normalized),
                isLoadingDir = true,
                errorMessage = null,
                searchQuery = "",
                viewerImageIndex = null
            )
            try {
                val entries = SmbRepository.listDirectory(
                    server = server,
                    smbUrl = normalized,
                    forceRefresh = forceRefresh,
                    showHidden = _uiState.value.showHiddenFiles
                )
                _uiState.value = _uiState.value.copy(
                    rawEntries = entries,
                    isLoadingDir = false,
                    errorMessage = null
                )
                applyFilterAndSort()
            } catch (e: Exception) {
                val msg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                _uiState.value = _uiState.value.copy(
                    rawEntries = emptyList(),
                    filteredEntries = emptyList(),
                    isLoadingDir = false,
                    errorMessage = "Accès impossible ($msg). Vérifie le Wi-Fi ou les identifiants SMB de ce NAS."
                )
            }
        }
    }

    fun refreshCurrentDirectory() {
        val srv = _uiState.value.activeServer ?: return
        val url = _uiState.value.currentUrl.ifBlank { SmbRepository.rootUrlFor(srv.host) }
        navigateTo(srv, url, forceRefresh = true)
    }

    fun navigateUp(): Boolean {
        val crumbs = _uiState.value.breadcrumbs
        val srv = _uiState.value.activeServer ?: return false
        if (crumbs.size <= 1) {
            _uiState.value = _uiState.value.copy(
                activeServer = null,
                currentUrl = "",
                breadcrumbs = emptyList(),
                rawEntries = emptyList(),
                filteredEntries = emptyList(),
                errorMessage = null
            )
            return true
        }
        val parent = crumbs[crumbs.size - 2]
        navigateTo(srv, parent.smbUrl, forceRefresh = false)
        return true
    }

    // =========================================================================
    // COPIE TÉLÉPHONE -> NAS (Multi-fichiers, Partage Android & Nouveau dossier)
    // =========================================================================
    fun queueIncomingShareUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        _uiState.value = _uiState.value.copy(pendingSharedUris = uris)
        Toast.makeText(
            appContext,
            "${uris.size} fichier(s) prêt(s) — choisis le dossier NAS cible",
            Toast.LENGTH_LONG
        ).show()
    }

    fun clearPendingShare() {
        _uiState.value = _uiState.value.copy(pendingSharedUris = emptyList())
    }

    fun confirmPendingShareUpload() {
        val uris = _uiState.value.pendingSharedUris
        if (uris.isEmpty()) return
        if (!_uiState.value.canWriteInCurrentFolder) {
            Toast.makeText(
                appContext,
                "Ouvre d'abord un partage/dossier sur ton NAS avant d'envoyer",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        _uiState.value = _uiState.value.copy(pendingSharedUris = emptyList())
        uploadUrisToCurrentFolder(uris)
    }

    fun uploadUrisToCurrentFolder(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val srv = _uiState.value.activeServer ?: return
        if (!_uiState.value.canWriteInCurrentFolder) {
            Toast.makeText(
                appContext,
                "Entre d'abord dans un partage du NAS (impossible d'écrire à la racine)",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (_uiState.value.isUploading) {
            Toast.makeText(appContext, "Un envoi vers le NAS est déjà en cours", Toast.LENGTH_SHORT).show()
            return
        }

        val targetUrl = _uiState.value.currentUrl
        val targetFolderName = _uiState.value.breadcrumbs.lastOrNull()?.label ?: srv.name
        val overwrite = _uiState.value.overwriteOnUpload

        cancelUploadFlag.set(false)
        LocalSmbProxyService.start(appContext, "Envoi vers $targetFolderName...")

        uploadJob = viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isUploading = true,
                transferProgress = 0f,
                transferLabel = "Préparation de l'envoi (${uris.size} fichier(s))..."
            )

            val result = runCatching {
                SmbRepository.uploadUrisToDirectory(
                    context = appContext,
                    server = srv,
                    targetDirUrl = targetUrl,
                    uris = uris,
                    overwriteExisting = overwrite,
                    isCancelled = { cancelUploadFlag.get() },
                    onProgress = { idx, total, fileName, pct, speedMb, engineTag ->
                        val speedStr = if (speedMb > 0.05) String.format(" · %.1f Mo/s", speedMb) else ""
                        val tagStr = if (engineTag.isNotBlank()) " [$engineTag]" else ""
                        _uiState.value = _uiState.value.copy(
                            transferProgress = pct,
                            transferLabel = "Envoi $idx/$total : $fileName$speedStr$tagStr"
                        )
                    }
                )
            }.getOrElse { err ->
                Toast.makeText(
                    appContext,
                    "Erreur d'envoi SMB : ${err.message ?: err.javaClass.simpleName}",
                    Toast.LENGTH_LONG
                ).show()
                null
            }

            _uiState.value = _uiState.value.copy(
                isUploading = false,
                transferProgress = null,
                transferLabel = null
            )

            if (result != null) {
                val summary = when {
                    result.cancelled -> "Envoi annulé (${result.uploadedCount} copié(s))"
                    result.failedFiles.isEmpty() -> "${result.uploadedCount} fichier(s) copié(s) dans $targetFolderName (${if (result.usedTurboEngine) "SMB2/3 Turbo" else "SMBv1"})"
                    else -> "${result.uploadedCount} copié(s), ${result.failedFiles.size} échec(s) : ${result.failedFiles.first()}"
                }
                Toast.makeText(appContext, summary, Toast.LENGTH_LONG).show()
                if (_uiState.value.currentUrl == targetUrl) {
                    refreshCurrentDirectory()
                }
            }
        }
    }

    fun cancelUpload() {
        cancelUploadFlag.set(true)
        _uiState.value = _uiState.value.copy(transferLabel = "Annulation en cours...")
    }

    fun createFolderInCurrentDir(folderName: String) {
        val srv = _uiState.value.activeServer ?: return
        if (!_uiState.value.canWriteInCurrentFolder) {
            Toast.makeText(appContext, "Entre d'abord dans un partage du NAS", Toast.LENGTH_SHORT).show()
            return
        }
        val targetUrl = _uiState.value.currentUrl
        viewModelScope.launch {
            runCatching {
                SmbRepository.createFolder(srv, targetUrl, folderName)
            }.onSuccess {
                Toast.makeText(appContext, "Dossier \"$folderName\" créé", Toast.LENGTH_SHORT).show()
                refreshCurrentDirectory()
            }.onFailure { err ->
                Toast.makeText(
                    appContext,
                    "Impossible de créer le dossier : ${err.message ?: "accès refusé"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    fun setCategory(cat: MediaCategory) {
        _uiState.value = _uiState.value.copy(selectedCategory = cat)
        applyFilterAndSort()
    }

    fun setSearchQuery(q: String) {
        _uiState.value = _uiState.value.copy(searchQuery = q)
        applyFilterAndSort()
    }

    fun toggleGridView() {
        val next = !_uiState.value.isGridView
        prefs.isGridView = next
        _uiState.value = _uiState.value.copy(isGridView = next)
    }

    fun setSortMode(mode: SortMode) {
        prefs.sortMode = mode
        _uiState.value = _uiState.value.copy(sortMode = mode)
        applyFilterAndSort()
    }

    fun setPreferredVideoPlayer(player: PreferredPlayer) {
        prefs.preferredVideoPlayer = player
        _uiState.value = _uiState.value.copy(preferredVideoPlayer = player)
    }

    fun setPreferredAudioPlayer(player: PreferredPlayer) {
        prefs.preferredAudioPlayer = player
        _uiState.value = _uiState.value.copy(preferredAudioPlayer = player)
    }

    fun setThemeMode(mode: AppThemeMode) {
        prefs.themeMode = mode
        _uiState.value = _uiState.value.copy(themeMode = mode)
    }

    fun setShowHiddenFiles(enabled: Boolean) {
        prefs.showHiddenFiles = enabled
        _uiState.value = _uiState.value.copy(showHiddenFiles = enabled)
        refreshCurrentDirectory()
    }

    fun setEnableImageThumbnails(enabled: Boolean) {
        prefs.enableImageThumbnails = enabled
        _uiState.value = _uiState.value.copy(enableImageThumbnails = enabled)
    }

    fun setOverwriteOnUpload(enabled: Boolean) {
        prefs.overwriteOnUpload = enabled
        _uiState.value = _uiState.value.copy(overwriteOnUpload = enabled)
    }

    fun toggleCurrentFolderFavorite() {
        val srv = _uiState.value.activeServer ?: return
        val url = _uiState.value.currentUrl
        if (url.isBlank()) return
        val currentFavs = _uiState.value.favorites.toMutableList()
        val existingIdx = currentFavs.indexOfFirst { it.smbUrl == url }
        if (existingIdx >= 0) {
            currentFavs.removeAt(existingIdx)
            Toast.makeText(appContext, "Retiré des favoris", Toast.LENGTH_SHORT).show()
        } else {
            val label = _uiState.value.breadcrumbs.lastOrNull()?.label ?: srv.name
            currentFavs.add(
                FavoriteFolder(
                    id = url,
                    label = "$label (${srv.name})",
                    serverId = srv.id,
                    serverHost = srv.host,
                    smbUrl = url
                )
            )
            Toast.makeText(appContext, "Épinglé dans les favoris", Toast.LENGTH_SHORT).show()
        }
        prefs.saveFavorites(currentFavs)
        _uiState.value = _uiState.value.copy(favorites = currentFavs)
    }

    fun removeFavorite(fav: FavoriteFolder) {
        val list = _uiState.value.favorites.filterNot { it.id == fav.id }
        prefs.saveFavorites(list)
        _uiState.value = _uiState.value.copy(favorites = list)
    }

    fun buildProxyUrl(entry: NasEntry): String? {
        val srv = _uiState.value.activeServer ?: return null
        val url = LocalSmbProxyServer.registerAndBuildUrl(srv, entry.smbUrl, entry.name, entry.sizeBytes)
        _uiState.value = _uiState.value.copy(proxyPort = LocalSmbProxyServer.port)
        return url
    }

    fun openEntry(context: Context, entry: NasEntry, forcedPlayer: PreferredPlayer? = null) {
        val srv = _uiState.value.activeServer ?: return
        if (entry.isDirectory) {
            navigateTo(srv, entry.smbUrl)
            return
        }

        if (entry.category == MediaCategory.IMAGE && forcedPlayer == null) {
            val imgs = _uiState.value.imageEntriesInCurrentDir
            val idx = imgs.indexOfFirst { it.smbUrl == entry.smbUrl }
            if (idx >= 0) {
                _uiState.value = _uiState.value.copy(viewerImageIndex = idx)
                return
            }
        }

        if (entry.category == MediaCategory.DOCUMENT && forcedPlayer == null) {
            openDocumentViaCache(context, srv, entry)
            return
        }

        val streamUrl = LocalSmbProxyServer.registerAndBuildUrl(srv, entry.smbUrl, entry.name, entry.sizeBytes)
        LocalSmbProxyService.start(appContext, entry.name)
        _uiState.value = _uiState.value.copy(proxyPort = LocalSmbProxyServer.port)

        val mime = MediaTypeHelper.mimeTypeFor(entry.name)
        val player = forcedPlayer ?: when (entry.category) {
            MediaCategory.VIDEO -> _uiState.value.preferredVideoPlayer
            MediaCategory.AUDIO -> _uiState.value.preferredAudioPlayer
            else -> PreferredPlayer.SYSTEM_CHOOSER
        }

        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(streamUrl), mime)
            putExtra("title", entry.name)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            player.packageName?.let { setPackage(it) }
        }

        val launched = runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)

        if (!launched) {
            val fallback = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(streamUrl), mime)
                putExtra("title", entry.name)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val ok = runCatching {
                context.startActivity(Intent.createChooser(fallback, "Ouvrir ${entry.name} avec"))
                true
            }.getOrDefault(false)
            if (!ok) {
                Toast.makeText(context, "Aucun lecteur trouvé pour ${entry.name}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openDocumentViaCache(context: Context, srv: NasServer, entry: NasEntry) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                transferProgress = 0f,
                transferLabel = "Ouverture : ${entry.name}",
                isUploading = false
            )
            runCatching {
                val file = SmbRepository.downloadToTempCache(appContext, srv, entry) { p ->
                    _uiState.value = _uiState.value.copy(transferProgress = p)
                }
                val uri = FileProvider.getUriForFile(
                    appContext,
                    "${appContext.packageName}.fileprovider",
                    file
                )
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, MediaTypeHelper.mimeTypeFor(entry.name))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(Intent.createChooser(intent, "Ouvrir ${entry.name}"))
            }.onFailure { err ->
                Toast.makeText(context, "Erreur d'ouverture : ${err.message}", Toast.LENGTH_LONG).show()
            }
            _uiState.value = _uiState.value.copy(transferProgress = null, transferLabel = null)
        }
    }

    fun downloadEntryToPhone(entry: NasEntry) {
        val srv = _uiState.value.activeServer ?: return
        if (entry.isDirectory) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                transferProgress = 0f,
                transferLabel = "Téléchargement : ${entry.name}",
                isUploading = false
            )
            runCatching {
                val dest = SmbRepository.downloadToPublicDownloads(appContext, srv, entry) { p, speedMb, engineTag ->
                    val speedStr = if (speedMb > 0.05) String.format(" · %.1f Mo/s", speedMb) else ""
                    val tagStr = if (engineTag.isNotBlank()) " [$engineTag]" else ""
                    _uiState.value = _uiState.value.copy(
                        transferProgress = p,
                        transferLabel = "Téléchargement : ${entry.name}$speedStr$tagStr"
                    )
                }
                Toast.makeText(appContext, "Téléchargé : $dest", Toast.LENGTH_LONG).show()
            }.onFailure { err ->
                Toast.makeText(appContext, "Échec téléchargement : ${err.message}", Toast.LENGTH_LONG).show()
            }
            _uiState.value = _uiState.value.copy(transferProgress = null, transferLabel = null)
        }
    }

    fun copyLocalStreamUrl(entry: NasEntry) {
        val srv = _uiState.value.activeServer ?: return
        val url = LocalSmbProxyServer.registerAndBuildUrl(srv, entry.smbUrl, entry.name, entry.sizeBytes)
        LocalSmbProxyService.start(appContext, entry.name)
        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("NAS Stream URL", url))
        Toast.makeText(appContext, "Lien HTTP local copié", Toast.LENGTH_SHORT).show()
    }

    fun closeImageViewer() {
        _uiState.value = _uiState.value.copy(viewerImageIndex = null)
    }

    fun setViewerImageIndex(index: Int) {
        val max = _uiState.value.imageEntriesInCurrentDir.lastIndex
        if (max < 0) return
        _uiState.value = _uiState.value.copy(viewerImageIndex = index.coerceIn(0, max))
    }

    fun clearLocalCache() {
        SmbRepository.clearDirectoryCache()
        runCatching {
            appContext.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        }
        Toast.makeText(appContext, "Cache local vidé", Toast.LENGTH_SHORT).show()
    }

    fun stopBackgroundProxy() {
        LocalSmbProxyService.stop(appContext)
        _uiState.value = _uiState.value.copy(proxyPort = 0)
        Toast.makeText(appContext, "Proxy de streaming arrêté", Toast.LENGTH_SHORT).show()
    }

    private fun applyFilterAndSort() {
        val st = _uiState.value
        val q = st.searchQuery.trim().lowercase()
        val cat = st.selectedCategory

        val filtered = st.rawEntries.filter { item ->
            val matchQuery = q.isEmpty() || item.name.lowercase().contains(q)
            val matchCat = cat == MediaCategory.ALL || item.isDirectory || item.category == cat
            matchQuery && matchCat
        }

        val dirs = filtered.filter { it.isDirectory }.sortedBy { it.name.lowercase() }
        val files = filtered.filterNot { it.isDirectory }.let { list ->
            when (st.sortMode) {
                SortMode.NAME_ASC -> list.sortedBy { it.name.lowercase() }
                SortMode.DATE_DESC -> list.sortedByDescending { it.lastModified }
                SortMode.SIZE_DESC -> list.sortedByDescending { it.sizeBytes }
            }
        }

        _uiState.value = st.copy(filteredEntries = dirs + files)
    }

    private fun buildBreadcrumbs(server: NasServer, fullUrl: String): List<BreadcrumbNode> {
        val rootUrl = SmbRepository.rootUrlFor(server.host)
        val out = mutableListOf(BreadcrumbNode(server.name, rootUrl))
        val rel = fullUrl.removePrefix(rootUrl).trim('/')
        if (rel.isBlank()) return out

        var acc = rootUrl
        rel.split("/").filter { it.isNotBlank() }.forEach { seg ->
            acc = "$acc$seg/"
            out.add(BreadcrumbNode(seg, acc))
        }
        return out
    }
}
