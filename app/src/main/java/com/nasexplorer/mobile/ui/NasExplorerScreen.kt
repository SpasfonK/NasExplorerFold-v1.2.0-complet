package com.nasexplorer.mobile.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.nasexplorer.mobile.data.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NasExplorerApp(vm: NasViewModel) {
    val state by vm.uiState.collectAsState()
    val context = LocalContext.current

    var showAddServerDialog by remember { mutableStateOf(false) }
    var editingServer by remember { mutableStateOf<NasServer?>(null) }
    var showCreateFolderDialog by remember { mutableStateOf(false) }
    var showSettingsSheet by remember { mutableStateOf(false) }
    var selectedEntryForActions by remember { mutableStateOf<NasEntry?>(null) }
    var showSearchBar by remember { mutableStateOf(false) }

    // Sélecteur multi-fichiers natif Android (Galerie, Téléchargements, Documents, etc.)
    val multiFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            vm.uploadUrisToCurrentFolder(uris)
        }
    }

    // Gestion propre du bouton / geste Retour Android
    BackHandler(enabled = state.viewerImageIndex != null || showSearchBar || state.activeServer != null) {
        when {
            state.viewerImageIndex != null -> vm.closeImageViewer()
            showSearchBar -> {
                showSearchBar = false
                vm.setSearchQuery("")
            }
            state.activeServer != null -> vm.navigateUp()
        }
    }

    MaterialTheme(colorScheme = NasColors.colorScheme(state.themeMode)) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                // Adaptation automatique Honor Magic V2 :
                // - Plié (écran externe ~412 dp) : mode 1 panneau fluide au pouce
                // - Déplié (écran interne ~720-840 dp) : double panneau permanent (NAS/Favoris + Explorateur)
                val isUnfolded = maxWidth >= 600.dp
                val gridColumns = when {
                    maxWidth >= 820.dp -> 4
                    maxWidth >= 600.dp -> 3
                    else -> 2
                }

                Scaffold(
                    containerColor = MaterialTheme.colorScheme.background,
                    topBar = {
                        NasTopBar(
                            state = state,
                            isUnfolded = isUnfolded,
                            showSearchBar = showSearchBar,
                            onToggleSearch = {
                                showSearchBar = !showSearchBar
                                if (!showSearchBar) vm.setSearchQuery("")
                            },
                            onSearchChange = vm::setSearchQuery,
                            onBack = { vm.navigateUp() },
                            onToggleView = vm::toggleGridView,
                            onToggleFavorite = vm::toggleCurrentFolderFavorite,
                            onCreateFolder = { showCreateFolderDialog = true },
                            onRefresh = {
                                if (state.activeServer != null) vm.refreshCurrentDirectory()
                                else vm.scanNetwork()
                            },
                            onOpenSettings = { showSettingsSheet = true }
                        )
                    },
                    floatingActionButton = {
                        when {
                            state.canWriteInCurrentFolder && !state.isUploading -> {
                                ExtendedFloatingActionButton(
                                    onClick = { multiFilePicker.launch(arrayOf("*/*")) },
                                    icon = { Icon(Icons.Rounded.Upload, contentDescription = null) },
                                    text = { Text("Copier ici", fontWeight = FontWeight.SemiBold) },
                                    containerColor = NasColors.Emerald,
                                    contentColor = Color(0xFF04131D)
                                )
                            }
                            state.activeServer == null -> {
                                FloatingActionButton(
                                    onClick = {
                                        editingServer = null
                                        showAddServerDialog = true
                                    },
                                    containerColor = NasColors.Accent,
                                    contentColor = Color(0xFF04131D)
                                ) {
                                    Icon(Icons.Rounded.Add, contentDescription = "Ajouter un NAS")
                                }
                            }
                        }
                    }
                ) { padding ->
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(padding)
                    ) {
                        // Bandeau de fichiers partagés depuis une autre application (Galerie, Fichiers, etc.)
                        if (state.pendingSharedUris.isNotEmpty()) {
                            Surface(
                                color = NasColors.Accent.copy(alpha = 0.16f),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Icon(Icons.Rounded.Upload, contentDescription = null, tint = NasColors.Accent)
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "${state.pendingSharedUris.size} fichier(s) à copier vers le NAS",
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 13.5.sp
                                        )
                                        Text(
                                            text = if (state.canWriteInCurrentFolder) {
                                                "Destination : ${state.breadcrumbs.lastOrNull()?.label.orEmpty()}"
                                            } else {
                                                "Ouvre un partage / dossier NAS pour activer l'envoi"
                                            },
                                            fontSize = 12.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    TextButton(onClick = vm::clearPendingShare) {
                                        Text("Annuler")
                                    }
                                    Button(
                                        onClick = vm::confirmPendingShareUpload,
                                        enabled = state.canWriteInCurrentFolder && !state.isUploading
                                    ) {
                                        Text("Envoyer ici")
                                    }
                                }
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                        }

                        // Barre de progression (Copie Téléphone -> NAS ou Téléchargement NAS -> Téléphone)
                        state.transferProgress?.let { progress ->
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = state.transferLabel.orEmpty(),
                                            style = MaterialTheme.typography.labelMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = "${(progress * 100).toInt()} %",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (state.isUploading) NasColors.Emerald else NasColors.Accent
                                        )
                                        if (state.isUploading) {
                                            Spacer(Modifier.width(8.dp))
                                            TextButton(
                                                onClick = vm::cancelUpload,
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                            ) {
                                                Text("Annuler", color = NasColors.Rose, fontSize = 12.sp)
                                            }
                                        }
                                    }
                                    Spacer(Modifier.height(4.dp))
                                    LinearProgressIndicator(
                                        progress = { progress },
                                        modifier = Modifier.fillMaxWidth(),
                                        color = if (state.isUploading) NasColors.Emerald else NasColors.Accent
                                    )
                                }
                            }
                        }

                        if (isUnfolded) {
                            // =================================================
                            // MODE DÉPLIÉ (HONOR MAGIC V2 ÉCRAN INTERNE)
                            // =================================================
                            Row(modifier = Modifier.fillMaxSize()) {
                                NasSidebarPane(
                                    state = state,
                                    modifier = Modifier
                                        .width(290.dp)
                                        .fillMaxHeight()
                                        .background(MaterialTheme.colorScheme.surface),
                                    onSelectServer = vm::openServer,
                                    onAddServer = {
                                        editingServer = null
                                        showAddServerDialog = true
                                    },
                                    onEditServer = {
                                        editingServer = it
                                        showAddServerDialog = true
                                    },
                                    onDeleteServer = vm::deleteSavedServer,
                                    onOpenFavorite = vm::openFavorite,
                                    onRemoveFavorite = vm::removeFavorite,
                                    onScan = vm::scanNetwork
                                )
                                VerticalDivider(color = MaterialTheme.colorScheme.outline)
                                Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                                    if (state.activeServer == null) {
                                        EmptyExplorerPlaceholder(
                                            isDiscovering = state.isDiscovering,
                                            onScan = vm::scanNetwork,
                                            onAddManual = {
                                                editingServer = null
                                                showAddServerDialog = true
                                            }
                                        )
                                    } else {
                                        DirectoryBrowserPane(
                                            state = state,
                                            gridColumns = gridColumns,
                                            vm = vm,
                                            onEntryClick = { vm.openEntry(context, it) },
                                            onEntryLongClick = { selectedEntryForActions = it },
                                            onBreadcrumbClick = { crumb ->
                                                state.activeServer?.let { srv ->
                                                    vm.navigateTo(srv, crumb.smbUrl)
                                                }
                                            },
                                            onEditActiveServer = {
                                                editingServer = state.activeServer
                                                showAddServerDialog = true
                                            }
                                        )
                                    }
                                }
                            }
                        } else {
                            // =================================================
                            // MODE PLIÉ (ÉCRAN EXTERNE SMARTPHONE)
                            // =================================================
                            if (state.activeServer == null) {
                                NasSidebarPane(
                                    state = state,
                                    modifier = Modifier.fillMaxSize(),
                                    onSelectServer = vm::openServer,
                                    onAddServer = {
                                        editingServer = null
                                        showAddServerDialog = true
                                    },
                                    onEditServer = {
                                        editingServer = it
                                        showAddServerDialog = true
                                    },
                                    onDeleteServer = vm::deleteSavedServer,
                                    onOpenFavorite = vm::openFavorite,
                                    onRemoveFavorite = vm::removeFavorite,
                                    onScan = vm::scanNetwork
                                )
                            } else {
                                DirectoryBrowserPane(
                                    state = state,
                                    gridColumns = gridColumns,
                                    vm = vm,
                                    onEntryClick = { vm.openEntry(context, it) },
                                    onEntryLongClick = { selectedEntryForActions = it },
                                    onBreadcrumbClick = { crumb ->
                                        state.activeServer?.let { srv ->
                                            vm.navigateTo(srv, crumb.smbUrl)
                                        }
                                    },
                                    onEditActiveServer = {
                                        editingServer = state.activeServer
                                        showAddServerDialog = true
                                    }
                                )
                            }
                        }
                    }
                }

                // Visionneuse Photo plein écran (pinch-to-zoom + navigation fluide)
                val viewerIdx = state.viewerImageIndex
                if (viewerIdx != null) {
                    val images = state.imageEntriesInCurrentDir
                    if (viewerIdx in images.indices) {
                        FullscreenImageViewer(
                            images = images,
                            currentIndex = viewerIdx,
                            buildUrl = vm::buildProxyUrl,
                            onChangeIndex = vm::setViewerImageIndex,
                            onDownload = vm::downloadEntryToPhone,
                            onClose = vm::closeImageViewer
                        )
                    }
                }
            }
        }

        // Dialogue ajout / édition serveur NAS
        if (showAddServerDialog) {
            ServerEditorDialog(
                initial = editingServer,
                onDismiss = { showAddServerDialog = false },
                onSave = { name, host, user, pass, domain ->
                    showAddServerDialog = false
                    vm.addOrUpdateServer(name, host, user, pass, domain)
                }
            )
        }

        // Dialogue création de dossier sur le NAS
        if (showCreateFolderDialog) {
            CreateFolderDialog(
                onDismiss = { showCreateFolderDialog = false },
                onCreate = { folderName ->
                    showCreateFolderDialog = false
                    vm.createFolderInCurrentDir(folderName)
                }
            )
        }

        // Menu d'actions fichier (appui long ou ⋮)
        selectedEntryForActions?.let { entry ->
            FileActionsSheet(
                entry = entry,
                onDismiss = { selectedEntryForActions = null },
                onOpenDefault = {
                    selectedEntryForActions = null
                    vm.openEntry(context, entry)
                },
                onOpenWithPlayer = { player ->
                    selectedEntryForActions = null
                    vm.openEntry(context, entry, forcedPlayer = player)
                },
                onDownload = {
                    selectedEntryForActions = null
                    vm.downloadEntryToPhone(entry)
                },
                onCopyUrl = {
                    selectedEntryForActions = null
                    vm.copyLocalStreamUrl(entry)
                }
            )
        }

        // Feuille Réglages
        if (showSettingsSheet) {
            SettingsSheet(
                state = state,
                vm = vm,
                onDismiss = { showSettingsSheet = false }
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NasTopBar(
    state: NasUiState,
    isUnfolded: Boolean,
    showSearchBar: Boolean,
    onToggleSearch: () -> Unit,
    onSearchChange: (String) -> Unit,
    onBack: () -> Unit,
    onToggleView: () -> Unit,
    onToggleFavorite: () -> Unit,
    onCreateFolder: () -> Unit,
    onRefresh: () -> Unit,
    onOpenSettings: () -> Unit
) {
    TopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.surface,
            titleContentColor = MaterialTheme.colorScheme.onSurface
        ),
        navigationIcon = {
            if (state.activeServer != null && (!isUnfolded || state.breadcrumbs.size > 1)) {
                IconButton(onClick = onBack) {
                    Icon(Icons.Rounded.ArrowBack, contentDescription = "Retour")
                }
            } else {
                Icon(
                    imageVector = Icons.Rounded.Dns,
                    contentDescription = null,
                    tint = NasColors.Accent,
                    modifier = Modifier.padding(start = 14.dp, end = 4.dp)
                )
            }
        },
        title = {
            if (showSearchBar && state.activeServer != null) {
                OutlinedTextField(
                    value = state.searchQuery,
                    onValueChange = onSearchChange,
                    placeholder = { Text("Filtrer ce dossier...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(end = 8.dp),
                    textStyle = LocalTextStyle.current.copy(fontSize = 14.sp)
                )
            } else {
                Column {
                    Text(
                        text = state.breadcrumbs.lastOrNull()?.label ?: "NasExplorer Fold",
                        fontWeight = FontWeight.Bold,
                        fontSize = 18.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (state.activeServer != null) {
                        Text(
                            text = "${state.activeServer.host} · ${state.filteredEntries.size} éléments",
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    } else {
                        Text(
                            text = "SMBv1 / SMBv2 / SMBv3 · Proxy Range & Envoi",
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        },
        actions = {
            if (state.activeServer != null) {
                if (state.canWriteInCurrentFolder) {
                    IconButton(onClick = onCreateFolder) {
                        Icon(Icons.Rounded.CreateNewFolder, contentDescription = "Nouveau dossier")
                    }
                }
                IconButton(onClick = onToggleSearch) {
                    Icon(
                        if (showSearchBar) Icons.Rounded.Close else Icons.Rounded.Search,
                        contentDescription = "Rechercher"
                    )
                }
                IconButton(onClick = onToggleFavorite) {
                    Icon(
                        imageVector = if (state.isCurrentFolderFavorite) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                        contentDescription = "Favori",
                        tint = if (state.isCurrentFolderFavorite) NasColors.Amber else MaterialTheme.colorScheme.onSurface
                    )
                }
                IconButton(onClick = onToggleView) {
                    Icon(
                        if (state.isGridView) Icons.Rounded.ViewList else Icons.Rounded.GridView,
                        contentDescription = "Changer la vue"
                    )
                }
            }
            IconButton(onClick = onRefresh) {
                Icon(Icons.Rounded.Refresh, contentDescription = "Actualiser")
            }
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Rounded.Settings, contentDescription = "Réglages")
            }
        }
    )
}

@Composable
private fun NasSidebarPane(
    state: NasUiState,
    modifier: Modifier,
    onSelectServer: (NasServer) -> Unit,
    onAddServer: () -> Unit,
    onEditServer: (NasServer) -> Unit,
    onDeleteServer: (NasServer) -> Unit,
    onOpenFavorite: (FavoriteFolder) -> Unit,
    onRemoveFavorite: (FavoriteFolder) -> Unit,
    onScan: () -> Unit
) {
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "SERVEURS NAS",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = NasColors.Accent,
                    letterSpacing = 1.sp
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onAddServer, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Rounded.Add, contentDescription = "Ajouter un NAS", modifier = Modifier.size(18.dp))
                    }
                    TextButton(onClick = onScan, enabled = !state.isDiscovering) {
                        if (state.isDiscovering) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = NasColors.Accent
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Scan...", fontSize = 12.sp)
                        } else {
                            Icon(Icons.Rounded.Wifi, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Scanner", fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        if (state.allServers.isEmpty() && !state.isDiscovering) {
            item {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("Aucun NAS détecté pour l'instant", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Vérifie que le Honor Magic V2 est bien sur le Wi-Fi local, relance un scan ou utilise le bouton + pour entrer l'adresse IP du NAS.",
                            fontSize = 12.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        items(state.allServers, key = { it.host }) { srv ->
            val selected = state.activeServer?.host == srv.host
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (selected) NasColors.Accent.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceVariant,
                border = BorderStroke(
                    width = if (selected) 1.5.dp else 1.dp,
                    color = if (selected) NasColors.Accent else MaterialTheme.colorScheme.outline
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { onSelectServer(srv) }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Storage,
                        contentDescription = null,
                        tint = if (selected) NasColors.Accent else NasColors.Emerald,
                        modifier = Modifier.size(26.dp)
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = srv.name,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${srv.host} · ${srv.discoveredMethod} · ${if (srv.isGuest) "Invité" else srv.username}",
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(onClick = { onEditServer(srv) }, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Rounded.Edit, contentDescription = "Identifiants", modifier = Modifier.size(18.dp))
                    }
                    if (srv.isSaved) {
                        IconButton(onClick = { onDeleteServer(srv) }, modifier = Modifier.size(34.dp)) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Supprimer", modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }

        if (state.favorites.isNotEmpty()) {
            item {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "DOSSIERS FAVORIS",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = NasColors.Amber,
                    letterSpacing = 1.sp
                )
            }
            items(state.favorites, key = { it.id }) { fav ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onOpenFavorite(fav) }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.Star, contentDescription = null, tint = NasColors.Amber, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = fav.label,
                            fontSize = 13.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = { onRemoveFavorite(fav) }, modifier = Modifier.size(30.dp)) {
                            Icon(Icons.Rounded.Close, contentDescription = "Retirer", modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
        }

        item {
            Spacer(Modifier.height(72.dp))
        }
    }
}

@Composable
private fun DirectoryBrowserPane(
    state: NasUiState,
    gridColumns: Int,
    vm: NasViewModel,
    onEntryClick: (NasEntry) -> Unit,
    onEntryLongClick: (NasEntry) -> Unit,
    onBreadcrumbClick: (BreadcrumbNode) -> Unit,
    onEditActiveServer: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        // Fil d'Ariane cliquable
        LazyRow(
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface.copy(alpha = 0.65f))
        ) {
            items(state.breadcrumbs.indices.toList()) { idx ->
                val crumb = state.breadcrumbs[idx]
                val isLast = idx == state.breadcrumbs.lastIndex
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = crumb.label,
                        fontSize = 12.5.sp,
                        fontWeight = if (isLast) FontWeight.Bold else FontWeight.Medium,
                        color = if (isLast) NasColors.Accent else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { onBreadcrumbClick(crumb) }
                            .padding(horizontal = 6.dp, vertical = 4.dp)
                    )
                    if (!isLast) {
                        Icon(
                            Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }

        // Filtres catégorie + Tri
        LazyRow(
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            items(MediaCategory.entries) { cat ->
                FilterChip(
                    selected = state.selectedCategory == cat,
                    onClick = { vm.setCategory(cat) },
                    label = { Text(cat.label, fontSize = 12.sp) }
                )
            }
            item {
                var sortExpanded by remember { mutableStateOf(false) }
                Box {
                    AssistChip(
                        onClick = { sortExpanded = true },
                        label = { Text(state.sortMode.label, fontSize = 12.sp) },
                        leadingIcon = { Icon(Icons.Rounded.Sort, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    )
                    DropdownMenu(expanded = sortExpanded, onDismissRequest = { sortExpanded = false }) {
                        SortMode.entries.forEach { mode ->
                            DropdownMenuItem(
                                text = { Text(mode.label) },
                                onClick = {
                                    sortExpanded = false
                                    vm.setSortMode(mode)
                                }
                            )
                        }
                    }
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outline)

        when {
            state.isLoadingDir -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator(color = NasColors.Accent)
                        Text("Lecture du partage SMB...", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                    }
                }
            }

            state.errorMessage != null -> {
                Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = NasColors.Rose, modifier = Modifier.size(44.dp))
                        Text(state.errorMessage, color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(onClick = onEditActiveServer) {
                                Icon(Icons.Rounded.VpnKey, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Identifiants SMB")
                            }
                            Button(onClick = vm::refreshCurrentDirectory) {
                                Text("Réessayer")
                            }
                        }
                    }
                }
            }

            state.filteredEntries.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Dossier vide ou aucun fichier correspondant", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            state.isGridView -> {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(gridColumns),
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 84.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(state.filteredEntries, key = { it.smbUrl }) { entry ->
                        FileGridCard(
                            entry = entry,
                            showThumbnail = state.enableImageThumbnails && entry.category == MediaCategory.IMAGE,
                            thumbUrl = if (state.enableImageThumbnails && entry.category == MediaCategory.IMAGE) vm.buildProxyUrl(entry) else null,
                            onClick = { onEntryClick(entry) },
                            onLongClick = { onEntryLongClick(entry) }
                        )
                    }
                }
            }

            else -> {
                LazyColumn(
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 84.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(state.filteredEntries, key = { it.smbUrl }) { entry ->
                        FileListRow(
                            entry = entry,
                            thumbUrl = if (state.enableImageThumbnails && entry.category == MediaCategory.IMAGE) vm.buildProxyUrl(entry) else null,
                            onClick = { onEntryClick(entry) },
                            onLongClick = { onEntryLongClick(entry) }
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileGridCard(
    entry: NasEntry,
    showThumbnail: Boolean,
    thumbUrl: String?,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val (icon, tint) = iconAndColorFor(entry)
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(106.dp)
                    .background(MaterialTheme.colorScheme.surface),
                contentAlignment = Alignment.Center
            ) {
                if (showThumbnail && thumbUrl != null) {
                    AsyncImage(
                        model = ImageRequest.Builder(LocalContext.current)
                            .data(thumbUrl)
                            .crossfade(true)
                            .size(360)
                            .build(),
                        contentDescription = entry.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = tint,
                        modifier = Modifier.size(44.dp)
                    )
                }

                if (!entry.isDirectory && entry.extension.isNotBlank()) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                            .background(Color(0xCC0B0E14), RoundedCornerShape(6.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = entry.extension.uppercase(),
                            color = tint,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = entry.name,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        lineHeight = 16.sp
                    )
                    if (!entry.isDirectory) {
                        Text(
                            text = MediaTypeHelper.formatSize(entry.sizeBytes),
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (!entry.isDirectory) {
                    IconButton(onClick = onLongClick, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = "Actions", modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileListRow(
    entry: NasEntry,
    thumbUrl: String?,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val (icon, tint) = iconAndColorFor(entry)
    val dateText = remember(entry.lastModified) {
        if (entry.lastModified <= 0L) ""
        else SimpleDateFormat("dd/MM/yyyy", Locale.FRANCE).format(Date(entry.lastModified))
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surface),
                contentAlignment = Alignment.Center
            ) {
                if (thumbUrl != null) {
                    AsyncImage(
                        model = ImageRequest.Builder(LocalContext.current)
                            .data(thumbUrl)
                            .crossfade(true)
                            .size(160)
                            .build(),
                        contentDescription = entry.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(26.dp))
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.name,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val subtitle = if (entry.isDirectory) {
                    if (dateText.isNotEmpty()) "Dossier · $dateText" else "Dossier"
                } else {
                    listOfNotNull(
                        entry.extension.uppercase().takeIf { it.isNotBlank() },
                        MediaTypeHelper.formatSize(entry.sizeBytes),
                        dateText.takeIf { it.isNotBlank() }
                    ).joinToString(" · ")
                }
                Text(
                    text = subtitle,
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
            if (!entry.isDirectory) {
                IconButton(onClick = onLongClick) {
                    Icon(Icons.Rounded.MoreVert, contentDescription = "Options")
                }
            }
        }
    }
}

@Composable
private fun EmptyExplorerPlaceholder(
    isDiscovering: Boolean,
    onScan: () -> Unit,
    onAddManual: () -> Unit
) {
    Box(modifier = Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Rounded.FolderShared, contentDescription = null, tint = NasColors.Accent, modifier = Modifier.size(56.dp))
            Text("Sélectionne un NAS à gauche", fontWeight = FontWeight.Bold, fontSize = 18.sp)
            Text(
                "Compatible SMBv1 (anciens NAS LaCie / WD), SMBv2 et SMBv3 — lecture streaming et copie bidirectionnelle.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.5.sp
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = onScan, enabled = !isDiscovering) {
                    Text(if (isDiscovering) "Scan en cours..." else "Scanner le réseau")
                }
                Button(onClick = onAddManual) {
                    Text("Ajouter un NAS par IP")
                }
            }
        }
    }
}

@Composable
private fun FullscreenImageViewer(
    images: List<NasEntry>,
    currentIndex: Int,
    buildUrl: (NasEntry) -> String?,
    onChangeIndex: (Int) -> Unit,
    onDownload: (NasEntry) -> Unit,
    onClose: () -> Unit
) {
    val item = images[currentIndex]
    val url = remember(item.smbUrl) { buildUrl(item) }
    var scale by remember(currentIndex) { mutableStateOf(1f) }
    var offset by remember(currentIndex) { mutableStateOf(Offset.Zero) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(currentIndex) {
                detectTransformGestures { _, pan, zoom, _ ->
                    val newScale = (scale * zoom).coerceIn(1f, 5f)
                    scale = newScale
                    offset = if (newScale > 1f) offset + pan else Offset.Zero
                }
            }
    ) {
        AsyncImage(
            model = ImageRequest.Builder(LocalContext.current)
                .data(url)
                .crossfade(true)
                .build(),
            contentDescription = item.name,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(
                    scaleX = scale,
                    scaleY = scale,
                    translationX = offset.x,
                    translationY = offset.y
                )
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .background(Color(0xAA000000))
                .statusBarsPadding()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onClose) {
                Icon(Icons.Rounded.Close, contentDescription = "Fermer", tint = Color.White)
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(item.name, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${currentIndex + 1} / ${images.size} · ${MediaTypeHelper.formatSize(item.sizeBytes)}", color = Color(0xFFCBD5E1), fontSize = 12.sp)
            }
            IconButton(onClick = { onDownload(item) }) {
                Icon(Icons.Rounded.Download, contentDescription = "Télécharger", tint = Color.White)
            }
        }

        if (currentIndex > 0) {
            IconButton(
                onClick = { onChangeIndex(currentIndex - 1) },
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(12.dp)
                    .background(Color(0x88000000), CircleShape)
            ) {
                Icon(Icons.Rounded.ChevronLeft, contentDescription = "Précédent", tint = Color.White)
            }
        }
        if (currentIndex < images.lastIndex) {
            IconButton(
                onClick = { onChangeIndex(currentIndex + 1) },
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(12.dp)
                    .background(Color(0x88000000), CircleShape)
            ) {
                Icon(Icons.Rounded.ChevronRight, contentDescription = "Suivant", tint = Color.White)
            }
        }
    }
}

@Composable
private fun CreateFolderDialog(
    onDismiss: () -> Unit,
    onCreate: (String) -> Unit
) {
    var folderName by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Nouveau dossier sur le NAS") },
        text = {
            OutlinedTextField(
                value = folderName,
                onValueChange = { folderName = it },
                label = { Text("Nom du dossier") },
                placeholder = { Text("Vacances 2026") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(
                onClick = { onCreate(folderName.trim()) },
                enabled = folderName.trim().isNotEmpty()
            ) {
                Text("Créer")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Annuler") }
        }
    )
}

@Composable
private fun ServerEditorDialog(
    initial: NasServer?,
    onDismiss: () -> Unit,
    onSave: (String, String, String, String, String) -> Unit
) {
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var host by remember { mutableStateOf(initial?.host.orEmpty()) }
    var username by remember { mutableStateOf(initial?.username.orEmpty()) }
    var password by remember { mutableStateOf(initial?.password.orEmpty()) }
    var domain by remember { mutableStateOf(initial?.domain.orEmpty()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "Ajouter un NAS (SMB)" else "Configurer ${initial.name}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Nom affiché (ex. LaCie, WD)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it },
                    label = { Text("Adresse IP ou nom d'hôte") },
                    placeholder = { Text("192.168.1.50") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text("Utilisateur (laisser vide = Invité)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Mot de passe") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = domain,
                    onValueChange = { domain = it },
                    label = { Text("Domaine / Workgroup (optionnel)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(name, host, username, password, domain) },
                enabled = host.isNotBlank()
            ) {
                Text("Enregistrer")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Annuler") }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FileActionsSheet(
    entry: NasEntry,
    onDismiss: () -> Unit,
    onOpenDefault: () -> Unit,
    onOpenWithPlayer: (PreferredPlayer) -> Unit,
    onDownload: () -> Unit,
    onCopyUrl: () -> Unit
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(entry.name, fontWeight = FontWeight.Bold, fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                text = "${MediaTypeHelper.formatSize(entry.sizeBytes)} · ${entry.extension.uppercase().ifBlank { "FICHIER" }}",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 12.sp
            )
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            ActionSheetRow(Icons.Rounded.PlayArrow, "Ouvrir / Lire", onOpenDefault)
            ActionSheetRow(Icons.Rounded.VideoLibrary, "Lire dans VLC", { onOpenWithPlayer(PreferredPlayer.VLC) })
            ActionSheetRow(Icons.Rounded.Movie, "Lire dans Nova Video Player", { onOpenWithPlayer(PreferredPlayer.NOVA) })
            ActionSheetRow(Icons.Rounded.MusicNote, "Lire dans AIMP", { onOpenWithPlayer(PreferredPlayer.AIMP) })
            ActionSheetRow(Icons.Rounded.OpenInNew, "Choisir une autre application...", { onOpenWithPlayer(PreferredPlayer.SYSTEM_CHOOSER) })
            ActionSheetRow(Icons.Rounded.Download, "Télécharger dans Téléchargements/NasExplorer", onDownload)
            ActionSheetRow(Icons.Rounded.ContentCopy, "Copier l'URL HTTP Range locale", onCopyUrl)
        }
    }
}

@Composable
private fun ActionSheetRow(icon: ImageVector, label: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = NasColors.Accent, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(14.dp))
        Text(label, fontSize = 14.5.sp)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsSheet(
    state: NasUiState,
    vm: NasViewModel,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            contentPadding = PaddingValues(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Text("Réglages NasExplorer Fold v1.2.1", fontWeight = FontWeight.Bold, fontSize = 18.sp)
            }
            item {
                Text("LECTEUR VIDÉO PAR DÉFAUT", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = NasColors.Accent)
                Spacer(Modifier.height(6.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(listOf(PreferredPlayer.SYSTEM_CHOOSER, PreferredPlayer.VLC, PreferredPlayer.NOVA, PreferredPlayer.MX_PLAYER)) { p ->
                        FilterChip(
                            selected = state.preferredVideoPlayer == p,
                            onClick = { vm.setPreferredVideoPlayer(p) },
                            label = { Text(p.label, fontSize = 12.sp) }
                        )
                    }
                }
            }
            item {
                Text("LECTEUR AUDIO PAR DÉFAUT", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = NasColors.Accent)
                Spacer(Modifier.height(6.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(listOf(PreferredPlayer.SYSTEM_CHOOSER, PreferredPlayer.AIMP, PreferredPlayer.VLC)) { p ->
                        FilterChip(
                            selected = state.preferredAudioPlayer == p,
                            onClick = { vm.setPreferredAudioPlayer(p) },
                            label = { Text(p.label, fontSize = 12.sp) }
                        )
                    }
                }
            }
            item {
                Text("THÈME ÉCRAN OLED / MAGIC V2", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = NasColors.Accent)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppThemeMode.entries.forEach { t ->
                        FilterChip(
                            selected = state.themeMode == t,
                            onClick = { vm.setThemeMode(t) },
                            label = { Text(t.label, fontSize = 12.sp) }
                        )
                    }
                }
            }
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("Remplacer les fichiers existants", fontSize = 14.sp)
                        Text(
                            "Si désactivé, renomme automatiquement en « fichier (1).ext » lors d'un envoi",
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = state.overwriteOnUpload, onCheckedChange = vm::setOverwriteOnUpload)
                }
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Miniatures des photos (cache local)", fontSize = 14.sp)
                    Switch(checked = state.enableImageThumbnails, onCheckedChange = vm::setEnableImageThumbnails)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Afficher les fichiers cachés (.*)", fontSize = 14.sp)
                    Switch(checked = state.showHiddenFiles, onCheckedChange = vm::setShowHiddenFiles)
                }
            }
            item {
                HorizontalDivider()
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = vm::clearLocalCache, modifier = Modifier.weight(1f)) {
                        Text("Vider le cache")
                    }
                    OutlinedButton(onClick = vm::stopBackgroundProxy, modifier = Modifier.weight(1f)) {
                        Text("Arrêter le proxy")
                    }
                }
            }
        }
    }
}

private fun iconAndColorFor(entry: NasEntry): Pair<ImageVector, Color> {
    if (entry.isDirectory) return Icons.Rounded.Folder to NasColors.Amber
    return when (entry.category) {
        MediaCategory.VIDEO -> Icons.Rounded.Movie to NasColors.Accent
        MediaCategory.AUDIO -> Icons.Rounded.MusicNote to NasColors.Emerald
        MediaCategory.IMAGE -> Icons.Rounded.Image to NasColors.Violet
        MediaCategory.DOCUMENT -> Icons.Rounded.Description to NasColors.Rose
        MediaCategory.ALL -> Icons.Rounded.InsertDriveFile to Color(0xFF94A3B8)
    }
}
