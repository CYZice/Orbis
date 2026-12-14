package com.orbising.orbis

import android.content.Context
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

internal class LocalSessionDraft(agent: String = "codex", cwd: String = "", text: String = "") {
    val agent = mutableStateOf(agent)
    val cwd = mutableStateOf(cwd)
    val text = mutableStateOf(text)
    val editing = mutableStateOf(TextFieldValue(text, selection = TextRange(text.length)))
}

/** Persists the last successfully created new-session type across app restarts. */
internal class LastNewSessionAgentStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    fun load(): String = preferences.getString(KEY_AGENT, null)
        ?.takeIf(::isVisibleNewSessionAgent) ?: "codex"

    fun save(agent: String) {
        if (isVisibleNewSessionAgent(agent)) preferences.edit().putString(KEY_AGENT, agent).apply()
    }

    private companion object {
        const val PREFERENCES = "orbis_new_session"
        const val KEY_AGENT = "last_agent"
    }
}

private const val SESSION_DRAFT_SAVER_MARKER = "__session_draft_store_v2__"

/** Lives above the inline card, so closing it and switching computers keep separate drafts. */
internal class SessionDraftStore(initialAgent: String = "codex") {
    private val rows = mutableMapOf<String, LocalSessionDraft>()
    private var defaultAgent = initialAgent.takeIf(::isVisibleNewSessionAgent) ?: "codex"

    fun draft(host: String?) = rows.getOrPut(host.orEmpty()) { LocalSessionDraft(defaultAgent) }

    /** Make a future new draft use the type that was just created. */
    fun rememberCreatedAgent(agent: String) {
        if (isVisibleNewSessionAgent(agent)) defaultAgent = agent
    }

    companion object {
        val Saver = listSaver<SessionDraftStore, String>(
            save = { store -> listOf(SESSION_DRAFT_SAVER_MARKER, store.defaultAgent) +
                store.rows.flatMap { (host, row) -> listOf(host, row.agent.value, row.cwd.value, row.text.value) } },
            restore = { values ->
                val versioned = values.firstOrNull() == SESSION_DRAFT_SAVER_MARKER
                val offset = if (versioned) 2 else 0
                SessionDraftStore(if (versioned) values.getOrNull(1).orEmpty() else "codex").apply {
                    values.drop(offset).chunked(4).forEach { row ->
                        if (row.size == 4) rows[row[0]] = LocalSessionDraft(row[1], row[2], row[3])
                    }
                }
            },
        )
    }
}

/** Only these agents are offered by the compact new-session chooser. */
private fun isVisibleNewSessionAgent(agent: String): Boolean =
    agent == "codex" || agent == "codexDesktop" || agent == "claude" || agent == KIMI_CODE_KIND

internal fun RemoteState.defaultDraftDirectory(kind: String): String {
    if (agentFamily(kind) == "codex") return projectlessWorkspaceRoot.orEmpty()
    return runtimes.values.firstOrNull()?.cwd ?: sessions.values.firstOrNull { it.cwd.isNotBlank() }?.cwd.orEmpty()
}

/** Local draft only: starting explicitly creates a session, with an optional first message. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun SessionDraftCard(state: RemoteState, open: Boolean, presetCwd: String?,
    onBrowse: (String?) -> Unit, onBrowseInto: (String) -> Unit, onBrowseUp: () -> Unit,
    onCancel: () -> Unit = {}, drafts: SessionDraftStore? = null,
    onLoadConfiguration: (String, String) -> Unit = { _, _ -> },
    onSaveConfiguration: (SessionConfigurationValues) -> Unit = {},
    importMode: Boolean = false,
    onLoadProjects: () -> Unit = {},
    onSubmit: (String, String, String, Rect, Rect) -> Boolean) {
    val localStore = rememberSaveable(saver = SessionDraftStore.Saver) { SessionDraftStore() }
    val draft = remember(state.hostId, drafts) { (drafts ?: localStore).draft(state.hostId) }
    var kind by draft.agent
    var text by draft.text
    var cwd by draft.cwd
    var fieldValue by draft.editing
    LaunchedEffect(text) { if (fieldValue.text != text) fieldValue = TextFieldValue(text, selection = TextRange(text.length)) }
    var directoryOpen by rememberSaveable { mutableStateOf(false) }
    var browsingFolders by rememberSaveable { mutableStateOf(false) }
    var projectSearch by rememberSaveable { mutableStateOf("") }
    var agentMenu by remember { mutableStateOf<String?>(null) }
    var pressed by remember { mutableStateOf(true) }
    val appearance = remember { Animatable(0f) }
    var bounds by remember { mutableStateOf(Rect.Zero) }
    var fieldBounds by remember { mutableStateOf(Rect.Zero) }
    val focus = remember { FocusRequester() }
    var configurationPanel by remember { mutableStateOf<String?>(null) }
    var permissionCategory by remember { mutableStateOf<String?>(null) }
    var proposedPermissions by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    val enabledAgentKinds = state.enabledAgentKinds()
    val supported: Set<String>? = (state.launchableAgents ?: state.supportedAgents)?.filterTo(mutableSetOf()) { enabledAgentKinds?.contains(it) != false }
        ?: enabledAgentKinds?.let { emptySet() }
    val openCode = state.openCodeAvailability.takeIf { state.e2eReady && enabledAgentKinds?.contains("opencode") != false }
    val showOpenCode = openCode != null || (state.e2eReady && supported?.contains("opencode") == true)
    val canChooseOpenCode = state.e2eReady && openCode?.canStart != false && supported?.contains("opencode") == true
    val canLaunchOpenClaw = state.canLaunchOpenClaw()
    val openClawDiagnostic = state.openClawDraftDiagnostic()
    val canUseSelectedAgent = when (kind) {
        "opencode" -> canChooseOpenCode
        "openclaw" -> canLaunchOpenClaw
        else -> supported?.contains(kind) != false
    }
    val config = state.sessionConfiguration.takeIf { it.agentKind == kind && it.cwd == cwd }
    val projectless = state.projectlessWorkspaceRoot?.let { root ->
        root.trimEnd('/', '\\').equals(cwd.trimEnd('/', '\\'), ignoreCase = true)
    } == true
    LaunchedEffect(open, kind, cwd, state.e2eReady, state.supportsSessionConfiguration(kind), canUseSelectedAgent) {
        if (open && state.e2eReady && state.supportsSessionConfiguration(kind) && cwd.isNotBlank() && canUseSelectedAgent) onLoadConfiguration(kind, cwd)
    }
    val kinds = listOf("codex", "claude", "dsh", "openclaw", "pi", KIMI_CODE_KIND, "hermes", "opencode", AGY_KIND).filter {
        (enabledAgentKinds == null || agentVariants(it).any(enabledAgentKinds::contains)) && when (it) {
            "opencode" -> showOpenCode
            AGY_KIND -> state.canLaunchAgy()
            "hermes" -> supported?.contains("hermes") == true
            "openclaw" -> canLaunchOpenClaw || openClawDiagnostic != null
            KIMI_CODE_KIND -> agentVariants(it).any { variant -> state.supportsKimiCode(variant) && (supported == null || variant in supported) }
            else -> true
        }
    }
    val allDisabled = enabledAgentKinds?.isEmpty() == true
    fun launchLabel(kind: String): String = if (state.unifiedCodexHistory && agentFamily(kind) == "codex") {
        codexModeTitle(if (kind == "codexDesktop") "desktop" else "terminal")
    } else agentVariantTitle(kind)
    val canStart = canUseSelectedAgent && cwd.isNotBlank() && state.canCreateSessionOn(state.hostId) &&
        (kind != "openclaw" || config?.snapshot != null && config.error == null) &&
        (agentFamily(kind) != KIMI_CODE_KIND || state.supportsKimiCode(kind) && config?.snapshot != null) &&
        (!importMode || config?.snapshot != null && config.requestId == null && config.error == null)
    val workDirectory = state.sessionBrowse?.takeUnless { it.forDownload }
    fun submit() {
        if (canStart && onSubmit(kind, cwd, text.trim(), bounds, fieldBounds)) text = ""
    }
    val family = agentFamily(kind)
    /** Both native entries of a family can start here, so its version is a real choice (Codex terminal / desktop, DeepSeek Web / Desktop). */
    fun versionsAvailable(of: String) = agentVariants(of).size > 1 && agentVariants(of).count { supported?.contains(it) == true && state.supportsKimiCode(it) } > 1
    LaunchedEffect(open) {
        if (open) {
            pressed = true; appearance.snapTo(0f)
            delay(InteractionMotion.duration(200).toLong())
            pressed = false
            delay(InteractionMotion.duration(120).toLong())
            appearance.animateTo(1f, tween(InteractionMotion.duration(InteractionMotion.State)))
            if (!importMode && !directoryOpen) focus.requestFocus()
        } else {
            appearance.animateTo(0f, tween(InteractionMotion.duration(InteractionMotion.State)))
            pressed = true
        }
    }
    val codexDraft = agentFamily(kind) == "codex"
    LaunchedEffect(open, presetCwd, state.hostId) {
        if (open && !importMode && presetCwd != null) cwd = presetCwd
    }
    LaunchedEffect(open, state.hostId, codexDraft, state.projectlessWorkspaceRoot) {
        if (open && !importMode) {
            if (cwd.isBlank()) cwd = state.defaultDraftDirectory(kind)
            if (!codexDraft && cwd.isBlank() && workDirectory == null) onBrowse(null)
        }
    }
    LaunchedEffect(workDirectory?.path, codexDraft) {
        if (!importMode && !codexDraft && cwd.isBlank()) cwd = workDirectory?.path.orEmpty()
    }
    var allowUnavailableOpenCode by remember(state.hostId) { mutableStateOf(false) }
    var opened by remember(state.hostId) { mutableStateOf(false) }
    val configInProgress = state.supportsSessionConfiguration(kind) && (config?.requestId != null || config?.error != null)
    val retainOpenClawDraft = kind == "openclaw" && !canLaunchOpenClaw && (configInProgress || openClawDiagnostic != null)
    LaunchedEffect(open, supported, kinds, canChooseOpenCode, retainOpenClawDraft) {
        if (!open) {
            opened = false
            allowUnavailableOpenCode = false
            return@LaunchedEffect
        }
        val initialOpen = !opened
        opened = true
        // Preserve the draft while inspecting a current diagnostic or waiting on its own configuration.
        // Neither condition adds OpenClaw to the set of launchable agents.
        if (retainOpenClawDraft) return@LaunchedEffect
        val next = reconcileDraftAgent(
            current = kind,
            supported = supported,
            kinds = kinds,
            canChooseOpenCode = canChooseOpenCode,
            allowUnavailableOpenCode = allowUnavailableOpenCode,
            preferLaunchable = initialOpen,
        )
        allowUnavailableOpenCode = next.allowUnavailableOpenCode
        if (next.kind != kind) kind = next.kind
    }
    AgentTheme(agentBrand(kind)) {
        NeumorphSurface(Modifier.fillMaxWidth().testTag("session-draft").onGloballyPositioned { bounds = it.boundsInWindow() },
            style = if (pressed) NeumorphStyle.Pressed else NeumorphStyle.Raised, contentPadding = 16.dp) {
            Column(Modifier.fillMaxWidth().graphicsLayer { alpha = appearance.value; translationY = 4.dp.toPx() * (1 - appearance.value) },
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val agentLabel: @Composable (Modifier) -> Unit = { modifier ->
                    val hasVariants = agentVariants(family).size > 1
                    val versionChoice = versionsAvailable(family)
                    Row(modifier.heightIn(min = 48.dp)
                        .testTag(if (family == "codex") "draft-codex-version" else if (hasVariants) "draft-$family-version" else "draft-agent-label")
                        .then(if (versionChoice) Modifier.orbisKeyboardFocus().clickable(
                            interactionSource = remember { MutableInteractionSource() }, indication = null,
                            role = Role.Button,
                        ) { agentMenu = family } else Modifier)
                        .semantics {
                            if (hasVariants) stateDescription = launchLabel(kind)
                        }, verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End)) {
                        Text(if (family == "codex") "Codex" else agentTitle(kind),
                            modifier = Modifier.weight(1f).testTag("draft-agent-name"), style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary, textAlign = TextAlign.End,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (hasVariants) Icon(when (kind) { "codexDesktop", "dshDesktop" -> OrbisSymbols.Computer; "dsh" -> Icons.Rounded.Language; else -> Icons.Rounded.Terminal },
                            null, Modifier.size(18.dp).testTag(if (family == "codex") "draft-codex-mode-icon" else "draft-$family-mode-icon"), tint = MaterialTheme.colorScheme.primary)
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    kinds.forEach { agent ->
                        val brand = agentBrand(agent)
                        val variants = agentVariants(agent)
                        val selected = family == agent
                        val available = when (agent) {
                            "opencode" -> canChooseOpenCode
                            "openclaw" -> canLaunchOpenClaw
                            else -> supported == null || variants.any { it in supported }
                        }
                        val enabled = when (agent) {
                            "opencode" -> showOpenCode
                            "openclaw" -> available || openClawDiagnostic != null
                            else -> available
                        }
                        val chooseCodexVersion = versionsAvailable(agent)
                        Box(Modifier.size(48.dp).testTag("draft-agent-$agent").combinedClickable(
                            interactionSource = remember { MutableInteractionSource() }, indication = null,
                            enabled = enabled,
                            role = if (chooseCodexVersion) Role.Button else Role.RadioButton,
                            onClick = {
                                allowUnavailableOpenCode = agent == "opencode" && !canChooseOpenCode
                                if (chooseCodexVersion) agentMenu = agent
                                else kind = variants.firstOrNull { supported?.contains(it) != false } ?: agent
                            },
                            onLongClick = if (chooseCodexVersion) ({ agentMenu = agent }) else null,
                        ).semantics {
                            this.selected = selected
                            if (chooseCodexVersion) stateDescription = if (agent == "codex" && state.unifiedCodexHistory) L10n.tr("启动方式")
                                else variants.joinToString(" / ") { launchLabel(it) }
                        }) {
                            Box(Modifier.align(Alignment.Center).size(36.dp), contentAlignment = Alignment.Center) {
                                if (selected) AgentIconRecess(Modifier.fillMaxSize(), CircleShape)
                                AgentIcon(brand, Modifier.size(20.dp).graphicsLayer {
                                    alpha = if (selected) (if (available) 1f else 0.6f) else (if (available) 0.4f else 0.25f)
                                }, brand.title,
                                    tintOverride = if (selected && available) null else LocalOrbisPalette.current.faint)
                            }
                            if (variants.size > 1) NeumorphMenu(agentMenu == agent, { agentMenu = null }) {
                                variants.filter { enabledAgentKinds?.contains(it) != false }.forEach { value ->
                                    NeumorphMenuItem(text = { Text(launchLabel(value)) },
                                        onClick = { allowUnavailableOpenCode = false; kind = value; agentMenu = null }, enabled = supported?.contains(value) != false)
                                }
                            }
                        }
                    }
                    if (kinds.size <= 5 && enabledAgentKinds?.contains(kind) != false) agentLabel(Modifier.weight(1f))
                }
                if (kinds.size > 5 && enabledAgentKinds?.contains(kind) != false) agentLabel(Modifier.fillMaxWidth())
                if (allDisabled) Text(L10n.tr("没有已启用的 Agent"), Modifier.testTag("draft-no-enabled-agents"),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                openCode.draftNotice(kind)?.let { message ->
                    Text(message, Modifier.testTag("draft-opencode-unavailable"), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("draft-directory")
                    .orbisKeyboardFocus().clickable(role = Role.Button) { browsingFolders = false; projectSearch = ""; directoryOpen = true },
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(OrbisSymbols.Folder, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(if (projectless) L10n.tr("无项目的聊天") else cwd.ifBlank { L10n.tr("选择工作目录") }, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                        fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Icon(OrbisSymbols.KeyboardArrowDown, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (state.sessionConfigurationSupported && kind != KIMI_CODE_KIND) {
                    val permissionSummary = config?.snapshot?.catalog?.permissions?.mapNotNull { setting ->
                        setting.options.firstOrNull { it.value == config.values.permissions[setting.id] }?.label
                    }?.takeIf { it.isNotEmpty() }?.joinToString(" · ") { L10n.hostText(it) } ?: L10n.tr("电脑端默认")
                    val thinking = config?.model?.thinking?.firstOrNull { it.value == config.values.thinking }?.label
                        ?.let(L10n::hostText) ?: config?.values?.thinking ?: L10n.tr("默认深度")
                    // Keep the choices visible without a separate advanced-settings step.
                    Row(Modifier.fillMaxWidth().testTag("draft-configuration-row"), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DraftConfigurationButton(L10n.tr("模型"), config?.model?.label ?: L10n.tr(if (config?.snapshot == null) "模型" else "电脑端默认"),
                            panel = "model", enabled = config?.snapshot?.catalog?.models?.isNotEmpty() == true && config.requestId == null,
                            modifier = Modifier.weight(1.25f), onClick = { configurationPanel = "model" })
                        DraftConfigurationButton(L10n.tr("思考深度"), thinking, panel = "thinking",
                            enabled = config?.model?.thinking?.isNotEmpty() == true && config.requestId == null,
                            modifier = Modifier.weight(1f), onClick = { configurationPanel = "thinking" })
                        DraftConfigurationButton(L10n.tr("权限"), null, panel = "permissions", accessibilityValue = permissionSummary,
                            enabled = config?.snapshot != null && config.requestId == null, modifier = Modifier.weight(1f),
                            onClick = { proposedPermissions = config?.values?.permissions.orEmpty(); configurationPanel = "permissions" })
                    }
                } else if (!state.sessionConfigurationSupported) {
                    StatusWithInfo(L10n.tr("电脑端默认"), L10n.tr("升级电脑端后可在此选择模型、思考深度和权限"))
                }
                config?.error?.let { StatusWithInfo(L10n.tr("设置未确认"), L10n.hostText(it), error = true) }
                if (config?.requestId != null) Text(L10n.tr("正在确认配置…"), style = MaterialTheme.typography.labelMedium)
                if (config?.error != null) NeumorphTextButton(L10n.tr("刷新"), onClick = { onLoadConfiguration(kind, cwd) })
                config?.launchError?.let { error ->
                    val title = config.launchErrorTitle
                    if (title != null) StatusWithInfo(title, L10n.hostText(error), error = true)
                    else Text(L10n.hostText(error), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
                }
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NeumorphTextField(fieldValue, { fieldValue = it; text = it.text }, Modifier.weight(1f).testTag("draft-message").focusRequester(focus).onGloballyPositioned { fieldBounds = it.boundsInWindow() }.onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) { onCancel(); true }
                            else if (event.type == KeyEventType.KeyDown && event.key == Key.Enter && fieldValue.composition == null && !event.isShiftPressed &&
                                !event.nativeKeyEvent.isAltPressed) { submit(); true }
                            else false
                        },
                        placeholder = { Text(if (canUseSelectedAgent) L10n.tr("让 {0} 做什么？", agentTitle(kind)) else L10n.tr("输入消息")) }, maxLines = 6,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { if (fieldValue.composition == null) submit() }))
                    NeumorphIconButton(onClick = ::submit,
                        icon = if (text.isBlank() && !importMode) Icons.Rounded.PlayArrow else OrbisSymbols.ArrowUpward,
                        contentDescription = L10n.tr(if (text.isBlank() && !importMode) "启动" else "发出第一句话并创建会话"),
                        enabled = canStart,
                        tint = MaterialTheme.colorScheme.primary, modifier = Modifier.testTag("draft-send"))
                }

            }
        }
        val panel = configurationPanel
        if (panel != null && panel != "permissions" && config?.snapshot != null) OrbisChoiceSheet(L10n.tr(if (panel == "model") "模型" else if (panel == "thinking") "思考深度" else "权限"), { configurationPanel = null }) {
            Column(Modifier.fillMaxWidth().heightIn(max = 440.dp).verticalScroll(androidx.compose.foundation.rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (panel == "model") config.snapshot.catalog.models.forEach { model ->
                    NeumorphTextButton(model.label, filled = config.values.model == model.value, onClick = {
                        val thinking = config.values.thinking?.takeIf { value -> model.thinking.any { it.value == value } } ?: model.defaultThinking
                        onSaveConfiguration(config.values.copy(model = model.value, thinking = thinking)); configurationPanel = null
                    }, modifier = Modifier.fillMaxWidth())
                }
                if (panel == "thinking") config.model?.thinking?.forEach { option ->
                    NeumorphTextButton(L10n.hostText(option.label), filled = config.values.thinking == option.value, onClick = {
                        onSaveConfiguration(config.values.copy(thinking = option.value)); configurationPanel = null
                    }, modifier = Modifier.fillMaxWidth())
                }

            }
        }
        if (panel == "permissions" && config?.snapshot != null) SessionControlDialog(L10n.tr("新会话权限"), { configurationPanel = null }) {
            val closeAndApply = sheetCloseAction {
                onSaveConfiguration(config.values.copy(permissions = proposedPermissions)); configurationPanel = null
            }
            PermissionSettingChoices(config.snapshot.catalog.permissions, permissionCategory, proposedPermissions, config.values.permissions,
                enabled = state.e2eReady && config.requestId == null, modifier = Modifier.weight(1f), onCategory = { permissionCategory = it },
                onSelect = { id, value ->
                    proposedPermissions = proposedPermissions + (id to value)
                    if (id == "sandbox" && value == "dangerFullAccess") proposedPermissions = proposedPermissions + ("network" to "enabled")
                })
            config.snapshot.catalog.notice?.let { InlineInfoButton(L10n.hostText(it), L10n.tr("新会话权限")) }
            if (config.snapshot.catalog.permissions.isNotEmpty()) NeumorphTextButton(L10n.tr("应用到新会话"), filled = true,
                dismissOnClick = false, onClick = closeAndApply,
                enabled = state.e2eReady && config.requestId == null && proposedPermissions != config.values.permissions,
                modifier = Modifier.fillMaxWidth().padding(16.dp).testTag("draft-permissions-apply"))
        }
        if (directoryOpen) OrbisChoiceSheet(
            L10n.tr(if (browsingFolders) "工作目录" else "选择项目"),
            { directoryOpen = false },
        ) {
            if (!browsingFolders) {
                val root = state.projectlessWorkspaceRoot
                val allProjects = state.homeProjectPickerEntries().filterNot { codexDraft && it.cwd == root }
                val search = projectSearch.trim()
                val matches = if (search.isEmpty()) allProjects else allProjects.filter { project ->
                    project.label.contains(search, ignoreCase = true) ||
                        project.cwd.contains(search, ignoreCase = true)
                }
                // Four rows on entry; never expand the entire project catalog into a long modal.
                val visibleProjects = matches.take(if (search.isEmpty()) 4 else 6)
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (codexDraft) {
                        NeumorphTextButton(
                            text = L10n.tr("无项目的聊天"),
                            filled = projectless,
                            enabled = root != null,
                            onClick = {
                                root?.let { cwd = it; directoryOpen = false; focus.requestFocus() }
                            },
                            modifier = Modifier.fillMaxWidth().testTag("draft-projectless"),
                        )
                        if (root == null) {
                            if (state.sessionListRequests.isNotEmpty()) {
                                Text(L10n.tr("正在加载会话…"), style = MaterialTheme.typography.bodySmall)
                            } else {
                                state.sessionListError?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                                NeumorphTextButton(L10n.tr("重新读取"), onClick = onLoadProjects,
                                    enabled = state.e2eReady, dismissOnClick = false)
                            }
                        }
                    }
                    OutlinedTextField(
                        value = projectSearch,
                        onValueChange = { projectSearch = it },
                        modifier = Modifier.fillMaxWidth().testTag("draft-project-search"),
                        label = { Text(L10n.tr("搜索项目")) },
                        singleLine = true,
                        maxLines = 1,
                        colors = neumorphFieldColors(),
                    )
                    if (visibleProjects.isNotEmpty()) {
                        visibleProjects.forEach { project ->
                            NeumorphTextButton(
                                text = project.label,
                                onClick = { cwd = project.cwd; directoryOpen = false; focus.requestFocus() },
                                filled = project.cwd == cwd,
                                modifier = Modifier.fillMaxWidth().testTag("draft-recent-project"),
                            )
                        }
                    } else {
                        Text(L10n.tr(if (search.isEmpty()) "暂无最近项目" else "没有找到匹配的项目"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    NeumorphTextButton(
                        text = L10n.tr("浏览其他文件夹"),
                        onClick = { browsingFolders = true; onBrowse(cwd.takeIf(String::isNotBlank)) },
                        dismissOnClick = false,
                        modifier = Modifier.fillMaxWidth().testTag("draft-browse-other-folders"),
                    )
                }
            } else {
                RemoteDirectoryBrowser(workDirectory, state.e2eReady, onBrowse, onBrowseInto, onBrowseUp,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 440.dp))
                val browse = workDirectory
                NeumorphActionButton(text = L10n.tr("使用此目录"), onClick = {
                    browse?.path?.takeIf(String::isNotBlank)?.let { cwd = it; directoryOpen = false }
                }, enabled = browse != null && !browse.isLoading && browse.error == null && !browse.path.isNullOrBlank(),
                    modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

/** Fixed slots use the shared surface and type scale; full values remain available to accessibility. */
@Composable
private fun DraftConfigurationButton(label: String, value: String?, panel: String, enabled: Boolean,
    modifier: Modifier = Modifier, accessibilityValue: String? = value, onClick: () -> Unit) {
    NeumorphSurface(modifier.testTag("draft-config-$panel").semantics {
        contentDescription = label
        accessibilityValue?.let { stateDescription = it }
    }, shape = RemoteUi.ControlShape, shadowScale = 0.5f, enabled = enabled, onClick = onClick) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val tint = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else LocalOrbisPalette.current.faint
            if (value != null) Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelSmall, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(value, Modifier.testTag("draft-config-$panel-value"),
                    style = if (panel == "model") MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleSmall,
                    color = if (enabled) MaterialTheme.colorScheme.onSurface else tint, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else {
                Icon(OrbisSymbols.Shield, null, Modifier.size(16.dp), tint = tint)
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = tint,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Icon(OrbisSymbols.KeyboardArrowDown, null, Modifier.size(14.dp), tint = tint)
        }
    }
}

/** Agents with a second native entry keep one emblem; the entry is a version beside it (ADR-0022, ADR-0076). */
internal fun agentFamily(kind: String): String = when (kind) { "codexDesktop" -> "codex"; "dshDesktop" -> "dsh"; KIMI_CODE_DESKTOP_KIND -> KIMI_CODE_KIND; else -> kind }
internal fun agentVariants(family: String): List<String> = when (family) {
    "codex" -> listOf("codex", "codexDesktop")
    "dsh" -> listOf("dsh", "dshDesktop")
    KIMI_CODE_KIND -> listOf(KIMI_CODE_KIND, KIMI_CODE_DESKTOP_KIND)
    else -> listOf(family)
}
internal fun agentVariantTitle(kind: String): String = when (kind) {
    "codex" -> "Codex CLI"
    "codexDesktop" -> CODEX_DESKTOP_LABEL
    "dsh" -> "DeepSeek Web"
    "dshDesktop" -> DEEPSEEK_DESKTOP_LABEL
    KIMI_CODE_KIND -> L10n.tr("Kimi Code Web")
    KIMI_CODE_DESKTOP_KIND -> agentTitle(kind)
    "openclaw" -> "OpenClaw"
    else -> agentTitle(kind)
}
