package com.fanja.solvequiz.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Persistent encrypted storage backed by Android Keystore (AES-256-GCM).
 * Supports multiple named API keys per AI provider and auto-migrates legacy single keys.
 */
class SecurePrefs(context: Context) {

    private val appContext = context.applicationContext

    private val prefs: SharedPreferences by lazy {
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        EncryptedSharedPreferences.create(
            appContext,
            PREFS_FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    fun getProvider(): AiProvider {
        val raw = prefs.getString(KEY_PROVIDER, AiProvider.GEMINI.name)
        return AiProvider.entries.firstOrNull { it.name == raw } ?: AiProvider.GEMINI
    }

    fun setProvider(provider: AiProvider) {
        prefs.edit().putString(KEY_PROVIDER, provider.name).apply()
    }

    fun getKeysForProvider(provider: AiProvider): List<SavedApiKey> {
        migrateLegacyKeysIfNeeded()
        return loadAllKeys().filter { it.provider == provider }
    }

    fun getActiveKey(provider: AiProvider = getProvider()): SavedApiKey? {
        val keys = getKeysForProvider(provider)
        if (keys.isEmpty()) return null
        val activeId = prefs.getString(activeKeyPref(provider), null)
        return keys.firstOrNull { it.id == activeId } ?: keys.first()
    }

    fun getApiKey(provider: AiProvider = getProvider()): String {
        return getActiveKey(provider)?.key?.trim().orEmpty()
    }

    fun hasApiKey(provider: AiProvider = getProvider()): Boolean = getApiKey(provider).isNotBlank()

    fun saveKey(
        provider: AiProvider,
        label: String,
        rawKey: String,
        existingId: String? = null
    ): SavedApiKey {
        migrateLegacyKeysIfNeeded()
        val cleanKey = rawKey.trim()
        val all = loadAllKeys().toMutableList()
        val existingIdx = if (existingId != null) all.indexOfFirst { it.id == existingId } else -1

        val finalLabel = label.trim().ifEmpty {
            val count = all.count { it.provider == provider } + 1
            "Key $count"
        }

        val saved = if (existingIdx >= 0) {
            val updated = all[existingIdx].copy(label = finalLabel, key = cleanKey)
            all[existingIdx] = updated
            updated
        } else {
            val created = SavedApiKey(
                id = UUID.randomUUID().toString(),
                provider = provider,
                label = finalLabel,
                key = cleanKey
            )
            all.add(created)
            created
        }

        persistAllKeys(all)
        prefs.edit().putString(activeKeyPref(provider), saved.id).apply()
        return saved
    }

    fun selectActiveKey(provider: AiProvider, keyId: String) {
        prefs.edit().putString(activeKeyPref(provider), keyId).apply()
    }

    fun deleteKey(provider: AiProvider, keyId: String) {
        migrateLegacyKeysIfNeeded()
        val all = loadAllKeys().filterNot { it.id == keyId }
        persistAllKeys(all)
        val remaining = all.filter { it.provider == provider }
        val activeId = prefs.getString(activeKeyPref(provider), null)
        if (activeId == keyId) {
            prefs.edit().putString(activeKeyPref(provider), remaining.firstOrNull()?.id).apply()
        }
    }

    fun getTargetPackage(): String = prefs.getString(KEY_TARGET_PACKAGE, "")?.trim().orEmpty()

    fun getTargetAppLabel(): String = prefs.getString(KEY_TARGET_LABEL, "")?.trim().orEmpty()

    fun setTargetApp(packageName: String, label: String) {
        prefs.edit()
            .putString(KEY_TARGET_PACKAGE, packageName.trim())
            .putString(KEY_TARGET_LABEL, label.trim())
            .apply()
    }

    fun getTriggerMode(): TriggerMode {
        val raw = prefs.getString(KEY_TRIGGER_MODE, TriggerMode.AUTO.name)
        return TriggerMode.entries.firstOrNull { it.name == raw } ?: TriggerMode.AUTO
    }

    fun setTriggerMode(mode: TriggerMode) {
        prefs.edit().putString(KEY_TRIGGER_MODE, mode.name).apply()
    }

    fun getReadMode(): ReadMode {
        val raw = prefs.getString(KEY_READ_MODE, ReadMode.AUTO.name)
        return ReadMode.entries.firstOrNull { it.name == raw } ?: ReadMode.AUTO
    }

    fun setReadMode(mode: ReadMode) {
        prefs.edit().putString(KEY_READ_MODE, mode.name).apply()
    }

    private fun migrateLegacyKeysIfNeeded() {
        if (prefs.getBoolean(KEY_MIGRATED_MULTI_KEYS, false)) return
        val migrated = loadAllKeys().toMutableList()
        val editor = prefs.edit()

        AiProvider.entries.forEach { provider ->
            val legacy = prefs.getString("api_key_${provider.name}", null)?.trim()
                ?: if (provider == AiProvider.GEMINI) {
                    prefs.getString(KEY_LEGACY_GEMINI_API_KEY, null)?.trim()
                } else {
                    null
                }
            if (!legacy.isNullOrEmpty() && migrated.none { it.provider == provider && it.key == legacy }) {
                val entry = SavedApiKey(
                    id = UUID.randomUUID().toString(),
                    provider = provider,
                    label = "Key Utama",
                    key = legacy
                )
                migrated.add(entry)
                editor.putString(activeKeyPref(provider), entry.id)
            }
        }

        editor.putBoolean(KEY_MIGRATED_MULTI_KEYS, true).apply()
        if (migrated.isNotEmpty()) {
            persistAllKeys(migrated)
        }
    }

    private fun loadAllKeys(): List<SavedApiKey> {
        val raw = prefs.getString(KEY_SAVED_KEYS_JSON, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val providerName = obj.optString("provider")
                    val provider = AiProvider.entries.firstOrNull { it.name == providerName }
                        ?: continue
                    val id = obj.optString("id").ifBlank { UUID.randomUUID().toString() }
                    val label = obj.optString("label", "Key")
                    val key = obj.optString("key", "")
                    if (key.isNotBlank()) {
                        add(SavedApiKey(id = id, provider = provider, label = label, key = key))
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun persistAllKeys(keys: List<SavedApiKey>) {
        val arr = JSONArray()
        keys.forEach { item ->
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("provider", item.provider.name)
                    put("label", item.label)
                    put("key", item.key)
                }
            )
        }
        prefs.edit().putString(KEY_SAVED_KEYS_JSON, arr.toString()).apply()
    }

    private fun activeKeyPref(provider: AiProvider): String = "active_key_id_${provider.name}"

    companion object {
        private const val PREFS_FILE_NAME = "solvequiz_secure_prefs"
        private const val KEY_PROVIDER = "selected_provider"
        private const val KEY_LEGACY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_SAVED_KEYS_JSON = "saved_api_keys_json"
        private const val KEY_MIGRATED_MULTI_KEYS = "migrated_multi_keys_v1"
        private const val KEY_TARGET_PACKAGE = "target_package"
        private const val KEY_TARGET_LABEL = "target_label"
        private const val KEY_TRIGGER_MODE = "trigger_mode"
        private const val KEY_READ_MODE = "read_mode"
    }
}
