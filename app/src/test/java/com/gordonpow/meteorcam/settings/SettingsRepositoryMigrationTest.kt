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
    fun 舊手動曝光在V3遷移前一律改為自動() = withRepo { repo, store ->
        store.edit {
            it[booleanPreferencesKey("manualExposure")] = true
            it[longPreferencesKey("exposureTimeNs")] = 33_333_333L
            it[booleanPreferencesKey("focusAuto")] = false
        }
        val s = repo.settings.first()
        // 2026-12-16 使用者要求相機參數預設全自動，V3 旗標寫入前一律 AUTO
        assertEquals(true, s.shutterAuto)
        assertEquals(true, s.isoAuto)
        assertEquals(true, s.focusAuto)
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
    fun V3遷移後新鍵優先於舊鍵() = withRepo { repo, store ->
        store.edit {
            it[booleanPreferencesKey("settingsMigratedV3")] = true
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

    @Test
    fun AI門檻舊預設0點4遷移為新預設() = withRepo { repo, store ->
        store.edit { it[androidx.datastore.preferences.core.floatPreferencesKey("aiThreshold")] = 0.4f }
        assertEquals(0.25f, repo.settings.first().aiThreshold, 0f)
    }

    @Test
    fun AI門檻自訂值保留() = withRepo { repo, store ->
        store.edit { it[androidx.datastore.preferences.core.floatPreferencesKey("aiThreshold")] = 0.6f }
        assertEquals(0.6f, repo.settings.first().aiThreshold, 0f)
    }

    @Test
    fun 最短線長舊預設0點05遷移為新預設() = withRepo { repo, store ->
        store.edit { it[androidx.datastore.preferences.core.floatPreferencesKey("minLineFraction")] = 0.05f }
        assertEquals(0.04f, repo.settings.first().minLineFraction, 0f)
    }

    @Test
    fun 遷移旗標寫入後使用者可設回舊預設值() = withRepo { repo, _ ->
        repo.update { it.copy(aiThreshold = 0.4f, minLineFraction = 0.05f) }
        val s = repo.settings.first()
        assertEquals(0.4f, s.aiThreshold, 0f)
        assertEquals(0.05f, s.minLineFraction, 0f)
    }
}
