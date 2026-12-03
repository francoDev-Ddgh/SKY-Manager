package com.github.manager

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import java.io.File

class PaneState(initialPath: String) {
    var currentPath by mutableStateOf(initialPath)
    var archivePath by mutableStateOf<String?>(null)
    var internalPrefix by mutableStateOf("")
    var files by mutableStateOf<List<SkyFile>>(emptyList())
    var selectedPaths by mutableStateOf<Set<String>>(emptySet())
    var refreshTrigger by mutableIntStateOf(0)

    fun refresh() { refreshTrigger++ }

    fun canNavigateUp(): Boolean {
        if (archivePath != null) return true
        val parent = File(currentPath).parentFile
        return parent != null && currentPath != SkyFileSystem.rootStoragePath && parent.canRead()
    }

    fun navigateUp(): Boolean {
        if (archivePath != null) {
            if (internalPrefix.isEmpty()) {
                archivePath = null
                internalPrefix = ""
            } else {
                val trimmed = internalPrefix.trimEnd('/')
                val parent = trimmed.substringBeforeLast('/', "")
                internalPrefix = if (parent.isEmpty()) "" else "$parent/"
            }
            selectedPaths = emptySet()
            refresh()
            return true
        }
        val parent = File(currentPath).parentFile
        if (parent != null && currentPath != SkyFileSystem.rootStoragePath && parent.canRead()) {
            currentPath = parent.absolutePath
            selectedPaths = emptySet()
            refresh()
            return true
        }
        return false
    }
}

@Composable
fun DualPaneScreen(
    isSplitView: Boolean,
    isDrawerOpen: Boolean,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var hasPermission by remember { mutableStateOf(SkyFileSystem.hasStoragePermission(context)) }
    val paneA = remember { PaneState(SkyFileSystem.rootStoragePath) }
    val paneB = remember { PaneState(SkyFileSystem.rootStoragePath) }
    val pagerState = rememberPagerState(pageCount = { 2 })
    val scope = rememberCoroutineScope()

    var lastFocusedPane by remember { mutableStateOf(paneA) }
    val activePane = if (isSplitView) lastFocusedPane else if (pagerState.currentPage == 0) paneA else paneB

    var showNewFolderDialogFor by remember { mutableStateOf<PaneState?>(null) }
    var packageActionTarget by remember { mutableStateOf<Pair<SkyFile, PaneState>?>(null) }
    var renameTarget by remember { mutableStateOf<Pair<SkyFile, PaneState>?>(null) }
    var deleteConfirmTarget by remember { mutableStateOf<Pair<List<SkyFile>, PaneState>?>(null) }
    var infoTarget by remember { mutableStateOf<SkyFile?>(null) }
    var mediaViewerState by remember { mutableStateOf<Triple<List<File>, Int, MediaType>?>(null) }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    BackHandler(enabled = !isDrawerOpen && mediaViewerState == null && (activePane.selectedPaths.isNotEmpty() || activePane.canNavigateUp())) {
        if (activePane.selectedPaths.isNotEmpty()) {
            activePane.selectedPaths = emptySet()
        } else {
            activePane.navigateUp()
        }
    }

    LaunchedEffect(Unit) {
        hasPermission = SkyFileSystem.hasStoragePermission(context)
    }

    if (!hasPermission) {
        Box(modifier = modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Card(shape = RoundedCornerShape(24.dp)) {
                Column(modifier = Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(12.dp))
                    Text("Permiso de Archivos", style = MaterialTheme.typography.titleLarge)
                    Spacer(Modifier.height(8.dp))
                    Text("SKY Manager necesita acceso al almacenamiento para explorar y editar tus archivos.", style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { SkyFileSystem.requestStoragePermission(context) }) { Text("Conceder") }
                        OutlinedButton(onClick = { hasPermission = SkyFileSystem.hasStoragePermission(context) }) { Text("Ya lo di") }
                    }
                }
            }
        }
        return
    }

    val openMedia: (SkyFile, PaneState, MediaType) -> Unit = { skyFile, sourcePane, type ->
        scope.launch {
            if (type == MediaType.AUDIO) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                val playlist = if (skyFile.isArchiveEntry) {
                    listOfNotNull(SkyFileSystem.extractEntryToCache(context, skyFile))
                } else {
                    sourcePane.files.filter { it.isAudio }.map { File(it.path) }
                }
                val idx = playlist.indexOfFirst { it.absolutePath == skyFile.path }.coerceAtLeast(0)
                if (playlist.isNotEmpty()) {
                    AudioService.startPlaylist(context, playlist, idx)
                    mediaViewerState = Triple(playlist, idx, MediaType.AUDIO)
                }
            } else {
                val list = if (skyFile.isArchiveEntry) {
                    listOfNotNull(SkyFileSystem.extractEntryToCache(context, skyFile))
                } else {
                    sourcePane.files.filter {
                        if (type == MediaType.IMAGE) it.isImage else it.isVideo
                    }.map { File(it.path) }
                }
                val idx = list.indexOfFirst { it.absolutePath == skyFile.path }.coerceAtLeast(0)
                if (list.isNotEmpty()) {
                    mediaViewerState = Triple(list, idx, type)
                }
            }
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        Box(modifier = Modifier.weight(1f)) {
            Column(modifier = Modifier.fillMaxSize()) {
                if (isSplitView) {
                    FilePaneView(
                        label = "Panel A",
                        pane = paneA,
                        otherPane = paneB,
                        onInteract = { lastFocusedPane = paneA },
                        onCreateFolder = { showNewFolderDialogFor = paneA },
                        onAppPackageClick = { file -> packageActionTarget = file to paneA },
                        onRenameClick = { file -> renameTarget = file to paneA },
                        onDeleteRequest = { items -> deleteConfirmTarget = items to paneA },
                        onInfoClick = { file -> infoTarget = file },
                        onMediaClick = { file, type -> openMedia(file, paneA, type) },
                        modifier = Modifier.weight(1f)
                    )
                    HorizontalDivider(thickness = 2.dp, color = MaterialTheme.colorScheme.primaryContainer)
                    FilePaneView(
                        label = "Panel B",
                        pane = paneB,
                        otherPane = paneA,
                        onInteract = { lastFocusedPane = paneB },
                        onCreateFolder = { showNewFolderDialogFor = paneB },
                        onAppPackageClick = { file -> packageActionTarget = file to paneB },
                        onRenameClick = { file -> renameTarget = file to paneB },
                        onDeleteRequest = { items -> deleteConfirmTarget = items to paneB },
                        onInfoClick = { file -> infoTarget = file },
                        onMediaClick = { file, type -> openMedia(file, paneB, type) },
                        modifier = Modifier.weight(1f)
                    )
                } else {
                    TabRow(selectedTabIndex = pagerState.currentPage) {
                        Tab(
                            selected = pagerState.currentPage == 0,
                            onClick = { scope.launch { pagerState.animateScrollToPage(0) } },
                            text = { Text("Panel A") }
                        )
                        Tab(
                            selected = pagerState.currentPage == 1,
                            onClick = { scope.launch { pagerState.animateScrollToPage(1) } },
                            text = { Text("Panel B") }
                        )
                    }
                    HorizontalPager(state = pagerState, modifier = Modifier.weight(1f)) { page ->
                        if (page == 0) {
                            FilePaneView(
                                label = "Panel A",
                                pane = paneA,
                                otherPane = paneB,
                                onInteract = { lastFocusedPane = paneA },
                                onCreateFolder = { showNewFolderDialogFor = paneA },
                                onAppPackageClick = { file -> packageActionTarget = file to paneA },
                                onRenameClick = { file -> renameTarget = file to paneA },
                                onDeleteRequest = { items -> deleteConfirmTarget = items to paneA },
                                onInfoClick = { file -> infoTarget = file },
                                onMediaClick = { file, type -> openMedia(file, paneA, type) },
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            FilePaneView(
                                label = "Panel B",
                                pane = paneB,
                                otherPane = paneA,
                                onInteract = { lastFocusedPane = paneB },
                                onCreateFolder = { showNewFolderDialogFor = paneB },
                                onAppPackageClick = { file -> packageActionTarget = file to paneB },
                                onRenameClick = { file -> renameTarget = file to paneB },
                                onDeleteRequest = { items -> deleteConfirmTarget = items to paneB },
                                onInfoClick = { file -> infoTarget = file },
                                onMediaClick = { file, type -> openMedia(file, paneB, type) },
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                }
            }
        }

        // Mini-reproductor flotante cuando suena audio en segundo plano
        if (AudioPlayerState.isActive && AudioPlayerState.currentFile != null) {
            Surface(
                tonalElevation = 8.dp,
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        mediaViewerState = Triple(
                            AudioPlayerState.playlist,
                            AudioPlayerState.currentIndex,
                            MediaType.AUDIO
                        )
                    }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.MusicNote, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = AudioPlayerState.currentFile?.name ?: "",
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = { AudioService.sendAction(context, AudioService.ACTION_PLAY_PAUSE) }) {
                        Icon(
                            if (AudioPlayerState.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = "Play/Pausa"
                        )
                    }
                    IconButton(onClick = { AudioService.sendAction(context, AudioService.ACTION_STOP) }) {
                        Icon(Icons.Default.Close, contentDescription = "Detener")
                    }
                }
            }
        }
    }

    // Visor Multimedia
    mediaViewerState?.let { (files, idx, type) ->
        MediaViewerDialog(
            files = files,
            initialIndex = idx,
            mediaType = type,
            onDismiss = { mediaViewerState = null }
        )
    }

    // Diálogo Confirmación de Borrado
    deleteConfirmTarget?.let { (items, targetPane) ->
        AlertDialog(
            onDismissRequest = { deleteConfirmTarget = null },
            icon = { Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("¿Eliminar ${items.size} elemento(s)?") },
            text = {
                val preview = if (items.size == 1) items.first().name else "${items.first().name} y ${items.size - 1} más"
                Text("Esta acción no se puede deshacer.\n\n$preview")
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        scope.launch {
                            SkyFileSystem.deleteItems(context, items)
                            targetPane.selectedPaths = emptySet()
                            targetPane.refresh()
                        }
                        deleteConfirmTarget = null
                    }
                ) { Text("Eliminar") }
            },
            dismissButton = {
                TextButton(onClick = { deleteConfirmTarget = null }) { Text("Cancelar") }
            }
        )
    }

    // Diálogo Instalar o Inspeccionar
    packageActionTarget?.let { (file, targetPane) ->
        AlertDialog(
            onDismissRequest = { packageActionTarget = null },
            icon = { Icon(Icons.Default.Android, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
            title = { Text(file.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = { Text("¿Qué deseas hacer con este paquete de aplicación?") },
            confirmButton = {
                Button(onClick = {
                    packageActionTarget = null
                    scope.launch { SkyFileSystem.installPackage(context, file) }
                }) { Text("Instalar") }
            },
            dismissButton = {
                OutlinedButton(onClick = {
                    targetPane.archivePath = file.path
                    targetPane.internalPrefix = ""
                    targetPane.refresh()
                    packageActionTarget = null
                }) { Text("Inspeccionar") }
            }
        )
    }

    // Diálogo Renombrar
    renameTarget?.let { (file, targetPane) ->
        var newName by remember { mutableStateOf(file.name) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Renombrar") },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text("Nuevo nombre") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    if (newName.isNotBlank() && newName != file.name) {
                        scope.launch {
                            SkyFileSystem.renameItem(context, file, newName)
                            targetPane.selectedPaths = emptySet()
                            targetPane.refresh()
                        }
                    }
                    renameTarget = null
                }) { Text("Guardar") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("Cancelar") }
            }
        )
    }

    // Diálogo Propiedades
    infoTarget?.let { file ->
        var sha256 by remember { mutableStateOf("Calculando...") }
        LaunchedEffect(file.path) {
            sha256 = if (!file.isDirectory && !file.isArchiveEntry) {
                SkyFileSystem.calculateSha256(file.path)
            } else {
                "N/A"
            }
        }
        AlertDialog(
            onDismissRequest = { infoTarget = null },
            title = { Text("Propiedades", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Nombre: ${file.name}", style = MaterialTheme.typography.bodyMedium)
                    Text("Ruta: ${file.path}", style = MaterialTheme.typography.bodySmall)
                    if (!file.isDirectory) {
                        Text("Tamaño: ${SkyFileSystem.formatSize(file.size)} (${file.size} bytes)", style = MaterialTheme.typography.bodySmall)
                        Text("SHA-256:\n$sha256", style = MaterialTheme.typography.labelSmall)
                    }
                }
            },
            confirmButton = {
                Button(onClick = { infoTarget = null }) { Text("Cerrar") }
            }
        )
    }

    // Diálogo Nueva Carpeta
    showNewFolderDialogFor?.let { targetPane ->
        var folderName by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showNewFolderDialogFor = null },
            title = { Text("Nueva Carpeta") },
            text = {
                OutlinedTextField(
                    value = folderName,
                    onValueChange = { folderName = it },
                    label = { Text("Nombre") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    if (folderName.isNotBlank()) {
                        scope.launch {
                            SkyFileSystem.createFolder(targetPane.currentPath, folderName)
                            targetPane.refresh()
                        }
                    }
                    showNewFolderDialogFor = null
                }) { Text("Crear") }
            },
            dismissButton = {
                TextButton(onClick = { showNewFolderDialogFor = null }) { Text("Cancelar") }
            }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FilePaneView(
    label: String,
    pane: PaneState,
    otherPane: PaneState,
    onInteract: () -> Unit,
    onCreateFolder: () -> Unit,
    onAppPackageClick: (SkyFile) -> Unit,
    onRenameClick: (SkyFile) -> Unit,
    onDeleteRequest: (List<SkyFile>) -> Unit,
    onInfoClick: (SkyFile) -> Unit,
    onMediaClick: (SkyFile, MediaType) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    LaunchedEffect(pane.currentPath, pane.archivePath, pane.internalPrefix, pane.refreshTrigger) {
        pane.files = SkyFileSystem.listFiles(pane.currentPath, pane.archivePath, pane.internalPrefix)
    }

    val selectedItems = remember(pane.files, pane.selectedPaths) {
        pane.files.filter { it.path in pane.selectedPaths }
    }

    Scaffold(
        modifier = modifier,
        floatingActionButton = {
            if (pane.archivePath == null && selectedItems.isEmpty()) {
                SmallFloatingActionButton(onClick = {
                    onInteract()
                    onCreateFolder()
                }) {
                    Icon(Icons.Default.CreateNewFolder, contentDescription = "Nueva carpeta")
                }
            }
        },
        bottomBar = {
            if (selectedItems.isNotEmpty()) {
                Surface(tonalElevation = 6.dp) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp, horizontal = 4.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        BottomActionItem(
                            icon = Icons.Default.ContentCopy,
                            label = "Copiar",
                            enabled = otherPane.archivePath == null
                        ) {
                            scope.launch {
                                SkyFileSystem.copyOrMove(context, selectedItems, otherPane.currentPath, move = false)
                                pane.selectedPaths = emptySet()
                                otherPane.refresh()
                            }
                        }
                        BottomActionItem(
                            icon = Icons.Default.DriveFileMove,
                            label = "Mover",
                            enabled = otherPane.archivePath == null && pane.archivePath == null
                        ) {
                            scope.launch {
                                SkyFileSystem.copyOrMove(context, selectedItems, otherPane.currentPath, move = true)
                                pane.selectedPaths = emptySet()
                                pane.refresh()
                                otherPane.refresh()
                            }
                        }
                        if (selectedItems.size == 1 && pane.archivePath == null) {
                            BottomActionItem(
                                icon = Icons.Default.Edit,
                                label = "Renombrar",
                                enabled = true
                            ) {
                                onRenameClick(selectedItems.first())
                            }
                        }
                        if (selectedItems.size == 1) {
                            BottomActionItem(
                                icon = Icons.Default.Info,
                                label = "Info",
                                enabled = true
                            ) {
                                onInfoClick(selectedItems.first())
                            }
                        }
                        BottomActionItem(
                            icon = Icons.Default.Delete,
                            label = "Borrar",
                            enabled = pane.archivePath == null
                        ) {
                            onDeleteRequest(selectedItems)
                        }
                        IconButton(onClick = { pane.selectedPaths = emptySet() }) {
                            Icon(Icons.Default.Close, contentDescription = "Deseleccionar")
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        Column(modifier = Modifier.padding(innerPadding).fillMaxSize()) {
            Surface(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = { onInteract(); pane.navigateUp() }, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Atrás", modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = {
                        onInteract()
                        pane.archivePath = null
                        pane.internalPrefix = ""
                        pane.currentPath = SkyFileSystem.rootStoragePath
                        pane.selectedPaths = emptySet()
                        pane.refresh()
                    }, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Default.Home, contentDescription = "Inicio", modifier = Modifier.size(18.dp))
                    }
                    val displayPath = if (pane.archivePath != null) {
                        "${File(pane.archivePath!!).name}/${pane.internalPrefix}"
                    } else {
                        pane.currentPath.replace(SkyFileSystem.rootStoragePath, "Interno")
                    }
                    Text(
                        text = "$label: $displayPath",
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(horizontal = 6.dp)
                    )
                    IconButton(onClick = { onInteract(); pane.refresh() }, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Default.Refresh, contentDescription = "Recargar", modifier = Modifier.size(18.dp))
                    }
                }
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(vertical = 4.dp, horizontal = 8.dp)
            ) {
                items(pane.files, key = { it.path }) { file ->
                    val isSelected = file.path in pane.selectedPaths
                    val isApk = !file.isDirectory && !file.isArchiveEntry && file.name.endsWith(".apk", true)
                    val apkIcon by produceState<ImageBitmap?>(initialValue = null, key1 = file.path) {
                        if (isApk) value = SkyFileSystem.getApkIcon(context, file.path)
                    }

                    val fallbackIcon = when {
                        file.isDirectory -> Icons.Default.Folder
                        file.isAppPackage -> Icons.Default.Android
                        file.isArchiveContainer -> Icons.Default.FolderZip
                        file.isImage -> Icons.Default.Image
                        file.isAudio -> Icons.Default.AudioFile
                        file.isVideo -> Icons.Default.VideoFile
                        else -> Icons.Default.InsertDriveFile
                    }

                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp)
                            .combinedClickable(
                                onClick = {
                                    onInteract()
                                    if (pane.selectedPaths.isNotEmpty()) {
                                        pane.selectedPaths = if (isSelected) pane.selectedPaths - file.path else pane.selectedPaths + file.path
                                    } else if (file.isDirectory) {
                                        if (file.isArchiveEntry) {
                                            pane.internalPrefix = file.internalPath
                                        } else {
                                            pane.currentPath = file.path
                                        }
                                        pane.refresh()
                                    } else if (file.isAppPackage) {
                                        onAppPackageClick(file)
                                    } else if (file.isArchiveContainer) {
                                        pane.archivePath = file.path
                                        pane.internalPrefix = ""
                                        pane.refresh()
                                    } else if (file.isImage) {
                                        onMediaClick(file, MediaType.IMAGE)
                                    } else if (file.isAudio) {
                                        onMediaClick(file, MediaType.AUDIO)
                                    } else if (file.isVideo) {
                                        onMediaClick(file, MediaType.VIDEO)
                                    }
                                },
                                onLongClick = {
                                    onInteract()
                                    pane.selectedPaths = if (isSelected) pane.selectedPaths - file.path else pane.selectedPaths + file.path
                                }
                            ),
                        colors = CardDefaults.cardColors(
                            containerColor = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
                        ),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (apkIcon != null) {
                                Image(
                                    bitmap = apkIcon!!,
                                    contentDescription = null,
                                    modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp))
                                )
                            } else {
                                Icon(
                                    fallbackIcon,
                                    contentDescription = null,
                                    modifier = Modifier.size(28.dp),
                                    tint = if (file.isDirectory) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(file.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (!file.isDirectory) {
                                    Text(SkyFileSystem.formatSize(file.size), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            if (pane.selectedPaths.isNotEmpty()) {
                                Icon(
                                    if (isSelected) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BottomActionItem(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val alpha = if (enabled) 1f else 0.38f
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(icon, contentDescription = label, modifier = Modifier.size(20.dp), tint = LocalContentColor.current.copy(alpha = alpha))
        Text(label, style = MaterialTheme.typography.labelSmall, color = LocalContentColor.current.copy(alpha = alpha))
    }
}