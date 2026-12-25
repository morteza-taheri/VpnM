package vn.unlimit.vpngate.ui.screens.home

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.VerticalAlignTop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import vn.unlimit.vpngate.App
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.activities.DetailActivity
import vn.unlimit.vpngate.automode.AutoModeEngine
import vn.unlimit.vpngate.automode.AutoModeState
import vn.unlimit.vpngate.models.VPNGateConnection
import vn.unlimit.vpngate.models.VPNGateConnectionList
import vn.unlimit.vpngate.provider.BaseProvider
import vn.unlimit.vpngate.repository.OpenVpnProfileManager
import vn.unlimit.vpngate.repository.OpenVpnProfileStatus
import vn.unlimit.vpngate.repository.ServerListScreenPolicy
import vn.unlimit.vpngate.state.GlobalVpnState
import vn.unlimit.vpngate.state.GlobalVpnTracker
import vn.unlimit.vpngate.state.VpnConnectionStatus
import vn.unlimit.vpngate.ui.components.FullScreenError
import vn.unlimit.vpngate.ui.components.FullScreenLoading
import vn.unlimit.vpngate.ui.components.FullScreenNoNetwork
import vn.unlimit.vpngate.ui.components.ServerCard
import vn.unlimit.vpngate.ui.components.ServerCardHighlight
import vn.unlimit.vpngate.ui.theme.ExtendedTheme
import vn.unlimit.vpngate.ui.theme.rememberWindowMetrics
import vn.unlimit.vpngate.update.AppUpdateChecker
import vn.unlimit.vpngate.update.AppUpdateDecision
import vn.unlimit.vpngate.utils.DateTimeFormatterUtil
import vn.unlimit.vpngate.viewmodels.ConnectionListViewModel

/**
 * Home: the redesigned server list. Holds the search/sort/filter state that
 * used to live in MainActivity's toolbar + HomeFragment and renders the
 * result in a LazyColumn of ServerCards.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    connectionListViewModel: ConnectionListViewModel,
    onOpenStatus: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val app = context.applicationContext as App
    val dataUtil = remember { app.dataUtil!! }
    val scope = rememberCoroutineScope()
    var updateManifest by remember { mutableStateOf<vn.unlimit.vpngate.update.AppUpdateManifest?>(null) }
    var updateCheckBusy by remember { mutableStateOf(false) }

    // Check once when Home is first shown. The existing About action remains
    // the always-available manual check; this banner is only shown for a newer build.
    LaunchedEffect(Unit) {
        if (!updateCheckBusy && updateManifest == null) {
            updateCheckBusy = true
            try {
                val decision = withContext(Dispatchers.IO) { AppUpdateChecker().check() }
                updateManifest = (decision as? AppUpdateDecision.UpdateAvailable)?.manifest
            } finally {
                updateCheckBusy = false
            }
        }
    }

    // ----- State (formerly MainActivity menu state + HomeFragment fields)
    // Search state and the displayed rows live together in one owner: the rows
    // are an immutable snapshot, so a re-filtered result is a real state change.
    val searchState = remember { ServerListSearchState() }
    var isLoading by remember { mutableStateOf(false) }
    var isError by remember { mutableStateOf(false) }
    var sortProperty by remember { mutableStateOf(dataUtil.getStringSetting(SORT_PROPERTY_KEY, "") ?: "") }
    var sortType by remember { mutableStateOf(dataUtil.getIntSetting(SORT_TYPE_KEY, VPNGateConnectionList.ORDER.ASC)) }
    var activeFilter by remember { mutableStateOf<VPNGateConnectionList.Filter?>(null) }
    var emptyMessageRes by remember { mutableStateOf<Int?>(null) }
    var showFilterSheet by remember { mutableStateOf(false) }
    var showSortSheet by remember { mutableStateOf(false) }
    var copyTarget by remember { mutableStateOf<VPNGateConnection?>(null) }
    var debugTarget by remember { mutableStateOf<VPNGateConnection?>(null) }
    // SERVER-ACTIONS: the row awaiting a destructive confirmation, and the CSV
    // text waiting for the SAF document picker to return a Uri.
    var deleteTarget by remember { mutableStateOf<VPNGateConnection?>(null) }
    var pendingExportFilePath by rememberSaveable { mutableStateOf<String?>(null) }
    var noNetwork by remember { mutableStateOf(false) }
    var contentVisible by remember { mutableStateOf(false) }

    // ----- Server the app is dialing / already bound to (list highlight)
    val autoState by AutoModeEngine.stateFlow.collectAsState()
    val globalVpnState by GlobalVpnTracker.vpnState.collectAsState()
    val activeServer = remember(autoState, globalVpnState) {
        activeServerOf(autoState, globalVpnState) { dataUtil.lastVPNConnection }
    }
    // v1.0.54 (§1.6.48) PART 3: the identity of the row to freeze at index 0.
    // Derived from the state the screen already collects — no new state, no DB
    // write, no network. Null means "nothing is active", which makes the pin a
    // no-op by identity.
    val pinnedKey = remember(activeServer) {
        activeServer?.let { ServerListPinning.identity(it.ip, it.hostname) }
    }

    // ----- Data helpers (same threading model as HomeFragment)
    fun applyView(listModel: VPNGateConnectionList?, emptyRes: Int?) {
        searchState.publish(listModel)
        emptyMessageRes = emptyRes
    }

    fun refreshView() {
        // Read every query input here, on the main thread, so the background
        // pass never reads Compose state from another thread and so a slow
        // query cannot pick up a newer keyword half way through.
        val query = searchState.effectiveKeyword()
        val currentFilter = activeFilter
        val currentSort = sortProperty
        val currentSortType = sortType
        val searching = searchState.isSearching
        searchState.startRefresh(scope) {
            val (result, emptyRes) = withContext(Dispatchers.IO) {
            val base = connectionListViewModel.vpnGateConnectionList.value
            // The shared model remembers the last keyword, and advancedFilter()
            // rebuilds its SQL from it, so drop it before the base query:
            // otherwise a cleared or abandoned search keeps constraining the list.
            base?.clearKeyword()
            var result = base?.advancedFilter(currentFilter)
            if (query.isNotEmpty()) {
                result = result?.filter(query)
            }
            if (result != null && currentSort.isNotEmpty()) {
                result.sort(currentSort, currentSortType)
            }
            val size = result?.size() ?: 0
            val emptyRes = when {
                size == 0 && searching && query.isNotEmpty() -> R.string.empty_search_result
                size == 0 && currentFilter != null -> R.string.empty_filter_result
                size == 0 -> R.string.no_server_available
                else -> null
            }
            result to emptyRes
            }
            applyView(result, emptyRes)
        }
    }

    // SERVER-ACTIONS: write the single-server CSV to a user-chosen document.
    // SAF needs no storage permission and works on every API level here.
    val csvSaver = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv"),
    ) { uri ->
        val exportFile = pendingExportFilePath?.let { java.io.File(it) }
        pendingExportFilePath = null
        if (uri == null || exportFile == null) {
            exportFile?.delete()
            return@rememberLauncherForActivityResult
        }
        val ok = runCatching {
            if (!exportFile.isFile) return@runCatching false
            context.contentResolver.openOutputStream(uri)?.use { out ->
                exportFile.inputStream().use { input -> input.copyTo(out) }
            } != null
        }.getOrDefault(false)
        exportFile.delete()
        Toast.makeText(
            context,
            context.getString(
                if (ok) R.string.server_export_saved else R.string.server_export_failed,
            ),
            Toast.LENGTH_SHORT,
        ).show()
    }

    fun exportToClipboard(connection: VPNGateConnection) {
        val csv = vn.unlimit.vpngate.repository.ServerActions.toCsv(connection)
        val ok = runCatching {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("server.csv", csv))
            true
        }.getOrDefault(false)
        Toast.makeText(
            context,
            context.getString(
                if (ok) R.string.server_export_copied else R.string.server_export_failed,
            ),
            Toast.LENGTH_SHORT,
        ).show()
    }

    fun search(query: String) {
        searchState.onQueryChanged(query)
        refreshView()
    }

    // ----- Observers (same as old MainActivity + HomeFragment)
    val isLoadingVm by connectionListViewModel.isLoading.observeAsState(false)
    val isErrorVm by connectionListViewModel.isError.observeAsState(false)
    val lastUpdatedTime by connectionListViewModel.lastUpdatedTime.observeAsState(0L)
    LaunchedEffect(isLoadingVm) {
        isLoading = isLoadingVm
        if (!isLoadingVm) {
            val value = connectionListViewModel.vpnGateConnectionList.value
            if (value != null && value.size() > 0) {
                isError = false
                noNetwork = false
                contentVisible = true
                refreshView()
            }
        }
    }
    LaunchedEffect(isErrorVm) {
        if (isErrorVm) {
            val hasData = (searchState.rowCount > 0) || (dataUtil.connectionsCache?.size() ?: 0) > 0
            if (!hasData) {
                isError = true
                contentVisible = false
            } else {
                isError = false
                contentVisible = true
            }
        }
    }
    // v1.0.26: a refresh that was fetched but rejected as degraded keeps the
    // stored list, so every visible thing stays exactly as it was. This is the
    // only signal that an update was attempted and refused — `isError` cannot
    // carry it, because it means "nothing to show" and would blank a list that
    // is present and correct, just stale. Shown as a Toast, which is the
    // mechanism the other Compose screens already use (AutoModeScreen,
    // CopyDebugSheets); no new snackbar host is introduced.
    val refreshNotice by connectionListViewModel.refreshNotice.observeAsState()
    val discoveryStage by connectionListViewModel.sourceDiscoveryStage.observeAsState("")
    val profileRows by connectionListViewModel.openVpnProfileRows.collectAsState()
    val profileBatch by connectionListViewModel.openVpnProfileBatch.collectAsState()
    LaunchedEffect(refreshNotice) {
        val message = refreshNotice ?: return@LaunchedEffect
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        // One-shot: without this, a rotation would replay a message about a
        // refresh that finished minutes ago.
        connectionListViewModel.clearRefreshNotice()
    }
    // Initial load: show what is stored. Opening the screen is not a request
    // to refresh it — a populated list is displayed as-is, and freshness stays
    // with the Update button and ServerListUpdateScheduler, which downloads
    // only when an update is actually due. A list with nothing stored has
    // nothing to show, so it loads.
    LaunchedEffect(Unit) {
        val cached = withContext(Dispatchers.IO) { dataUtil.connectionsCache }
        val cachedCount = cached?.size() ?: 0
        if (cachedCount > 0) {
            contentVisible = true
            refreshView()
        }
        if (ServerListScreenPolicy.shouldLoadOnOpen(cachedCount)) {
            val bootstrapped = connectionListViewModel.bootstrapEmergencyIfEmpty()
            if (bootstrapped > 0) {
                isError = false
                noNetwork = false
                contentVisible = true
                refreshView()
            } else {
                connectionListViewModel.getAPIData()
            }
        }
    }
    // A successful API load also flips content visible via the isLoading observer.

    // ----- Render
    Box(modifier = Modifier.fillMaxSize()) {
        when {
            isError -> FullScreenError(onRetry = {
                isError = false
                connectionListViewModel.getAPIData(isUserInitiated = true)
            })
            noNetwork -> FullScreenNoNetwork()
            !contentVisible || (isLoading && searchState.rowCount == 0) -> FullScreenLoading()
            else -> {
                val listState = rememberLazyListState()
                var showToTop by remember { mutableStateOf(false) }
                LaunchedEffect(listState) {
                    snapshotFlow {
                        val info = listState.layoutInfo
                        val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
                        lastVisible > 0 && listState.firstVisibleItemIndex > 4
                    }.distinctUntilChanged().collect { showToTop = it }
                }
                BackHandler(enabled = searchState.isSearching) {
                    searchState.closeSearch()
                    refreshView()
                }
                val metrics = rememberWindowMetrics()
                val supportsL2tp = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU
                val activeFilterCount = remember(activeFilter) {
                    countActiveFilters(activeFilter, supportsL2tp)
                }
                Scaffold(
                    containerColor = MaterialTheme.colorScheme.background,
                    topBar = {
                        Column {
                            if (searchState.isSearching) {
                                val focusRequester = remember { FocusRequester() }
                                val focusManager = LocalFocusManager.current
                                LaunchedEffect(Unit) {
                                    focusRequester.requestFocus()
                                }
                                Surface(
                                    color = MaterialTheme.colorScheme.background,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        OutlinedTextField(
                                            value = searchState.keyword,
                                            onValueChange = { search(it) },
                                            modifier = Modifier
                                                .weight(1f)
                                                .focusRequester(focusRequester),
                                            shape = RoundedCornerShape(18.dp),
                                            placeholder = {
                                                Text(
                                                    text = stringResource(R.string.search_hint),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            },
                                            leadingIcon = {
                                                IconButton(
                                                    onClick = {
                                                        focusManager.clearFocus()
                                                        searchState.closeSearch()
                                                        refreshView()
                                                    },
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                                        contentDescription = stringResource(R.string.close),
                                                    )
                                                }
                                            },
                                            trailingIcon = {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    modifier = Modifier.padding(end = 4.dp),
                                                ) {
                                                    if (searchState.keyword.isNotBlank()) {
                                                        Surface(
                                                            shape = RoundedCornerShape(50),
                                                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f),
                                                        ) {
                                                            Text(
                                                                text = searchState.rowCount.toString(),
                                                                style = MaterialTheme.typography.labelSmall.copy(
                                                                    fontWeight = FontWeight.SemiBold,
                                                                    fontFeatureSettings = "tnum",
                                                                ),
                                                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                                            )
                                                        }
                                                        IconButton(
                                                            onClick = {
                                                                searchState.clearQuery()
                                                                refreshView()
                                                            },
                                                            modifier = Modifier.size(36.dp),
                                                        ) {
                                                            Icon(
                                                                imageVector = Icons.Filled.Close,
                                                                contentDescription = stringResource(R.string.search_clear),
                                                                modifier = Modifier.size(18.dp),
                                                            )
                                                        }
                                                    }
                                                }
                                            },
                                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                            keyboardActions = KeyboardActions(
                                                onSearch = { focusManager.clearFocus() },
                                            ),
                                            colors = OutlinedTextFieldDefaults.colors(
                                                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                                                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                                                focusedBorderColor = MaterialTheme.colorScheme.primary,
                                                unfocusedBorderColor = ExtendedTheme.cardBorder,
                                            ),
                                            singleLine = true,
                                        )
                                    }
                                }
                            } else {
                                TopAppBar(
                                    title = {
                                        val updatedFormatted = if (lastUpdatedTime > 0L) {
                                            DateTimeFormatterUtil.formatLastUpdated(lastUpdatedTime)
                                        } else ""
                                        val subtitleText = when {
                                            isLoading && discoveryStage.isNotBlank() -> discoveryStage
                                            updatedFormatted.isNotEmpty() ->
                                                stringResource(R.string.server_list_last_updated, updatedFormatted)
                                            else -> stringResource(R.string.server_list_never_updated)
                                        }
                                        Column {
                                            Text(
                                                text = stringResource(R.string.home),
                                                style = if (metrics.isCompactWidth) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = subtitleText,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    },
                                    actions = {
                                        val actionBtnSize = if (metrics.isCompactWidth) 38.dp else 46.dp
                                        IconButton(
                                            onClick = { connectionListViewModel.getAPIData(isUserInitiated = true) },
                                            enabled = !isLoading,
                                            modifier = Modifier.size(actionBtnSize),
                                        ) {
                                            if (isLoading) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(19.dp),
                                                    strokeWidth = 2.dp,
                                                    color = MaterialTheme.colorScheme.primary,
                                                )
                                            } else {
                                                Icon(
                                                    Icons.Filled.Refresh,
                                                    contentDescription = stringResource(R.string.refresh),
                                                )
                                            }
                                        }
                                        IconButton(
                                            onClick = { searchState.openSearch() },
                                            modifier = Modifier.size(actionBtnSize),
                                        ) {
                                            Icon(
                                                Icons.Filled.Search,
                                                contentDescription = stringResource(R.string.search),
                                            )
                                        }
                                        IconButton(
                                            onClick = { showSortSheet = true },
                                            modifier = Modifier.size(actionBtnSize),
                                        ) {
                                            Box {
                                                Icon(
                                                    Icons.Filled.Sort,
                                                    contentDescription = stringResource(R.string.sort),
                                                    tint = if (sortProperty.isNotEmpty()) {
                                                        MaterialTheme.colorScheme.primary
                                                    } else {
                                                        MaterialTheme.colorScheme.onSurface
                                                    },
                                                )
                                                if (sortProperty.isNotEmpty()) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(7.dp)
                                                            .align(Alignment.TopEnd)
                                                            .clip(CircleShape)
                                                            .background(MaterialTheme.colorScheme.primary),
                                                    )
                                                }
                                            }
                                        }
                                        IconButton(
                                            onClick = { showFilterSheet = true },
                                            modifier = Modifier.size(actionBtnSize),
                                        ) {
                                            Box {
                                                Icon(
                                                    Icons.Filled.FilterList,
                                                    contentDescription = stringResource(R.string.filter),
                                                    tint = if (activeFilterCount > 0) {
                                                        MaterialTheme.colorScheme.primary
                                                    } else {
                                                        MaterialTheme.colorScheme.onSurface
                                                    },
                                                )
                                                if (activeFilterCount > 0) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(15.dp)
                                                            .align(Alignment.TopEnd)
                                                            .clip(CircleShape)
                                                            .background(MaterialTheme.colorScheme.primary),
                                                        contentAlignment = Alignment.Center,
                                                    ) {
                                                        Text(
                                                            text = activeFilterCount.toString(),
                                                            style = MaterialTheme.typography.labelSmall.copy(
                                                                fontSize = 9.sp,
                                                                fontWeight = FontWeight.Bold,
                                                            ),
                                                            color = MaterialTheme.colorScheme.onPrimary,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    },
                                    colors = TopAppBarDefaults.topAppBarColors(
                                        containerColor = MaterialTheme.colorScheme.background,
                                    ),
                                )
                            }

                            // Compact active sort / filter strip
                            val hasActiveChips = sortProperty.isNotEmpty() || activeFilterCount > 0
                            AnimatedVisibility(visible = hasActiveChips) {
                                ActiveControlsStrip(
                                    sortProperty = sortProperty,
                                    sortType = sortType,
                                    filter = activeFilter,
                                    supportsL2tp = supportsL2tp,
                                    onOpenSort = { showSortSheet = true },
                                    onClearSort = {
                                        sortProperty = ""
                                        sortType = VPNGateConnectionList.ORDER.ASC
                                        dataUtil.setStringSetting(SORT_PROPERTY_KEY, "")
                                        dataUtil.setIntSetting(SORT_TYPE_KEY, VPNGateConnectionList.ORDER.ASC)
                                        refreshView()
                                    },
                                    onOpenFilter = { showFilterSheet = true },
                                    onUpdateFilter = { updated ->
                                        val clean = if (countActiveFilters(updated, supportsL2tp) == 0) null else updated
                                        activeFilter = clean
                                        connectionListViewModel.vpnGateConnectionList.value?.filter = clean
                                        refreshView()
                                    },
                                    onClearAll = {
                                        sortProperty = ""
                                        sortType = VPNGateConnectionList.ORDER.ASC
                                        dataUtil.setStringSetting(SORT_PROPERTY_KEY, "")
                                        dataUtil.setIntSetting(SORT_TYPE_KEY, VPNGateConnectionList.ORDER.ASC)
                                        activeFilter = null
                                        connectionListViewModel.vpnGateConnectionList.value?.filter = null
                                        refreshView()
                                    },
                                )
                            }

                            HorizontalDivider(
                                thickness = 0.75.dp,
                                color = ExtendedTheme.cardBorder.copy(alpha = 0.65f),
                            )
                        }
                    },
                    floatingActionButton = {
                        AnimatedVisibility(visible = showToTop) {
                            FloatingActionButton(
                                onClick = {
                                    scope.launch { listState.animateScrollToItem(0) }
                                },
                                shape = RoundedCornerShape(16.dp),
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            ) {
                                Icon(
                                    Icons.Filled.VerticalAlignTop,
                                    contentDescription = stringResource(R.string.to_top),
                                )
                            }
                        }
                    },
                ) { padding ->
                    val baseItems = remember(searchState.rows) { searchState.rows ?: emptyList() }
                    // BLOCK v1.0.81: the quick reachability test was removed on
                    // operator request, so there is no results snapshot, no
                    // "only reachable" filter and no REACHABILITY ordering to
                    // apply here — the list is exactly the filtered, sorted rows.
                    val serverItems = remember(
                        baseItems,
                        sortProperty,
                        sortType,
                        activeFilter,
                        pinnedKey,
                    ) {
                        var items = baseItems
                        // BLOCK v1.0.81: favourites float to the top. This runs
                        // AFTER the user's filter+sort and BEFORE the pin, and it
                        // is a STABLE sort on one boolean, so the chosen sort order
                        // is preserved inside each group (starred first, everything
                        // else exactly as it was). Reading the snapshot here also
                        // makes the list repaint the moment a star is tapped.
                        val favouriteSnapshot = vn.unlimit.vpngate.favourites
                            .FavouriteServers.snapshot()
                        // BLOCK v1.0.82: the favourites-only filter. Applied before
                        // the ordering so a starred row is both the only thing shown
                        // and the first thing shown.
                        if (activeFilter?.isFavouriteOnly == true) {
                            items = items.filter { it.hostName?.trim() in favouriteSnapshot }
                        }
                        if (favouriteSnapshot.isNotEmpty()) {
                            items = items.sortedByDescending {
                                it.hostName?.trim() in favouriteSnapshot
                            }
                        }
                        // v1.0.54 (§1.6.48) PART 3: pinning runs LAST, after the
                        // user's filter and sort, so the frozen row survives both
                        // — and so it can never influence Auto Connect's own
                        // ordering, which was decided elsewhere. It is a move,
                        // not a copy, so the row cannot appear twice.
                        ServerListPinning.pin(items, { ServerListPinning.identityOf(it) }, pinnedKey)
                    }
                    // Resolve favourites-only empty state cleanly instead of the
                    // retired reachability message.
                    val emptyResForView = emptyMessageRes ?: if (
                        serverItems.isEmpty() && baseItems.isNotEmpty() && activeFilter?.isFavouriteOnly == true
                    ) {
                        R.string.empty_favourites_filter_result
                    } else {
                        null
                    }
                    if (serverItems.isEmpty()) {
                        val isSearchEmpty = searchState.isSearching && searchState.effectiveKeyword().isNotEmpty()
                        val isFilterEmpty = activeFilter != null
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(padding),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                                modifier = Modifier.padding(24.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(64.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = when {
                                            isSearchEmpty -> Icons.Filled.Search
                                            isFilterEmpty -> Icons.Filled.FilterList
                                            else -> Icons.Filled.Refresh
                                        },
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(30.dp),
                                    )
                                }
                                emptyResForView?.let {
                                    Text(
                                        if (it == R.string.empty_search_result) {
                                            stringResource(it, searchState.keyword)
                                        } else {
                                            stringResource(it)
                                        },
                                        style = MaterialTheme.typography.bodyLarge,
                                        textAlign = TextAlign.Center,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                } ?: Text(
                                    stringResource(R.string.no_server_available),
                                    style = MaterialTheme.typography.bodyLarge,
                                    textAlign = TextAlign.Center,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )

                                when {
                                    isSearchEmpty -> {
                                        FilledTonalButton(
                                            onClick = {
                                                searchState.closeSearch()
                                                refreshView()
                                            },
                                            shape = RoundedCornerShape(14.dp),
                                        ) {
                                            Icon(
                                                Icons.Filled.Close,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(stringResource(R.string.search_clear))
                                        }
                                    }
                                    isFilterEmpty -> {
                                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                            FilledTonalButton(
                                                onClick = {
                                                    activeFilter = null
                                                    connectionListViewModel.vpnGateConnectionList.value?.filter = null
                                                    refreshView()
                                                },
                                                shape = RoundedCornerShape(14.dp),
                                            ) {
                                                Text(stringResource(R.string.filter_reset_action))
                                            }
                                            OutlinedButton(
                                                onClick = { showFilterSheet = true },
                                                shape = RoundedCornerShape(14.dp),
                                                border = BorderStroke(0.75.dp, ExtendedTheme.cardBorder),
                                            ) {
                                                Text(stringResource(R.string.filter))
                                            }
                                        }
                                    }
                                    else -> {
                                        Button(
                                            onClick = { connectionListViewModel.getAPIData() },
                                            enabled = !isLoading,
                                            shape = RoundedCornerShape(14.dp),
                                        ) {
                                            if (isLoading) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(18.dp),
                                                    strokeWidth = 2.dp,
                                                    color = MaterialTheme.colorScheme.onPrimary,
                                                )
                                            } else {
                                                Row(
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    Icon(
                                                        Icons.Filled.Refresh,
                                                        contentDescription = null,
                                                        modifier = Modifier.size(18.dp),
                                                    )
                                                    Text(stringResource(R.string.refresh_servers))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(padding),
                        ) {
                            LazyColumn(
                                state = listState,
                                contentPadding = PaddingValues(
                                    start = 12.dp, end = 12.dp, top = 8.dp, bottom = 20.dp,
                                ),
                                verticalArrangement = Arrangement.spacedBy(9.dp),
                            ) {
                                updateManifest?.let { manifest ->
                                    item(key = "app_update_banner") {
                                        Surface(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 2.dp),
                                            shape = MaterialTheme.shapes.large,
                                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f),
                                            border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(40.dp)
                                                        .clip(RoundedCornerShape(12.dp))
                                                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    Icon(
                                                        Icons.Filled.SystemUpdate,
                                                        contentDescription = null,
                                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                                        modifier = Modifier.size(22.dp),
                                                    )
                                                }
                                                Column(
                                                    modifier = Modifier.weight(1f),
                                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                                ) {
                                                    Text(
                                                        stringResource(R.string.update_check_available_title),
                                                        style = MaterialTheme.typography.titleSmall,
                                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                    )
                                                    Text(
                                                        stringResource(
                                                            R.string.update_check_available_body,
                                                            manifest.versionName,
                                                            manifest.versionCode,
                                                        ),
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.88f),
                                                    )
                                                }
                                                Button(
                                                    onClick = {
                                                        runCatching {
                                                            context.startActivity(
                                                                Intent(Intent.ACTION_VIEW, android.net.Uri.parse(manifest.releasePageUrl))
                                                            )
                                                        }
                                                    },
                                                    shape = RoundedCornerShape(12.dp),
                                                ) {
                                                    Text(stringResource(R.string.update_check_open_page))
                                                }
                                            }
                                        }
                                    }
                                }
                                if (profileBatch.running || profileBatch.completed > 0) {
                                    item(key = "openvpn_profile_batch_progress") {
                                        Surface(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 2.dp),
                                            shape = MaterialTheme.shapes.large,
                                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
                                            border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.3f)),
                                        ) {
                                            Column(
                                                modifier = Modifier.padding(14.dp),
                                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                Text(
                                                    when {
                                                        profileBatch.running -> stringResource(
                                                            R.string.openvpn_profile_batch_progress,
                                                            profileBatch.completed,
                                                            profileBatch.total,
                                                        )
                                                        profileBatch.cancelled -> stringResource(
                                                            R.string.openvpn_profile_batch_cancelled,
                                                        )
                                                        else -> stringResource(
                                                            R.string.openvpn_profile_batch_summary,
                                                            profileBatch.downloaded,
                                                            profileBatch.failed,
                                                            profileBatch.unavailable,
                                                        )
                                                    },
                                                    style = MaterialTheme.typography.labelLarge,
                                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                                )
                                                LinearProgressIndicator(
                                                    progress = { profileBatch.percent },
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .clip(RoundedCornerShape(4.dp)),
                                                )
                                                if (profileBatch.running && !profileBatch.currentServer.isNullOrBlank()) {
                                                    Text(
                                                        stringResource(
                                                            R.string.openvpn_profile_batch_current,
                                                            profileBatch.currentServer!!,
                                                        ),
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                                        maxLines = 1,
                                                    )
                                                }
                                                if (profileBatch.running) {
                                                    Row(
                                                        modifier = Modifier.fillMaxWidth(),
                                                        horizontalArrangement = Arrangement.End,
                                                    ) {
                                                        TextButton(
                                                            onClick = { connectionListViewModel.cancelOpenVpnProfileBatch() },
                                                        ) {
                                                            Text(stringResource(R.string.openvpn_profile_batch_cancel))
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                item(key = "server_list_header") {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 4.dp, vertical = 2.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = stringResource(R.string.server_list_count, serverItems.size),
                                                style = MaterialTheme.typography.labelLarge.copy(
                                                    fontFeatureSettings = "tnum",
                                                    fontWeight = FontWeight.SemiBold,
                                                ),
                                                color = MaterialTheme.colorScheme.onSurface,
                                            )
                                            if (activeFilter != null && baseItems.isNotEmpty() &&
                                                serverItems.size != baseItems.size
                                            ) {
                                                Text(
                                                    text = stringResource(
                                                        R.string.server_list_filtered,
                                                        serverItems.size,
                                                        baseItems.size,
                                                    ),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.primary,
                                                )
                                            }
                                        }
                                        FilledTonalButton(
                                            onClick = {
                                                if (profileBatch.running) {
                                                    connectionListViewModel.cancelOpenVpnProfileBatch()
                                                } else {
                                                    val stored = connectionListViewModel.vpnGateConnectionList.value
                                                    val allConnections = stored?.let { list ->
                                                        (0 until list.size()).mapNotNull { index -> list.get(index) }
                                                    }.orEmpty()
                                                    connectionListViewModel.updateAllOpenVpnProfiles(allConnections)
                                                }
                                            },
                                            enabled = profileBatch.running || !isLoading,
                                            shape = RoundedCornerShape(12.dp),
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                        ) {
                                            if (!profileBatch.running) {
                                                Icon(
                                                    Icons.Filled.CloudDownload,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(16.dp),
                                                )
                                                androidx.compose.foundation.layout.Spacer(
                                                    modifier = Modifier.size(6.dp),
                                                )
                                            }
                                            Text(
                                                stringResource(
                                                    if (profileBatch.running) {
                                                        R.string.openvpn_profile_batch_cancel
                                                    } else {
                                                        R.string.openvpn_profile_batch_start
                                                    },
                                                ),
                                                style = MaterialTheme.typography.labelMedium,
                                            )
                                        }
                                    }
                                }
                                items(
                                    items = serverItems,
                                    key = { conn ->
                                        "${conn.calculateHostName}#${conn.ip}#${conn.tcpPort}#${conn.udpPort}#${conn.countryLong}"
                                    },
                                ) { conn ->
                                    ServerCard(
                                        connection = conn,
                                        dataUtil = dataUtil,
                                        // BLOCK v1.0.81: the star. Reading the
                                        // snapshot here subscribes this row to the
                                        // favourite set, so a tap repaints instantly.
                                        favourite = vn.unlimit.vpngate.favourites
                                            .FavouriteServers.isFavourite(conn.hostName),
                                        onToggleFavourite = {
                                            vn.unlimit.vpngate.favourites.FavouriteServers
                                                .toggle(conn.hostName)
                                        },
                                        pinned = pinnedKey != null &&
                                            ServerListPinning.identityOf(conn) == pinnedKey,
                                        highlight = when {
                                            !matchesActiveServer(conn, activeServer) -> null
                                            activeServer?.connecting == true -> ServerCardHighlight.CONNECTING
                                            else -> ServerCardHighlight.CONNECTED
                                        },
                                        onClick = {
                                            try {
                                                val intent = Intent(context, DetailActivity::class.java)
                                                intent.putExtra(
                                                    BaseProvider.PASS_DETAIL_VPN_CONNECTION,
                                                    conn,
                                                )
                                                context.startActivity(intent)
                                            } catch (e: Exception) {
                                                e.printStackTrace()
                                            }
                                        },
                                        onLongClick = { copyTarget = conn },
                                        onDownloadOpenVpn = if (OpenVpnProfileManager.canDownloadOnDemand(conn)) {
                                            { connectionListViewModel.downloadOpenVpnProfile(conn) }
                                        } else {
                                            null
                                        },
                                        profileDownloadStatus = conn.hostName
                                            ?.trim()
                                            ?.lowercase()
                                            ?.let { profileRows[it]?.status }
                                            ?: OpenVpnProfileStatus.IDLE,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (showFilterSheet) {
            FilterSheet(
                initial = activeFilter,
                onApply = { filter ->
                    activeFilter = filter
                    showFilterSheet = false
                    connectionListViewModel.vpnGateConnectionList.value?.filter = filter
                    refreshView()
                },
                onReset = {
                    activeFilter = null
                    showFilterSheet = false
                    connectionListViewModel.vpnGateConnectionList.value?.filter = null
                    refreshView()
                },
                onDismiss = { showFilterSheet = false },
            )
        }
        if (showSortSheet) {
            SortSheet(
                initialProperty = sortProperty,
                initialType = sortType,
                onApply = { property, type ->
                    sortProperty = property ?: ""
                    sortType = type
                    dataUtil.setStringSetting(SORT_PROPERTY_KEY, property)
                    dataUtil.setIntSetting(SORT_TYPE_KEY, type)
                    showSortSheet = false
                    refreshView()
                },
                onDismiss = { showSortSheet = false },
            )
        }
        copyTarget?.let { target ->
            val targetFav = vn.unlimit.vpngate.favourites.FavouriteServers.isFavourite(target.hostName)
            CopySheet(
                connection = target,
                isFavourite = targetFav,
                onToggleFavourite = {
                    vn.unlimit.vpngate.favourites.FavouriteServers.toggle(target.hostName)
                },
                onOpenDetails = {
                    copyTarget = null
                    try {
                        val intent = Intent(context, DetailActivity::class.java)
                        intent.putExtra(BaseProvider.PASS_DETAIL_VPN_CONNECTION, target)
                        context.startActivity(intent)
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                },
                onCopyIp = {
                    copyToClipboard(context, target.ip ?: "")
                    copyTarget = null
                },
                onCopyHostname = {
                    copyToClipboard(context, target.calculateHostName)
                    copyTarget = null
                },
                onDebugInfo = {
                    copyTarget = null
                    debugTarget = target
                },
                onDelete = {
                    deleteTarget = target
                    copyTarget = null
                },
                onExportClipboard = {
                    exportToClipboard(target)
                    copyTarget = null
                },
                onExportFile = {
                    runCatching {
                        pendingExportFilePath?.let { java.io.File(it).delete() }
                        val payload = vn.unlimit.vpngate.repository.ServerActions.toCsv(target)
                        val temp = java.io.File.createTempFile("server-export-", ".csv", context.cacheDir)
                        temp.writeText(payload, Charsets.UTF_8)
                        pendingExportFilePath = temp.absolutePath
                        csvSaver.launch(
                            vn.unlimit.vpngate.repository.ServerActions.fileNameFor(target),
                        )
                    }.onFailure {
                        pendingExportFilePath?.let { java.io.File(it).delete() }
                        pendingExportFilePath = null
                        Toast.makeText(
                            context,
                            context.getString(R.string.server_export_failed),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    copyTarget = null
                },
                onDismiss = { copyTarget = null },
            )
        }
        deleteTarget?.let { target ->
            AlertDialog(
                onDismissRequest = { deleteTarget = null },
                title = { Text(stringResource(R.string.server_delete_confirm_title)) },
                text = {
                    Text(
                        stringResource(
                            R.string.server_delete_confirm_text,
                            target.hostName ?: target.ip.orEmpty(),
                        ),
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        deleteTarget = null
                        val identity = target.hostName?.trim().orEmpty()
                            .ifEmpty { target.ip.orEmpty() }
                        connectionListViewModel.deleteServer(identity) {
                            Toast.makeText(
                                context,
                                context.getString(R.string.server_deleted),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }) {
                        Text(stringResource(R.string.server_delete_confirm_action))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { deleteTarget = null }) {
                        Text(stringResource(android.R.string.cancel))
                    }
                },
            )
        }
        debugTarget?.let { target ->
            DebugSheet(
                hostname = target.calculateHostName,
                payload = connectionListViewModel.debugPayload(target),
                onDismiss = { debugTarget = null },
            )
        }
    }
}

private fun copyToClipboard(context: Context, text: String) {
    try {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("text", text))
        Toast.makeText(context, context.getString(R.string.copied), Toast.LENGTH_SHORT).show()
    } catch (e: Exception) {
        e.printStackTrace()
    }
}

private const val SORT_PROPERTY_KEY = "SORT_PROPERTY_KEY"
private const val SORT_TYPE_KEY = "SORT_TYPE_KEY"

/** Target of the server-list highlight: the server the app is dialing / bound to. */
private data class ActiveServer(
    val ip: String?,
    val hostname: String?,
    val connecting: Boolean,
)

/**
 * Active target of the list highlight. An Auto Mode run wins because it knows
 * the exact server it is dialing; otherwise the global VPN tracker snapshot is
 * used, falling back to the last connected profile when the tracker only
 * reports an anonymous tunnel (SoftEther/SSTP expose no server IP).
 */
private fun activeServerOf(
    state: AutoModeState,
    global: GlobalVpnState,
    lastConnection: () -> VPNGateConnection?,
): ActiveServer? = when (state) {
    is AutoModeState.Connecting -> ActiveServer(state.ip, state.hostname, connecting = true)
    is AutoModeState.Connected -> ActiveServer(state.ip, state.hostname, connecting = false)
    else -> when (global.status) {
        VpnConnectionStatus.CONNECTING, VpnConnectionStatus.CONNECTED -> {
            val last = lastConnection()
            ActiveServer(
                ip = global.serverIp ?: last?.ip,
                hostname = global.serverHost ?: last?.hostName,
                connecting = global.status == VpnConnectionStatus.CONNECTING,
            )
        }
        else -> null
    }
}

/** Matches the active target against a list row by IP, then by hostname. */
private fun matchesActiveServer(connection: VPNGateConnection, active: ActiveServer?): Boolean {
    if (active == null) return false
    val ip = active.ip
    if (!ip.isNullOrBlank() && connection.ip == ip) return true
    val hostname = active.hostname
    return !hostname.isNullOrBlank() && connection.hostName == hostname
}

private fun countActiveFilters(
    filter: VPNGateConnectionList.Filter?,
    supportsL2tp: Boolean,
): Int {
    if (filter == null) return 0
    var count = 0
    val allProtocols = filter.isShowTCP &&
        filter.isShowUDP &&
        (!supportsL2tp || filter.isShowL2TP) &&
        filter.isShowSSTP &&
        filter.isShowSoftEther
    if (!allProtocols) count++
    if (filter.isFavouriteOnly) count++
    if (filter.ping != null) count++
    if (filter.speed != null) count++
    if (filter.sessionCount != null) count++
    return count
}

private fun copyFilter(source: VPNGateConnectionList.Filter): VPNGateConnectionList.Filter =
    VPNGateConnectionList.Filter().apply {
        isShowTCP = source.isShowTCP
        isShowUDP = source.isShowUDP
        isShowL2TP = source.isShowL2TP
        isShowSSTP = source.isShowSSTP
        isShowSoftEther = source.isShowSoftEther
        isFavouriteOnly = source.isFavouriteOnly
        ping = source.ping
        pingFilterOperator = source.pingFilterOperator
        speed = source.speed
        speedFilterOperator = source.speedFilterOperator
        sessionCount = source.sessionCount
        sessionCountFilterOperator = source.sessionCountFilterOperator
    }

private fun operatorSymbol(op: VPNGateConnectionList.NumberFilterOperator): String = when (op) {
    VPNGateConnectionList.NumberFilterOperator.EQUAL -> "="
    VPNGateConnectionList.NumberFilterOperator.GREATER -> ">"
    VPNGateConnectionList.NumberFilterOperator.GREATER_OR_EQUAL -> "≥"
    VPNGateConnectionList.NumberFilterOperator.LESS -> "<"
    VPNGateConnectionList.NumberFilterOperator.LESS_OR_EQUAL -> "≤"
}

@Composable
private fun ActiveControlsStrip(
    sortProperty: String,
    sortType: Int,
    filter: VPNGateConnectionList.Filter?,
    supportsL2tp: Boolean,
    onOpenSort: () -> Unit,
    onClearSort: () -> Unit,
    onOpenFilter: () -> Unit,
    onUpdateFilter: (VPNGateConnectionList.Filter) -> Unit,
    onClearAll: () -> Unit,
) {
    val sortLabel = when (sortProperty) {
        VPNGateConnectionList.SortProperty.COUNTRY -> stringResource(R.string.country)
        VPNGateConnectionList.SortProperty.SPEED -> stringResource(R.string.speed)
        VPNGateConnectionList.SortProperty.PING -> stringResource(R.string.ping)
        VPNGateConnectionList.SortProperty.SCORE -> stringResource(R.string.score)
        VPNGateConnectionList.SortProperty.UPTIME -> stringResource(R.string.uptime)
        VPNGateConnectionList.SortProperty.SESSION -> stringResource(R.string.session)
        else -> ""
    }

    LazyRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp),
        contentPadding = PaddingValues(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (sortProperty.isNotEmpty() && sortLabel.isNotEmpty()) {
            item(key = "chip_sort") {
                DismissibleControlChip(
                    label = sortLabel,
                    leadingIcon = if (sortType == VPNGateConnectionList.ORDER.ASC) {
                        Icons.Filled.ArrowUpward
                    } else {
                        Icons.Filled.ArrowDownward
                    },
                    onClick = onOpenSort,
                    onRemove = onClearSort,
                )
            }
        }
        if (filter != null) {
            val allProtocols = filter.isShowTCP &&
                filter.isShowUDP &&
                (!supportsL2tp || filter.isShowL2TP) &&
                filter.isShowSSTP &&
                filter.isShowSoftEther
            if (!allProtocols) {
                val enabledNames = buildList {
                    if (filter.isShowTCP) add("TCP")
                    if (filter.isShowUDP) add("UDP")
                    if (supportsL2tp && filter.isShowL2TP) add("L2TP")
                    if (filter.isShowSSTP) add("SSTP")
                    if (filter.isShowSoftEther) add("SE")
                }
                item(key = "chip_protocols") {
                    DismissibleControlChip(
                        label = enabledNames.joinToString("·"),
                        onClick = onOpenFilter,
                        onRemove = {
                            onUpdateFilter(
                                copyFilter(filter).apply {
                                    isShowTCP = true
                                    isShowUDP = true
                                    isShowL2TP = supportsL2tp
                                    isShowSSTP = true
                                    isShowSoftEther = true
                                },
                            )
                        },
                    )
                }
            }
            if (filter.isFavouriteOnly) {
                item(key = "chip_fav") {
                    DismissibleControlChip(
                        label = stringResource(R.string.filter_favourites_short),
                        onClick = onOpenFilter,
                        onRemove = {
                            onUpdateFilter(copyFilter(filter).apply { isFavouriteOnly = false })
                        },
                    )
                }
            }
            filter.ping?.let { ping ->
                item(key = "chip_ping") {
                    DismissibleControlChip(
                        label = "${stringResource(R.string.ping)} ${operatorSymbol(filter.pingFilterOperator)} $ping ms",
                        onClick = onOpenFilter,
                        onRemove = {
                            onUpdateFilter(copyFilter(filter).apply { this.ping = null })
                        },
                    )
                }
            }
            filter.speed?.let { speed ->
                item(key = "chip_speed") {
                    DismissibleControlChip(
                        label = "${stringResource(R.string.speed)} ${operatorSymbol(filter.speedFilterOperator)} $speed Mbps",
                        onClick = onOpenFilter,
                        onRemove = {
                            onUpdateFilter(copyFilter(filter).apply { this.speed = null })
                        },
                    )
                }
            }
            filter.sessionCount?.let { sessions ->
                item(key = "chip_sessions") {
                    DismissibleControlChip(
                        label = "${stringResource(R.string.session)} ${operatorSymbol(filter.sessionCountFilterOperator)} $sessions",
                        onClick = onOpenFilter,
                        onRemove = {
                            onUpdateFilter(copyFilter(filter).apply { sessionCount = null })
                        },
                    )
                }
            }
        }
        item(key = "chip_clear_all") {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onClearAll),
            ) {
                Text(
                    text = stringResource(R.string.filter_clear_all),
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun DismissibleControlChip(
    label: String,
    leadingIcon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    onClick: () -> Unit,
    onRemove: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
        border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(start = 9.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (leadingIcon != null) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(13.dp),
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = "tnum",
                ),
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onRemove),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = stringResource(R.string.close),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.75f),
                    modifier = Modifier.size(13.dp),
                )
            }
        }
    }
}

