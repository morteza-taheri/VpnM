package vn.unlimit.vpngate.ui.screens.settings

import android.app.Activity
import android.content.Intent
import android.Manifest
import android.net.InetAddresses
import android.os.Build
import android.util.Patterns
import android.widget.Toast
import androidx.appcompat.app.AppCompatDelegate
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.FileUpload
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Launch
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Reorder
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.TextButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.preference.PreferenceManager
import de.blinkt.openvpn.core.OpenVPNService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import vn.unlimit.vpngate.App
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.activities.DetailActivity
import vn.unlimit.vpngate.activities.MainActivity
import vn.unlimit.vpngate.automode.AutoModeEngine
import vn.unlimit.vpngate.automode.AutoModeLogStore
import vn.unlimit.vpngate.automode.AutoModeProtocol
import vn.unlimit.vpngate.data.model.CollectorLog
import vn.unlimit.vpngate.history.NetworkType
import vn.unlimit.vpngate.history.WifiSsidAccess
import vn.unlimit.vpngate.provider.BaseProvider
import vn.unlimit.vpngate.repository.ManualCsvImport
import vn.unlimit.vpngate.repository.ServerListUpdateScheduler
import vn.unlimit.vpngate.ui.components.FlagImage
import vn.unlimit.vpngate.utils.DataUtil
import vn.unlimit.vpngate.utils.NotificationPolicy
import vn.unlimit.vpngate.utils.DnsPresets
import vn.unlimit.vpngate.utils.IranIpRulesRepository
import kotlinx.coroutines.CancellationException
import vn.unlimit.routing.IpCidr
import android.net.Uri
import androidx.compose.material3.CircularProgressIndicator
import vn.unlimit.vpngate.BuildConfig
import vn.unlimit.vpngate.update.AppUpdateChecker
import vn.unlimit.vpngate.update.AppUpdateDecision
import vn.unlimit.vpngate.ui.theme.ExtendedTheme
import vn.unlimit.vpngate.ui.theme.rememberWindowMetrics
import vn.unlimit.vpngate.utils.ExcludeAppsManager
import vn.unlimit.vpngate.viewmodels.ConnectionListViewModel
import java.text.DateFormat

/**
 * Index of the daily (24 h) entry in `DataUtil.serverListUpdateIntervalOptions`.
 * Used only as a UI fallback if the stored value somehow matches no option; the
 * default itself is `DataUtil.DEFAULT_SERVER_LIST_UPDATE_INTERVAL_HOURS`.
 */
private const val DEFAULT_SERVER_UPDATE_INTERVAL_INDEX = 5

/**
 * Redesigned Settings screen: sleek, well-ordered Material 3 layout with compact
 * card groups, clean typography, consistent icons, and dialog pickers.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    onNavigateHomeRequested: () -> Unit,
) {
    val metrics = rememberWindowMetrics()
    val context = LocalContext.current
    // v1.0.71: resource lookups below go through LocalResources rather than
    // LocalContext.current so they stay configuration-aware. `context` is kept
    // for the non-resource uses (Toast, intents, managers); the older
    // `context.getString(...)` calls in this file are the pre-existing
    // LocalContextGetResourceValueCall backlog, which this change does not add
    // to.
    val resources = LocalResources.current
    val app = context.applicationContext as App
    val dataUtil = remember { app.dataUtil!! }
    val prefs = remember {
        PreferenceManager.getDefaultSharedPreferences(context)
    }
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val excludeAppsManager = remember { ExcludeAppsManager(context) }

    // Emergency bootstrap sources: automatically fetched on first launch when the
    // local server list is empty, and fetchable anytime via the manual Fetch button.
    val connectionListViewModel: ConnectionListViewModel = viewModel()
    val emergencySources by connectionListViewModel.emergencySources.collectAsState()
    val emergencyFetchBusy by connectionListViewModel.emergencyFetchBusy.collectAsState()
    var emergencyUrlInput by remember { mutableStateOf("") }
    var emergencyLabelInput by remember { mutableStateOf("") }

    // Manual & CSV imported servers
    val manualServers by connectionListViewModel.manualServers.collectAsState()
    val importedServers by connectionListViewModel.importedServers.collectAsState()
    var csvTextInput by remember { mutableStateOf("") }
    var importSummary by remember { mutableStateOf<String?>(null) }
    var importBusy by remember { mutableStateOf(false) }

    // App update check state (consolidated under Updates & Server Sources)
    var updateCheckBusy by remember { mutableStateOf(false) }
    var updateCheckDecision by remember { mutableStateOf<AppUpdateDecision?>(null) }

    // ---- Setting states
    var notifySpeed by remember {
        mutableStateOf(dataUtil.getBooleanSetting(DataUtil.SETTING_NOTIFY_SPEED, DataUtil.DEFAULT_NOTIFY_SPEED))
    }
    var notifyDisconnectErrors by remember {
        mutableStateOf(dataUtil.getDisconnectNotificationsEnabled())
    }
    var notifyAutoModeProgress by remember {
        mutableStateOf(dataUtil.getBooleanSetting(
            DataUtil.SETTING_NOTIFY_AUTO_MODE_PROGRESS,
            DataUtil.DEFAULT_NOTIFY_AUTO_MODE_PROGRESS,
        ))
    }
    var downloadVpnGateCsv by remember { mutableStateOf(dataUtil.getDownloadVpnGateCsv()) }
    var excludeRussia by remember { mutableStateOf(dataUtil.getBooleanSetting(DataUtil.SETTING_EXCLUDE_RUSSIA, true)) }
    var autoModeExcludedCountries by remember { mutableStateOf(dataUtil.getAutoModeExcludedCountries()) }
    var availableCountries by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var excludeCountryMenuExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        availableCountries = withContext(Dispatchers.IO) { AutoModeEngine.availableCountries() }
    }
    var useCustomDns by remember { mutableStateOf(dataUtil.getBooleanSetting(DataUtil.USE_CUSTOM_DNS, false)) }
    // Defaults shown for the fields when nothing is stored yet. These are only
    // *applied* to the tunnel when Custom DNS is ON, so a fresh install keeps
    // the app's existing default DNS behavior.
    var dns1 by remember {
        mutableStateOf(dataUtil.getStringSetting(DataUtil.CUSTOM_DNS_IP_1, DnsPresets.DEFAULT.primary) ?: "")
    }
    var dns2 by remember {
        mutableStateOf(dataUtil.getStringSetting(DataUtil.CUSTOM_DNS_IP_2, DnsPresets.DEFAULT.secondary) ?: "")
    }
    // Which preset the current address pair corresponds to (CUSTOM when hand-typed).
    var dnsPresetId by remember { mutableStateOf(DnsPresets.idFor(dns1, dns2)) }
    var useDomain by remember { mutableStateOf(dataUtil.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false)) }
    var splitRoutingEnabled by remember {
        mutableStateOf(dataUtil.getBooleanSetting(DataUtil.SETTING_SPLIT_ROUTING_ENABLED, true))
    }
    var splitRoutingCidrs by remember {
        mutableStateOf(dataUtil.getStringSetting(DataUtil.SETTING_SPLIT_ROUTING_BYPASS_CIDRS, "") ?: "")
    }
    val iranIpRulesRepository = remember { IranIpRulesRepository(context) }
    var useIranIpSource by remember {
        mutableStateOf(dataUtil.getBooleanSetting(DataUtil.SETTING_SPLIT_ROUTING_USE_IRAN_IPS, true))
    }
    var iranIpSnapshot by remember { mutableStateOf(iranIpRulesRepository.loadCachedSnapshot()) }
    var iranIpRefreshBusy by remember { mutableStateOf(false) }

    // First-run bootstrap: obtain a validated Iranian IP snapshot automatically
    // when Split Routing is enabled and no last-known-good cache exists.
    LaunchedEffect(splitRoutingEnabled, useIranIpSource) {
        if (splitRoutingEnabled && useIranIpSource && iranIpSnapshot == null && !iranIpRefreshBusy) {
            iranIpRefreshBusy = true
            try {
                iranIpSnapshot = iranIpRulesRepository.refresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep VPN startup and Settings usable; a later visit or manual
                // refresh can retry, and no invalid/partial cache is installed.
            } finally {
                iranIpRefreshBusy = false
            }
        }
    }
    var startupScreenIndex by remember {
        mutableStateOf(dataUtil.getIntSetting(DataUtil.SETTING_STARTUP_SCREEN, 0).coerceIn(0, 2))
    }
    var themeIndex by remember {
        mutableStateOf(dataUtil.getIntSetting(DataUtil.SETTING_THEME, 2).coerceIn(0, 2))
    }
    var languageIndex by remember {
        mutableStateOf(
            when (AppCompatDelegate.getApplicationLocales().toLanguageTags()) {
                "fa" -> 2
                "en" -> 1
                else -> 0
            },
        )
    }
    var developerMode by remember { mutableStateOf(dataUtil.getDeveloperMode()) }
    var recordWifiSsid by remember {
        mutableStateOf(WifiSsidAccess.isEnabled(context) && WifiSsidAccess.hasPermission(context))
    }
    var showWifiSsidConsent by remember { mutableStateOf(false) }
    val wifiSsidPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        val granted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true
        if (granted) WifiSsidAccess.setEnabled(context, true)
        else (context.applicationContext as? App)?.disableWifiSsidRecording()
            ?: WifiSsidAccess.setEnabled(context, false)
        recordWifiSsid = granted
    }
    LaunchedEffect(Unit) {
        if (WifiSsidAccess.isEnabled(context) && !WifiSsidAccess.hasPermission(context)) {
            (context.applicationContext as? App)?.disableWifiSsidRecording() ?: WifiSsidAccess.setEnabled(context, false)
            recordWifiSsid = false
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME &&
                WifiSsidAccess.isEnabled(context) && !WifiSsidAccess.hasPermission(context)
            ) {
                // Permission revoked in Android Settings: fail closed immediately.
                (context.applicationContext as? App)?.disableWifiSsidRecording() ?: WifiSsidAccess.setEnabled(context, false)
                recordWifiSsid = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    var excludedAppsCount by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        excludedAppsCount = withContext(Dispatchers.IO) {
            excludeAppsManager.getExcludedAppsCount()
        }
    }
    var showExcludedApps by remember { mutableStateOf(false) }
    var autoTimeout by remember { mutableStateOf(dataUtil.getAutoModeTimeoutSeconds()) }
    // v1.0.88: how many times Auto Mode may re-dial one server before moving on.
    var autoMaxAttempts by remember { mutableStateOf(dataUtil.getAutoMaxAttemptsPerServer()) }
    var showAutoMaxAttemptsPicker by remember { mutableStateOf(false) }
    // v1.0.52 (§1.6.44) TASK B.1: the "Auto-Reconnect in Auto Mode" switch moved
    // to the Auto Connect screen (AutoModeScreen.kt). It keeps the same
    // persisted key and the same default, so this is a move, not a behaviour
    // change — and a value already stored by the user keeps applying.
    //
    // v1.0.52 TASK A.1: the "try tunnel first for server-list update" switch was
    // REMOVED. Collector routing is fully automatic; the collector measures
    // which transport works instead of asking the user to declare it.
    // SoftEther tuning state & dialogs live in SoftEtherSettingsSection.kt.
    // Scheduled server list refresh interval, in hours (1..24, default 12).
    var serverUpdateInterval by remember {
        mutableStateOf(dataUtil.getServerListUpdateIntervalHours())
    }
    // Operator-configurable server-list refresh deadline (10..180 s, default 45).
    var serverUpdateTimeout by remember {
        mutableStateOf(dataUtil.getServerListUpdateTimeoutSeconds())
    }

    // Dialog picker visibility
    var showThemePicker by remember { mutableStateOf(false) }
    var showLanguagePicker by remember { mutableStateOf(false) }
    var showStartupPicker by remember { mutableStateOf(false) }
    var showWifiProtocolPriorityDialog by remember { mutableStateOf(false) }
    var showCellularProtocolPriorityDialog by remember { mutableStateOf(false) }
    var showAutoTimeoutPicker by remember { mutableStateOf(false) }
    // BLOCK v1.0.86: operator-configurable server-list ceiling.
    var serverListCap by remember { mutableStateOf(dataUtil!!.getServerListCap()) }
    var showServerListCapPicker by remember { mutableStateOf(false) }
    var showPurgeServersConfirm by remember { mutableStateOf(false) }
    var showServerUpdateIntervalPicker by remember { mutableStateOf(false) }
    var showServerUpdateTimeoutPicker by remember { mutableStateOf(false) }
    var settingsReloadKey by remember { mutableIntStateOf(0) }

    val serverUpdateIntervalOptions = remember { dataUtil.serverListUpdateIntervalOptions }
    val serverUpdateIntervalLabels = serverUpdateIntervalOptions.map { hours ->
        when (hours) {
            1 -> stringResource(R.string.setting_server_update_interval_1h)
            24 -> stringResource(R.string.setting_server_update_interval_24h)
            168 -> stringResource(R.string.setting_server_update_interval_168h)
            else -> stringResource(R.string.setting_server_update_interval_hours, hours)
        }
    }

    val applyNextConnectionNote = stringResource(R.string.setting_apply_on_next_connection_time)
    val showImportOptions = remember { App.isImportToOpenVPN }

    val startupScreens = listOf(
        stringResource(R.string.startup_screen_auto),
        stringResource(R.string.startup_screen_list),
        stringResource(R.string.startup_screen_status),
    )
    val themeNames = listOf(
        stringResource(R.string.setting_theme_system),
        stringResource(R.string.setting_theme_light),
        stringResource(R.string.setting_theme_dark),
    )
    val languageNames = listOf(
        stringResource(R.string.setting_language_system),
        "English",
        "فارسی",
    )

    fun clearListServerCache(showToast: Boolean) {
        scope.launch {
            // v1.0.54 (§1.6.47) PART 2.3: the one manual cache control. It
            // clears transient files only (app cacheDir + a legacy marker) and
            // has no database access, so the server dataset, imported/manual
            // servers, emergency sources, excluded apps and settings are all
            // untouched.
            val ok = withContext(Dispatchers.IO) { dataUtil.clearTransientCache() }
            if (ok) {
                if (showToast) {
                    Toast.makeText(context, context.getString(R.string.setting_clear_cache_success), Toast.LENGTH_SHORT).show()
                }
                withContext(Dispatchers.IO) {
                    context.sendBroadcast(Intent(BaseProvider.ACTION.ACTION_CLEAR_CACHE))
                }
            } else if (showToast) {
                Toast.makeText(context, context.getString(R.string.setting_clear_cache_error), Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * v1.0.54 (§1.6.49) PART 4: runs one import and returns the single line the
     * user sees — accepted/rejected counts plus the first few reasons.
     *
     * Every reason string comes from the parser's own verdict; nothing here
     * invents a cause. Content is never logged and never echoed back, because a
     * pasted profile can contain a private address.
     */
    suspend fun runImport(text: String): String {
        val outcome = connectionListViewModel.importManualCsv(text)
        val result = outcome.parse
        return when (result) {
            is ManualCsvImport.Result.Success -> {
                // REQ-RETENTION-003/004 (v1.0.71): the counts come from what the
                // quota-aware store actually persisted, not from how many rows
                // the parser recognised — otherwise a full manual quota would
                // read as a successful import of rows that were never stored.
                val stored = outcome.stored
                // SEC-F11: a write that never reached disk is a failure, not
                // "0 imported, N rejected". Say so before any count summary.
                if (stored != null && !stored.persisted) {
                    return context.getString(R.string.manual_server_storage_failed)
                }
                val imported = stored?.stored ?: 0
                val rejected = result.rejectedCount + (stored?.quotaRejected ?: 0)
                val base = context.getString(
                    R.string.manual_server_result,
                    imported,
                    rejected,
                )
                val withReasons = if (result.rejectedReasons.isEmpty()) {
                    base
                } else {
                    base + " — " + context.getString(
                        R.string.manual_server_reject_reasons,
                        result.rejectedReasons.joinToString("; "),
                    )
                }
                if (stored != null && stored.quotaRejected > 0) {
                    withReasons + "\n" + resources.getString(
                        R.string.manual_server_quota_reached,
                        stored.manualCount,
                        stored.quota,
                        stored.totalCapacity,
                    )
                } else {
                    withReasons
                }
            }
            is ManualCsvImport.Result.Failure -> when (result.reason) {
                ManualCsvImport.Reason.TOO_LARGE ->
                    context.getString(R.string.manual_server_too_large)
                ManualCsvImport.Reason.TOO_MANY_ROWS ->
                    context.getString(R.string.manual_server_too_many_rows, ManualCsvImport.MAX_ROWS)
                ManualCsvImport.Reason.UNRECOGNIZED ->
                    context.getString(R.string.manual_server_unrecognized)
                ManualCsvImport.Reason.EMPTY,
                ManualCsvImport.Reason.NO_VALID_ROWS ->
                    context.getString(R.string.manual_server_import_failed)
                ManualCsvImport.Reason.PARSE_ERROR ->
                    context.getString(R.string.manual_server_import_error) +
                        (result.detail?.let { ": $it" } ?: "")
            }
        }
    }

    // System document picker (SAF). The MIME filter includes */* on purpose:
    // messengers label CSV attachments inconsistently, and refusing a file the
    // user can see would be worse than parsing it and reporting "unrecognised".
    val csvPicker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        importBusy = true
        scope.launch {
            try {
                val readOutcome = withContext(Dispatchers.IO) {
                    try {
                        val input = context.contentResolver.openInputStream(uri)
                            ?: throw java.io.IOException("The selected document could not be opened")
                        val bytes = input.use {
                            readCappedUtf8(it, ManualCsvImport.MAX_BYTES)
                        }
                        if (bytes == null) {
                            null // The only null result is a confirmed size-limit violation.
                        } else {
                            val decoder = Charsets.UTF_8.newDecoder()
                                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                            Result.success(decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString())
                        }
                    } catch (error: Exception) {
                        Result.failure<String>(error)
                    }
                }
                importSummary = when {
                    readOutcome == null ->
                        context.getString(R.string.manual_server_too_large)
                    readOutcome.isFailure ->
                        context.getString(R.string.manual_server_import_error) +
                            (readOutcome.exceptionOrNull()?.javaClass?.simpleName?.let { ": $it" } ?: "")
                    else -> runImport(readOutcome.getOrThrow())
                }
            } finally {
                // A provider failure or parser/storage exception must never
                // leave the import controls permanently disabled.
                importBusy = false
            }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.primaryContainer),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Settings,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                stringResource(R.string.setting),
                                style = MaterialTheme.typography.titleLarge,
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background,
                    ),
                )
                HorizontalDivider(
                    thickness = 0.75.dp,
                    color = ExtendedTheme.cardBorder.copy(alpha = 0.65f),
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(
                start = metrics.screenPaddingHorizontal,
                top = 8.dp,
                end = metrics.screenPaddingHorizontal,
                bottom = 28.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // ---------------- 1. Connection & Protocols
            item {
                SettingsSection(
                    title = stringResource(R.string.settings_section_connection),
                    icon = Icons.Outlined.Hub,
                ) {
                    SettingSwitchRow(
                        title = stringResource(R.string.use_domain_label),
                        subtitle = stringResource(R.string.use_domain_hint),
                        icon = Icons.Outlined.Language,
                        checked = useDomain,
                        onChecked = {
                            useDomain = it
                            dataUtil.setBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, it)
                        },
                    )
                    SettingDivider()
                    key(settingsReloadKey) {
                        SoftEtherSettingsSection(
                            dataUtil = dataUtil,
                            onFeedback = { message ->
                                scope.launch { snackbarHostState.showSnackbar(message) }
                            },
                        )
                        SettingDivider()
                        SstpSettingsSection(
                            onFeedback = { message ->
                                scope.launch { snackbarHostState.showSnackbar(message) }
                            },
                        )
                        SettingDivider()
                        OpenVpnSettingsSection(
                            dataUtil = dataUtil,
                            onFeedback = { message ->
                                scope.launch { snackbarHostState.showSnackbar(message) }
                            },
                        )
                    }
                    SettingDivider()
                    SettingActionRow(
                        title = stringResource(R.string.setting_excluded_apps_label),
                        subtitle = stringResource(R.string.exclude_apps_text, excludedAppsCount),
                        icon = Icons.Outlined.Apps,
                        onClick = { showExcludedApps = true },
                    )
                }
            }

            // ---------------- 2. Auto Connect
            item {
                SettingsSection(
                    title = stringResource(R.string.auto_mode),
                    icon = Icons.Outlined.Reorder,
                ) {
                    SettingValueRow(
                        title = stringResource(R.string.setting_auto_protocol_priority_wifi),
                        value = dataUtil.getAutoModeProtocolPriority(NetworkType.WIFI)
                            .joinToString(" → ") { it.id.lowercase().replace('_', ' ') }
                            .ifEmpty { stringResource(R.string.setting_auto_protocol_priority_none) },
                        icon = Icons.Outlined.Reorder,
                        onClick = { showWifiProtocolPriorityDialog = true },
                    )
                    SettingDivider()
                    SettingValueRow(
                        title = stringResource(R.string.setting_auto_protocol_priority_mobile_data),
                        value = dataUtil.getAutoModeProtocolPriority(NetworkType.CELLULAR)
                            .joinToString(" → ") { it.id.lowercase().replace('_', ' ') }
                            .ifEmpty { stringResource(R.string.setting_auto_protocol_priority_none) },
                        icon = Icons.Outlined.Reorder,
                        onClick = { showCellularProtocolPriorityDialog = true },
                    )
                    SettingDivider()
                    SettingValueRow(
                        title = stringResource(R.string.setting_auto_timeout_label),
                        subtitle = stringResource(R.string.setting_auto_timeout_subtitle),
                        value = "$autoTimeout s",
                        icon = Icons.Outlined.Timer,
                        onClick = { showAutoTimeoutPicker = true },
                    )
                    SettingDivider()
                    SettingValueRow(
                        title = stringResource(R.string.setting_auto_max_attempts_label),
                        subtitle = stringResource(R.string.setting_auto_max_attempts_subtitle),
                        value = stringResource(
                            R.string.setting_auto_max_attempts_value,
                            autoMaxAttempts,
                        ),
                        icon = Icons.Outlined.Refresh,
                        onClick = { showAutoMaxAttemptsPicker = true },
                    )
                }
            }

            // ---------------- 3. DNS & Split Routing
            if (!showImportOptions) {
                item {
                    SettingsSection(
                        title = stringResource(R.string.dns_setting_label),
                        icon = Icons.Outlined.Dns,
                    ) {
                        SettingSwitchRow(
                            title = stringResource(R.string.dns_setting_label),
                            subtitle = stringResource(R.string.dns_setting_hint),
                            icon = Icons.Outlined.Dns,
                            checked = useCustomDns,
                            onChecked = {
                                useCustomDns = it
                                dataUtil.setBooleanSetting(DataUtil.USE_CUSTOM_DNS, it)
                                prefs.edit().apply {
                                    if (it) {
                                        putBoolean(kittoku.osc.preference.OscPrefKey.DNS_DO_USE_CUSTOM_SERVER.toString(), true)
                                        putString(
                                            kittoku.osc.preference.OscPrefKey.DNS_CUSTOM_ADDRESS.toString(),
                                            dns1.ifEmpty { DnsPresets.DEFAULT.primary },
                                        )
                                        putString(
                                            kittoku.osc.preference.OscPrefKey.DNS_CUSTOM_ADDRESS_SECONDARY.toString(),
                                            dns2.ifEmpty { DnsPresets.DEFAULT.secondary },
                                        )
                                    } else {
                                        remove(kittoku.osc.preference.OscPrefKey.DNS_CUSTOM_ADDRESS.toString())
                                        remove(kittoku.osc.preference.OscPrefKey.DNS_CUSTOM_ADDRESS_SECONDARY.toString())
                                        putBoolean(kittoku.osc.preference.OscPrefKey.DNS_DO_USE_CUSTOM_SERVER.toString(), false)
                                    }
                                }.apply()
                            },
                        )
                        AnimatedVisibility(
                            visible = useCustomDns,
                            enter = expandVertically() + fadeIn(),
                            exit = shrinkVertically() + fadeOut(),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 16.dp, bottom = 12.dp, top = 4.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    stringResource(R.string.dns_preset_label),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                val presetOptions: List<Pair<String, String>> =
                                    DnsPresets.all.map { it.id to stringResource(it.labelRes) } +
                                        (DnsPresets.ID_CUSTOM to stringResource(R.string.dns_preset_custom))
                                presetOptions.forEach { (id, label) ->
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .selectable(
                                                selected = dnsPresetId == id,
                                                onClick = {
                                                    dnsPresetId = id
                                                    DnsPresets.byId(id)?.let { preset ->
                                                        dns1 = preset.primary
                                                        dns2 = preset.secondary
                                                    }
                                                },
                                            )
                                            .padding(vertical = 2.dp),
                                    ) {
                                        RadioButton(
                                            selected = dnsPresetId == id,
                                            onClick = {
                                                dnsPresetId = id
                                                DnsPresets.byId(id)?.let { preset ->
                                                    dns1 = preset.primary
                                                    dns2 = preset.secondary
                                                }
                                            },
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(label, style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                                OutlinedTextField(
                                    value = dns1,
                                    onValueChange = {
                                        dns1 = it
                                        dnsPresetId = DnsPresets.idFor(it, dns2)
                                    },
                                    label = { Text(stringResource(R.string.dns_ip_1)) },
                                    placeholder = { Text("9.9.9.9") },
                                    modifier = Modifier.fillMaxWidth(),
                                    singleLine = true,
                                    shape = RoundedCornerShape(12.dp),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                )
                                OutlinedTextField(
                                    value = dns2,
                                    onValueChange = {
                                        dns2 = it
                                        dnsPresetId = DnsPresets.idFor(dns1, it)
                                    },
                                    label = { Text(stringResource(R.string.dns_ip_2)) },
                                    placeholder = { Text("149.112.112.112") },
                                    modifier = Modifier.fillMaxWidth(),
                                    singleLine = true,
                                    shape = RoundedCornerShape(12.dp),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                )
                                Button(
                                    onClick = {
                                        fun isValidIp(ip: String): Boolean =
                                            if (ip.isEmpty()) true else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                                InetAddresses.isNumericAddress(ip)
                                            } else {
                                                @Suppress("DEPRECATION")
                                                Patterns.IP_ADDRESS.matcher(ip).matches()
                                            }
                                        if (isValidIp(dns1) && isValidIp(dns2)) {
                                            dataUtil.setStringSetting(DataUtil.CUSTOM_DNS_IP_1, dns1)
                                            dataUtil.setStringSetting(DataUtil.CUSTOM_DNS_IP_2, dns2)
                                            dataUtil.setStringSetting(
                                                DataUtil.CUSTOM_DNS_PRESET,
                                                DnsPresets.idFor(dns1, dns2),
                                            )
                                            prefs.edit()
                                                .putString(kittoku.osc.preference.OscPrefKey.DNS_CUSTOM_ADDRESS.toString(), dns1)
                                                .putString(
                                                    kittoku.osc.preference.OscPrefKey.DNS_CUSTOM_ADDRESS_SECONDARY.toString(),
                                                    dns2.ifEmpty { DnsPresets.DEFAULT.secondary },
                                                )
                                                .apply()
                                            scope.launch {
                                                snackbarHostState.showSnackbar(context.getString(R.string.apply))
                                            }
                                        } else {
                                            scope.launch {
                                                snackbarHostState.showSnackbar(
                                                    context.getString(R.string.dns_invalid_ip),
                                                )
                                            }
                                        }
                                    },
                                    modifier = Modifier.align(Alignment.End),
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Text(stringResource(R.string.apply))
                                }
                            }
                        }
                    }
                }
            }

            item {
                SettingsSection(
                    title = stringResource(R.string.setting_split_routing_title),
                    icon = Icons.Outlined.Settings,
                ) {
                    SettingSwitchRow(
                        title = stringResource(R.string.setting_split_routing_enabled),
                        subtitle = stringResource(R.string.setting_split_routing_hint),
                        icon = Icons.Outlined.Settings,
                        checked = splitRoutingEnabled,
                        onChecked = {
                            splitRoutingEnabled = it
                            dataUtil.setBooleanSetting(DataUtil.SETTING_SPLIT_ROUTING_ENABLED, it)
                        },
                    )
                    AnimatedVisibility(visible = splitRoutingEnabled) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SettingSwitchRow(
                                title = stringResource(R.string.setting_iran_ip_source_enabled),
                                subtitle = stringResource(R.string.setting_iran_ip_source_hint),
                                icon = Icons.Outlined.Dns,
                                checked = useIranIpSource,
                                onChecked = {
                                    useIranIpSource = it
                                    dataUtil.setBooleanSetting(DataUtil.SETTING_SPLIT_ROUTING_USE_IRAN_IPS, it)
                                },
                            )
                            Text(
                                iranIpSnapshot?.let { snapshot ->
                                    context.getString(
                                        R.string.setting_iran_ip_cache_summary,
                                        snapshot.ipv4Cidrs.size,
                                        snapshot.ipv6Cidrs.size,
                                        DateFormat.getDateTimeInstance().format(java.util.Date(snapshot.fetchedAtMillis)),
                                    )
                                } ?: stringResource(R.string.setting_iran_ip_cache_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Button(
                                enabled = !iranIpRefreshBusy,
                                onClick = {
                                    scope.launch {
                                        iranIpRefreshBusy = true
                                        try {
                                            iranIpSnapshot = iranIpRulesRepository.refresh()
                                            snackbarHostState.showSnackbar(
                                                context.getString(R.string.setting_iran_ip_refresh_success),
                                            )
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (error: Exception) {
                                            snackbarHostState.showSnackbar(
                                                context.getString(
                                                    R.string.setting_iran_ip_refresh_failed,
                                                    error.message ?: error.javaClass.simpleName,
                                                ),
                                            )
                                        } finally {
                                            iranIpRefreshBusy = false
                                        }
                                    }
                                },
                                modifier = Modifier.align(Alignment.End),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(
                                    if (iranIpRefreshBusy) {
                                        stringResource(R.string.setting_iran_ip_refreshing)
                                    } else {
                                        stringResource(R.string.setting_iran_ip_refresh)
                                    },
                                )
                            }
                            Text(
                                stringResource(R.string.setting_split_routing_cidrs_label),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            OutlinedTextField(
                                value = splitRoutingCidrs,
                                onValueChange = { splitRoutingCidrs = it },
                                modifier = Modifier.fillMaxWidth(),
                                placeholder = { Text("10.0.0.0/8\n192.168.0.0/16\n2001:db8::/32") },
                                minLines = 3,
                                maxLines = 6,
                                shape = RoundedCornerShape(12.dp),
                            )
                            Text(
                                stringResource(R.string.setting_split_routing_cidrs_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Button(
                                onClick = {
                                    val entries = splitRoutingCidrs
                                        .split(Regex("[,;\\r\\n]+"))
                                        .map { it.trim() }
                                        .filter { it.isNotEmpty() }
                                    val invalid = entries.filter { IpCidr.parse(it) == null }
                                    if (entries.size > DataUtil.MAX_SPLIT_ROUTING_CIDRS) {
                                        scope.launch {
                                            snackbarHostState.showSnackbar(context.getString(R.string.setting_split_routing_too_many))
                                        }
                                    } else if (invalid.isNotEmpty()) {
                                        scope.launch {
                                            snackbarHostState.showSnackbar(
                                                context.getString(R.string.setting_split_routing_invalid, invalid.first()),
                                            )
                                        }
                                    } else {
                                        val canonical = entries.mapNotNull { IpCidr.parse(it)?.toString() }
                                            .distinct()
                                            .joinToString("\n")
                                        splitRoutingCidrs = canonical
                                        dataUtil.setStringSetting(DataUtil.SETTING_SPLIT_ROUTING_BYPASS_CIDRS, canonical)
                                        scope.launch {
                                            snackbarHostState.showSnackbar(context.getString(R.string.setting_split_routing_saved))
                                        }
                                    }
                                },
                                modifier = Modifier.align(Alignment.End),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(stringResource(R.string.save))
                            }
                        }
                    }
                }
            }

            // ---------------- 4. Updates & Server Sources (consolidated)
            item {
                SettingsSection(
                    title = stringResource(R.string.settings_section_updates_sources),
                    icon = Icons.Outlined.CloudDownload,
                ) {
                    SettingActionRow(
                        title = stringResource(R.string.update_check_button),
                        subtitle = if (updateCheckBusy) {
                            stringResource(R.string.setting_app_update_checking)
                        } else {
                            stringResource(
                                R.string.update_check_button_subtitle,
                                BuildConfig.VERSION_NAME,
                                BuildConfig.VERSION_CODE,
                            )
                        },
                        icon = Icons.Outlined.Refresh,
                        actionLabel = if (updateCheckBusy) {
                            stringResource(R.string.setting_app_update_checking)
                        } else {
                            null
                        },
                        onClick = {
                            if (!updateCheckBusy) {
                                scope.launch {
                                    updateCheckBusy = true
                                    updateCheckDecision = try {
                                        withContext(Dispatchers.IO) {
                                            AppUpdateChecker().check()
                                        }
                                    } catch (e: Exception) {
                                        AppUpdateDecision.Unknown(e.message ?: "error")
                                    } finally {
                                        updateCheckBusy = false
                                    }
                                }
                            }
                        },
                    )
                    SettingDivider()
                    SettingValueRow(
                        title = stringResource(R.string.setting_server_update_interval_label),
                        value = serverUpdateIntervalLabels[
                            serverUpdateIntervalOptions.indexOf(serverUpdateInterval)
                                .takeIf { it >= 0 } ?: DEFAULT_SERVER_UPDATE_INTERVAL_INDEX
                        ],
                        subtitle = stringResource(R.string.setting_server_update_interval_subtitle),
                        icon = Icons.Outlined.Schedule,
                        onClick = { showServerUpdateIntervalPicker = true },
                    )
                    SettingDivider()
                    SettingValueRow(
                        title = stringResource(R.string.setting_server_update_timeout_label),
                        value = stringResource(R.string.setting_server_update_timeout_value, serverUpdateTimeout),
                        subtitle = stringResource(R.string.setting_server_update_timeout_subtitle),
                        icon = Icons.Outlined.Timer,
                        onClick = { showServerUpdateTimeoutPicker = true },
                    )
                    SettingDivider()
                    SettingSwitchRow(
                        title = stringResource(R.string.setting_download_vpn_gate_csv),
                        subtitle = stringResource(R.string.setting_download_vpn_gate_csv_hint),
                        icon = Icons.Outlined.CloudDownload,
                        checked = downloadVpnGateCsv,
                        onChecked = {
                            downloadVpnGateCsv = it
                            dataUtil.setDownloadVpnGateCsv(it)
                        },
                    )
                    SettingDivider()
                    SettingSwitchRow(
                        title = stringResource(R.string.setting_exclude_russia),
                        subtitle = stringResource(R.string.setting_exclude_russia_hint),
                        icon = Icons.Outlined.Language,
                        checked = excludeRussia,
                        onChecked = {
                            excludeRussia = it
                            dataUtil.setBooleanSetting(DataUtil.SETTING_EXCLUDE_RUSSIA, it)
                        },
                    )
                    SettingDivider()
                    AutoModeExcludedCountriesRow(
                        excludedCodes = autoModeExcludedCountries,
                        availableCountries = availableCountries,
                        menuExpanded = excludeCountryMenuExpanded,
                        onMenuExpandedChange = { excludeCountryMenuExpanded = it },
                        onAddCountry = { code ->
                            val updated = autoModeExcludedCountries + code.uppercase()
                            autoModeExcludedCountries = updated
                            dataUtil.setAutoModeExcludedCountries(updated)
                        },
                        onRemoveCountry = { code ->
                            val updated = autoModeExcludedCountries - code.uppercase()
                            autoModeExcludedCountries = updated
                            dataUtil.setAutoModeExcludedCountries(updated)
                        },
                        selectedAutoModeCountry = dataUtil.getStringSetting(
                            DataUtil.SETTING_AUTO_MODE_COUNTRY,
                            AutoModeEngine.COUNTRY_RANDOM,
                        ),
                    )
                    SettingDivider()
                    SettingValueRow(
                        title = stringResource(R.string.setting_server_list_cap_label),
                        subtitle = stringResource(
                            R.string.setting_server_list_cap_subtitle,
                            serverListCap / 2,
                        ),
                        value = context.getString(
                            R.string.setting_server_list_cap_value,
                            serverListCap,
                        ),
                        icon = Icons.Outlined.Dns,
                        onClick = { showServerListCapPicker = true },
                    )
                }
            }

            // ---------------- 5. Emergency & Import (manual Fetch button, NO enable/disable toggle)
            item {
                SettingsSection(
                    title = stringResource(R.string.settings_section_emergency_import),
                    icon = Icons.Outlined.FileUpload,
                ) {
                    Text(
                        text = stringResource(R.string.emergency_source_auto_empty_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                    // Prominent manual Fetch Emergency List button
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                    ) {
                        Button(
                            enabled = !emergencyFetchBusy,
                            onClick = {
                                scope.launch {
                                    val result = connectionListViewModel.fetchEmergencyServersNow(null)
                                    val message = when {
                                        result.fetchedCount > 0 -> context.getString(
                                            R.string.emergency_fetch_success,
                                            result.fetchedCount,
                                            result.totalStored,
                                        )
                                        !result.error.isNullOrBlank() -> context.getString(
                                            R.string.emergency_fetch_failed,
                                            result.error,
                                        )
                                        else -> context.getString(R.string.emergency_fetch_empty)
                                    }
                                    snackbarHostState.showSnackbar(message)
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            if (emergencyFetchBusy) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(stringResource(R.string.emergency_fetching))
                            } else {
                                Icon(
                                    imageVector = Icons.Outlined.CloudDownload,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(stringResource(R.string.emergency_fetch_now))
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    if (emergencySources.isEmpty()) {
                        Text(
                            text = stringResource(R.string.emergency_source_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    } else {
                        emergencySources.forEachIndexed { index, source ->
                            if (index > 0) {
                                SettingDivider()
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = source.label?.takeIf { it.isNotBlank() }
                                            ?: source.url,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (!source.label.isNullOrBlank()) {
                                        Text(
                                            text = source.url,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                // Per-source Fetch icon button replaces the old enable/disable Switch
                                IconButton(
                                    enabled = !emergencyFetchBusy,
                                    onClick = {
                                        scope.launch {
                                            val result = connectionListViewModel.fetchEmergencyServersNow(source.url)
                                            val message = when {
                                                result.fetchedCount > 0 -> context.getString(
                                                    R.string.emergency_fetch_success,
                                                    result.fetchedCount,
                                                    result.totalStored,
                                                )
                                                !result.error.isNullOrBlank() -> context.getString(
                                                    R.string.emergency_fetch_failed,
                                                    result.error,
                                                )
                                                else -> context.getString(R.string.emergency_fetch_empty)
                                            }
                                            snackbarHostState.showSnackbar(message)
                                        }
                                    },
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.CloudDownload,
                                        contentDescription = stringResource(R.string.emergency_fetch_source),
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        connectionListViewModel.removeEmergencySource(source.url)
                                    },
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.DeleteOutline,
                                        contentDescription = stringResource(R.string.emergency_source_remove),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                    val defaultEmergencyUrl = stringResource(R.string.default_emergency_source_url)
                    if (emergencySources.none { it.url == defaultEmergencyUrl }) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            TextButton(
                                onClick = {
                                    connectionListViewModel.addEmergencySource(
                                        defaultEmergencyUrl,
                                        context.getString(R.string.emergency_source_default_label),
                                    )
                                },
                            ) {
                                Text(stringResource(R.string.emergency_source_restore_default))
                            }
                        }
                    }
                    SettingDivider()
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = emergencyUrlInput,
                            onValueChange = { emergencyUrlInput = it },
                            label = { Text(stringResource(R.string.emergency_source_url_label)) },
                            placeholder = { Text("https://") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        )
                        OutlinedTextField(
                            value = emergencyLabelInput,
                            onValueChange = { emergencyLabelInput = it },
                            label = { Text(stringResource(R.string.emergency_source_label_label)) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                        )
                        Button(
                            onClick = {
                                val added = connectionListViewModel.addEmergencySource(
                                    emergencyUrlInput,
                                    emergencyLabelInput,
                                )
                                if (added) {
                                    emergencyUrlInput = ""
                                    emergencyLabelInput = ""
                                } else {
                                    scope.launch {
                                        snackbarHostState.showSnackbar(
                                            context.getString(R.string.emergency_source_invalid_url),
                                        )
                                    }
                                }
                            },
                            enabled = emergencyUrlInput.isNotBlank(),
                            modifier = Modifier.align(Alignment.End),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(stringResource(R.string.emergency_source_add))
                        }
                    }
                }
            }

            item {
                SettingsSection(
                    title = stringResource(R.string.manual_server_title),
                    icon = Icons.Outlined.FileUpload,
                ) {
                    Text(
                        text = stringResource(R.string.manual_server_summary),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                    if (importedServers.isEmpty() && manualServers.isEmpty()) {
                        Text(
                            text = stringResource(R.string.manual_server_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    } else {
                        importedServers.forEachIndexed { index, server ->
                            if (index > 0) SettingDivider()
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = server.hostName,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = buildString {
                                            append(server.ip ?: "")
                                            if (server.seTcpPort > 0) append(" · SE/TCP ${server.seTcpPort}")
                                            if (server.seUdpPort > 0) append(" · SE/UDP ${server.seUdpPort}")
                                            if (!server.openVpnConfigData.isNullOrBlank()) append(" · OpenVPN")
                                            if (server.isSSTPSupport) append(" · SSTP")
                                            if (server.isL2TPSupport) append(" · L2TP")
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                    )
                                }
                                Spacer(modifier = Modifier.width(12.dp))
                                IconButton(
                                    onClick = {
                                        connectionListViewModel.removeImportedServer(server.hostName)
                                    },
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.DeleteOutline,
                                        contentDescription = stringResource(R.string.manual_server_remove),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        manualServers.forEachIndexed { index, server ->
                            if (index > 0 || importedServers.isNotEmpty()) SettingDivider()
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = server.label?.takeIf { it.isNotBlank() }
                                            ?: "${server.host}:${server.port}",
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = "${server.host}:${server.port} · ${server.protocol}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                    )
                                }
                                Spacer(modifier = Modifier.width(12.dp))
                                Switch(
                                    checked = server.enabled,
                                    onCheckedChange = {
                                        connectionListViewModel.toggleManualServer(server.id, it)
                                    },
                                )
                                IconButton(
                                    onClick = {
                                        connectionListViewModel.removeManualServer(server.id)
                                    },
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.DeleteOutline,
                                        contentDescription = stringResource(R.string.manual_server_remove),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                    SettingDivider()
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = csvTextInput,
                            onValueChange = { csvTextInput = it },
                            label = { Text(stringResource(R.string.manual_server_paste_label)) },
                            placeholder = { Text(stringResource(R.string.manual_server_paste_hint)) },
                            modifier = Modifier.fillMaxWidth(),
                            minLines = 5,
                            maxLines = 10,
                            shape = RoundedCornerShape(12.dp),
                        )
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = {
                                    importBusy = true
                                    scope.launch {
                                        importSummary = runImport(csvTextInput)
                                        importBusy = false
                                    }
                                },
                                enabled = csvTextInput.isNotBlank() && !importBusy,
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(stringResource(R.string.manual_server_import_paste))
                            }
                            androidx.compose.material3.OutlinedButton(
                                onClick = {
                                    importSummary = null
                                    csvPicker.launch(arrayOf("text/csv", "text/plain", "*/*"))
                                },
                                enabled = !importBusy,
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(stringResource(R.string.manual_server_import_file))
                            }
                        }
                        importSummary?.let { summary ->
                            Text(
                                text = summary,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Text(
                            text = stringResource(R.string.manual_server_format_help),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // ---------------- 5b. Full-App Backup & Restore
            item {
                BackupSettingsSection(
                    onFeedback = { message ->
                        scope.launch { snackbarHostState.showSnackbar(message) }
                    },
                    onRestoreCompleted = {
                        notifySpeed = dataUtil.getBooleanSetting(DataUtil.SETTING_NOTIFY_SPEED, DataUtil.DEFAULT_NOTIFY_SPEED)
                        notifyDisconnectErrors = dataUtil.getDisconnectNotificationsEnabled()
                        notifyAutoModeProgress = dataUtil.getBooleanSetting(
                            DataUtil.SETTING_NOTIFY_AUTO_MODE_PROGRESS,
                            DataUtil.DEFAULT_NOTIFY_AUTO_MODE_PROGRESS,
                        )
                        downloadVpnGateCsv = dataUtil.getDownloadVpnGateCsv()
                        excludeRussia = dataUtil.getBooleanSetting(DataUtil.SETTING_EXCLUDE_RUSSIA, true)
                        autoModeExcludedCountries = dataUtil.getAutoModeExcludedCountries()
                        useCustomDns = dataUtil.getBooleanSetting(DataUtil.USE_CUSTOM_DNS, false)
                        dns1 = dataUtil.getStringSetting(DataUtil.CUSTOM_DNS_IP_1, DnsPresets.DEFAULT.primary) ?: ""
                        dns2 = dataUtil.getStringSetting(DataUtil.CUSTOM_DNS_IP_2, DnsPresets.DEFAULT.secondary) ?: ""
                        dnsPresetId = DnsPresets.idFor(dns1, dns2)
                        useDomain = dataUtil.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false)
                        splitRoutingEnabled = dataUtil.getBooleanSetting(DataUtil.SETTING_SPLIT_ROUTING_ENABLED, true)
                        splitRoutingCidrs = dataUtil.getStringSetting(DataUtil.SETTING_SPLIT_ROUTING_BYPASS_CIDRS, "") ?: ""
                        useIranIpSource = dataUtil.getBooleanSetting(DataUtil.SETTING_SPLIT_ROUTING_USE_IRAN_IPS, true)
                        startupScreenIndex = dataUtil.getIntSetting(DataUtil.SETTING_STARTUP_SCREEN, 0).coerceIn(0, 2)
                        themeIndex = dataUtil.getIntSetting(DataUtil.SETTING_THEME, 2).coerceIn(0, 2)
                        languageIndex = when (AppCompatDelegate.getApplicationLocales().toLanguageTags()) {
                            "fa" -> 2
                            "en" -> 1
                            else -> 0
                        }
                        developerMode = dataUtil.getDeveloperMode()
                        recordWifiSsid = WifiSsidAccess.isEnabled(context) && WifiSsidAccess.hasPermission(context)
                        autoTimeout = dataUtil.getAutoModeTimeoutSeconds()
                        autoMaxAttempts = dataUtil.getAutoMaxAttemptsPerServer()
                        serverUpdateInterval = dataUtil.getServerListUpdateIntervalHours()
                        serverUpdateTimeout = dataUtil.getServerListUpdateTimeoutSeconds()
                        serverListCap = dataUtil.getServerListCap()
                        connectionListViewModel.refreshImportedServers()
                        scope.launch {
                            excludedAppsCount = withContext(Dispatchers.IO) { excludeAppsManager.getExcludedAppsCount() }
                            availableCountries = withContext(Dispatchers.IO) { AutoModeEngine.availableCountries() }
                        }
                        settingsReloadKey++
                    },
                )
            }

            // ---------------- 6. Storage & Maintenance
            item {
                SettingsSection(
                    title = stringResource(R.string.settings_section_maintenance),
                    icon = Icons.Outlined.DeleteOutline,
                ) {
                    SettingActionRow(
                        title = stringResource(R.string.setting_cache_clear_label),
                        subtitle = stringResource(R.string.setting_cache_clear_subtitle),
                        icon = Icons.Outlined.DeleteOutline,
                        actionLabel = stringResource(R.string.setting_cache_clear),
                        onClick = { clearListServerCache(true) },
                    )
                    SettingDivider()
                    SettingActionRow(
                        title = stringResource(R.string.setting_purge_servers_label),
                        subtitle = stringResource(R.string.setting_purge_servers_subtitle),
                        icon = Icons.Outlined.DeleteOutline,
                        onClick = { showPurgeServersConfirm = true },
                    )
                }
            }

            // ---------------- 7. Notifications
            item {
                SettingsSection(
                    title = stringResource(R.string.settings_section_notifications),
                    icon = Icons.Outlined.Notifications,
                ) {
                    SettingSwitchRow(
                        title = stringResource(R.string.enable_notification_speed),
                        subtitle = stringResource(R.string.enable_notification_speed_hint),
                        icon = Icons.Outlined.Speed,
                        checked = notifySpeed,
                        onChecked = {
                            notifySpeed = it
                            Toast.makeText(context, applyNextConnectionNote, Toast.LENGTH_SHORT).show()
                            dataUtil.setBooleanSetting(DataUtil.SETTING_NOTIFY_SPEED, it)
                        },
                    )
                    SettingDivider()
                    SettingSwitchRow(
                        title = stringResource(R.string.setting_disconnect_notifications),
                        subtitle = stringResource(R.string.setting_disconnect_notifications_hint),
                        icon = Icons.Outlined.Notifications,
                        checked = notifyDisconnectErrors,
                        onChecked = {
                            notifyDisconnectErrors = it
                            dataUtil.setBooleanSetting(DataUtil.SETTING_NOTIFY_DISCONNECT_ERRORS, it)
                            NotificationPolicy.applyNotificationPreferences(dataUtil, context)
                        },
                    )
                    SettingDivider()
                    SettingSwitchRow(
                        title = stringResource(R.string.setting_auto_mode_progress_notification),
                        subtitle = stringResource(R.string.setting_auto_mode_progress_notification_hint),
                        icon = Icons.Outlined.Notifications,
                        checked = notifyAutoModeProgress,
                        onChecked = {
                            notifyAutoModeProgress = it
                            dataUtil.setBooleanSetting(DataUtil.SETTING_NOTIFY_AUTO_MODE_PROGRESS, it)
                            NotificationPolicy.applyNotificationPreferences(dataUtil, context)
                        },
                    )
                }
            }

            // ---------------- 8. Appearance & General
            item {
                SettingsSection(
                    title = stringResource(R.string.settings_section_appearance),
                    icon = Icons.Outlined.Palette,
                ) {
                    SettingValueRow(
                        title = stringResource(R.string.setting_startup_screen),
                        value = startupScreens[startupScreenIndex],
                        icon = Icons.Outlined.Launch,
                        onClick = { showStartupPicker = true },
                    )
                    SettingDivider()
                    SettingValueRow(
                        title = stringResource(R.string.setting_language_label),
                        value = languageNames[languageIndex],
                        icon = Icons.Outlined.Translate,
                        onClick = { showLanguagePicker = true },
                    )
                    SettingDivider()
                    SettingValueRow(
                        title = stringResource(R.string.setting_theme_label),
                        value = themeNames[themeIndex],
                        subtitle = stringResource(R.string.setting_theme_subtitle),
                        icon = Icons.Outlined.Palette,
                        onClick = { showThemePicker = true },
                    )
                }
            }

            // ---------------- 9. Privacy & Advanced
            item {
                SettingsSection(
                    title = stringResource(R.string.settings_section_privacy_advanced),
                    icon = Icons.Outlined.Code,
                ) {
                    SettingSwitchRow(
                        title = stringResource(R.string.setting_wifi_ssid_history_label),
                        subtitle = stringResource(R.string.setting_wifi_ssid_history_summary),
                        icon = Icons.Outlined.Wifi,
                        checked = recordWifiSsid,
                        onChecked = { enabled ->
                            if (enabled) showWifiSsidConsent = true
                            else {
                                (context.applicationContext as? App)?.disableWifiSsidRecording()
                                    ?: WifiSsidAccess.setEnabled(context, false)
                                recordWifiSsid = false
                            }
                        },
                    )
                    SettingDivider()
                    SettingSwitchRow(
                        title = stringResource(R.string.setting_developer_mode_label),
                        subtitle = stringResource(R.string.setting_developer_mode_enhanced_hint),
                        icon = Icons.Outlined.Code,
                        checked = developerMode,
                        onChecked = {
                            developerMode = it
                            dataUtil.setDeveloperMode(it)
                            CollectorLog.enabled = it
                            AutoModeLogStore.setPaused(!it)
                        },
                    )
                }
            }
        }
    }

    // The app-level consent is deliberately separate from Android's permission
    // dialog: no permission is requested until the user explicitly opts in.
    if (showWifiSsidConsent) {
        AlertDialog(
            onDismissRequest = { showWifiSsidConsent = false },
            title = { Text(stringResource(R.string.setting_wifi_ssid_consent_title)) },
            text = { Text(stringResource(R.string.setting_wifi_ssid_consent_message)) },
            confirmButton = {
                TextButton(onClick = {
                    showWifiSsidConsent = false
                    if (WifiSsidAccess.hasPermission(context)) {
                        WifiSsidAccess.setEnabled(context, true)
                        recordWifiSsid = true
                    } else {
                        wifiSsidPermissionLauncher.launch(
                            arrayOf(
                                Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION,
                            ),
                        )
                    }
                }) { Text(stringResource(R.string.apply)) }
            },
            dismissButton = {
                TextButton(onClick = { showWifiSsidConsent = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    updateCheckDecision?.let { decision ->
        val titleRes: Int
        val bodyText: String
        when (decision) {
            is AppUpdateDecision.UpToDate -> {
                titleRes = R.string.update_check_up_to_date_title
                bodyText = stringResource(
                    R.string.update_check_up_to_date_body,
                    BuildConfig.VERSION_NAME,
                    BuildConfig.VERSION_CODE,
                )
            }
            is AppUpdateDecision.UpdateAvailable -> {
                titleRes = R.string.update_check_available_title
                bodyText = stringResource(
                    R.string.update_check_available_body,
                    decision.manifest.versionName,
                    decision.manifest.versionCode,
                )
            }
            is AppUpdateDecision.Unknown -> {
                titleRes = R.string.update_check_failed_title
                bodyText = stringResource(R.string.update_check_failed_body)
            }
        }
        AlertDialog(
            onDismissRequest = { updateCheckDecision = null },
            shape = RoundedCornerShape(26.dp),
            title = { Text(stringResource(titleRes)) },
            text = { Text(bodyText) },
            confirmButton = {
                if (decision is AppUpdateDecision.UpdateAvailable) {
                    TextButton(onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(decision.manifest.releasePageUrl)),
                            )
                        }
                        updateCheckDecision = null
                    }) { Text(stringResource(R.string.update_check_open_page)) }
                } else {
                    TextButton(onClick = { updateCheckDecision = null }) {
                        Text(stringResource(R.string.update_check_later))
                    }
                }
            },
            dismissButton = if (decision is AppUpdateDecision.UpdateAvailable) {
                {
                    TextButton(onClick = { updateCheckDecision = null }) {
                        Text(stringResource(R.string.update_check_later))
                    }
                }
            } else {
                null
            },
        )
    }

    // ---- Dialog Pickers

    if (showStartupPicker) {
        SingleChoiceDialog(
            title = stringResource(R.string.setting_startup_screen),
            options = startupScreens,
            selectedIndex = startupScreenIndex,
            onSelect = { index ->
                startupScreenIndex = index
                dataUtil.setIntSetting(DataUtil.SETTING_STARTUP_SCREEN, index)
                OpenVPNService.setNotificationActivityClass(
                    if (index == 2) DetailActivity::class.java
                    else MainActivity::class.java,
                )
            },
            onDismiss = { showStartupPicker = false },
        )
    }

    if (showLanguagePicker) {
        SingleChoiceDialog(
            title = stringResource(R.string.setting_language_label),
            options = languageNames,
            selectedIndex = languageIndex,
            onSelect = { index ->
                languageIndex = index
                val locales = when (index) {
                    1 -> LocaleListCompat.forLanguageTags("en")
                    2 -> LocaleListCompat.forLanguageTags("fa")
                    else -> LocaleListCompat.getEmptyLocaleList()
                }
                AppCompatDelegate.setApplicationLocales(locales)
            },
            onDismiss = { showLanguagePicker = false },
        )
    }

    if (showThemePicker) {
        SingleChoiceDialog(
            title = stringResource(R.string.setting_theme_label),
            options = themeNames,
            selectedIndex = themeIndex,
            onSelect = { index ->
                if (themeIndex != index) {
                    themeIndex = index
                    dataUtil.setIntSetting(DataUtil.SETTING_THEME, index)
                    val mode = when (index) {
                        1 -> AppCompatDelegate.MODE_NIGHT_NO
                        2 -> AppCompatDelegate.MODE_NIGHT_YES
                        else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                    }
                    AppCompatDelegate.setDefaultNightMode(mode)
                    (context as? Activity)?.recreate()
                }
            },
            onDismiss = { showThemePicker = false },
        )
    }

    if (showWifiProtocolPriorityDialog) {
        ProtocolPriorityDialog(
            dataUtil = dataUtil,
            networkType = NetworkType.WIFI,
            onDismiss = { showWifiProtocolPriorityDialog = false },
        )
    }
    if (showCellularProtocolPriorityDialog) {
        ProtocolPriorityDialog(
            dataUtil = dataUtil,
            networkType = NetworkType.CELLULAR,
            onDismiss = { showCellularProtocolPriorityDialog = false },
        )
    }

    if (showAutoTimeoutPicker) {
        // The diagnostic minimum is 5 seconds; DataUtil applies the same 5..30
        // clamp on both read and write. The fresh-install default remains 8 s.
        val values = (5..30).toList()
        SingleChoiceDialog(
            title = stringResource(R.string.setting_auto_timeout_label),
            options = values.map { "$it seconds" },
            selectedIndex = values.indexOf(autoTimeout).let { if (it < 0) values.indexOf(8) else it },
            onSelect = { index ->
                autoTimeout = values[index]
                dataUtil.setAutoModeTimeoutSeconds(values[index])
            },
            onDismiss = { showAutoTimeoutPicker = false },
        )
    }

    if (showAutoMaxAttemptsPicker) {
        // v1.0.88: 1..10, default 2. `autoMaxAttempts` comes from
        // DataUtil.getAutoMaxAttemptsPerServer(), which clamps on read, so
        // `indexOf` always finds a valid index.
        val values = (DataUtil.MIN_AUTO_MAX_ATTEMPTS_PER_SERVER..
            DataUtil.MAX_AUTO_MAX_ATTEMPTS_PER_SERVER).toList()
        SingleChoiceDialog(
            title = stringResource(R.string.setting_auto_max_attempts_label),
            options = values.map { stringResource(R.string.setting_auto_max_attempts_value, it) },
            selectedIndex = values.indexOf(autoMaxAttempts)
                .let { if (it < 0) values.indexOf(DataUtil.DEFAULT_AUTO_MAX_ATTEMPTS_PER_SERVER) else it },
            onSelect = { index ->
                autoMaxAttempts = values[index]
                dataUtil.setAutoMaxAttemptsPerServer(values[index])
            },
            onDismiss = { showAutoMaxAttemptsPicker = false },
        )
    }

    if (showPurgeServersConfirm) {
        AlertDialog(
            onDismissRequest = { showPurgeServersConfirm = false },
            title = { Text(stringResource(R.string.setting_purge_servers_label)) },
            text = { Text(stringResource(R.string.setting_purge_servers_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    showPurgeServersConfirm = false
                    scope.launch {
                        runCatching {
                            vn.unlimit.vpngate.repository.ServerPurge
                                .purgeAllExceptConnected(context)
                        }.onSuccess { result ->
                            Toast.makeText(
                                context,
                                context.getString(
                                    R.string.setting_purge_servers_done,
                                    result.removedServers,
                                ),
                                Toast.LENGTH_LONG,
                            ).show()
                        }.onFailure {
                            Toast.makeText(
                                context,
                                context.getString(R.string.error_unknown),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }
                }) { Text(stringResource(R.string.setting_purge_servers_action)) }
            },
            dismissButton = {
                TextButton(onClick = { showPurgeServersConfirm = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    if (showServerListCapPicker) {
        // Default 1500, range 10..5000. Half of whatever is
        // chosen becomes the manual/CSV import quota (ServerListCap.manualQuota).
        val values = listOf(10, 25, 50, 100, 150, 200, 300, 400, 500, 750, 1000, 1500, 2000, 3000, 4000, 5000)
        SingleChoiceDialog(
            title = stringResource(R.string.setting_server_list_cap_label),
            options = values.map {
                context.getString(R.string.setting_server_list_cap_value, it)
            },
            selectedIndex = values.indexOf(serverListCap).let {
                if (it < 0) values.indexOf(DataUtil.DEFAULT_SERVER_LIST_CAP).coerceAtLeast(0) else it
            },
            onSelect = { index ->
                serverListCap = values[index]
                dataUtil!!.setServerListCap(values[index])
            },
            onDismiss = { showServerListCapPicker = false },
        )
    }

    if (showServerUpdateIntervalPicker) {
        SingleChoiceDialog(
            title = stringResource(R.string.setting_server_update_interval_label),
            options = serverUpdateIntervalLabels,
            selectedIndex = serverUpdateIntervalOptions.indexOf(serverUpdateInterval)
                .let { if (it < 0) DEFAULT_SERVER_UPDATE_INTERVAL_INDEX else it },
            onSelect = { index ->
                val hours = serverUpdateIntervalOptions[index]
                serverUpdateInterval = hours
                dataUtil.setServerListUpdateIntervalHours(hours)
                // Apply immediately: the user just told the app how often the
                // list may refresh, so a due update should not wait for the
                // next cold start.
                ServerListUpdateScheduler.runIfDue()
            },
            onDismiss = { showServerUpdateIntervalPicker = false },
        )
    }

    if (showServerUpdateTimeoutPicker) {
        val values = listOf(10, 20, 30, 45, 60, 90, 120, 180)
        SingleChoiceDialog(
            title = stringResource(R.string.setting_server_update_timeout_label),
            options = values.map { "$it s" },
            selectedIndex = values.indexOf(serverUpdateTimeout)
                .let { if (it < 0) values.indexOf(45) else it },
            onSelect = { index ->
                val seconds = values[index]
                serverUpdateTimeout = seconds
                dataUtil.setServerListUpdateTimeoutSeconds(seconds)
            },
            onDismiss = { showServerUpdateTimeoutPicker = false },
        )
    }

    if (showExcludedApps) {
        ExcludedAppsSheet(
            manager = excludeAppsManager,
            onDismiss = {
                showExcludedApps = false
                scope.launch {
                    excludedAppsCount = withContext(Dispatchers.IO) { excludeAppsManager.getExcludedAppsCount() }
                }
            },
            onSaved = { success ->
                // The sheet has already closed, so the confirmation snackbar is
                // hosted here in Settings where it stays visible.
                scope.launch {
                    snackbarHostState.showSnackbar(
                        context.getString(
                            if (success) R.string.apps_updated_successfully
                            else R.string.error_saving_apps,
                        ),
                    )
                }
            },
        )
    }
}

/**
 * v1.0.54 (§1.6.49) PART 4: reads at most [maxBytes] from [input] and returns
 * them, or null when the stream is larger than that.
 *
 * Why a manual cap instead of `readBytes()`: the document picker hands back a
 * stream of *unknown* length chosen by whoever sent the file. A messenger
 * attachment can legitimately be a 40 MB video with a `.csv` name. Buffering it
 * whole to discover that would spike the heap on a low-RAM device and, worse,
 * happen before the parser's own `MAX_BYTES` check could run — the parser only
 * sees a `String`, which already costs ~2 bytes per char. So the cap is applied
 * at the byte layer, before any decoding.
 *
 * Reading is chunked, and the running total is compared against [maxBytes] after
 * each chunk, so an oversize stream is abandoned as soon as it crosses the
 * limit rather than after it has been fully buffered. The consequence is that
 * the function never distinguishes "exactly at the limit" from "over the
 * limit" by truncating: it returns the bytes only when the whole stream fit.
 * Silently importing a truncated profile list would be worse than refusing it.
 *
 * Returns null only when the byte limit is exceeded. IO failures propagate
 * to the caller so a cloud-provider/network error is not misreported as an
 * oversized file; UTF-8 decoding is also performed strictly by the caller.
 */
internal fun readCappedUtf8(input: java.io.InputStream, maxBytes: Int): ByteArray? {
    val buffer = java.io.ByteArrayOutputStream(minOf(maxBytes, 8192))
    val chunk = ByteArray(8192)
    var total = 0
    while (true) {
        val read = input.read(chunk)
        if (read < 0) break
        if (read == 0) continue
        total += read
        if (total > maxBytes) return null
        buffer.write(chunk, 0, read)
    }
    return buffer.toByteArray()
}

/**
 * §6-§10 Protocol Priority Profile editor: enable/disable protocols and
 * reorder them (priority = list order). Persisted via DataUtil.
 */
@Composable
private fun ProtocolPriorityDialog(
    dataUtil: DataUtil,
    networkType: NetworkType,
    onDismiss: () -> Unit,
) {
    // Start from the persisted order, then append disabled protocols so every
    // protocol remains available to enable. Previously this was initialized
    // from enum declaration order, which made saved reordering appear to reset.
    var ordered by remember(dataUtil, networkType) {
        val saved = dataUtil.getAutoModeProtocolPriority(networkType)
        mutableStateOf(saved + AutoModeProtocol.entries.filterNot { it in saved })
    }
    var enabledIds by remember(dataUtil, networkType) {
        mutableStateOf(dataUtil.getAutoModeProtocolPriority(networkType).map { it.id }.toSet())
    }

    fun persist() {
        dataUtil.setAutoModeProtocolPriority(
            networkType,
            ordered.filter { it.id in enabledIds },
        )
    }

    val profileTitle = when (networkType) {
        NetworkType.WIFI -> stringResource(R.string.setting_auto_protocol_priority_wifi)
        NetworkType.CELLULAR -> stringResource(R.string.setting_auto_protocol_priority_mobile_data)
        NetworkType.UNKNOWN -> stringResource(R.string.setting_auto_protocol_priority_label)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(profileTitle) },
        text = {
            Column {
                Text(
                    stringResource(R.string.setting_auto_protocol_priority_hint),
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(8.dp))
                ordered.forEachIndexed { index, protocol ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Checkbox(
                            checked = protocol.id in enabledIds,
                            onCheckedChange = { checked ->
                                enabledIds =
                                    if (checked) enabledIds + protocol.id else enabledIds - protocol.id
                                persist()
                            },
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                protocol.id.lowercase().replace('_', ' ')
                                    .replaceFirstChar { it.uppercase() },
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            if (protocol.id in enabledIds) {
                                Text(
                                    stringResource(
                                        R.string.setting_auto_protocol_priority_rank,
                                        ordered.filter { it.id in enabledIds }.indexOf(protocol) + 1,
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                        IconButton(
                            enabled = index > 0,
                            onClick = {
                                ordered = ordered.toMutableList().apply {
                                    add(index - 1, removeAt(index))
                                }
                                persist()
                            },
                        ) { Icon(Icons.Outlined.KeyboardArrowUp, contentDescription = "up") }
                        IconButton(
                            enabled = index < ordered.lastIndex,
                            onClick = {
                                ordered = ordered.toMutableList().apply {
                                    add(index + 1, removeAt(index))
                                }
                                persist()
                            },
                        ) { Icon(Icons.Outlined.KeyboardArrowDown, contentDescription = "down") }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AutoModeExcludedCountriesRow(
    excludedCodes: Set<String>,
    availableCountries: List<Pair<String, String>>,
    menuExpanded: Boolean,
    onMenuExpandedChange: (Boolean) -> Unit,
    onAddCountry: (String) -> Unit,
    onRemoveCountry: (String) -> Unit,
    selectedAutoModeCountry: String?,
) {
    val countryNameByCode = remember(availableCountries) {
        availableCountries.associate { it.first.uppercase() to it.second }
    }
    val remainingCountries = remember(availableCountries, excludedCodes) {
        availableCountries.filterNot { it.first.uppercase() in excludedCodes }
    }
    val sortedExcluded = remember(excludedCodes) {
        excludedCodes.map { it.uppercase() }.sorted()
    }
    val selectedExcluded = !selectedAutoModeCountry.isNullOrBlank() &&
        !selectedAutoModeCountry.equals(AutoModeEngine.COUNTRY_RANDOM, ignoreCase = true) &&
        selectedAutoModeCountry.uppercase() in excludedCodes

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Block,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(22.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.setting_auto_mode_excluded_countries_title),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.setting_auto_mode_excluded_countries_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Dropdown selector to add countries from the current server list
        Box(modifier = Modifier.fillMaxWidth()) {
            Surface(
                onClick = { onMenuExpandedChange(true) },
                enabled = remainingCountries.isNotEmpty(),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(0.75.dp, ExtendedTheme.cardBorder),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Add,
                            contentDescription = null,
                            tint = if (remainingCountries.isNotEmpty()) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                            },
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = if (remainingCountries.isNotEmpty()) {
                                stringResource(R.string.setting_auto_mode_excluded_countries_add)
                            } else {
                                stringResource(R.string.setting_auto_mode_excluded_countries_none_left)
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = if (remainingCountries.isNotEmpty()) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Icon(
                        imageVector = Icons.Outlined.KeyboardArrowDown,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { onMenuExpandedChange(false) },
                modifier = Modifier.fillMaxWidth(0.85f),
            ) {
                remainingCountries.forEach { (code, name) ->
                    DropdownMenuItem(
                        text = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                FlagImage(
                                    countryCode = code,
                                    modifier = Modifier.size(24.dp),
                                    corner = 6.dp,
                                )
                                Text(
                                    text = "$name ($code)",
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        },
                        onClick = {
                            onAddCountry(code)
                            onMenuExpandedChange(false)
                        },
                    )
                }
            }
        }

        if (sortedExcluded.isEmpty()) {
            Text(
                text = stringResource(R.string.setting_auto_mode_excluded_countries_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                sortedExcluded.forEach { code ->
                    val label = countryNameByCode[code]?.let { "$it ($code)" } ?: code
                    FilterChip(
                        selected = true,
                        onClick = { onRemoveCountry(code) },
                        modifier = Modifier.minimumInteractiveComponentSize(),
                        leadingIcon = {
                            FlagImage(
                                countryCode = code,
                                modifier = Modifier.size(20.dp),
                                corner = 4.dp,
                            )
                        },
                        label = {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        trailingIcon = {
                            Icon(
                                imageVector = Icons.Outlined.Close,
                                contentDescription = stringResource(
                                    R.string.setting_auto_mode_excluded_countries_remove_cd,
                                    label,
                                ),
                                modifier = Modifier.size(16.dp),
                            )
                        },
                    )
                }
            }
        }

        if (selectedExcluded) {
            Text(
                text = stringResource(R.string.auto_mode_country_excluded_warning),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

