package com.warpy.app.data

import android.content.SharedPreferences
import com.warpy.app.model.AppSettings
import com.warpy.app.model.Protocol
import com.warpy.app.model.VpnProfile
import com.warpy.app.model.reserveIndices
import com.warpy.app.removeProfile
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class SettingsStoreTest {
    private val prefs = MemoryPreferences()
    private val securePrefs = MemoryPreferences()
    private val uiStore = SettingsStore(prefs, securePrefs)
    private val serviceStore = SettingsStore(prefs, securePrefs)
    private val profiles = listOf("old", "backup", "new").map { name ->
        VpnProfile(name, Protocol.Vless, "$name.example.com", 443)
    }

    @Test
    fun explicitReservesFollowTheConnectionAcrossReorderingAndNeverAdoptAnotherServer() {
        val settings = AppSettings(profiles = profiles, reserveProfiles = listOf(profiles[2], profiles[0]))
        assertTrue(uiStore.save(settings))
        assertEquals(listOf(2, 0), serviceStore.load().reserveIndices())
        assertFalse(prefs.contains("reserveProfilesJson"))
        val changed = listOf(profiles[0].copy(name = "Renamed"), profiles[2], profiles[1])
        assertTrue(uiStore.save(settings.copy(profiles = changed)))
        assertEquals(listOf(1, 0), serviceStore.load().reserveIndices())

        val replacement = listOf(changed[0].copy(uuid = "other"), changed[1].copy(server = "other.example.com"))
        assertTrue(uiStore.save(settings.copy(profiles = replacement)))
        assertTrue(serviceStore.load().reserveProfiles.isEmpty())
    }

    @Test
    fun deletingAReserveRemovesItsApprovalEvenIfImportedAgain() {
        val settings = AppSettings(profiles = profiles, reserveProfiles = profiles.takeLast(2))
        val reduced = requireNotNull(settings.removeProfile(1))
        assertEquals(listOf(profiles[2]), reduced.reserveProfiles)
        assertTrue(uiStore.save(reduced.copy(profiles = profiles)))
        assertEquals(listOf(2), serviceStore.load().reserveIndices())
    }

    @Test
    fun reservesAreOptInOrderedDistinctAndLimited() {
        val all = List(12) { profiles[0].copy(server = "$it.example.com") }
        val settings = AppSettings(profiles = all)
        assertTrue(settings.reserveIndices().isEmpty())
        assertTrue(uiStore.save(settings.copy(reserveProfiles = listOf(all[11]) + all.reversed())))
        assertEquals((11 downTo 4).toList(), serviceStore.load().reserveIndices())
        securePrefs.edit().putString("reserveProfilesJson", "{broken").commit()
        assertTrue(serviceStore.load().reserveIndices().isEmpty())
        assertEquals(all, serviceStore.load().profiles)
    }

    @Test
    fun migratesOnlyKnownLegacyTrojanPasswordsFromTheirOriginalLink() {
        val legacy = VpnProfile(
            "Trojan", Protocol.Trojan, "vpn.example.com", 443,
            password = "secret+value", raw = "trojan://secret%252Bvalue@vpn.example.com#Trojan",
        )
        val override = legacy.copy(password = "manual-override")
        val changedEndpoint = legacy.copy(server = "other.example.com")
        val unknownSource = legacy.copy(raw = "")
        val stored = listOf(legacy, override, changedEndpoint, unknownSource)
        prefs.edit().putInt("profilesSchemaVersion", 5).commit()
        securePrefs.edit().putString("profilesJson", serializeProfilesJson(stored)).commit()

        val expected = listOf(legacy.copy(password = "secret%2Bvalue"), override, changedEndpoint, unknownSource)

        assertEquals(expected, uiStore.load().profiles)
        assertEquals(expected, parseProfilesJson(securePrefs.getString("profilesJson", "").orEmpty()).getOrThrow())
        assertEquals(expected, SettingsStore(prefs, securePrefs).load().profiles)

        securePrefs.edit().putString("profilesJson", "{broken").commit()
        assertEquals(expected, SettingsStore(prefs, securePrefs).load().profiles)
        assertEquals(expected, parseProfilesJson(securePrefs.getString("profilesJson", "").orEmpty()).getOrThrow())
    }

    @Test
    fun delayedServiceSelectionDoesNotRestoreDeletedProfiles() {
        assertTrue(uiStore.save(AppSettings(profiles = profiles, activeProfileIndex = 2)))
        val switchSnapshot = serviceStore.load()
        val remaining = profiles.drop(2)
        assertTrue(uiStore.save(switchSnapshot.copy(profiles = remaining, activeProfileIndex = 0)))

        assertFalse(serviceStore.saveSelectedProfile(0, switchSnapshot))

        val restored = SettingsStore(prefs, securePrefs).load()
        assertEquals(remaining, restored.profiles)
        assertEquals("new", restored.profile?.name)
    }

    @Test
    fun delayedSwitchCannotReplaceANewerUserSelection() {
        assertTrue(uiStore.save(AppSettings(profiles = profiles, activeProfileIndex = 1)))
        val switchSnapshot = serviceStore.load()
        assertTrue(uiStore.save(switchSnapshot.copy(activeProfileIndex = 2)))

        assertFalse(serviceStore.saveSelectedProfile(0, switchSnapshot))
        assertEquals("new", uiStore.load().profile?.name)
    }

    @Test
    fun selectedProfileUpdatePreservesNewerRoutingSettingsAndProfileSnapshots() {
        assertTrue(uiStore.save(AppSettings(profiles = profiles)))
        val switchSnapshot = serviceStore.load()
        val updated = switchSnapshot.copy(adBlockEnabled = false, tunneledSites = setOf("ru"))
        assertTrue(uiStore.save(updated))
        val encryptedBefore = securePrefs.all

        assertTrue(serviceStore.saveSelectedProfile(2, switchSnapshot))

        assertEquals(updated.copy(activeProfileIndex = 2), uiStore.load())
        assertEquals(encryptedBefore, securePrefs.all)
    }

    @Test
    fun deletingEveryProfileSurvivesALateSwitchAndReload() {
        assertTrue(uiStore.save(AppSettings(profiles = profiles)))
        val switchSnapshot = serviceStore.load()
        assertTrue(uiStore.save(switchSnapshot.copy(profiles = emptyList())))

        assertFalse(serviceStore.saveSelectedProfile(0, switchSnapshot))
        assertEquals(emptyList(), SettingsStore(prefs, securePrefs).load().profiles)
    }

    @Test
    fun profileEditsInvalidateAnInFlightSwitchEvenWhenIndicesMatch() {
        assertTrue(uiStore.save(AppSettings(profiles = profiles)))
        val switchSnapshot = serviceStore.load()
        val edited = profiles.map { it.copy(server = "replacement.example.com") }
        assertTrue(uiStore.save(switchSnapshot.copy(profiles = edited)))

        assertFalse(serviceStore.saveSelectedProfile(1, switchSnapshot))
        assertEquals(edited, uiStore.load().profiles)
    }

    @Test
    fun outOfRangeSelectionDoesNotChangeTheStoredProfile() {
        assertTrue(uiStore.save(AppSettings(profiles = profiles, activeProfileIndex = 2)))
        val snapshot = serviceStore.load()

        assertFalse(serviceStore.saveSelectedProfile(-1, snapshot))
        assertFalse(serviceStore.saveSelectedProfile(profiles.size, snapshot))
        assertEquals(snapshot, uiStore.load())
    }

    @Test
    fun failedSelectionCommitIsReported() {
        assertTrue(uiStore.save(AppSettings(profiles = profiles)))
        val snapshot = serviceStore.load()
        prefs.commitSucceeds = false

        assertFalse(serviceStore.saveSelectedProfile(2, snapshot))
    }
}

private class MemoryPreferences : SharedPreferences {
    private val values = mutableMapOf<String?, Any?>()
    var commitSucceeds = true

    override fun getAll(): MutableMap<String, *> = values.filterKeys { it != null }
        .mapKeys { it.key!! }.toMutableMap()
    override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
        (values[key] as? Set<*>)?.filterIsInstance<String>()?.toMutableSet() ?: defValues
    override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
    override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
    override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
    override fun contains(key: String?): Boolean = values.containsKey(key)
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val changes = mutableMapOf<String?, Any?>()
        private var clear = false
        override fun putString(key: String?, value: String?) = apply { changes[key] = value }
        override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { changes[key] = values?.toSet() }
        override fun putInt(key: String?, value: Int) = apply { changes[key] = value }
        override fun putLong(key: String?, value: Long) = apply { changes[key] = value }
        override fun putFloat(key: String?, value: Float) = apply { changes[key] = value }
        override fun putBoolean(key: String?, value: Boolean) = apply { changes[key] = value }
        override fun remove(key: String?) = apply { changes[key] = null }
        override fun clear() = apply { clear = true }
        override fun commit(): Boolean {
            if (!commitSucceeds) return false
            if (clear) values.clear()
            changes.forEach { (key, value) ->
                if (value == null) values.remove(key) else values[key] = value
            }
            return true
        }
        override fun apply() { commit() }
    }
}
