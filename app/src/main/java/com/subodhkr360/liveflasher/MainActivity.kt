package com.subodhkr360.liveflasher

import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.util.Locale

data class PartitionEntry(
    val name: String,
    val sizeBytes: Long
) {
    val label: String
        get() = String.format(Locale.US, "%s  (%.1f MB)", name, sizeBytes / (1024.0 * 1024.0))
}

data class ColorOsPalette(
    val bgMain: Color,
    val bgCard: Color,
    val bgSecondary: Color,
    val border: Color,
    val accent: Color,
    val green: Color,
    val red: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color
)

@Composable
fun colorOsPalette(dark: Boolean = isSystemInDarkTheme()): ColorOsPalette {
    return if (dark) {
        ColorOsPalette(
            bgMain = Color(0xFF000000),
            bgCard = Color(0xFF1C1C1E),
            bgSecondary = Color(0xFF2C2C2E),
            border = Color(0xFF262628),
            accent = Color(0xFF0084FF),
            green = Color(0xFF34C759),
            red = Color(0xFFFF453A),
            textPrimary = Color(0xFFFFFFFF),
            textSecondary = Color(0xFF8E8E93),
            textTertiary = Color(0xFF636366)
        )
    } else {
        ColorOsPalette(
            bgMain = Color(0xFFF1F2F6),
            bgCard = Color(0xFFFFFFFF),
            bgSecondary = Color(0xFFF5F6F9),
            border = Color(0xFFE5E6EB),
            accent = Color(0xFF0084FF),
            green = Color(0xFF34C759),
            red = Color(0xFFFF453A),
            textPrimary = Color(0xFF111111),
            textSecondary = Color(0xFF757575),
            textTertiary = Color(0xFF9E9E9E)
        )
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val palette = colorOsPalette()
            MaterialTheme(
                colorScheme = if (isSystemInDarkTheme()) {
                    darkColorScheme(
                        primary = palette.accent,
                        background = palette.bgMain,
                        surface = palette.bgCard
                    )
                } else {
                    lightColorScheme(
                        primary = palette.accent,
                        background = palette.bgMain,
                        surface = palette.bgCard
                    )
                }
            ) {
                LiveFlasherScreen(activity = this, palette = palette)
            }
        }
    }

    fun runRootHelper(vararg args: String): Process {
        val apkPath = applicationInfo.sourceDir
        val sb = StringBuilder()
        sb.append("CLASSPATH='").append(apkPath.replace("'", "'\\''"))
            .append("' /system/bin/app_process /system/bin com.subodhkr360.liveflasher.RootFlasher")
        for (a in args) {
            sb.append(" '").append(a.replace("'", "'\\''")).append("'")
        }
        return ProcessBuilder("su", "-c", sb.toString()).redirectErrorStream(true).start()
    }

    fun getDisplayName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0)
            }
        } catch (_: Exception) {}
        return uri.lastPathSegment ?: "image.img"
    }

    fun tryResolveDirectPath(uri: Uri): String? {
        if ("file".equals(uri.scheme, ignoreCase = true)) return uri.path
        if ("com.android.externalstorage.documents" == uri.authority) {
            val docId = DocumentsContract.getDocumentId(uri)
            val split = docId.split(":")
            if (split.size >= 2 && "primary".equals(split[0], ignoreCase = true)) {
                val f = File(Environment.getExternalStorageDirectory(), split[1])
                if (f.exists() && f.canRead()) return f.absolutePath
            }
        }
        return null
    }
}

@Composable
fun LiveFlasherScreen(activity: MainActivity, palette: ColorOsPalette) {
    val scope = rememberCoroutineScope()
    val logs = remember { mutableStateListOf<String>() }
    val partitions = remember { mutableStateListOf<PartitionEntry>() }

    var activeTab by remember { mutableIntStateOf(0) } // 0 = Flash, 1 = Backup
    var slotBadge by remember { mutableStateOf("...") }
    var superStats by remember { mutableStateOf("Scanning super partition...") }
    var superSizeBytes by remember { mutableLongStateOf(0L) }
    var busy by remember { mutableStateOf(false) }
    var progressPct by remember { mutableIntStateOf(0) }
    var progressLabel by remember { mutableStateOf("Ready") }
    var canReboot by remember { mutableStateOf(false) }

    var selectedImgPath by remember { mutableStateOf<String?>(null) }
    var selectedImgDisplay by remember { mutableStateOf("No image selected") }
    var isStagedCopy by remember { mutableStateOf(false) }
    var selectedFlashIdx by remember { mutableIntStateOf(0) }
    var selectedBackupIdx by remember { mutableIntStateOf(0) }

    var showFlashConfirm by remember { mutableStateOf(false) }
    var showBackupPartConfirm by remember { mutableStateOf(false) }
    var showBackupSuperConfirm by remember { mutableStateOf(false) }
    var showRebootConfirm by remember { mutableStateOf(false) }

    val backupDir = remember {
        File(Environment.getExternalStorageDirectory(), "LiveFlasher_Backups").absolutePath
    }
    var storageFreeGb by remember {
        mutableDoubleStateOf(Environment.getExternalStorageDirectory().usableSpace / (1024.0 * 1024.0 * 1024.0))
    }

    fun addLog(msg: String) {
        logs.add(msg)
        if (logs.size > 300) logs.removeAt(0)
    }

    fun autoMatchPartition(path: String?) {
        if (path == null || partitions.isEmpty()) return
        var base = File(path).name.lowercase(Locale.US)
        if (base.endsWith(".img")) base = base.dropLast(4)
        val idx = partitions.indexOfFirst {
            val p = it.name.lowercase(Locale.US)
            p == base || p == "${base}_a" || p == "${base}_b"
        }
        if (idx >= 0) selectedFlashIdx = idx
    }

    fun refreshSuperInfo() {
        if (busy) return
        busy = true
        progressLabel = "Scanning..."
        scope.launch {
            try {
                var slotMode = "A/B"
                var activeSlot = ""
                var superSize = 0L
                var totalFree = 0L
                val newParts = mutableListOf<PartitionEntry>()

                val rc = withContext(Dispatchers.IO) {
                    val p = activity.runRootHelper("info")
                    BufferedReader(InputStreamReader(p.inputStream)).use { br ->
                        var line: String?
                        while (br.readLine().also { line = it } != null) {
                            val l = line!!
                            when {
                                l.startsWith("SLOT_MODE=") -> slotMode = l.substring(10)
                                l.startsWith("ACTIVE_SLOT=") -> activeSlot = l.substring(12)
                                l.startsWith("SUPER_SIZE=") -> superSize = l.substring(11).toLongOrNull() ?: 0L
                                l.startsWith("TOTAL_FREE_BYTES=") -> totalFree = l.substring(17).toLongOrNull() ?: 0L
                                l.startsWith("PART|") -> {
                                    val cols = l.split("|")
                                    if (cols.size >= 6) {
                                        newParts.add(PartitionEntry(cols[1], cols[5].toLongOrNull() ?: 0L))
                                    }
                                }
                                l.startsWith("ERROR|") -> withContext(Dispatchers.Main) { addLog("[ERR] ${l.substring(6)}") }
                            }
                        }
                    }
                    p.waitFor()
                }

                superSizeBytes = superSize
                storageFreeGb = Environment.getExternalStorageDirectory().usableSpace / (1024.0 * 1024.0 * 1024.0)
                if (rc == 0 && newParts.isNotEmpty()) {
                    partitions.clear()
                    partitions.addAll(newParts)
                    if (selectedFlashIdx >= partitions.size) selectedFlashIdx = 0
                    if (selectedBackupIdx >= partitions.size) selectedBackupIdx = 0
                    slotBadge = if (slotMode == "A-Only") "A-Only" else "A/B ($activeSlot)"
                    superStats = String.format(
                        Locale.US,
                        "Super: %.2f GB  •  Free: %.2f GB  •  %d partitions",
                        superSize / (1024.0 * 1024.0 * 1024.0),
                        totalFree / (1024.0 * 1024.0 * 1024.0),
                        newParts.size
                    )
                    progressLabel = "Ready"
                    autoMatchPartition(selectedImgPath)
                } else {
                    slotBadge = "No Root"
                    superStats = "Failed to query super (grant KernelSU/root)"
                    progressLabel = "Error"
                }
            } catch (e: Exception) {
                addLog("[ERR] ${e.message}")
            } finally {
                busy = false
            }
        }
    }

    fun runRootTask(vararg args: String) {
        if (busy) return
        val isFlash = args.isNotEmpty() && args[0] == "flash"
        busy = true
        if (isFlash) canReboot = false
        logs.clear()
        progressPct = 0
        progressLabel = "Starting..."

        scope.launch {
            var success = false
            try {
                val rc = withContext(Dispatchers.IO) {
                    val p = activity.runRootHelper(*args)
                    BufferedReader(InputStreamReader(p.inputStream)).use { br ->
                        var line: String?
                        while (br.readLine().also { line = it } != null) {
                            val l = line!!
                            withContext(Dispatchers.Main) {
                                when {
                                    l.startsWith("PROGRESS|") -> {
                                        val cols = l.split("|")
                                        if (cols.size >= 3) {
                                            progressLabel = "${cols[1]} ${cols[2]}%"
                                            progressPct = cols[2].toIntOrNull() ?: 0
                                        }
                                    }
                                    l.startsWith("LOG|") -> addLog(l.substring(4))
                                    l.startsWith("DONE|") -> {
                                        addLog("[OK] ${l.substring(5)}")
                                        success = true
                                    }
                                    l.startsWith("ERROR|") -> addLog("[ERROR] ${l.substring(6)}")
                                    else -> addLog(l)
                                }
                            }
                        }
                    }
                    p.waitFor()
                }
                if (rc != 0) success = false
            } catch (e: Exception) {
                addLog("[EXCEPTION] ${e.message}")
            } finally {
                if (isFlash && isStagedCopy && selectedImgPath != null) {
                    File(selectedImgPath!!).delete()
                    isStagedCopy = false
                }
                if (isFlash && success) canReboot = true
                progressPct = if (success) 100 else 0
                progressLabel = if (success) "Completed" else "Failed"
                busy = false
                refreshSuperInfo()
            }
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val name = activity.getDisplayName(uri)
        val direct = activity.tryResolveDirectPath(uri)
        if (direct != null) {
            val f = File(direct)
            selectedImgPath = direct
            isStagedCopy = false
            selectedImgDisplay = String.format(Locale.US, "%s  (%.1f MB)\n%s", name, f.length() / (1024.0 * 1024.0), direct)
            autoMatchPartition(direct)
        } else {
            busy = true
            selectedImgDisplay = "Staging $name..."
            progressLabel = "Staging..."
            scope.launch {
                try {
                    val staged = File(activity.filesDir, "staged_flash.img")
                    withContext(Dispatchers.IO) {
                        activity.contentResolver.openInputStream(uri)?.use { input ->
                            FileOutputStream(staged).use { out ->
                                val buf = ByteArray(4 * 1024 * 1024)
                                var n: Int
                                while (input.read(buf).also { n = it } > 0) {
                                    out.write(buf, 0, n)
                                }
                                out.fd.sync()
                            }
                        } ?: throw RuntimeException("Cannot open URI stream")
                    }
                    selectedImgPath = staged.absolutePath
                    isStagedCopy = true
                    selectedImgDisplay = String.format(Locale.US, "%s  (%.1f MB) [staged]", name, staged.length() / (1024.0 * 1024.0))
                    progressLabel = "Ready"
                    autoMatchPartition(selectedImgPath)
                } catch (e: Exception) {
                    addLog("[ERR] Staging failed: ${e.message}")
                } finally {
                    busy = false
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        refreshSuperInfo()
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = palette.bgMain
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            // Top Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Live LP Flasher",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.textPrimary
                    )
                    Text(
                        text = superStats,
                        fontSize = 12.sp,
                        color = palette.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(8.dp))
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = palette.bgCard,
                    border = BorderStroke(1.dp, palette.border)
                ) {
                    Text(
                        text = slotBadge,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.accent,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(
                    onClick = { refreshSuperInfo() },
                    enabled = !busy,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, palette.border),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = palette.bgSecondary,
                        contentColor = palette.textPrimary
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Text("Sync", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            Spacer(Modifier.height(12.dp))

            BoxWithConstraints(modifier = Modifier.weight(1f)) {
                val isTablet = maxWidth >= 600.dp

                val tabsAndControls: @Composable () -> Unit = {
                    Column {
                        // ColorOS Pill Tabs
                        Row(modifier = Modifier.fillMaxWidth()) {
                            PillTabButton(
                                text = "Flash Partition",
                                selected = activeTab == 0,
                                palette = palette,
                                modifier = Modifier.weight(1f),
                                onClick = { if (!busy) activeTab = 0 }
                            )
                            Spacer(Modifier.width(10.dp))
                            PillTabButton(
                                text = "Backup",
                                selected = activeTab == 1,
                                palette = palette,
                                modifier = Modifier.weight(1f),
                                onClick = { if (!busy) activeTab = 1 }
                            )
                        }

                        Spacer(Modifier.height(12.dp))

                        if (activeTab == 0) {
                            ColorOsCard(palette = palette) {
                                SectionLabel("IMAGE SOURCE", palette)
                                Spacer(Modifier.height(8.dp))
                                Button(
                                    onClick = { filePicker.launch(arrayOf("*/*")) },
                                    enabled = !busy,
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = palette.bgSecondary,
                                        contentColor = palette.textPrimary
                                    ),
                                    modifier = Modifier.fillMaxWidth().height(46.dp)
                                ) {
                                    Text("Choose .img from File Manager", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                }
                                Spacer(Modifier.height(8.dp))
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = palette.bgSecondary,
                                    border = BorderStroke(1.dp, palette.border),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = selectedImgDisplay,
                                        fontSize = 12.sp,
                                        color = palette.accent,
                                        modifier = Modifier.padding(12.dp)
                                    )
                                }

                                Spacer(Modifier.height(14.dp))
                                SectionLabel("TARGET LOGICAL PARTITION", palette)
                                Spacer(Modifier.height(6.dp))
                                PartitionDropdown(
                                    partitions = partitions,
                                    selectedIdx = selectedFlashIdx,
                                    enabled = !busy,
                                    palette = palette,
                                    onSelect = { selectedFlashIdx = it }
                                )

                                Spacer(Modifier.height(14.dp))
                                Row(modifier = Modifier.fillMaxWidth()) {
                                    Button(
                                        onClick = { showFlashConfirm = true },
                                        enabled = !busy && selectedImgPath != null && partitions.isNotEmpty(),
                                        shape = RoundedCornerShape(12.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = palette.accent,
                                            contentColor = Color.White
                                        ),
                                        modifier = Modifier.weight(1f).height(46.dp)
                                    ) {
                                        Text("Flash Live", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Button(
                                        onClick = { showRebootConfirm = true },
                                        enabled = canReboot && !busy,
                                        shape = RoundedCornerShape(12.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = palette.red,
                                            contentColor = Color.White
                                        ),
                                        modifier = Modifier.height(46.dp)
                                    ) {
                                        Text("Reboot", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        } else {
                            ColorOsCard(palette = palette) {
                                SectionLabel("BACKUP DESTINATION", palette)
                                Spacer(Modifier.height(6.dp))
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = palette.bgSecondary,
                                    border = BorderStroke(1.dp, palette.border),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = String.format(Locale.US, "%s\nStorage free: %.2f GB", backupDir, storageFreeGb),
                                        fontSize = 12.sp,
                                        color = palette.textSecondary,
                                        modifier = Modifier.padding(12.dp)
                                    )
                                }

                                Spacer(Modifier.height(14.dp))
                                SectionLabel("SELECT LOGICAL PARTITION", palette)
                                Spacer(Modifier.height(6.dp))
                                PartitionDropdown(
                                    partitions = partitions,
                                    selectedIdx = selectedBackupIdx,
                                    enabled = !busy,
                                    palette = palette,
                                    onSelect = { selectedBackupIdx = it }
                                )

                                Spacer(Modifier.height(14.dp))
                                Button(
                                    onClick = { showBackupPartConfirm = true },
                                    enabled = !busy && partitions.isNotEmpty(),
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = palette.accent,
                                        contentColor = Color.White
                                    ),
                                    modifier = Modifier.fillMaxWidth().height(46.dp)
                                ) {
                                    Text("Backup Logical Partition (.img)", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                                }
                                Spacer(Modifier.height(8.dp))
                                OutlinedButton(
                                    onClick = { showBackupSuperConfirm = true },
                                    enabled = !busy && superSizeBytes > 0L,
                                    shape = RoundedCornerShape(12.dp),
                                    border = BorderStroke(1.dp, palette.border),
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        containerColor = palette.bgSecondary,
                                        contentColor = palette.textPrimary
                                    ),
                                    modifier = Modifier.fillMaxWidth().height(44.dp)
                                ) {
                                    Text("Backup Full super.img", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }

                val consoleCard: @Composable (Modifier) -> Unit = { mod ->
                    ColorOsCard(palette = palette, modifier = mod) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            SectionLabel("OPERATION LOG", palette, modifier = Modifier.weight(1f))
                            Text(
                                text = progressLabel,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = palette.accent
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = { progressPct / 100f },
                            color = palette.accent,
                            trackColor = palette.bgSecondary,
                            modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(4.dp))
                        )
                        Spacer(Modifier.height(10.dp))
                        val listState = rememberLazyListState()
                        LaunchedEffect(logs.size) {
                            if (logs.isNotEmpty()) listState.animateScrollToItem(logs.size - 1)
                        }
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = palette.bgSecondary,
                            border = BorderStroke(1.dp, palette.border),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            LazyColumn(
                                state = listState,
                                contentPadding = PaddingValues(10.dp),
                                modifier = Modifier.fillMaxSize()
                            ) {
                                items(logs) { line ->
                                    Text(
                                        text = line,
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = palette.textSecondary
                                    )
                                }
                            }
                        }
                    }
                }

                if (isTablet) {
                    Row(modifier = Modifier.fillMaxSize()) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .verticalScroll(rememberScrollState())
                        ) {
                            tabsAndControls()
                        }
                        Spacer(Modifier.width(14.dp))
                        consoleCard(Modifier.weight(1f).fillMaxHeight())
                    }
                } else {
                    Column(modifier = Modifier.fillMaxSize()) {
                        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                            tabsAndControls()
                        }
                        Spacer(Modifier.height(12.dp))
                        consoleCard(Modifier.fillMaxWidth().weight(1f))
                    }
                }
            }
        }
    }

    if (showFlashConfirm && selectedImgPath != null && selectedFlashIdx in partitions.indices) {
        val part = partitions[selectedFlashIdx]
        val img = File(selectedImgPath!!)
        AlertDialog(
            onDismissRequest = { showFlashConfirm = false },
            containerColor = palette.bgCard,
            title = { Text("Confirm Live Flash", color = palette.textPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    String.format(
                        Locale.US,
                        "Target: %s\nImage: %s (%.1f MB)\n\nWrites only to unmounted free sectors in super, verifies SHA-256 readback, then updates LP metadata.",
                        part.name, img.name, img.length() / (1024.0 * 1024.0)
                    ),
                    color = palette.textSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showFlashConfirm = false
                        runRootTask("flash", part.name, selectedImgPath!!, backupDir)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.White),
                    shape = RoundedCornerShape(10.dp)
                ) { Text("Flash") }
            },
            dismissButton = {
                TextButton(onClick = { showFlashConfirm = false }) { Text("Cancel", color = palette.textSecondary) }
            }
        )
    }

    if (showBackupPartConfirm && selectedBackupIdx in partitions.indices) {
        val part = partitions[selectedBackupIdx]
        AlertDialog(
            onDismissRequest = { showBackupPartConfirm = false },
            containerColor = palette.bgCard,
            title = { Text("Backup Logical Partition", color = palette.textPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    String.format(Locale.US, "Backup %s (%.1f MB) to:\n%s", part.name, part.sizeBytes / (1024.0 * 1024.0), backupDir),
                    color = palette.textSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showBackupPartConfirm = false
                        runRootTask("backup-part", part.name, backupDir)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.White),
                    shape = RoundedCornerShape(10.dp)
                ) { Text("Backup") }
            },
            dismissButton = {
                TextButton(onClick = { showBackupPartConfirm = false }) { Text("Cancel", color = palette.textSecondary) }
            }
        )
    }

    if (showBackupSuperConfirm) {
        AlertDialog(
            onDismissRequest = { showBackupSuperConfirm = false },
            containerColor = palette.bgCard,
            title = { Text("Backup Full super.img", color = palette.textPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    String.format(Locale.US, "Dump full super.img (%.2f GB) to:\n%s", superSizeBytes / (1024.0 * 1024.0 * 1024.0), backupDir),
                    color = palette.textSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showBackupSuperConfirm = false
                        runRootTask("backup-super", backupDir)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.White),
                    shape = RoundedCornerShape(10.dp)
                ) { Text("Backup") }
            },
            dismissButton = {
                TextButton(onClick = { showBackupSuperConfirm = false }) { Text("Cancel", color = palette.textSecondary) }
            }
        )
    }

    if (showRebootConfirm) {
        AlertDialog(
            onDismissRequest = { showRebootConfirm = false },
            containerColor = palette.bgCard,
            title = { Text("Reboot Device", color = palette.textPrimary, fontWeight = FontWeight.Bold) },
            text = { Text("Reboot now to mount the newly flashed partition?", color = palette.textSecondary) },
            confirmButton = {
                Button(
                    onClick = {
                        showRebootConfirm = false
                        ProcessBuilder("su", "-c", "svc power reboot").start()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = palette.red, contentColor = Color.White),
                    shape = RoundedCornerShape(10.dp)
                ) { Text("Reboot") }
            },
            dismissButton = {
                TextButton(onClick = { showRebootConfirm = false }) { Text("Later", color = palette.textSecondary) }
            }
        )
    }
}

@Composable
private fun PillTabButton(
    text: String,
    selected: Boolean,
    palette: ColorOsPalette,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val bg by animateColorAsState(if (selected) palette.accent else palette.bgCard, label = "tabBg")
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = bg,
        border = if (selected) null else BorderStroke(1.dp, palette.border),
        modifier = modifier.height(38.dp).clip(RoundedCornerShape(18.dp)).clickable(onClick = onClick)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = text,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = if (selected) Color.White else palette.textSecondary
            )
        }
    }
}

@Composable
private fun ColorOsCard(
    palette: ColorOsPalette,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = palette.bgCard,
        border = BorderStroke(1.dp, palette.border),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp), content = content)
    }
}

@Composable
private fun SectionLabel(text: String, palette: ColorOsPalette, modifier: Modifier = Modifier) {
    Text(
        text = text,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 0.8.sp,
        color = palette.textTertiary,
        modifier = modifier
    )
}

@Composable
private fun PartitionDropdown(
    partitions: List<PartitionEntry>,
    selectedIdx: Int,
    enabled: Boolean,
    palette: ColorOsPalette,
    onSelect: (Int) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val currentLabel = if (selectedIdx in partitions.indices) partitions[selectedIdx].label else "No partitions"
    Box(modifier = Modifier.fillMaxWidth()) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = palette.bgSecondary,
            border = BorderStroke(1.dp, palette.border),
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp)
                .clip(RoundedCornerShape(12.dp))
                .clickable(enabled = enabled && partitions.isNotEmpty()) { expanded = true }
        ) {
            Row(
                modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = currentLabel,
                    fontSize = 13.sp,
                    color = palette.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text("▼", fontSize = 11.sp, color = palette.textSecondary)
            }
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.background(palette.bgCard)
        ) {
            partitions.forEachIndexed { idx, entry ->
                DropdownMenuItem(
                    text = {
                        Text(
                            entry.label,
                            color = if (idx == selectedIdx) palette.accent else palette.textPrimary,
                            fontWeight = if (idx == selectedIdx) FontWeight.Bold else FontWeight.Normal,
                            fontSize = 13.sp
                        )
                    },
                    onClick = {
                        onSelect(idx)
                        expanded = false
                    }
                )
            }
        }
    }
}
