package page.sharath.aato.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import page.sharath.aato.core.AsrClient
import page.sharath.aato.core.McpServer
import page.sharath.aato.core.McpTunnelClient
import page.sharath.aato.core.ProviderClient
import page.sharath.aato.core.UpdateChecker
import page.sharath.aato.service.AatoAccessibilityService
import page.sharath.aato.service.LocalAsrModelManager
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class AatoPrefs(context: Context) {
    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "aato_prefs_aes_v1"
        private const val ENC_PREFIX = "enc:v1:"
        private const val GCM_IV_LEN = 12
        private const val GCM_TAG_BITS = 128

        const val DEFAULT_OPENAI_MODEL = "gpt-5-mini"
        const val DEFAULT_ANTHROPIC_MODEL = "claude-sonnet-4-20250514"
        const val DEFAULT_GEMINI_MODEL = "gemini-2.5-flash"
        const val DEFAULT_MCP_PORT = 7337
    }

    private val mcpTokenLock = Any()

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("aato_prefs_v1", Context.MODE_PRIVATE)

    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    private fun bump() {
        _version.value = _version.value + 1
    }

    var provider: String
        get() = prefs.getString("provider", ProviderClient.PROVIDER_OPENCODE_GO) ?: ProviderClient.PROVIDER_OPENCODE_GO
        set(v) {
            prefs.edit().putString("provider", v).apply()
            bump()
        }

    private fun keyPrefName(prov: String): String = when (prov) {
        ProviderClient.PROVIDER_OPENROUTER -> "key_openrouter"
        ProviderClient.PROVIDER_OPENCODE_ZEN -> "key_opencode_zen"
        ProviderClient.PROVIDER_OPENAI -> "key_openai"
        ProviderClient.PROVIDER_ANTHROPIC -> "key_anthropic"
        ProviderClient.PROVIDER_GEMINI -> "key_gemini"
        ProviderClient.PROVIDER_CUSTOM -> "key_custom"
        else -> "key_opencode_go"
    }

    private fun modelPrefAndDefault(prov: String): Pair<String, String> = when (prov) {
        ProviderClient.PROVIDER_OPENROUTER -> "model_openrouter" to ProviderClient.DEFAULT_OPENROUTER_MODEL
        ProviderClient.PROVIDER_OPENCODE_ZEN -> "model_opencode_zen" to ProviderClient.DEFAULT_OPENCODE_MODEL
        ProviderClient.PROVIDER_OPENAI -> "model_openai" to DEFAULT_OPENAI_MODEL
        ProviderClient.PROVIDER_ANTHROPIC -> "model_anthropic" to DEFAULT_ANTHROPIC_MODEL
        ProviderClient.PROVIDER_GEMINI -> "model_gemini" to DEFAULT_GEMINI_MODEL
        ProviderClient.PROVIDER_CUSTOM -> "model_custom" to ""
        else -> "model_opencode_go" to ProviderClient.DEFAULT_OPENCODE_MODEL
    }

    fun getApiKey(prov: String = provider): String {
        val raw = prefs.getString(keyPrefName(prov), "")?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        // Transparent read fallback for legacy plaintext keys and test XML injection
        if (!raw.startsWith(ENC_PREFIX)) return raw
        return decryptValue(raw.removePrefix(ENC_PREFIX)).trim()
    }

    fun setApiKey(prov: String, key: String) {
        val trimmed = key.trim()
        val stored = if (trimmed.isEmpty()) {
            ""
        } else {
            runCatching { ENC_PREFIX + encryptValue(trimmed) }.getOrDefault(trimmed)
        }
        prefs.edit().putString(keyPrefName(prov), stored).apply()
        bump()
    }

    fun getModel(prov: String = provider): String {
        val (k, def) = modelPrefAndDefault(prov)
        return prefs.getString(k, def)?.trim().takeIf { !it.isNullOrBlank() } ?: def
    }

    fun setModel(prov: String, model: String) {
        val (k, _) = modelPrefAndDefault(prov)
        prefs.edit().putString(k, model.trim()).apply()
        bump()
    }

    var notificationsEnabled: Boolean
        get() = prefs.getBoolean("src_notifications", true)
        set(v) {
            prefs.edit().putBoolean("src_notifications", v).apply()
            bump()
        }

    var calendarEnabled: Boolean
        get() = prefs.getBoolean("src_calendar", true)
        set(v) {
            prefs.edit().putBoolean("src_calendar", v).apply()
            bump()
        }

    var contactsEnabled: Boolean
        get() = prefs.getBoolean("src_contacts", true)
        set(v) {
            prefs.edit().putBoolean("src_contacts", v).apply()
            bump()
        }

    var smsEnabled: Boolean
        get() = prefs.getBoolean("src_sms", false)
        set(v) {
            prefs.edit().putBoolean("src_sms", v).apply()
            bump()
        }

    var floatingBubbleEnabled: Boolean
        get() = prefs.getBoolean("floating_bubble_enabled", true)
        set(v) {
            prefs.edit().putBoolean("floating_bubble_enabled", v).apply()
            bump()
        }

    var orbOnRight: Boolean
        get() = prefs.getBoolean("orb_on_right", true)
        set(v) = prefs.edit().putBoolean("orb_on_right", v).apply()

    var orbYFraction: Float
        get() = prefs.getFloat("orb_y_fraction", 0.36f).coerceIn(0.08f, 0.88f)
        set(v) = prefs.edit().putFloat("orb_y_fraction", v.coerceIn(0.08f, 0.88f)).apply()

    var themeMode: String
        get() = prefs.getString("theme_mode", "dark") ?: "dark"
        set(v) {
            prefs.edit().putString("theme_mode", v).apply()
            bump()
        }

    var accentPreset: String
        get() = prefs.getString("accent_preset", "glass") ?: "glass"
        set(v) {
            prefs.edit().putString("accent_preset", v).apply()
            bump()
        }

    var reasoningEffort: String
        get() = prefs.getString("reasoning_effort", "medium") ?: "medium"
        set(v) {
            prefs.edit().putString("reasoning_effort", v).apply()
            bump()
        }

    var customProtocol: String
        get() = prefs.getString("custom_protocol", "chat-completions") ?: "chat-completions"
        set(v) {
            prefs.edit().putString("custom_protocol", v).apply()
            bump()
        }

    var onboardingCompleted: Boolean
        get() = prefs.getBoolean("onboarding_completed", false) ||
            (getApiKey().isNotBlank() && (AatoAccessibilityService.connected.value || onDemandControlEnabled || shizukuControlEnabled || bankingPausedByUser))
        set(v) {
            prefs.edit().putBoolean("onboarding_completed", v).apply()
            bump()
        }

    // Banking & App Compatibility settings
    /**
     * Tier 2 Zero-Accessibility Mode: controls the device via a Shizuku UserService (`UiAutomation`
     * running as UID 2000 `shell`), keeping `AatoAccessibilityService` permanently disabled and
     * hidden in `PackageManager` so strict apps like Google Pay India (v356+) never observe an
     * enabled Accessibility Service or trip their reboot latch.
     */
    var shizukuControlEnabled: Boolean
        get() = prefs.getBoolean("banking_shizuku_control", false)
        set(v) {
            prefs.edit().putBoolean("banking_shizuku_control", v).apply()
            bump()
        }

    var onDemandControlEnabled: Boolean
        get() = prefs.getBoolean("banking_on_demand_control", false)
        set(v) {
            prefs.edit()
                .putBoolean("banking_on_demand_control", v)
                .putBoolean("banking_on_demand_explicit", true)
                .apply()
            bump()
        }

    val onDemandExplicitlyConfigured: Boolean
        get() = prefs.getBoolean("banking_on_demand_explicit", false)

    var hideOverlayInBankingApps: Boolean
        get() = prefs.getBoolean("banking_hide_overlay", true)
        set(v) {
            prefs.edit().putBoolean("banking_hide_overlay", v).apply()
            bump()
        }

    var autoPauseForBankingApps: Boolean
        get() = prefs.getBoolean("banking_auto_pause", false)
        set(v) {
            prefs.edit().putBoolean("banking_auto_pause", v).apply()
            bump()
        }

    /**
     * When enabled, Banking Safe pause & On-Demand idle also disable Aato's Accessibility and
     * Notification Listener components in PackageManager (`COMPONENT_ENABLED_STATE_DISABLED`),
     * hiding them from strict sideload / manifest-component scanners (OCBC, DBS, ENBD X, Zimperium).
     */
    var deepBankingShieldEnabled: Boolean
        get() = prefs.getBoolean("banking_deep_shield", true)
        set(v) {
            prefs.edit().putBoolean("banking_deep_shield", v).apply()
            bump()
        }

    var pauseNotificationsInBankingSafe: Boolean
        get() = prefs.getBoolean("banking_pause_notifs", false)
        set(v) {
            prefs.edit().putBoolean("banking_pause_notifs", v).apply()
            bump()
        }

    var bankingPausedReasonApp: String
        get() = prefs.getString("banking_paused_reason_app", "")?.trim().orEmpty()
        set(v) {
            prefs.edit().putString("banking_paused_reason_app", v.trim()).apply()
            bump()
        }

    var wasNotifListenerEnabledBeforePause: Boolean
        get() = prefs.getBoolean("banking_notif_was_enabled", false)
        set(v) {
            prefs.edit().putBoolean("banking_notif_was_enabled", v).apply()
        }

    var bankingPausedByUser: Boolean
        get() = prefs.getBoolean("banking_paused_by_user", false)
        set(v) {
            prefs.edit().putBoolean("banking_paused_by_user", v).apply()
            bump()
        }

    var bankingExtraPackages: Set<String>
        get() = prefs.getStringSet("banking_extra_packages", emptySet())?.toSet() ?: emptySet()
        set(v) {
            prefs.edit().putStringSet("banking_extra_packages", v.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()).apply()
            bump()
        }

    var bankingExcludedPackages: Set<String>
        get() = prefs.getStringSet("banking_excluded_packages", emptySet())?.toSet() ?: emptySet()
        set(v) {
            prefs.edit().putStringSet("banking_excluded_packages", v.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()).apply()
            bump()
        }

    var touchRipplesEnabled: Boolean
        get() = prefs.getBoolean("touch_ripples_enabled", true)
        set(v) {
            prefs.edit().putBoolean("touch_ripples_enabled", v).apply()
            bump()
        }

    fun maskedKey(prov: String = provider): String {
        val raw = getApiKey(prov)
        if (raw.isEmpty()) return "Not set"
        if (raw.length <= 8) return "••••••••"
        return raw.take(4) + "••••••" + raw.takeLast(4)
    }

    var customBaseUrl: String
        get() = prefs.getString("custom_base_url", "")?.trim().orEmpty()
        set(v) {
            prefs.edit().putString("custom_base_url", v.trim()).apply()
            bump()
        }

    var mcpEnabled: Boolean
        get() = prefs.getBoolean("mcp_enabled", false)
        set(v) {
            prefs.edit().putBoolean("mcp_enabled", v).apply()
            bump()
        }

    var mcpPort: Int
        get() = prefs.getInt("mcp_port", DEFAULT_MCP_PORT).coerceIn(1024, 65535)
        set(v) {
            prefs.edit().putInt("mcp_port", v.coerceIn(1024, 65535)).apply()
            bump()
        }

    var mcpToken: String
        get() = synchronized(mcpTokenLock) {
            val raw = prefs.getString("mcp_token", "")?.trim().orEmpty()
            val decoded = when {
                raw.isEmpty() -> ""
                raw.startsWith(ENC_PREFIX) -> decryptValue(raw.removePrefix(ENC_PREFIX)).trim()
                else -> raw
            }
            if (decoded.isNotBlank()) return decoded
            val generated = McpServer.generateToken()
            val stored = runCatching { ENC_PREFIX + encryptValue(generated) }.getOrDefault(generated)
            prefs.edit().putString("mcp_token", stored).apply()
            generated
        }
        set(v) {
            val trimmed = v.trim()
            val stored = if (trimmed.isEmpty()) {
                ""
            } else {
                runCatching { ENC_PREFIX + encryptValue(trimmed) }.getOrDefault(trimmed)
            }
            synchronized(mcpTokenLock) {
                prefs.edit().putString("mcp_token", stored).apply()
            }
            bump()
        }

    fun rotateMcpToken(): String {
        val next = McpServer.generateToken()
        mcpToken = next
        return next
    }

    fun maskedMcpToken(): String {
        val raw = mcpToken
        return if (raw.startsWith("aato_")) "aato_••••••••" else "••••••••"
    }

    var mcpTunnelEnabled: Boolean
        get() = prefs.getBoolean("mcp_tunnel_enabled", false)
        set(v) {
            prefs.edit().putBoolean("mcp_tunnel_enabled", v).apply()
            bump()
        }

    var mcpTunnelHost: String
        get() = prefs.getString("mcp_tunnel_host", McpTunnelClient.DEFAULT_HOST)
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: McpTunnelClient.DEFAULT_HOST
        set(v) {
            val clean = v.trim().ifBlank { McpTunnelClient.DEFAULT_HOST }
            prefs.edit().putString("mcp_tunnel_host", clean).apply()
            bump()
        }

    var mcpAllowScreen: Boolean
        get() = prefs.getBoolean("mcp_allow_screen", true)
        set(v) {
            prefs.edit().putBoolean("mcp_allow_screen", v).apply()
            bump()
        }

    var mcpAllowData: Boolean
        get() = prefs.getBoolean("mcp_allow_data", true)
        set(v) {
            prefs.edit().putBoolean("mcp_allow_data", v).apply()
            bump()
        }

    var mcpAllowShell: Boolean
        get() = prefs.getBoolean("mcp_allow_shell", true)
        set(v) {
            prefs.edit().putBoolean("mcp_allow_shell", v).apply()
            bump()
        }

    var updateChannel: String
        get() = UpdateChecker.normalizeChannel(
            prefs.getString("update_channel", UpdateChecker.CHANNEL_STABLE),
        )
        set(v) {
            prefs.edit().putString("update_channel", UpdateChecker.normalizeChannel(v)).apply()
            bump()
        }

    // -------------------------------------------------------------------------
    // Voice & High-Speed ASR Preferences
    // -------------------------------------------------------------------------

    var asrEngine: String
        get() {
            val saved = prefs.getString("asr_engine", "")?.trim().orEmpty()
            if (saved.isNotEmpty()) return saved
            return if (getApiKey(ProviderClient.PROVIDER_OPENAI).isNotBlank()) {
                AsrClient.ENGINE_OPENAI_REALTIME
            } else {
                AsrClient.ENGINE_LOCAL_SHERPA
            }
        }
        set(v) {
            prefs.edit().putString("asr_engine", v.trim()).apply()
            bump()
        }

    private fun asrKeyPrefName(engine: String): String = when (engine) {
        AsrClient.ENGINE_OPENAI_REALTIME,
        AsrClient.ENGINE_OPENAI_HTTP,
        -> "asr_key_openai"
        AsrClient.ENGINE_GROQ -> "asr_key_groq"
        AsrClient.ENGINE_DEEPGRAM -> "asr_key_deepgram"
        AsrClient.ENGINE_CUSTOM -> "asr_key_custom"
        else -> "asr_key_other"
    }

    private fun asrModelPrefName(engine: String): String = "asr_model_${engine.replace('-', '_')}"

    /** Returns dedicated ASR key, falling back cleanly to saved OpenAI LLM key for OpenAI ASR engines. */
    fun getAsrApiKey(engine: String = asrEngine): String {
        val raw = prefs.getString(asrKeyPrefName(engine), "")?.trim().orEmpty()
        val dedicated = when {
            raw.isEmpty() -> ""
            !raw.startsWith(ENC_PREFIX) -> raw
            else -> decryptValue(raw.removePrefix(ENC_PREFIX)).trim()
        }
        if (dedicated.isNotEmpty()) return dedicated
        if (engine == AsrClient.ENGINE_OPENAI_REALTIME || engine == AsrClient.ENGINE_OPENAI_HTTP) {
            return getApiKey(ProviderClient.PROVIDER_OPENAI)
        }
        return ""
    }

    fun hasDedicatedAsrKey(engine: String = asrEngine): Boolean =
        !prefs.getString(asrKeyPrefName(engine), "").isNullOrBlank()

    fun setAsrApiKey(engine: String, key: String) {
        val trimmed = key.trim()
        val stored = if (trimmed.isEmpty()) {
            ""
        } else {
            runCatching { ENC_PREFIX + encryptValue(trimmed) }.getOrDefault(trimmed)
        }
        prefs.edit().putString(asrKeyPrefName(engine), stored).apply()
        bump()
    }

    fun getAsrModel(engine: String = asrEngine): String {
        val saved = prefs.getString(asrModelPrefName(engine), "")?.trim().orEmpty()
        return saved.ifBlank { AsrClient.defaultModelFor(engine) }
    }

    fun setAsrModel(engine: String, model: String) {
        prefs.edit().putString(asrModelPrefName(engine), model.trim()).apply()
        bump()
    }

    var asrCustomBaseUrl: String
        get() = prefs.getString("asr_custom_base_url", "")?.trim().orEmpty()
        set(v) {
            prefs.edit().putString("asr_custom_base_url", v.trim()).apply()
            bump()
        }

    var asrLanguage: String
        get() = prefs.getString("asr_language", "auto")?.trim().orEmpty().ifBlank { "auto" }
        set(v) {
            prefs.edit().putString("asr_language", v.trim().ifBlank { "auto" }).apply()
            bump()
        }

    var asrLocalModelId: String
        get() = prefs.getString("asr_local_model_id", LocalAsrModelManager.MODEL_PARAKEET_V3)
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: LocalAsrModelManager.MODEL_PARAKEET_V3
        set(v) {
            prefs.edit().putString("asr_local_model_id", v.trim()).apply()
            bump()
        }

    var asrSilenceMs: Int
        get() = prefs.getInt("asr_silence_ms", 480).coerceIn(280, 1800)
        set(v) {
            prefs.edit().putInt("asr_silence_ms", v.coerceIn(280, 1800)).apply()
            bump()
        }

    var asrAutoSendInComposer: Boolean
        get() = prefs.getBoolean("asr_auto_send_composer", true)
        set(v) {
            prefs.edit().putBoolean("asr_auto_send_composer", v).apply()
            bump()
        }

    var powerButtonSkydiveVoice: Boolean
        get() = prefs.getBoolean("power_button_skydive_voice", true)
        set(v) {
            prefs.edit().putBoolean("power_button_skydive_voice", v).apply()
            bump()
        }

    fun toAsrConfig(engineOverride: String? = null): AsrClient.AsrConfig {
        val eng = engineOverride ?: asrEngine
        return AsrClient.AsrConfig(
            engine = eng,
            apiKey = getAsrApiKey(eng),
            model = getAsrModel(eng),
            customBaseUrl = asrCustomBaseUrl,
            language = asrLanguage,
            silenceMs = asrSilenceMs,
        )
    }

    fun toRequestConfig(sessionId: String): ProviderClient.RequestConfig {
        val p = provider
        return ProviderClient.RequestConfig(
            provider = p,
            apiKey = getApiKey(p),
            model = getModel(p),
            sessionId = sessionId,
            baseUrlOverride = customBaseUrl.ifBlank { null },
            protocolOverride = if (p == ProviderClient.PROVIDER_CUSTOM) customProtocol else null,
            reasoningEffort = reasoningEffort,
        )
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    private fun encryptValue(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8))
        val combined = ByteArray(iv.size + ct.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ct, 0, combined, iv.size, ct.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decryptValue(b64: String): String = runCatching {
        val combined = Base64.decode(b64, Base64.DEFAULT)
        if (combined.size <= GCM_IV_LEN) return ""
        val iv = combined.copyOfRange(0, GCM_IV_LEN)
        val ct = combined.copyOfRange(GCM_IV_LEN, combined.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        String(cipher.doFinal(ct), StandardCharsets.UTF_8)
    }.getOrDefault("")
}
