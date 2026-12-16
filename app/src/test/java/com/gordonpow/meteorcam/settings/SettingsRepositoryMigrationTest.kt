package com.gordonpow.meteorcam.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class SettingsRepositoryMigrationTest {

    private fun withRepo(block: suspend (SettingsRepository, androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>) -> Unit) {
        val file = File.createTempFile("settings", ".preferences_pb").also { it.delete() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
            runBlocking { block(SettingsRepository(store), store) }
        } finally {
            scope.cancel()
            file.delete()
        }
    }

    @Test
    fun 舊手動曝光開啟遷移為快門與ISO非自動() = withRepo { repo, store ->
        store.edit {
            it[booleanPreferencesKey("manualExposure")] = true
            it[longPreferencesKey("exposureTimeNs")] = 33_333_333L
        }
        val s = repo.settings.first()
        assertEquals(false, s.shutterAuto)
        assertEquals(false, s.isoAuto)
        assertEquals(33_333_333L, s.exposureTimeNs)
    }

    @Test
    fun 舊手動曝光關閉遷移為快門與ISO自動() = withRepo { repo, store ->
        store.edit { it[booleanPreferencesKey("manualExposure")] = false }
        val s = repo.settings.first()
        assertEquals(true, s.shutterAuto)
        assertEquals(true, s.isoAuto)
    }

    @Test
    fun 新鍵存在時優先於舊鍵() = withRepo { repo, store ->
        store.edit {
            it[booleanPreferencesKey("manualExposure")] = false
            it[booleanPreferencesKey("shutterAuto")] = false
            it[booleanPreferencesKey("isoAuto")] = false
        }
        val s = repo.settings.first()
        assertEquals(false, s.shutterAuto)
        assertEquals(false, s.isoAuto)
    }

    @Test
    fun 全新安裝使用預設值() = withRepo { repo, _ ->
        assertEquals(AppSettings(), repo.settings.first())
    }

    @Test
    fun 寫入後讀回新欄位() = withRepo { repo, _ ->
        repo.update { it.copy(fps = 30, hdr = true, wbKelvin = 5200, focusAuto = true, shutterAuto = true) }
        val s = repo.settings.first()
        assertEquals(30, s.fps)
        assertEquals(true, s.hdr)
        assertEquals(5200, s.wbKelvin)
        assertEquals(true, s.focusAuto)
        assertEquals(true, s.shutterAuto)
    }
}
