package com.warpy.app

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.warpy.app.data.SettingsStore
import com.warpy.app.data.SubscriptionFetcher
import com.warpy.app.data.SubscriptionParser
import com.warpy.app.data.mergeImportedProfiles
import com.warpy.app.data.subscriptionDisplayName
import com.warpy.app.model.AppSettings
import com.warpy.app.model.AppLanguage
import com.warpy.app.model.AppTunnelMode
import com.warpy.app.model.Diagnostics
import com.warpy.app.model.SpeedTestState
import com.warpy.app.model.VpnStatus
import com.warpy.app.model.VpnProfile
import com.warpy.app.model.currentReserves
import com.warpy.app.vpn.SingBoxConfigBuilder
import com.warpy.app.vpn.failoverPlan
import com.warpy.app.vpn.tunnelSelectionError
import com.warpy.app.vpn.ProfileProbeService
import com.warpy.app.vpn.ProfileProbeRequest
import com.warpy.app.vpn.ProfileLatencyProbe
import com.warpy.app.vpn.VpnCommandCoordinator
import com.warpy.app.vpn.VpnLaunchResult
import com.warpy.app.updates.AndroidRelease
import com.warpy.app.updates.UpdateStage
import com.warpy.app.updates.UpdateUiState
import com.warpy.app.updates.WarpyUpdater
import android.content.Intent
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import com.warpy.app.vpn.measureTcpLatency
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

data class MainUiState(
    val vpnStartPending: Boolean = false,
    val settings: AppSettings = AppSettings(),
    val diagnostics: Diagnostics = Diagnostics(),
    val commandError: String? = null,
    val pendingImportedProfileIndex: Int? = null,
    val update: UpdateUiState = UpdateUiState(),
    val profileProbes: Map<Int, ProfileProbeResult> = emptyMap(),
)

enum class ProfileProbeStatus { Checking, Available, Unavailable, NoMeasurement }

data class ProfileProbeResult(
    val status: ProfileProbeStatus,
    val delayMillis: Int? = null,
    val checkedAtMillis: Long = 0L,
)

internal fun ProfileProbeResult.isFresh(now: Long): Boolean =
    status == ProfileProbeStatus.Available && now - checkedAtMillis in 0 until 180_000L

internal fun Map<Int, ProfileProbeResult>.completedProbes() =
    filterValues { it.status != ProfileProbeStatus.Checking }

internal fun connectedProbeResult(delayMillis: Long?): ProfileProbeResult =
    if (delayMillis == null) ProfileProbeResult(ProfileProbeStatus.NoMeasurement)
    else ProfileProbeResult(ProfileProbeStatus.Available, delayMillis.coerceAtLeast(1).toInt())

internal enum class ProfileRemovalRuntimeAction {
    Keep,
    Restart,
    Stop,
}

private val MainUiState.connectionActive: Boolean
    get() = vpnStartPending || diagnostics.status == VpnStatus.Connected || diagnostics.status == VpnStatus.Connecting

internal fun MainUiState.profileChangeError(
    serviceShouldRun: Boolean,
    action: ProfileRemovalRuntimeAction = ProfileRemovalRuntimeAction.Restart,
): String? {
    if (action != ProfileRemovalRuntimeAction.Restart || (!connectionActive && !serviceShouldRun)) return null
    return settings.tunnelSelectionError()
}

internal fun profileRemovalRuntimeAction(
    removedIndex: Int,
    remainingProfileCount: Int,
    runtimeProfileIndex: Int?,
    activeProfileIndex: Int,
    uiConnectionActive: Boolean,
    serviceShouldRun: Boolean,
): ProfileRemovalRuntimeAction {
    if (!uiConnectionActive && !serviceShouldRun) return ProfileRemovalRuntimeAction.Keep
    if (remainingProfileCount == 0) return ProfileRemovalRuntimeAction.Stop

    val effectiveRuntimeIndex = runtimeProfileIndex
        ?: activeProfileIndex.takeUnless { serviceShouldRun }
        ?: return ProfileRemovalRuntimeAction.Restart
    return if (removedIndex <= effectiveRuntimeIndex) {
        ProfileRemovalRuntimeAction.Restart
    } else {
        ProfileRemovalRuntimeAction.Keep
    }
}

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val store = SettingsStore(application)
    private val handler = Handler(Looper.getMainLooper())
    private var pingInFlight = false
    private var lastPingAt = 0L
    private var cleared = false
    private var uiVisible = false
    private var statsJob: kotlinx.coroutines.Job? = null
    private var automaticUpdateJob: kotlinx.coroutines.Job? = null
    private var speedTestJob: kotlinx.coroutines.Job? = null
    private val _state = mutableStateOf(MainUiState(settings = store.load()))
    val state: State<MainUiState> = _state
    private val vpnCommands = VpnCommandCoordinator(application, viewModelScope)
    private val updater = WarpyUpdater(application)
    private var pendingRelease: AndroidRelease? = null
    private var lastAutomaticUpdateCheckAt = 0L
    private var updateCheckInFlight = false
    private var profileProbeRequest: ProfileProbeRequest? = null
    private var profileProbeJob: kotlinx.coroutines.Job? = null
    private val pendingProfileProbeIndices = linkedSetOf<Int>()

    init {
        handler.post { regenerateConfig() }
        viewModelScope.launch(Dispatchers.IO) { ProfileProbeRequest.deleteLegacySnapshots(application.cacheDir) }
    }

    fun setUiVisible(visible: Boolean) {
        if (uiVisible == visible || cleared) return
        uiVisible = visible
        statsJob?.cancel()
        automaticUpdateJob?.cancel()
        statsJob = null
        automaticUpdateJob = null
        if (!visible) return

        statsJob = viewModelScope.launch {
            while (true) {
                updateConnectionStats()
                delay(STATS_INTERVAL_MS)
            }
        }
        automaticUpdateJob = viewModelScope.launch {
            while (true) {
                delay(15 * 60 * 1000L)
                checkForUpdates(silent = true)
            }
        }
    }

    fun checkForUpdates(silent: Boolean = false) {
        if (silent && !uiVisible) return
        val previous = _state.value.update
        if (updateCheckInFlight || !previous.canCheckForUpdates()) return
        if (silent) {
            val now = SystemClock.elapsedRealtime()
            if (lastAutomaticUpdateCheckAt != 0L && now - lastAutomaticUpdateCheckAt < 5 * 60 * 1000L) return
            lastAutomaticUpdateCheckAt = now
        }
        updateCheckInFlight = true
        if (!silent) {
            _state.value = _state.value.copy(update = UpdateUiState(stage = UpdateStage.Checking))
        }
        viewModelScope.launch {
            try {
                runCatching { updater.check() }
                    .onSuccess { release ->
                        // The user may have started downloading or dismissed the banner meanwhile.
                        if (silent && _state.value.update !== previous) return@onSuccess
                        pendingRelease = release
                        if (release != null) {
                            _state.value = _state.value.copy(
                                update = UpdateUiState(
                                    stage = UpdateStage.Available,
                                    version = release.version,
                                ),
                            )
                        } else if (!silent || previous.stage == UpdateStage.Available) {
                            _state.value = _state.value.copy(update = UpdateUiState())
                        }
                    }
                    .onFailure { error ->
                        if (!silent) {
                            _state.value = _state.value.copy(
                                update = UpdateUiState(
                                    stage = UpdateStage.Error,
                                    message = error.message.orEmpty(),
                                ),
                            )
                        }
                    }
            } finally {
                updateCheckInFlight = false
            }
        }
    }

    fun downloadUpdate() {
        val release = pendingRelease ?: return
        val update = _state.value.update
        if ((update.stage != UpdateStage.Available && update.stage != UpdateStage.Error) ||
            update.version != release.version
        ) return
        _state.value = _state.value.copy(
            update = UpdateUiState(
                stage = UpdateStage.Downloading,
                version = release.version,
                progress = 0,
            ),
        )
        viewModelScope.launch {
            runCatching {
                updater.download(release) { progress ->
                    withContext(Dispatchers.Main) {
                        _state.value = _state.value.copy(
                            update = _state.value.update.copy(progress = progress),
                        )
                    }
                }
            }.onSuccess { apk ->
                _state.value = _state.value.copy(
                    update = UpdateUiState(
                        stage = UpdateStage.Ready,
                        version = release.version,
                        progress = 100,
                        apkPath = apk.path,
                    ),
                )
            }.onFailure { error ->
                _state.value = _state.value.copy(
                    update = UpdateUiState(
                        stage = UpdateStage.Error,
                        version = release.version,
                        message = error.message.orEmpty(),
                    ),
                )
            }
        }
    }

    fun dismissUpdate() {
        if (_state.value.update.stage in setOf(UpdateStage.Available, UpdateStage.Error)) {
            _state.value = _state.value.copy(update = UpdateUiState())
        }
    }

    suspend fun measureConnectedProfile(): ProfileProbeResult {
        val client = withContext(Dispatchers.IO) { runCatching { createSpeedTestClient() }.getOrNull() }
        return connectedProbeResult(client?.let { measureHttpPing(it) })
    }

    fun refreshProfileProbes(indices: List<Int>) {
        val current = _state.value
        val profiles = current.settings.profiles
        val now = SystemClock.elapsedRealtime()
        val requested = indices.distinct().filter { index ->
            index in profiles.indices && current.profileProbes[index]?.isFresh(now) != true
        }
        if (requested.isEmpty()) return
        val activeRequest = profileProbeRequest
        if (activeRequest != null) {
            pendingProfileProbeIndices.addAll(requested - activeRequest.indices.toSet())
            return
        }

        val request = ProfileProbeRequest(profiles.toList(), requested)
        profileProbeRequest = request
        _state.value = current.copy(
            profileProbes = current.profileProbes + requested.associateWith {
                ProfileProbeResult(ProfileProbeStatus.Checking)
            },
        )
        profileProbeJob = viewModelScope.launch {
            try {
                val snapshotKey = withContext(Dispatchers.IO) {
                    request.writeSnapshot(getApplication<Application>().cacheDir)
                }
                if (profileProbeRequest?.id != request.id) return@launch
                getApplication<Application>().startService(
                    Intent(getApplication(), ProfileProbeService::class.java)
                        .setAction(ProfileProbeService.ACTION_PROBE)
                        .putExtra(ProfileProbeService.EXTRA_REQUEST_ID, request.id)
                        .putExtra(ProfileProbeService.EXTRA_SNAPSHOT_KEY, snapshotKey)
                        .putExtra(ProfileProbeService.EXTRA_INDICES, requested.toIntArray()),
                )
                delay(10_000L + ((requested.size + 3) / 4) * ProfileLatencyProbe.MAX_DURATION_MILLIS)
                cancelProfileProbes(clearQueue = false)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                finishProfileProbes(request.id)
            } finally {
                request.deleteSnapshot(getApplication<Application>().cacheDir)
            }
        }
    }

    fun applyProfileProbeResult(requestId: String, index: Int, delayMillis: Int) {
        if (profileProbeRequest?.accepts(requestId, index, _state.value.settings.profiles) != true) return
        val result = if (delayMillis > 0) {
            ProfileProbeResult(ProfileProbeStatus.Available, delayMillis, SystemClock.elapsedRealtime())
        } else {
            ProfileProbeResult(ProfileProbeStatus.Unavailable)
        }
        _state.value = _state.value.copy(profileProbes = _state.value.profileProbes + (index to result))
    }

    fun finishProfileProbes(requestId: String) {
        if (profileProbeRequest?.id != requestId) return
        profileProbeRequest = null
        profileProbeJob?.cancel()
        profileProbeJob = null
        _state.value = _state.value.copy(profileProbes = _state.value.profileProbes.completedProbes())
        if (pendingProfileProbeIndices.isNotEmpty()) {
            val pending = pendingProfileProbeIndices.toList()
            pendingProfileProbeIndices.clear()
            refreshProfileProbes(pending)
        }
    }

    private fun cancelProfileProbes(clearQueue: Boolean = true) {
        if (clearQueue) pendingProfileProbeIndices.clear()
        val request = profileProbeRequest ?: return
        getApplication<Application>().stopService(
            Intent(getApplication(), ProfileProbeService::class.java),
        )
        finishProfileProbes(request.id)
    }

    fun canInstallUpdates(): Boolean = updater.canRequestPackageInstalls()

    fun updatePermissionIntent(): Intent = updater.installPermissionIntent()

    fun updateInstallIntent(): Intent? = _state.value.update.apkPath
        .takeIf(String::isNotBlank)
        ?.let(::File)
        ?.takeIf(File::isFile)
        ?.let(updater::installIntent)

    fun markUpdateAwaitingPermission() {
        _state.value = _state.value.copy(
            update = _state.value.update.copy(stage = UpdateStage.AwaitingPermission),
        )
    }

    fun markUpdateInstallerOpened() {
        _state.value = _state.value.copy(
            update = _state.value.update.copy(stage = UpdateStage.Installing),
        )
    }

    fun failUpdateInstall(message: String) {
        _state.value = _state.value.copy(
            update = _state.value.update.copy(stage = UpdateStage.Error, message = message),
        )
    }

    suspend fun importProfile(value: String): Result<Unit> {
        val trimmed = value.trim()
        if (trimmed.isBlank()) return Result.failure(IllegalArgumentException("Буфер обмена пуст."))
        if (trimmed.startsWith("http://", ignoreCase = true)) {
            return Result.failure(IllegalArgumentException("Подписка должна использовать HTTPS"))
        }
        if (trimmed.startsWith("https://", ignoreCase = true)) {
            val groupName = runCatching { subscriptionDisplayName(trimmed) }.getOrElse {
                return Result.failure(IllegalArgumentException("Некорректная ссылка подписки"))
            }
            val parsed = withContext(Dispatchers.IO) {
                SubscriptionFetcher.fetch(trimmed).fold(SubscriptionParser::parse) { Result.failure(it) }
            }.getOrElse { error ->
                val reason = error.message ?: "Не удалось разобрать профили из подписки"
                return Result.failure(IllegalArgumentException("Ошибка загрузки подписки: $reason"))
            }
            return finishProfileImport(parsed.profiles.map { it.copy(group = groupName) })
        }

        val parsed = withContext(Dispatchers.Default) { SubscriptionParser.parse(trimmed) }
            .getOrElse { return Result.failure(it) }
        return finishProfileImport(parsed.profiles)
    }

    private fun finishProfileImport(importedProfiles: List<VpnProfile>): Result<Unit> {
        val current = _state.value
        val merged = mergeImportedProfiles(current.settings.profiles, importedProfiles)
            ?: return Result.failure(IllegalArgumentException("Не удалось разобрать профили из подписки"))
        // Importing never changes the selected profile or starts a connection on its own.
        if (!updateSettings(current.settings.copy(profiles = merged.profiles), reportFailure = false)) {
            return Result.failure(IllegalStateException("Не удалось сохранить настройки"))
        }
        _state.value = _state.value.copy(commandError = null, pendingImportedProfileIndex = merged.importedIndex)
        regenerateConfig()
        return Result.success(Unit)
    }

    fun dismissImportedProfilePrompt() {
        _state.value = _state.value.copy(pendingImportedProfileIndex = null)
    }

    fun connectImportedProfile(requestStart: () -> Unit) {
        val index = _state.value.pendingImportedProfileIndex ?: return
        val settings = _state.value.settings
        if (index !in settings.profiles.indices) {
            dismissImportedProfilePrompt()
            return
        }
        dismissImportedProfilePrompt()
        val running = com.warpy.app.vpn.WarpyService.shouldBeRunning(getApplication())
        if (running && index == settings.activeProfileIndex && settings.runtimeProfileIndex(_state.value.diagnostics) == index) return
        if (!saveProfileChange(settings.copy(activeProfileIndex = index), serviceShouldRun = running)) return
        regenerateConfig()
        if (running) restartActiveRuntimeNow() else requestStart()
    }

    fun deleteProfile(index: Int) {
        val current = _state.value
        val settings = current.settings.removeProfile(index) ?: return
        val uiConnectionActive = current.connectionActive
        val serviceShouldRun = com.warpy.app.vpn.WarpyService.shouldBeRunning(getApplication())
        val plan = current.settings.failoverPlan()
        val runtimeAction = if (plan != null && index <= plan.indices.max() &&
            (uiConnectionActive || serviceShouldRun)
        ) ProfileRemovalRuntimeAction.Restart else profileRemovalRuntimeAction(
            removedIndex = index,
            remainingProfileCount = settings.profiles.size,
            runtimeProfileIndex = current.diagnostics.runtimeProfileIndex,
            activeProfileIndex = current.settings.activeProfileIndex,
            uiConnectionActive = uiConnectionActive,
            serviceShouldRun = serviceShouldRun,
        )
        if (!saveProfileChange(settings, runtimeAction, serviceShouldRun)) return
        _state.value = _state.value.copy(
            diagnostics = _state.value.diagnostics.copy(
                runtimeProfileIndex = current.diagnostics.runtimeProfileIndex
                    .takeIf { runtimeAction == ProfileRemovalRuntimeAction.Keep },
            ),
            commandError = null,
        )
        regenerateConfig()
        when (runtimeAction) {
            ProfileRemovalRuntimeAction.Keep -> Unit
            ProfileRemovalRuntimeAction.Restart -> restartActiveRuntimeNow()
            ProfileRemovalRuntimeAction.Stop -> vpnCommands.stop()
        }
    }

    fun selectProfile(index: Int) {
        val settings = _state.value.settings
        if (index !in settings.profiles.indices) return
        cancelProfileProbes()
        if (!saveProfileChange(settings.copy(activeProfileIndex = index))) return

        clearCommandError()
        regenerateConfig()
        restartActiveRuntimeNow()
    }

    fun setAdBlockEnabled(enabled: Boolean) {
        if (!updateSettings(_state.value.settings.copy(adBlockEnabled = enabled))) return
        regenerateConfig()
        scheduleActiveRuntimeRestart()
    }

    fun setBlockQuic(enabled: Boolean) {
        if (!store.markBlockQuicUserConfigured()) {
            fail("Не удалось сохранить настройки")
            return
        }
        if (!updateSettings(_state.value.settings.copy(blockQuic = enabled))) return
        regenerateConfig()
        scheduleActiveRuntimeRestart()
    }

    fun setBypassLan(enabled: Boolean) {
        if (!updateSettings(_state.value.settings.copy(bypassLan = enabled))) return
        regenerateConfig()
        scheduleActiveRuntimeRestart()
    }

    fun setStabilityModeEnabled(enabled: Boolean) {
        if (!updateSettings(_state.value.settings.copy(stabilityModeEnabled = enabled))) return
        regenerateConfig()
        scheduleActiveRuntimeRestart()
    }

    fun setCellularRescueEnabled(enabled: Boolean) {
        updateSettings(_state.value.settings.copy(cellularRescueEnabled = enabled))
    }

    fun setReserveProfiles(profiles: List<VpnProfile>) {
        val settings = _state.value.settings
        if (!settings.stabilityModeEnabled || profiles == settings.reserveProfiles) return
        val next = settings.copy(reserveProfiles = profiles)
        val changed = next.failoverPlan() != settings.failoverPlan()
        if (!saveProfileChange(next)) return
        if (changed) {
            regenerateConfig()
            scheduleActiveRuntimeRestart()
        }
    }

    fun setAutoStartOnBoot(enabled: Boolean) {
        if (!updateSettings(_state.value.settings.copy(autoStartOnBoot = enabled))) return
        regenerateConfig()
    }

    fun setLanguage(language: AppLanguage) {
        updateSettings(_state.value.settings.copy(language = language))
    }

    fun setMtu(mtu: Int) {
        val normalizedMtu = if (mtu == 0) 0 else mtu.coerceIn(1280, 1500)
        if (!updateSettings(_state.value.settings.copy(mtu = normalizedMtu))) return
        regenerateConfig()
        scheduleActiveRuntimeRestart()
    }

    fun setAppTunnelMode(mode: AppTunnelMode) {
        if (!updateSettings(_state.value.settings.copy(appTunnelMode = mode))) return
        regenerateConfig()
        scheduleActiveRuntimeRestart()
    }

    fun toggleTunneledApp(packageName: String) {
        val settings = _state.value.settings
        val apps = settings.tunneledApps.toMutableSet()
        if (!apps.add(packageName)) apps.remove(packageName)
        if (!updateSettings(settings.copy(tunneledApps = apps))) return
        regenerateConfig()
        scheduleActiveRuntimeRestart()
    }

    fun setSiteTunnelMode(mode: AppTunnelMode) {
        if (!updateSettings(_state.value.settings.copy(siteTunnelMode = mode))) return
        regenerateConfig()
        scheduleActiveRuntimeRestart()
    }

    fun addTunneledSite(value: String) {
        val site = normalizeTunnelSite(value) ?: return
        val settings = _state.value.settings
        if (!updateSettings(settings.copy(tunneledSites = settings.tunneledSites + site))) return
        regenerateConfig()
        scheduleActiveRuntimeRestart()
    }

    fun removeTunneledSite(site: String) {
        val settings = _state.value.settings
        if (!updateSettings(settings.copy(tunneledSites = settings.tunneledSites - site))) return
        regenerateConfig()
        scheduleActiveRuntimeRestart()
    }

    internal fun startVpn(forceRestart: Boolean = false): VpnLaunchResult {
        cancelProfileProbes()
        val settings = _state.value.settings
        val result = vpnCommands.start(
            settings = settings,
            config = configForCurrentSettings(),
            forceRestart = forceRestart,
        )
        handleVpnLaunchResult(result)
        if (result == VpnLaunchResult.Started) {
            _state.value = _state.value.copy(vpnStartPending = true)
        }
        return result
    }

    fun stopVpn() {
        vpnCommands.stop()
        _state.value = _state.value.copy(vpnStartPending = false)
        clearCommandError()
    }

    fun applyServiceConnecting(message: String) {
        cancelSpeedTest()
        _state.value = _state.value.copy(
            vpnStartPending = false,
            diagnostics = _state.value.diagnostics.copy(
                status = VpnStatus.Connecting,
                message = message,
                speedText = "—",
                pingText = "—",
                connectedAtMillis = 0L,
                uptimeText = "",
            ),
            commandError = null,
        )
    }

    fun applyServiceConnected(
        message: String,
        connectedAtElapsedMillis: Long = 0L,
        runtimeProfileIndex: Int = -1,
    ) {
        val current = _state.value.diagnostics
        val connectedAt = connectedAtElapsedMillis
            .takeIf { it > 0L }
            ?: current.connectedAtMillis
                .takeIf { current.status == VpnStatus.Connected && it > 0L }
            ?: SystemClock.elapsedRealtime()
        val settings = store.load()
        applySettingsSnapshot(settings)
        val runtimeIndex = runtimeProfileIndex.takeIf { it in settings.profiles.indices }
        val changed = connectedAt != current.connectedAtMillis || current.runtimeProfileIndex != runtimeIndex
        if (changed) {
            cancelSpeedTest()
            lastPingAt = 0L
        }
        _state.value = _state.value.copy(
            settings = settings,
            diagnostics = _state.value.diagnostics.copy(
                status = VpnStatus.Connected,
                message = message,
                connectedAtMillis = connectedAt,
                runtimeProfileIndex = runtimeIndex,
                speedText = if (changed) "—" else current.speedText,
                pingText = if (changed) "—" else current.pingText,
            ),
            vpnStartPending = false,
            commandError = null,
        )
        updateConnectionStats()
    }

    fun applyServiceStopped() {
        cancelSpeedTest()
        _state.value = _state.value.copy(
            vpnStartPending = false,
            diagnostics = _state.value.diagnostics.copy(
                status = VpnStatus.Idle,
                message = "VPN выключен",
                speedText = "—",
                pingText = "—",
                uptimeText = "",
                connectedAtMillis = 0L,
                runtimeProfileIndex = null,
            ),
            commandError = null,
        )
    }

    fun fail(message: String) {
        _state.value = _state.value.copy(
            commandError = message,
        )
    }

    fun applyServiceError(message: String) {
        cancelSpeedTest()
        _state.value = _state.value.copy(
            vpnStartPending = false,
            diagnostics = _state.value.diagnostics.copy(
                status = VpnStatus.Error,
                message = message,
                speedText = "—",
                pingText = "—",
                uptimeText = "",
                connectedAtMillis = 0L,
            ),
            commandError = null,
        )
    }

    private fun clearCommandError() {
        if (_state.value.commandError != null) {
            _state.value = _state.value.copy(commandError = null)
        }
    }

    private fun handleVpnLaunchResult(result: VpnLaunchResult) {
        when (result) {
            VpnLaunchResult.Started -> clearCommandError()
            VpnLaunchResult.PermissionRequired -> fail("Android требует разрешение на VPN")
            VpnLaunchResult.MissingConfiguration -> fail("Профиль не настроен или конфиг пустой")
            is VpnLaunchResult.Failed -> fail(result.message)
        }
    }

    private fun scheduleActiveRuntimeRestart() {
        vpnCommands.scheduleRestartIfRunning(
            settings = { _state.value.settings },
            config = ::configForCurrentSettings,
            onResult = ::handleVpnLaunchResult,
        )
    }

    private fun restartActiveRuntimeNow() {
        vpnCommands.restartNowIfRunning(
            settings = _state.value.settings,
            config = configForCurrentSettings(),
        )?.let(::handleVpnLaunchResult)
    }

    fun runSpeedTest() {
        val current = _state.value
        if (current.diagnostics.speedTest.running) return
        if (current.diagnostics.status != VpnStatus.Connected) {
            setSpeedTest(
                SpeedTestState(
                    stage = "VPN выключен",
                    errorText = "Сначала включите VPN",
                )
            )
            return
        }

        speedTestJob?.cancel()
        speedTestJob = viewModelScope.launch {
            try {
                setSpeedTest(SpeedTestState(running = true, stage = "Сейчас замеряем: пинг"))
                val client = withContext(Dispatchers.IO) { runCatching { createSpeedTestClient() }.getOrNull() }
                if (client == null) {
                    setSpeedTest(
                        SpeedTestState(
                            running = false,
                            stage = "Тест неполный",
                            errorText = "Спидтест недоступен: локальный proxy не отвечает",
                        )
                    )
                    return@launch
                }

                val ping = measureHttpPing(client)
                val pingText = ping?.let { "$it мс" } ?: "—"
                setSpeedTest(SpeedTestState(running = true, stage = "Сейчас замеряем: загрузку", pingText = pingText))
                val download = runCatching {
                    measureTransfer(client, upload = false) { bytesPerSecond ->
                        updateSpeedTest {
                            val liveMbps = smoothLiveSpeed(it.liveMbps, bytesPerSecond.toMbps())
                            it.copy(
                                liveMbps = liveMbps,
                            )
                        }
                    }
                }
                coroutineContext.ensureActive()
                val downloadText = download.getOrNull()?.let(::formatMegabits) ?: "—"

                setSpeedTest(
                    SpeedTestState(
                        running = true,
                        stage = "Сейчас замеряем: отдачу",
                        pingText = pingText,
                        downloadText = downloadText,
                        liveMbps = 0f,
                    )
                )
                val upload = runCatching {
                    measureTransfer(client, upload = true) { bytesPerSecond ->
                        updateSpeedTest {
                            val liveMbps = smoothLiveSpeed(it.liveMbps, bytesPerSecond.toMbps())
                            it.copy(
                                liveMbps = liveMbps,
                            )
                        }
                    }
                }
                coroutineContext.ensureActive()
                val uploadText = upload.getOrNull()?.let(::formatMegabits) ?: "—"
                val error = speedTestError(ping == null, download.isFailure, upload.isFailure)

                setSpeedTest(
                    SpeedTestState(
                        running = false,
                        stage = if (error.isBlank()) "" else "Тест неполный",
                        pingText = pingText,
                        downloadText = downloadText,
                        uploadText = uploadText,
                        liveMbps = upload.getOrNull()?.toMbps() ?: 0f,
                        errorText = error,
                    )
                )
            } finally {
                if (speedTestJob === coroutineContext[kotlinx.coroutines.Job]) speedTestJob = null
            }
        }
    }

    fun cancelSpeedTest() {
        speedTestJob?.cancel()
        speedTestJob = null
        val current = _state.value
        if (current.diagnostics.speedTest.running) {
            setSpeedTest(current.diagnostics.speedTest.cancelled())
        }
    }

    fun clearSpeedTestError() {
        _state.value = _state.value.copy(
            diagnostics = _state.value.diagnostics.copy(speedTest = _state.value.diagnostics.speedTest.copy(errorText = ""))
        )
    }

    fun configForCurrentSettings(): String {
        regenerateConfig()
        return _state.value.diagnostics.generatedConfig
    }

    private fun saveProfileChange(
        settings: AppSettings,
        action: ProfileRemovalRuntimeAction = ProfileRemovalRuntimeAction.Restart,
        serviceShouldRun: Boolean = com.warpy.app.vpn.WarpyService.shouldBeRunning(getApplication()),
    ): Boolean {
        // Keep the running profile in the saved list when the replacement cannot start.
        _state.value.profileChangeError(serviceShouldRun, action)?.let {
            fail(it)
            return false
        }
        return updateSettings(settings)
    }

    private fun updateSettings(settings: AppSettings, reportFailure: Boolean = true): Boolean {
        val normalizedSettings = settings.copy(
            activeProfileIndex = settings.activeProfileIndex.coerceIn(0, settings.profiles.lastIndex.coerceAtLeast(0)),
            reserveProfiles = settings.currentReserves(),
        )
        if (!store.save(normalizedSettings)) {
            if (reportFailure) fail("Не удалось сохранить настройки")
            return false
        }
        applySettingsSnapshot(normalizedSettings)
        return true
    }

    private fun applySettingsSnapshot(settings: AppSettings) {
        val profilesChanged = settings.profiles != _state.value.settings.profiles
        if (profilesChanged) cancelProfileProbes()
        _state.value = _state.value.copy(
            settings = settings,
            profileProbes = if (profilesChanged) emptyMap() else _state.value.profileProbes,
            pendingImportedProfileIndex = _state.value.pendingImportedProfileIndex.takeUnless { profilesChanged },
        )
    }

    private fun regenerateConfig() {
        val config = runCatching { SingBoxConfigBuilder.build(_state.value.settings) }.getOrDefault("")
        _state.value = _state.value.copy(
            diagnostics = _state.value.diagnostics.copy(generatedConfig = config)
        )
    }

    private fun setSpeedTest(speedTest: SpeedTestState) {
        _state.value = _state.value.copy(
            diagnostics = _state.value.diagnostics.copy(speedTest = speedTest)
        )
    }

    private fun updateSpeedTest(transform: (SpeedTestState) -> SpeedTestState) {
        _state.value = _state.value.copy(
            diagnostics = _state.value.diagnostics.copy(
                speedTest = transform(_state.value.diagnostics.speedTest),
            )
        )
    }

    fun setTrafficStats(rxSpeed: Long, txSpeed: Long) {
        if (!uiVisible) return
        val active = _state.value.diagnostics.status == VpnStatus.Connected || _state.value.diagnostics.status == VpnStatus.Connecting
        if (!active) return
        val speedText = formatSpeed(rxSpeed.toDouble() + txSpeed.toDouble())
        if (_state.value.diagnostics.speedText == speedText) return
        _state.value = _state.value.copy(
            diagnostics = _state.value.diagnostics.copy(
                speedText = speedText
            )
        )
    }

    private fun updateConnectionStats() {
        val state = _state.value
        val active = state.diagnostics.status == VpnStatus.Connected || state.diagnostics.status == VpnStatus.Connecting
        if (!active) {
            if (state.diagnostics.speedText != "—" || state.diagnostics.pingText != "—" || state.diagnostics.uptimeText.isNotBlank()) {
                _state.value = state.copy(diagnostics = state.diagnostics.copy(speedText = "—", pingText = "—", uptimeText = ""))
            }
            return
        }

        val now = SystemClock.elapsedRealtime()
        val uptimeText = if (state.diagnostics.status == VpnStatus.Connected && state.diagnostics.connectedAtMillis > 0L) {
            formatUptime(now - state.diagnostics.connectedAtMillis)
        } else {
            ""
        }

        _state.value = _state.value.copy(
            diagnostics = _state.value.diagnostics.copy(
                uptimeText = uptimeText,
            )
        )

        val profileIndex = state.diagnostics.runtimeProfileIndex ?: state.settings.activeProfileIndex
        val profile = state.settings.profiles.getOrNull(profileIndex) ?: return
        if (!pingInFlight && state.diagnostics.status == VpnStatus.Connected &&
            now - lastPingAt >= PING_INTERVAL_MS
        ) {
            pingInFlight = true
            lastPingAt = now
            viewModelScope.launch {
                try {
                    val ping = withContext(Dispatchers.IO) {
                        runCatching {
                            val network = checkNotNull(com.warpy.app.vpn.WarpyService.activePhysicalNetwork())
                            val address = network.getAllByName(profile.server).first()
                            // UDP listeners cannot answer a TCP handshake. Time the same
                            // server's HTTPS port, independently of tunnel validation.
                            val port = if (profile.protocol.isUdpBased) 443 else profile.port
                            "${measureTcpLatency(network.socketFactory, InetSocketAddress(address, port))} мс"
                        }.getOrDefault("—")
                    }
                    val current = _state.value
                    if (!cleared && uiVisible && current.diagnostics.status == VpnStatus.Connected &&
                        current.diagnostics.connectedAtMillis == state.diagnostics.connectedAtMillis &&
                        current.diagnostics.runtimeProfileIndex == state.diagnostics.runtimeProfileIndex &&
                        current.settings.activeProfileIndex == state.settings.activeProfileIndex
                    ) {
                        _state.value = current.copy(diagnostics = current.diagnostics.copy(pingText = ping))
                    }
                } finally {
                    pingInFlight = false
                }
            }
        }
    }

    private fun createSpeedTestClient(): OkHttpClient {
        val port = com.warpy.app.vpn.WarpyService.activeProxyPort()
        val authorization = com.warpy.app.vpn.WarpyService.activeProxyAuthorization()
        check(port > 0) { "speedtest proxy unavailable" }
        check(authorization != null) { "speedtest proxy credentials unavailable" }
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(SPEED_TEST_PROXY_HOST, port))
        return OkHttpClient.Builder()
            .followRedirects(false)
            .proxy(proxy)
            .proxyAuthenticator { _, response ->
                response.request.newBuilder()
                    .header("Proxy-Authorization", authorization)
                    .build()
            }
            .connectTimeout(SPEED_TEST_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(SPEED_TEST_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .callTimeout(SPEED_TEST_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .build()
    }

    override fun onCleared() {
        cleared = true
        cancelProfileProbes()
        vpnCommands.close()
        speedTestJob?.cancel()
        speedTestJob = null
        handler.removeCallbacksAndMessages(null)
        super.onCleared()
    }

    private fun formatSpeed(bytesPerSecond: Double): String =
        if (bytesPerSecond >= 1024 * 1024) {
            "%.1f МБ/с".format(bytesPerSecond / 1024 / 1024)
        } else {
            "%.0f КБ/с".format(bytesPerSecond / 1024)
        }

    private fun formatMegabits(bytesPerSecond: Double): String =
        "%.0f Мбит/с".format(bytesPerSecond * 8.0 / 1_000_000.0)

    private fun speedTestError(pingFailed: Boolean, downloadFailed: Boolean, uploadFailed: Boolean): String {
        val failed = buildList {
            if (pingFailed) add("пинг")
            if (downloadFailed) add("загрузка")
            if (uploadFailed) add("отдача")
        }
        return if (failed.isEmpty()) "" else "Не удалось измерить: ${failed.joinToString(", ")}"
    }

    private fun Double.toMbps(): Float =
        (this * 8.0 / 1_000_000.0).toFloat().coerceAtLeast(0f)

    private fun smoothLiveSpeed(previous: Float, next: Float): Float =
        if (previous <= 0f) next else previous * 0.70f + next * 0.30f

    private fun formatUptime(elapsedMillis: Long): String {
        val totalSeconds = (elapsedMillis / 1000).coerceAtLeast(0)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%02d:%02d".format(minutes, seconds)
        }
    }

    private companion object {
        const val STATS_INTERVAL_MS = 1000L
        const val PING_INTERVAL_MS = 10_000L
        const val SPEED_TEST_PROXY_HOST = "127.0.0.1"
        const val SPEED_TEST_TIMEOUT_MS = 3_000
    }
}

internal fun normalizeTunnelSite(value: String): String? {
    val host = value.trim()
        .lowercase()
        .removePrefix("https://")
        .removePrefix("http://")
        .substringBefore('/')
        .substringBefore(':')
        .trim('.')
    val isDomainSuffix = host.contains('.') || host.matches(Regex("[a-z]{2,63}|xn--[a-z0-9-]{1,59}"))
    return host.takeIf { it.isNotBlank() && isDomainSuffix && it.none(Char::isWhitespace) }
}

internal fun AppSettings.removeProfile(index: Int): AppSettings? {
    if (index !in profiles.indices) return null

    val remainingProfiles = profiles.filterIndexed { profileIndex, _ -> profileIndex != index }
    val nextActiveIndex = when {
        remainingProfiles.isEmpty() -> 0
        index < activeProfileIndex -> activeProfileIndex - 1
        index == activeProfileIndex -> index.coerceAtMost(remainingProfiles.lastIndex)
        else -> activeProfileIndex
    }
    return copy(
        profiles = remainingProfiles,
        reserveProfiles = reserveProfiles - profiles[index],
        activeProfileIndex = nextActiveIndex,
    )
}
