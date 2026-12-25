package com.warpy.app

import com.warpy.app.model.AppSettings
import com.warpy.app.model.AppTunnelMode
import com.warpy.app.model.Diagnostics
import com.warpy.app.model.Protocol
import com.warpy.app.model.VpnProfile
import com.warpy.app.model.VpnStatus
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test

class ProfileDeletionTest {
    private val profiles = listOf("one", "two", "three").map { name ->
        VpnProfile(name = name, protocol = Protocol.Vless, server = "127.0.0.1", port = 443)
    }

    @Test
    fun incompleteSelectionBlocksChangesThatWouldReplaceTheRunningProfile() {
        val settings = AppSettings(profiles = profiles, appTunnelMode = AppTunnelMode.Include)
        val current = MainUiState(settings = settings, diagnostics = Diagnostics(status = VpnStatus.Connected))
        val action = profileRemovalRuntimeAction(0, 2, 0, 0, true, true)
        assertNotNull(current.profileChangeError(true, action))
        assertNotNull(current.profileChangeError(false))
        assertNull(current.profileChangeError(true, ProfileRemovalRuntimeAction.Keep))
        assertNull(current.profileChangeError(true, ProfileRemovalRuntimeAction.Stop))
        assertNull(current.copy(settings = settings.copy(tunneledApps = setOf("org.example"))).profileChangeError(true))
    }

    @Test
    fun incompleteSiteSelectionAllowsOfflineEditsButProtectsPendingAndBackgroundConnections() {
        val idle = MainUiState(settings = AppSettings(profiles = profiles, siteTunnelMode = AppTunnelMode.Include))
        assertNull(idle.profileChangeError(false))
        assertNotNull(idle.profileChangeError(true))
        assertNotNull(idle.copy(vpnStartPending = true).profileChangeError(false))
    }

    @Test
    fun removingProfileBeforeActiveKeepsTheSameProfileSelected() {
        val updated = AppSettings(profiles = profiles, activeProfileIndex = 2).removeProfile(0)

        assertEquals(listOf("two", "three"), updated?.profiles?.map(VpnProfile::name))
        assertEquals(1, updated?.activeProfileIndex)
        assertEquals("three", updated?.profile?.name)
    }

    @Test
    fun removingActiveProfileSelectsItsNearestNeighbor() {
        val updated = AppSettings(profiles = profiles, activeProfileIndex = 2).removeProfile(2)

        assertEquals(listOf("one", "two"), updated?.profiles?.map(VpnProfile::name))
        assertEquals(1, updated?.activeProfileIndex)
        assertEquals("two", updated?.profile?.name)
    }

    @Test
    fun invalidIndexDoesNotChangeSettings() {
        assertNull(AppSettings(profiles = profiles).removeProfile(5))
    }

    @Test
    fun removingOnlyProfileResetsSelection() {
        val updated = AppSettings(profiles = profiles.take(1), activeProfileIndex = 0).removeProfile(0)

        assertEquals(emptyList(), updated?.profiles)
        assertEquals(0, updated?.activeProfileIndex)
        assertNull(updated?.profile)
    }

    @Test
    fun removingProfileAfterActiveKeepsActiveIndex() {
        val updated = AppSettings(profiles = profiles, activeProfileIndex = 0).removeProfile(2)

        assertEquals(listOf("one", "two"), updated?.profiles?.map(VpnProfile::name))
        assertEquals(0, updated?.activeProfileIndex)
        assertEquals("one", updated?.profile?.name)
    }

    @Test
    fun disconnectedRuntimeDoesNotRestart() {
        assertEquals(
            ProfileRemovalRuntimeAction.Keep,
            profileRemovalRuntimeAction(
                removedIndex = 0,
                remainingProfileCount = 2,
                runtimeProfileIndex = 2,
                activeProfileIndex = 2,
                uiConnectionActive = false,
                serviceShouldRun = false,
            ),
        )
    }

    @Test
    fun removingProfileBeforeRuntimeRestartsToRebuildTags() {
        assertEquals(
            ProfileRemovalRuntimeAction.Restart,
            profileRemovalRuntimeAction(
                removedIndex = 0,
                remainingProfileCount = 2,
                runtimeProfileIndex = 2,
                activeProfileIndex = 2,
                uiConnectionActive = true,
                serviceShouldRun = true,
            ),
        )
    }

    @Test
    fun removingRuntimeProfileRestarts() {
        assertEquals(
            ProfileRemovalRuntimeAction.Restart,
            profileRemovalRuntimeAction(
                removedIndex = 1,
                remainingProfileCount = 2,
                runtimeProfileIndex = 1,
                activeProfileIndex = 1,
                uiConnectionActive = true,
                serviceShouldRun = true,
            ),
        )
    }

    @Test
    fun removingProfileAfterRuntimeKeepsConnection() {
        assertEquals(
            ProfileRemovalRuntimeAction.Keep,
            profileRemovalRuntimeAction(
                removedIndex = 2,
                remainingProfileCount = 2,
                runtimeProfileIndex = 0,
                activeProfileIndex = 0,
                uiConnectionActive = true,
                serviceShouldRun = true,
            ),
        )
    }

    @Test
    fun removingLastProfileStopsRuntime() {
        assertEquals(
            ProfileRemovalRuntimeAction.Stop,
            profileRemovalRuntimeAction(
                removedIndex = 0,
                remainingProfileCount = 0,
                runtimeProfileIndex = 0,
                activeProfileIndex = 0,
                uiConnectionActive = true,
                serviceShouldRun = true,
            ),
        )
    }

    @Test
    fun persistedRuntimeWithUnknownIndexRestartsConservatively() {
        assertEquals(
            ProfileRemovalRuntimeAction.Restart,
            profileRemovalRuntimeAction(
                removedIndex = 2,
                remainingProfileCount = 2,
                runtimeProfileIndex = null,
                activeProfileIndex = 0,
                uiConnectionActive = false,
                serviceShouldRun = true,
            ),
        )
    }
}
