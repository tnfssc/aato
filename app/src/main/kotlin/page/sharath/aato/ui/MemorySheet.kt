package page.sharath.aato.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import page.sharath.aato.AatoApp
import page.sharath.aato.core.RoutineRule
import page.sharath.aato.core.RoutineStore
import page.sharath.aato.core.TriggerType
import page.sharath.aato.data.NotificationLedger
import page.sharath.aato.service.RoutineScheduler
import page.sharath.aato.ui.theme.AatoColors
import page.sharath.aato.ui.theme.AatoTypography
import page.sharath.aato.ui.theme.TABULAR_NUMS
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

private val BRAIN_TABS = listOf(
    "brain" to "Memory",
    "routines" to "Routines",
    "alerts" to "Alerts",
)

private val STARTER_SKILL_CARDS = listOf(
    Triple("expense-tracker.md", "Expense Tracker", "Log debits & math"),
    Triple("travel-bookings.md", "Travel Bookings", "Flights, PNRs & ETAs"),
    Triple("morning-brief.md", "Morning Brief", "5-bullet daily digest"),
)

private val ALERT_CATEGORIES = listOf(
    "all" to "All",
    "payments" to "Payments",
    "bookings" to "Bookings",
    "deliveries" to "Deliveries",
    "messages" to "Messages",
)

private val PAYMENTS_REGEX = Regex(
    "(debited|credited|spent|paid|payment|upi|card|bank|txn|transaction|₹|\\$|€|£|invoice|bill|wallet|gpay|paytm|phonepe|hdfc|icici|sbi|axis|amex|chase|stripe)",
    RegexOption.IGNORE_CASE,
)
private val BOOKINGS_REGEX = Regex(
    "(flight|pnr|boarding|gate|hotel|check-?in|booking|reservation|train|ticket|itinerary|airbnb|uber|ola|cab|airline|indigo|delta|united|emirates)",
    RegexOption.IGNORE_CASE,
)
private val DELIVERIES_REGEX = Regex(
    "(delivery|delivering|delivered|shipped|out for delivery|arriving|package|parcel|order|courier|amazon|flipkart|swiggy|zomato|fedex|ups|dhl|bluedart|instamart|blinkit)",
    RegexOption.IGNORE_CASE,
)
private val MESSAGES_REGEX = Regex(
    "(whatsapp|telegram|signal|messenger|slack|discord|sms|message|replied|sent a|chat|dm|mail|gmail|outlook|teams)",
    RegexOption.IGNORE_CASE,
)

private fun normalizeBrainTab(raw: String): String = when (raw.lowercase(Locale.ROOT)) {
    "routines" -> "routines"
    "alerts" -> "alerts"
    else -> "brain"
}

private fun brainTabIndex(id: String): Int = when (id) {
    "brain" -> 0
    "routines" -> 1
    "alerts" -> 2
    else -> 0
}

/**
 * 3-Tab Personal Brain Hub inside the continuous Bone sheet:
 * - Memory: Browse values.md, App Skills, starter playbooks, and notes with rendered Markdown preview + editor.
 * - Routines: Proactive notification watchers & daily schedules wired to `RoutineStore` + `RoutineScheduler`.
 * - Alerts: Actionable, filterable Notification Ledger with 1-tap "Ask Aato ->" handoff.
 */
@Composable
fun MemorySheet(
    initialTab: String = "brain",
    canGoBack: Boolean = false,
    onBack: () -> Unit = {},
    onDismiss: () -> Unit,
    onAskAato: (String) -> Unit = {},
) {
    val ctx = LocalContext.current
    val view = LocalView.current
    val app = AatoApp.instance

    var tab by remember(initialTab) { mutableStateOf(normalizeBrainTab(initialTab)) }
    var statusMsg by remember { mutableStateOf("") }

    LaunchedEffect(statusMsg) {
        if (statusMsg.isNotBlank()) {
            delay(2600L)
            statusMsg = ""
        }
    }

    // --- Memory Tab State ---
    fun loadMemoryFiles(): List<String> = app.memory.listFiles(includeScratch = false)
        .filter { !it.startsWith("ledger/") && it != "routines.json" }
        .sortedWith(compareBy<String> { if (it == "values.md") 0 else 1 }.thenBy { it })

    var files by remember { mutableStateOf(loadMemoryFiles()) }
    var selectedFile by remember { mutableStateOf<String?>(null) }
    var savedText by remember { mutableStateOf("") }
    var editorText by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf(false) }
    val isDirty = selectedFile != null && editorText != savedText

    fun openFile(rel: String, startInEdit: Boolean = false) {
        val loaded = app.memory.readText(rel)
        selectedFile = rel
        savedText = loaded
        editorText = loaded
        editing = startInEdit
    }

    fun saveActiveFile() {
        val file = selectedFile ?: return
        app.memory.writeText(file, editorText)
        savedText = editorText
        files = loadMemoryFiles()
        statusMsg = "Saved"
        AatoHaptics.confirm(view)
    }

    // --- Routines Tab State ---
    var routines by remember { mutableStateOf(app.routines.list()) }
    fun syncRoutines() {
        routines = app.routines.list()
        RoutineScheduler.sync(ctx)
    }

    // --- ZIP Export Launcher ---
    val zipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        if (uri != null) {
            runCatching {
                ctx.contentResolver.openOutputStream(uri)?.use { out ->
                    val n = app.memory.exportZip(out)
                    statusMsg = "Exported $n files"
                    AatoHaptics.confirm(view)
                }
            }.onFailure {
                statusMsg = "Export failed"
                AatoHaptics.reject(view)
            }
        }
    }

    val alertTotalCount = remember(tab) { app.ledger.count() }
    val showHeaderSave = tab == "brain" && selectedFile != null && editing && isDirty

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .fillMaxHeight()
            .padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 10.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Bone Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (canGoBack) {
                AatoCircleIconButton(
                    onClick = onBack,
                    contentDescription = "Back",
                    modifier = Modifier.testTag("aato_brain_back"),
                ) {
                    ChevronIcon(direction = "left", color = AatoColors.Ink, size = 14.dp)
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Brain",
                    style = AatoTypography.titleLarge,
                    color = AatoColors.Ink,
                )
                val subtitle = when {
                    statusMsg.isNotBlank() -> statusMsg
                    tab == "brain" -> "${files.size} ${if (files.size == 1) "file" else "files"} · /memory"
                    tab == "routines" -> "${routines.count { it.enabled }} of ${routines.size} active"
                    else -> "$alertTotalCount logged alerts"
                }
                Text(
                    text = subtitle,
                    style = AatoTypography.bodySmall.copy(fontFeatureSettings = TABULAR_NUMS),
                    color = if (statusMsg.isNotBlank()) AatoColors.Emerald else AatoColors.SubInk,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            AatoCircleIconButton(
                onClick = { zipLauncher.launch("aato-memory.zip") },
                contentDescription = "Export memory zip",
                modifier = Modifier.testTag("aato_brain_export"),
            ) {
                ShareIcon(color = AatoColors.Ink, size = 15.dp)
            }
            if (showHeaderSave) {
                AatoCircleIconButton(
                    onClick = { saveActiveFile() },
                    background = AatoColors.Primary,
                    border = Color.Transparent,
                    contentDescription = "Save note",
                    modifier = Modifier.testTag("aato_brain_save"),
                ) {
                    CheckIcon(color = AatoColors.OnPrimary, size = 15.dp)
                }
            }
        }

        // Sliding 3-Tab Control
        AatoSegmentedControl(
            options = BRAIN_TABS,
            selectedId = tab,
            onSelect = { next ->
                if (tab == "brain" && isDirty) {
                    saveActiveFile()
                }
                tab = next
            },
            modifier = Modifier.testTag("aato_brain_tabs"),
        )

        // Directional AnimatedContent (no conflicting horizontal drag gesture)
        AnimatedContent(
            targetState = tab,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            transitionSpec = {
                val forward = brainTabIndex(targetState) >= brainTabIndex(initialState)
                val slideIn = slideInHorizontally(
                    animationSpec = tween(AatoMotion.PAGE_PUSH_MS, easing = AatoMotion.BoneEase),
                ) { width -> if (forward) width / 5 else -width / 5 }
                val slideOut = slideOutHorizontally(
                    animationSpec = tween(AatoMotion.PAGE_POP_MS, easing = AatoMotion.BoneEase),
                ) { width -> if (forward) -width / 5 else width / 5 }
                (slideIn + fadeIn(tween(AatoMotion.PAGE_PUSH_MS, easing = AatoMotion.BoneEase)))
                    .togetherWith(slideOut + fadeOut(tween(AatoMotion.FAST_MS)))
            },
            label = "brain_tab_content",
        ) { currentTab ->
            when (currentTab) {
                "brain" -> BrainMemoryTab(
                    files = files,
                    selectedFile = selectedFile,
                    editorText = editorText,
                    editing = editing,
                    isDirty = isDirty,
                    onOpenFile = { rel -> openFile(rel, startInEdit = false) },
                    onBackToBrowse = {
                        if (isDirty) saveActiveFile()
                        selectedFile = null
                        editing = false
                        files = loadMemoryFiles()
                    },
                    onToggleEditing = { editing = !editing },
                    onEditorTextChange = { editorText = it },
                    onSave = { saveActiveFile() },
                    onCreateNote = { rawName ->
                        val slug = rawName.trim().replace(Regex("[^a-zA-Z0-9._-]"), "-")
                        if (slug.isNotBlank()) {
                            val path = "notes/" + if (slug.endsWith(".md")) slug else "$slug.md"
                            app.memory.writeText(path, "# ${slug.removeSuffix(".md")}\n\n")
                            files = loadMemoryFiles()
                            openFile(path, startInEdit = true)
                            statusMsg = "Created $path"
                            AatoHaptics.confirm(view)
                        }
                    },
                    onDeleteFile = { rel ->
                        app.memory.delete(rel)
                        files = loadMemoryFiles()
                        selectedFile = null
                        editing = false
                        statusMsg = "Deleted note"
                        AatoHaptics.reject(view)
                    },
                    onInstallStarterSkill = { slug, label ->
                        val installedPath = "skills/$slug"
                        if (installedPath in files) {
                            openFile(installedPath, startInEdit = false)
                        } else if (app.memory.installStarterSkill(slug)) {
                            files = loadMemoryFiles()
                            statusMsg = "Installed $label"
                            AatoHaptics.confirm(view)
                        }
                    },
                    readPreviewLine = { rel -> extractFilePreview(app.memory.readText(rel)) },
                )

                "routines" -> BrainRoutinesTab(
                    routines = routines,
                    onToggleRule = { rule ->
                        app.routines.setEnabled(rule.id, !rule.enabled)
                        syncRoutines()
                    },
                    onRunNow = { rule ->
                        AatoHaptics.confirm(view)
                        onAskAato(rule.promptTemplate)
                        onDismiss()
                    },
                    onDeleteRule = { rule ->
                        AatoHaptics.reject(view)
                        app.routines.delete(rule.id)
                        syncRoutines()
                        statusMsg = "Removed ${rule.name}"
                    },
                    onCreateRule = { rule ->
                        AatoHaptics.confirm(view)
                        app.routines.upsert(rule)
                        syncRoutines()
                        statusMsg = "Saved ${rule.name}"
                    },
                )

                else -> BrainAlertsTab(
                    onAskAlert = { record ->
                        AatoHaptics.confirm(view)
                        onAskAato("Handle or summarize this ${record.app} alert: \"${record.title} — ${record.text}\"")
                        onDismiss()
                    },
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Tab 1 — Memory & Skills (Browse Mode <-> Rendered Preview / Edit Mode)
// ---------------------------------------------------------------------------

@Composable
private fun BrainMemoryTab(
    files: List<String>,
    selectedFile: String?,
    editorText: String,
    editing: Boolean,
    isDirty: Boolean,
    onOpenFile: (String) -> Unit,
    onBackToBrowse: () -> Unit,
    onToggleEditing: () -> Unit,
    onEditorTextChange: (String) -> Unit,
    onSave: () -> Unit,
    onCreateNote: (String) -> Unit,
    onDeleteFile: (String) -> Unit,
    onInstallStarterSkill: (slug: String, label: String) -> Unit,
    readPreviewLine: (String) -> String,
) {
    val view = LocalView.current

    AnimatedContent(
        targetState = selectedFile != null,
        modifier = Modifier.fillMaxSize(),
        transitionSpec = {
            val enteringEditor = targetState
            val slideIn = slideInHorizontally(
                animationSpec = tween(AatoMotion.PAGE_PUSH_MS, easing = AatoMotion.BoneEase),
            ) { width -> if (enteringEditor) width / 4 else -width / 4 }
            val slideOut = slideOutHorizontally(
                animationSpec = tween(AatoMotion.PAGE_POP_MS, easing = AatoMotion.BoneEase),
            ) { width -> if (enteringEditor) -width / 4 else width / 4 }
            (slideIn + fadeIn(tween(AatoMotion.PAGE_PUSH_MS)))
                .togetherWith(slideOut + fadeOut(tween(AatoMotion.FAST_MS)))
        },
        label = "memory_browse_or_edit",
    ) { isReadingFile ->
        if (!isReadingFile) {
            MemoryBrowseContent(
                files = files,
                onOpenFile = onOpenFile,
                onCreateNote = onCreateNote,
                onInstallStarterSkill = onInstallStarterSkill,
                readPreviewLine = readPreviewLine,
            )
        } else {
            val file = selectedFile ?: "values.md"
            var confirmDelete by remember(file) { mutableStateOf(false) }

            LaunchedEffect(confirmDelete, file) {
                if (confirmDelete) {
                    delay(3000L)
                    confirmDelete = false
                }
            }

            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Top navigation & mode bar
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .boneSurface(
                                shape = CircleShape,
                                background = AatoColors.Surface,
                                border = AatoColors.SurfaceBorder,
                            )
                            .aatoPress(pressedScale = 0.94f, haptic = true, onClick = onBackToBrowse)
                            .padding(horizontal = 11.dp, vertical = 7.dp)
                            .testTag("aato_brain_all_notes"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        ChevronIcon(direction = "left", color = AatoColors.SubInk, size = 12.dp)
                        Text(
                            text = "All notes",
                            style = AatoTypography.labelMedium,
                            color = AatoColors.Ink,
                        )
                    }

                    Spacer(Modifier.weight(1f))

                    if (editing && isDirty) {
                        Box(
                            modifier = Modifier
                                .boneSurface(
                                    shape = CircleShape,
                                    background = AatoColors.Primary,
                                    border = Color.Transparent,
                                )
                                .aatoPress(pressedScale = 0.94f, haptic = true, onClick = onSave)
                                .padding(horizontal = 13.dp, vertical = 7.dp)
                                .testTag("aato_brain_inline_save"),
                        ) {
                            Text(
                                text = "Save",
                                style = AatoTypography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = AatoColors.OnPrimary,
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .boneSurface(
                                shape = CircleShape,
                                background = if (editing) AatoColors.SurfaceRaised else AatoColors.Surface,
                                border = AatoColors.SurfaceBorder,
                            )
                            .aatoPress(pressedScale = 0.94f, haptic = true, onClick = onToggleEditing)
                            .padding(horizontal = 13.dp, vertical = 7.dp)
                            .testTag("aato_brain_edit_toggle"),
                    ) {
                        Text(
                            text = if (editing) "Preview" else "Edit",
                            style = AatoTypography.labelMedium,
                            color = AatoColors.Ink,
                        )
                    }
                }

                // File path & safe 2-tap delete row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "/memory/$file",
                        style = AatoTypography.bodySmall.copy(
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                        ),
                        color = AatoColors.Muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (file != "values.md") {
                        Row(
                            modifier = Modifier
                                .boneSurface(
                                    shape = CircleShape,
                                    background = if (confirmDelete) AatoColors.DangerTint else Color.Transparent,
                                    border = if (confirmDelete) AatoColors.DangerStroke else Color.Transparent,
                                )
                                .aatoPress(pressedScale = 0.94f) {
                                    if (!confirmDelete) {
                                        AatoHaptics.tick(view)
                                        confirmDelete = true
                                    } else {
                                        confirmDelete = false
                                        onDeleteFile(file)
                                    }
                                }
                                .padding(horizontal = 9.dp, vertical = 4.dp)
                                .testTag("aato_brain_delete_file"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            TrashIcon(color = AatoColors.Danger, size = 12.dp)
                            Text(
                                text = if (confirmDelete) "Confirm delete" else "Delete",
                                style = AatoTypography.labelMedium.copy(
                                    fontSize = 11.5.sp,
                                    fontWeight = if (confirmDelete) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                color = AatoColors.Danger,
                            )
                        }
                    }
                }

                // Content surface: Rendered Markdown Preview (default) OR Monospace Editor
                if (!editing) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .boneSurface(
                                shape = RoundedCornerShape(18.dp),
                                background = AatoColors.Surface,
                                border = AatoColors.SurfaceBorder,
                            )
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp),
                    ) {
                        AatoMarkdown(
                            text = editorText.ifBlank { "_Empty file — tap Edit to write._" },
                            fontSize = 14.5.sp,
                            lineHeight = 22.sp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .boneSurface(
                                shape = RoundedCornerShape(18.dp),
                                background = AatoColors.Canvas,
                                border = AatoColors.SurfaceBorder,
                            )
                            .verticalScroll(rememberScrollState())
                            .padding(14.dp),
                    ) {
                        BasicTextField(
                            value = editorText,
                            onValueChange = onEditorTextChange,
                            textStyle = TextStyle(
                                color = AatoColors.Ink,
                                fontSize = 13.sp,
                                lineHeight = 20.sp,
                                fontFamily = FontFamily.Monospace,
                            ),
                            cursorBrush = SolidColor(AatoColors.Primary),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 260.dp)
                                .testTag("aato_brain_editor"),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MemoryBrowseContent(
    files: List<String>,
    onOpenFile: (String) -> Unit,
    onCreateNote: (String) -> Unit,
    onInstallStarterSkill: (slug: String, label: String) -> Unit,
    readPreviewLine: (String) -> String,
) {
    var creatingNote by remember { mutableStateOf(false) }
    var newNoteName by remember { mutableStateOf("") }
    val newNoteFocus = remember { FocusRequester() }

    LaunchedEffect(creatingNote) {
        if (creatingNote) {
            delay(80L)
            runCatching { newNoteFocus.requestFocus() }
        }
    }

    val hasValues = remember(files) { "values.md" in files }
    val skillFiles = remember(files) { files.filter { it.startsWith("skills/") } }
    val noteFiles = remember(files) { files.filter { it != "values.md" && !it.startsWith("skills/") } }

    fun submitNewNote() {
        val trimmed = newNoteName.trim()
        if (trimmed.isNotEmpty()) {
            onCreateNote(trimmed)
            newNoteName = ""
            creatingNote = false
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // + New Note bar + collapsible inline creator
        item(key = "new_note_bar") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "WORKSPACE",
                        style = AatoTypography.labelSmall,
                        color = AatoColors.Muted,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                    Row(
                        modifier = Modifier
                            .boneSurface(
                                shape = CircleShape,
                                background = AatoColors.Surface,
                                border = AatoColors.SurfaceBorder,
                            )
                            .aatoPress(pressedScale = 0.94f, haptic = true) {
                                creatingNote = !creatingNote
                            }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                            .testTag("aato_brain_new_note"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        PlusIcon(color = AatoColors.Ink, size = 12.dp)
                        Text(
                            text = "New note",
                            style = AatoTypography.labelMedium,
                            color = AatoColors.Ink,
                        )
                    }
                }

                AnimatedVisibility(
                    visible = creatingNote,
                    enter = fadeIn(tween(AatoMotion.FAST_MS)) +
                        expandVertically(tween(AatoMotion.PAGE_PUSH_MS, easing = AatoMotion.BoneEase)),
                    exit = fadeOut(tween(AatoMotion.FAST_MS)) +
                        shrinkVertically(tween(AatoMotion.PAGE_POP_MS, easing = AatoMotion.BoneEase)),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .boneSurface(
                                    shape = RoundedCornerShape(12.dp),
                                    background = AatoColors.Canvas,
                                    border = AatoColors.SurfaceBorder,
                                )
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            if (newNoteName.isEmpty()) {
                                Text(
                                    text = "e.g. tokyo-trip.md",
                                    style = AatoTypography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    color = AatoColors.Muted,
                                )
                            }
                            BasicTextField(
                                value = newNoteName,
                                onValueChange = { newNoteName = it },
                                singleLine = true,
                                textStyle = AatoTypography.bodySmall.copy(
                                    color = AatoColors.Ink,
                                    fontFamily = FontFamily.Monospace,
                                ),
                                cursorBrush = SolidColor(AatoColors.Primary),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                keyboardActions = KeyboardActions(onDone = { submitNewNote() }),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(newNoteFocus)
                                    .testTag("aato_brain_new_note_input"),
                            )
                        }
                        Box(
                            modifier = Modifier
                                .boneSurface(
                                    shape = RoundedCornerShape(12.dp),
                                    background = AatoColors.Primary,
                                    border = Color.Transparent,
                                )
                                .aatoPress(
                                    enabled = newNoteName.isNotBlank(),
                                    pressedScale = 0.94f,
                                    haptic = true,
                                    onClick = ::submitNewNote,
                                )
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                                .testTag("aato_brain_new_note_create"),
                        ) {
                            Text(
                                text = "Create",
                                style = AatoTypography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = AatoColors.OnPrimary,
                            )
                        }
                    }
                }
            }
        }

        // Core: values.md
        if (hasValues) {
            item(key = "group_values") {
                val preview = remember(files) { readPreviewLine("values.md") }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .boneSurface(
                            shape = RoundedCornerShape(18.dp),
                            background = AatoColors.Surface,
                            border = AatoColors.SurfaceBorder,
                        ),
                ) {
                    MemoryFileRow(
                        filename = "values.md",
                        subtitle = preview.ifBlank { "Personal preferences & standing rules" },
                        badge = "Core",
                        onClick = { onOpenFile("values.md") },
                        modifier = Modifier.testTag("aato_memory_file_values"),
                    )
                }
            }
        }

        // Horizontal Starter Skills Strip
        item(key = "starter_skills") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "STARTER SKILLS",
                    style = AatoTypography.labelSmall,
                    color = AatoColors.Muted,
                    modifier = Modifier.padding(start = 4.dp),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for ((slug, label, hint) in STARTER_SKILL_CARDS) {
                        val installed = "skills/$slug" in files
                        val bg by animateColorAsState(
                            targetValue = if (installed) AatoColors.EmeraldTint else AatoColors.Surface,
                            animationSpec = tween(AatoMotion.FAST_MS),
                            label = "starter_skill_bg_$slug",
                        )
                        val border by animateColorAsState(
                            targetValue = if (installed) AatoColors.EmeraldStroke else AatoColors.SurfaceBorder,
                            animationSpec = tween(AatoMotion.FAST_MS),
                            label = "starter_skill_border_$slug",
                        )
                        Row(
                            modifier = Modifier
                                .boneSurface(
                                    shape = RoundedCornerShape(14.dp),
                                    background = bg,
                                    border = border,
                                )
                                .aatoPress(pressedScale = 0.95f, haptic = true) {
                                    onInstallStarterSkill(slug, label)
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp)
                                .testTag("aato_starter_skill_$slug"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (installed) {
                                CheckIcon(color = AatoColors.Emerald, size = 14.dp)
                            } else {
                                PlusIcon(color = AatoColors.Ink, size = 14.dp)
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                Text(
                                    text = label,
                                    style = AatoTypography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = if (installed) AatoColors.Emerald else AatoColors.Ink,
                                    maxLines = 1,
                                )
                                Text(
                                    text = if (installed) "Installed · Tap to view" else hint,
                                    style = AatoTypography.bodySmall.copy(fontSize = 11.sp),
                                    color = AatoColors.SubInk,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
        }

        // App Skills (/memory/skills/)
        if (skillFiles.isNotEmpty()) {
            item(key = "group_skills") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "APP SKILLS",
                        style = AatoTypography.labelSmall,
                        color = AatoColors.Muted,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .boneSurface(
                                shape = RoundedCornerShape(18.dp),
                                background = AatoColors.Surface,
                                border = AatoColors.SurfaceBorder,
                            ),
                    ) {
                        skillFiles.forEachIndexed { idx, rel ->
                            if (idx > 0) AatoHairlineDivider(startInset = 14.dp, endInset = 14.dp)
                            val preview = remember(rel, files) { readPreviewLine(rel) }
                            MemoryFileRow(
                                filename = rel.removePrefix("skills/"),
                                subtitle = preview.ifBlank { "/memory/$rel" },
                                badge = "Skill",
                                onClick = { onOpenFile(rel) },
                            )
                        }
                    }
                }
            }
        }

        // Notes (/memory/notes/)
        item(key = "group_notes") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "NOTES",
                    style = AatoTypography.labelSmall,
                    color = AatoColors.Muted,
                    modifier = Modifier.padding(start = 4.dp),
                )
                if (noteFiles.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .boneSurface(
                                shape = RoundedCornerShape(18.dp),
                                background = AatoColors.Surface,
                                border = AatoColors.SurfaceBorder,
                            )
                            .padding(horizontal = 16.dp, vertical = 18.dp),
                    ) {
                        Text(
                            text = "No notes yet. Tap New note above or ask Aato to remember something for later.",
                            style = AatoTypography.bodySmall,
                            color = AatoColors.SubInk,
                        )
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .boneSurface(
                                shape = RoundedCornerShape(18.dp),
                                background = AatoColors.Surface,
                                border = AatoColors.SurfaceBorder,
                            ),
                    ) {
                        noteFiles.forEachIndexed { idx, rel ->
                            if (idx > 0) AatoHairlineDivider(startInset = 14.dp, endInset = 14.dp)
                            val preview = remember(rel, files) { readPreviewLine(rel) }
                            MemoryFileRow(
                                filename = rel.substringAfterLast('/'),
                                subtitle = preview.ifBlank { "/memory/$rel" },
                                onClick = { onOpenFile(rel) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MemoryFileRow(
    filename: String,
    subtitle: String,
    badge: String? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .aatoPress(pressedScale = 0.98f, haptic = true, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Text(
                    text = filename,
                    style = AatoTypography.labelLarge.copy(
                        fontSize = 13.5.sp,
                        fontFamily = FontFamily.Monospace,
                    ),
                    color = AatoColors.Ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (badge != null) {
                    Box(
                        modifier = Modifier
                            .boneSurface(
                                shape = CircleShape,
                                background = AatoColors.SurfaceRaised,
                                border = AatoColors.SurfaceBorder,
                            )
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = badge,
                            style = AatoTypography.labelSmall.copy(fontSize = 10.sp, letterSpacing = 0.2.sp),
                            color = AatoColors.SubInk,
                        )
                    }
                }
            }
            Text(
                text = subtitle,
                style = AatoTypography.bodySmall.copy(fontSize = 12.sp),
                color = AatoColors.SubInk,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        ChevronIcon(direction = "right", color = AatoColors.Muted, size = 13.dp)
    }
}

private fun extractFilePreview(content: String): String {
    val lines = content.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toList()
    val heading = lines.firstOrNull { it.startsWith("#") }
        ?.trimStart('#')
        ?.trim()
    return heading?.ifBlank { null } ?: lines.firstOrNull().orEmpty()
}

// ---------------------------------------------------------------------------
// Tab 2 — Proactive Routines (Watchers & Daily Schedules)
// ---------------------------------------------------------------------------

@Composable
private fun BrainRoutinesTab(
    routines: List<RoutineRule>,
    onToggleRule: (RoutineRule) -> Unit,
    onRunNow: (RoutineRule) -> Unit,
    onDeleteRule: (RoutineRule) -> Unit,
    onCreateRule: (RoutineRule) -> Unit,
) {
    val view = LocalView.current
    val starterIds = remember { RoutineStore.defaultStarterRoutines().map { it.id }.toSet() }
    var creatingRoutine by remember { mutableStateOf(false) }
    var armedDeleteId by remember { mutableStateOf<String?>(null) }

    var draftName by remember { mutableStateOf("") }
    var draftTrigger by remember { mutableStateOf("notification") }
    var draftPattern by remember { mutableStateOf("") }
    var draftHour by remember { mutableIntStateOf(8) }
    var draftPrompt by remember { mutableStateOf("") }

    LaunchedEffect(armedDeleteId) {
        if (armedDeleteId != null) {
            delay(3000L)
            armedDeleteId = null
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "routines_toolbar") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "PROACTIVE WATCHERS",
                        style = AatoTypography.labelSmall,
                        color = AatoColors.Muted,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                    Row(
                        modifier = Modifier
                            .boneSurface(
                                shape = CircleShape,
                                background = AatoColors.Surface,
                                border = AatoColors.SurfaceBorder,
                            )
                            .aatoPress(pressedScale = 0.94f, haptic = true) {
                                creatingRoutine = !creatingRoutine
                            }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                            .testTag("aato_routine_new"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        PlusIcon(color = AatoColors.Ink, size = 12.dp)
                        Text(
                            text = "New Routine",
                            style = AatoTypography.labelMedium,
                            color = AatoColors.Ink,
                        )
                    }
                }

                // Collapsible "+ New Routine" inline form
                AnimatedVisibility(
                    visible = creatingRoutine,
                    enter = fadeIn(tween(AatoMotion.FAST_MS)) +
                        expandVertically(tween(AatoMotion.PAGE_PUSH_MS, easing = AatoMotion.BoneEase)),
                    exit = fadeOut(tween(AatoMotion.FAST_MS)) +
                        shrinkVertically(tween(AatoMotion.PAGE_POP_MS, easing = AatoMotion.BoneEase)),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .boneSurface(
                                shape = RoundedCornerShape(18.dp),
                                background = AatoColors.Surface,
                                border = AatoColors.SurfaceBorder,
                            )
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "Create routine",
                            style = AatoTypography.titleMedium.copy(fontSize = 14.5.sp),
                            color = AatoColors.Ink,
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .boneSurface(
                                    shape = RoundedCornerShape(12.dp),
                                    background = AatoColors.Canvas,
                                    border = AatoColors.SurfaceBorder,
                                )
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            if (draftName.isEmpty()) {
                                Text(
                                    text = "Name (e.g. Flight Watch)",
                                    style = AatoTypography.bodySmall,
                                    color = AatoColors.Muted,
                                )
                            }
                            BasicTextField(
                                value = draftName,
                                onValueChange = { draftName = it },
                                singleLine = true,
                                textStyle = AatoTypography.bodySmall.copy(color = AatoColors.Ink),
                                cursorBrush = SolidColor(AatoColors.Primary),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("aato_routine_draft_name"),
                            )
                        }

                        AatoSegmentedControl(
                            options = listOf("notification" to "Notification", "daily" to "Daily"),
                            selectedId = draftTrigger,
                            onSelect = { draftTrigger = it },
                            modifier = Modifier.testTag("aato_routine_draft_trigger"),
                        )

                        if (draftTrigger == "notification") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .boneSurface(
                                        shape = RoundedCornerShape(12.dp),
                                        background = AatoColors.Canvas,
                                        border = AatoColors.SurfaceBorder,
                                    )
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                            ) {
                                if (draftPattern.isEmpty()) {
                                    Text(
                                        text = "Keyword regex (e.g. spent|debited)",
                                        style = AatoTypography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                        color = AatoColors.Muted,
                                    )
                                }
                                BasicTextField(
                                    value = draftPattern,
                                    onValueChange = { draftPattern = it },
                                    singleLine = true,
                                    textStyle = AatoTypography.bodySmall.copy(
                                        color = AatoColors.Ink,
                                        fontFamily = FontFamily.Monospace,
                                    ),
                                    cursorBrush = SolidColor(AatoColors.Primary),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("aato_routine_draft_pattern"),
                                )
                            }
                        } else {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .boneSurface(
                                        shape = RoundedCornerShape(12.dp),
                                        background = AatoColors.Canvas,
                                        border = AatoColors.SurfaceBorder,
                                    )
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "Run daily at",
                                    style = AatoTypography.bodySmall,
                                    color = AatoColors.SubInk,
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(28.dp)
                                            .boneSurface(
                                                shape = CircleShape,
                                                background = AatoColors.SurfaceRaised,
                                                border = AatoColors.SurfaceBorder,
                                            )
                                            .aatoPress(pressedScale = 0.90f, haptic = true) {
                                                draftHour = (draftHour + 23) % 24
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text("-", style = AatoTypography.labelLarge, color = AatoColors.Ink)
                                    }
                                    Text(
                                        text = String.format(Locale.US, "%02d:00", draftHour),
                                        style = AatoTypography.titleMedium.copy(
                                            fontSize = 14.sp,
                                            fontFeatureSettings = TABULAR_NUMS,
                                        ),
                                        color = AatoColors.Ink,
                                    )
                                    Box(
                                        modifier = Modifier
                                            .size(28.dp)
                                            .boneSurface(
                                                shape = CircleShape,
                                                background = AatoColors.SurfaceRaised,
                                                border = AatoColors.SurfaceBorder,
                                            )
                                            .aatoPress(pressedScale = 0.90f, haptic = true) {
                                                draftHour = (draftHour + 1) % 24
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text("+", style = AatoTypography.labelLarge, color = AatoColors.Ink)
                                    }
                                }
                            }
                        }

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 76.dp)
                                .boneSurface(
                                    shape = RoundedCornerShape(12.dp),
                                    background = AatoColors.Canvas,
                                    border = AatoColors.SurfaceBorder,
                                )
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            if (draftPrompt.isEmpty()) {
                                Text(
                                    text = "Instruction prompt for Aato…",
                                    style = AatoTypography.bodySmall,
                                    color = AatoColors.Muted,
                                )
                            }
                            BasicTextField(
                                value = draftPrompt,
                                onValueChange = { draftPrompt = it },
                                textStyle = AatoTypography.bodySmall.copy(color = AatoColors.Ink),
                                cursorBrush = SolidColor(AatoColors.Primary),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 56.dp)
                                    .testTag("aato_routine_draft_prompt"),
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .boneSurface(
                                        shape = CircleShape,
                                        background = AatoColors.SurfaceRaised,
                                        border = AatoColors.SurfaceBorder,
                                    )
                                    .aatoPress(pressedScale = 0.94f) {
                                        creatingRoutine = false
                                    }
                                    .padding(horizontal = 13.dp, vertical = 7.dp),
                            ) {
                                Text(
                                    text = "Cancel",
                                    style = AatoTypography.labelMedium,
                                    color = AatoColors.SubInk,
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            val canSave = draftName.isNotBlank() && draftPrompt.isNotBlank()
                            Box(
                                modifier = Modifier
                                    .boneSurface(
                                        shape = CircleShape,
                                        background = if (canSave) AatoColors.Primary else AatoColors.SurfaceRaised,
                                        border = Color.Transparent,
                                    )
                                    .aatoPress(enabled = canSave, pressedScale = 0.94f, haptic = true) {
                                        val isDaily = draftTrigger == "daily"
                                        val newRule = RoutineRule(
                                            id = "custom_" + UUID.randomUUID().toString().replace("-", "").take(8),
                                            name = draftName.trim(),
                                            description = if (isDaily) {
                                                String.format(Locale.US, "Runs daily at %02d:00", draftHour)
                                            } else {
                                                "Watches notifications matching your rule"
                                            },
                                            enabled = true,
                                            triggerType = if (isDaily) {
                                                TriggerType.DAILY_SCHEDULE
                                            } else {
                                                TriggerType.NOTIFICATION
                                            },
                                            textPattern = if (isDaily) "" else draftPattern.trim(),
                                            scheduleHour = draftHour,
                                            scheduleMinute = 0,
                                            promptTemplate = draftPrompt.trim(),
                                            cooldownMinutes = if (isDaily) 720 else 10,
                                            quietMode = !isDaily,
                                        )
                                        onCreateRule(newRule)
                                        draftName = ""
                                        draftPattern = ""
                                        draftPrompt = ""
                                        creatingRoutine = false
                                    }
                                    .padding(horizontal = 14.dp, vertical = 7.dp)
                                    .testTag("aato_routine_draft_save"),
                            ) {
                                Text(
                                    text = "Save",
                                    style = AatoTypography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = if (canSave) AatoColors.OnPrimary else AatoColors.Muted,
                                )
                            }
                        }
                    }
                }
            }
        }

        items(routines, key = { it.id }) { rule ->
            val isCustom = rule.id !in starterIds
            val deleteArmed = armedDeleteId == rule.id
            val cardBorder by animateColorAsState(
                targetValue = if (rule.enabled) AatoColors.EmeraldStroke else AatoColors.SurfaceBorder,
                animationSpec = tween(AatoMotion.FAST_MS),
                label = "routine_border_${rule.id}",
            )
            val iconBg by animateColorAsState(
                targetValue = if (rule.enabled) AatoColors.EmeraldTint else AatoColors.SurfaceRaised,
                animationSpec = tween(AatoMotion.FAST_MS),
                label = "routine_icon_bg_${rule.id}",
            )
            val iconTint by animateColorAsState(
                targetValue = if (rule.enabled) AatoColors.Emerald else AatoColors.SubInk,
                animationSpec = tween(AatoMotion.FAST_MS),
                label = "routine_icon_tint_${rule.id}",
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateItem()
                    .boneSurface(
                        shape = RoundedCornerShape(18.dp),
                        background = AatoColors.Surface,
                        border = cardBorder,
                    )
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(11.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .boneSurface(
                                shape = RoundedCornerShape(10.dp),
                                background = iconBg,
                                border = if (rule.enabled) AatoColors.EmeraldStroke else AatoColors.SurfaceBorder,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (rule.triggerType == TriggerType.DAILY_SCHEDULE) {
                            ClockIcon(color = iconTint, size = 16.dp)
                        } else {
                            BellIcon(color = iconTint, size = 16.dp)
                        }
                    }

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = rule.name,
                            style = AatoTypography.titleMedium.copy(fontSize = 14.5.sp),
                            color = AatoColors.Ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (rule.description.isNotBlank()) {
                            Text(
                                text = rule.description,
                                style = AatoTypography.bodySmall.copy(fontSize = 12.sp),
                                color = AatoColors.SubInk,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    AatoToggle(
                        checked = rule.enabled,
                        onToggle = { onToggleRule(rule) },
                        modifier = Modifier.testTag("aato_routine_toggle_${rule.id}"),
                    )
                }

                val triggerSummary = when (rule.triggerType) {
                    TriggerType.DAILY_SCHEDULE ->
                        String.format(Locale.US, "Daily at %02d:%02d", rule.scheduleHour, rule.scheduleMinute)
                    TriggerType.NOTIFICATION ->
                        "Matches: ${rule.textPattern.ifBlank { "Any notification" }}"
                }
                Text(
                    text = triggerSummary,
                    style = AatoTypography.bodySmall.copy(
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace,
                        fontFeatureSettings = TABULAR_NUMS,
                    ),
                    color = AatoColors.Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        modifier = Modifier
                            .boneSurface(
                                shape = CircleShape,
                                background = AatoColors.SurfaceRaised,
                                border = AatoColors.SurfaceBorder,
                            )
                            .aatoPress(pressedScale = 0.94f, haptic = true) {
                                onRunNow(rule)
                            }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                            .testTag("aato_routine_run_${rule.id}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        BoltIcon(color = AatoColors.Ink, size = 13.dp)
                        Text(
                            text = "Run now",
                            style = AatoTypography.labelMedium,
                            color = AatoColors.Ink,
                        )
                    }

                    if (isCustom) {
                        AnimatedContent(
                            targetState = deleteArmed,
                            transitionSpec = {
                                (fadeIn(tween(AatoMotion.FAST_MS)) + scaleIn(tween(AatoMotion.FAST_MS), initialScale = 0.88f))
                                    .togetherWith(
                                        fadeOut(tween(AatoMotion.MENU_OUT_MS)) +
                                            scaleOut(tween(AatoMotion.MENU_OUT_MS), targetScale = 0.88f),
                                    )
                            },
                            label = "routine_delete_morph_${rule.id}",
                        ) { armed ->
                            if (armed) {
                                Box(
                                    modifier = Modifier
                                        .boneSurface(
                                            shape = CircleShape,
                                            background = AatoColors.DangerTint,
                                            border = AatoColors.DangerStroke,
                                        )
                                        .aatoPress(pressedScale = 0.92f) {
                                            armedDeleteId = null
                                            onDeleteRule(rule)
                                        }
                                        .padding(horizontal = 10.dp, vertical = 5.dp)
                                        .testTag("aato_routine_delete_confirm_${rule.id}"),
                                ) {
                                    Text(
                                        text = "Delete",
                                        style = AatoTypography.labelMedium.copy(
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                        ),
                                        color = AatoColors.Danger,
                                    )
                                }
                            } else {
                                Box(
                                    modifier = Modifier
                                        .size(30.dp)
                                        .boneSurface(
                                            shape = CircleShape,
                                            background = Color.Transparent,
                                            border = Color.Transparent,
                                        )
                                        .aatoPress(pressedScale = 0.90f) {
                                            AatoHaptics.tick(view)
                                            armedDeleteId = rule.id
                                        }
                                        .testTag("aato_routine_delete_${rule.id}"),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    TrashIcon(color = AatoColors.Muted, size = 14.dp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Tab 3 — Actionable Notification Ledger
// ---------------------------------------------------------------------------

@Composable
private fun BrainAlertsTab(
    onAskAlert: (NotificationLedger.Record) -> Unit,
) {
    val app = AatoApp.instance
    var alertQuery by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf("all") }
    val fmt = remember { SimpleDateFormat("MMM d · HH:mm", Locale.getDefault()) }

    val alerts = remember(alertQuery, selectedCategory) {
        val raw = app.ledger.query(
            sinceMs = System.currentTimeMillis() - 30L * 86_400_000L,
            textQuery = alertQuery.trim().ifBlank { null },
            limit = 120,
        )
        if (selectedCategory == "all") {
            raw
        } else {
            raw.filter { matchesAlertCategory(it, selectedCategory) }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Search Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .boneSurface(
                    shape = RoundedCornerShape(13.dp),
                    background = AatoColors.Canvas,
                    border = AatoColors.SurfaceBorder,
                )
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SearchIcon(color = AatoColors.Muted, size = 15.dp)
            Spacer(Modifier.width(8.dp))
            Box(modifier = Modifier.weight(1f)) {
                if (alertQuery.isEmpty()) {
                    Text(
                        text = "Search bank, booking, or app alerts…",
                        style = AatoTypography.bodySmall,
                        color = AatoColors.Muted,
                    )
                }
                BasicTextField(
                    value = alertQuery,
                    onValueChange = { alertQuery = it },
                    singleLine = true,
                    textStyle = AatoTypography.bodySmall.copy(color = AatoColors.Ink),
                    cursorBrush = SolidColor(AatoColors.Primary),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("aato_alerts_search"),
                )
            }
            AnimatedVisibility(
                visible = alertQuery.isNotEmpty(),
                enter = fadeIn(tween(AatoMotion.FAST_MS)) + scaleIn(tween(AatoMotion.FAST_MS), initialScale = 0.8f),
                exit = fadeOut(tween(AatoMotion.FAST_MS)) + scaleOut(tween(AatoMotion.FAST_MS), targetScale = 0.8f),
            ) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .boneSurface(
                            shape = CircleShape,
                            background = AatoColors.SurfaceRaised,
                            border = AatoColors.SurfaceBorder,
                        )
                        .aatoPress(pressedScale = 0.90f) { alertQuery = "" },
                    contentAlignment = Alignment.Center,
                ) {
                    CloseIcon(color = AatoColors.SubInk, size = 10.dp)
                }
            }
        }

        // Category Filter Pills
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            for ((catId, label) in ALERT_CATEGORIES) {
                val active = selectedCategory == catId
                val pillBg by animateColorAsState(
                    targetValue = if (active) AatoColors.Primary else AatoColors.Surface,
                    animationSpec = tween(AatoMotion.FAST_MS),
                    label = "alert_cat_bg_$catId",
                )
                val pillBorder by animateColorAsState(
                    targetValue = if (active) Color.Transparent else AatoColors.SurfaceBorder,
                    animationSpec = tween(AatoMotion.FAST_MS),
                    label = "alert_cat_border_$catId",
                )
                val pillText by animateColorAsState(
                    targetValue = if (active) AatoColors.OnPrimary else AatoColors.SubInk,
                    animationSpec = tween(AatoMotion.FAST_MS),
                    label = "alert_cat_text_$catId",
                )
                Box(
                    modifier = Modifier
                        .boneSurface(
                            shape = CircleShape,
                            background = pillBg,
                            border = pillBorder,
                        )
                        .aatoPress(pressedScale = 0.95f, haptic = true) {
                            selectedCategory = catId
                        }
                        .padding(horizontal = 12.dp, vertical = 7.dp)
                        .testTag("aato_alerts_cat_$catId"),
                ) {
                    Text(
                        text = label,
                        style = AatoTypography.labelMedium.copy(
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = pillText,
                    )
                }
            }
        }

        // LazyColumn of Actionable Alerts
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (alerts.isEmpty()) {
                item(key = "alerts_empty") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .boneSurface(
                                shape = RoundedCornerShape(16.dp),
                                background = AatoColors.Surface,
                                border = AatoColors.SurfaceBorder,
                            )
                            .padding(horizontal = 16.dp, vertical = 20.dp),
                    ) {
                        val emptyMsg = if (alertQuery.isNotBlank() || selectedCategory != "all") {
                            "No alerts match this filter."
                        } else {
                            "No logged alerts yet. Enable Notifications in Settings so incoming alerts appear here."
                        }
                        Text(
                            text = emptyMsg,
                            style = AatoTypography.bodySmall,
                            color = AatoColors.SubInk,
                        )
                    }
                }
            } else {
                items(
                    items = alerts,
                    key = { "${it.ts}_${it.pkg}_${it.title.hashCode()}_${it.text.hashCode()}" },
                ) { record ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateItem()
                            .boneSurface(
                                shape = RoundedCornerShape(16.dp),
                                background = AatoColors.Surface,
                                border = AatoColors.SurfaceBorder,
                            )
                            .padding(13.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = record.app.ifBlank { record.pkg },
                                style = AatoTypography.labelSmall.copy(letterSpacing = 0.2.sp),
                                color = AatoColors.SubInk,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = fmt.format(Date(record.ts)),
                                style = AatoTypography.bodySmall.copy(
                                    fontSize = 11.sp,
                                    fontFeatureSettings = TABULAR_NUMS,
                                ),
                                color = AatoColors.Muted,
                            )
                        }

                        if (record.title.isNotBlank()) {
                            Text(
                                text = record.title,
                                style = AatoTypography.labelLarge.copy(
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = AatoColors.Ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        if (record.text.isNotBlank()) {
                            Text(
                                text = record.text,
                                style = AatoTypography.bodySmall.copy(fontSize = 12.5.sp),
                                color = AatoColors.SubInk,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 2.dp),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            Row(
                                modifier = Modifier
                                    .boneSurface(
                                        shape = CircleShape,
                                        background = AatoColors.SurfaceRaised,
                                        border = AatoColors.SurfaceBorder,
                                    )
                                    .aatoPress(pressedScale = 0.94f, haptic = true) {
                                        onAskAlert(record)
                                    }
                                    .padding(horizontal = 11.dp, vertical = 6.dp)
                                    .testTag("aato_alert_ask_${record.ts}"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                SparkIcon(color = AatoColors.Ink, size = 12.dp)
                                Text(
                                    text = "Ask Aato →",
                                    style = AatoTypography.labelMedium.copy(fontSize = 12.sp),
                                    color = AatoColors.Ink,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun matchesAlertCategory(record: NotificationLedger.Record, category: String): Boolean {
    val haystack = "${record.app} ${record.pkg} ${record.title} ${record.text}"
    return when (category) {
        "payments" -> PAYMENTS_REGEX.containsMatchIn(haystack)
        "bookings" -> BOOKINGS_REGEX.containsMatchIn(haystack)
        "deliveries" -> DELIVERIES_REGEX.containsMatchIn(haystack)
        "messages" -> MESSAGES_REGEX.containsMatchIn(haystack)
        else -> true
    }
}
