package com.loclab.freelocation.ai

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 内置的 OpenAI 兼容服务商。[baseUrl] 为空表示用户自己填（自定义）。 */
data class AiProvider(val id: String, val name: String, val baseUrl: String, val defaultModel: String)

/** 联网拿到的模型：id + 它支持的 reasoning_effort 档位（服务商没给就是空）。 */
data class AiModelInfo(val id: String, val efforts: List<String> = emptyList())

/**
 * AI 助手配置。
 *
 * 故意不放进 loclab_prefs：那个文件开了 xposedsharedprefs，会被注入到目标 App 的进程里读取，
 * API Key 不能出现在那里。这里用单独的私有文件，Key 再用 Android Keystore 的 AES-GCM 加密。
 *
 * 每个服务商各存一套 Base URL / Key / 已启用模型 / 当前模型，切换服务商不会丢 Key。
 */
class AiConfig(context: Context) {

    private val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        migrateLegacy()
    }

    // ---------------- 当前服务商 ----------------

    var providerId: String
        get() = sp.getString(KEY_PROVIDER, null)?.takeIf { id -> PROVIDERS.any { it.id == id } } ?: PROVIDERS.first().id
        set(value) = sp.edit().putString(KEY_PROVIDER, value).apply()

    val provider: AiProvider get() = providerById(providerId)

    var baseUrl: String
        get() = baseUrlOf(providerId)
        set(value) = setBaseUrlOf(providerId, value)

    var apiKey: String
        get() = apiKeyOf(providerId)
        set(value) = setApiKeyOf(providerId, value)

    var model: String
        get() = modelOf(providerId)
        set(value) = setModelOf(providerId, value)

    val isConfigured: Boolean get() = apiKey.isNotBlank() && baseUrl.isNotBlank() && model.isNotBlank()

    var thinking: ThinkingLevel
        get() = ThinkingLevel.fromId(sp.getString(KEY_THINKING, null))
        set(value) = sp.edit().putString(KEY_THINKING, value.id).apply()

    var webSearchEnabled: Boolean
        get() = sp.getBoolean(KEY_WEB_SEARCH, true)
        set(value) = sp.edit().putBoolean(KEY_WEB_SEARCH, value).apply()

    // ---------------- 按服务商读写 ----------------

    fun baseUrlOf(id: String): String {
        val saved = sp.getString(pk(id, "base"), null)?.trim().orEmpty()
        return saved.ifEmpty { providerById(id).baseUrl }
    }

    fun setBaseUrlOf(id: String, value: String) {
        val v = value.trim()
        // 和内置地址相同就不存，以后内置地址更新能自动跟上
        if (v.isEmpty() || v == providerById(id).baseUrl) sp.edit().remove(pk(id, "base")).apply()
        else sp.edit().putString(pk(id, "base"), v).apply()
    }

    fun apiKeyOf(id: String): String {
        val enc = sp.getString(pk(id, "key"), null) ?: return ""
        return runCatching { decrypt(enc) }.getOrDefault("")
    }

    fun setApiKeyOf(id: String, value: String) {
        val v = value.trim()
        if (v.isEmpty()) sp.edit().remove(pk(id, "key")).apply()
        else sp.edit().putString(pk(id, "key"), encrypt(v)).apply()
    }

    fun modelOf(id: String): String {
        val saved = sp.getString(pk(id, "model"), null)?.trim().orEmpty()
        if (saved.isNotEmpty()) return saved
        return enabledModelsOf(id).firstOrNull() ?: providerById(id).defaultModel
    }

    fun setModelOf(id: String, value: String) {
        sp.edit().putString(pk(id, "model"), value.trim()).apply()
    }

    /** 用户勾选启用的模型，顺序即切换菜单里的顺序。 */
    fun enabledModelsOf(id: String): List<String> =
        readStringArray(sp.getString(pk(id, "enabled"), null))

    fun setEnabledModelsOf(id: String, models: List<String>) {
        val arr = JSONArray()
        models.map { it.trim() }.filter { it.isNotEmpty() }.distinct().forEach { arr.put(it) }
        sp.edit().putString(pk(id, "enabled"), arr.toString()).apply()
    }

    /** 上次联网拿到的模型列表（缓存，打开设置时先显示它，再后台刷新）。 */
    fun fetchedModelsOf(id: String): List<AiModelInfo> {
        val raw = sp.getString(pk(id, "fetched"), null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<AiModelInfo>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val mid = o.optString("id").takeIf { it.isNotBlank() } ?: continue
            out += AiModelInfo(mid, readStringArray(o.optJSONArray("efforts")?.toString()))
        }
        return out
    }

    fun setFetchedModelsOf(id: String, models: List<AiModelInfo>) {
        val arr = JSONArray()
        models.forEach { m ->
            arr.put(JSONObject().apply {
                put("id", m.id)
                put("efforts", JSONArray(m.efforts))
            })
        }
        sp.edit().putString(pk(id, "fetched"), arr.toString()).apply()
    }

    /** 当前模型声明支持的思考档位；未知时返回空。 */
    fun effortsOfCurrentModel(): List<String> =
        fetchedModelsOf(providerId).firstOrNull { it.id == model }?.efforts.orEmpty()

    // ---------------- 旧版本迁移 ----------------

    /** 旧版只有一套 ai_base_url / ai_model / ai_api_key_enc，搬到对应服务商下。 */
    private fun migrateLegacy() {
        if (sp.contains(KEY_PROVIDER)) return
        val oldBase = sp.getString(LEGACY_BASE_URL, null)?.trim().orEmpty()
        val oldModel = sp.getString(LEGACY_MODEL, null)?.trim().orEmpty()
        val oldKey = sp.getString(LEGACY_API_KEY_ENC, null)
        if (oldBase.isEmpty() && oldModel.isEmpty() && oldKey == null) return

        val base = oldBase.ifEmpty { "https://api.deepseek.com" }
        val match = PROVIDERS.firstOrNull { it.baseUrl.isNotEmpty() && sameUrl(it.baseUrl, base) }
        val id = match?.id ?: CUSTOM_ID
        val e = sp.edit()
        e.putString(KEY_PROVIDER, id)
        if (match == null) e.putString(pk(id, "base"), base)
        if (oldKey != null) e.putString(pk(id, "key"), oldKey) // 同一把 Keystore 密钥，密文可以直接搬
        if (oldModel.isNotEmpty()) {
            e.putString(pk(id, "model"), oldModel)
            e.putString(pk(id, "enabled"), JSONArray().put(oldModel).toString())
        }
        e.remove(LEGACY_BASE_URL).remove(LEGACY_MODEL).remove(LEGACY_API_KEY_ENC)
        e.apply()
    }

    // ---------------- 加密 ----------------

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv + body, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String {
        val raw = Base64.decode(encoded, Base64.NO_WRAP)
        val iv = raw.copyOfRange(0, GCM_IV_LEN)
        val body = raw.copyOfRange(GCM_IV_LEN, raw.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(body), Charsets.UTF_8)
    }

    private fun readStringArray(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
    }

    companion object {
        const val PREFS_NAME = "loclab_ai"
        const val CUSTOM_ID = "custom"

        /** 内置服务商，第一个是默认。都走 OpenAI 兼容的 /chat/completions 和 /models。 */
        val PROVIDERS = listOf(
            AiProvider("opencode_go", "OpenCode Go", "https://opencode.ai/inference/go/openai/v1", "deepseek-v4.1-flash"),
            AiProvider("deepseek", "DeepSeek", "https://api.deepseek.com", "deepseek-chat"),
            AiProvider("qwen", "通义千问 (阿里云百炼)", "https://dashscope.aliyuncs.com/compatible-mode/v1", ""),
            AiProvider("moonshot", "Kimi (Moonshot)", "https://api.moonshot.cn/v1", ""),
            AiProvider("zhipu", "智谱 GLM", "https://open.bigmodel.cn/api/paas/v4", ""),
            AiProvider("siliconflow", "硅基流动 SiliconFlow", "https://api.siliconflow.cn/v1", ""),
            AiProvider("openrouter", "OpenRouter", "https://openrouter.ai/api/v1", ""),
            AiProvider("openai", "OpenAI", "https://api.openai.com/v1", ""),
            AiProvider(CUSTOM_ID, "自定义 (OpenAI 兼容)", "", ""),
        )

        fun providerById(id: String): AiProvider = PROVIDERS.firstOrNull { it.id == id } ?: PROVIDERS.last()

        private fun sameUrl(a: String, b: String) =
            a.trim().trimEnd('/').equals(b.trim().trimEnd('/'), ignoreCase = true)

        private fun pk(providerId: String, field: String) = "p.$providerId.$field"

        private const val KEY_PROVIDER = "ai_provider"
        private const val KEY_THINKING = "ai_thinking"
        private const val KEY_WEB_SEARCH = "ai_web_search"
        private const val LEGACY_BASE_URL = "ai_base_url"
        private const val LEGACY_MODEL = "ai_model"
        private const val LEGACY_API_KEY_ENC = "ai_api_key_enc"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "loclab_ai_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LEN = 12
    }
}

/** 思考等级。[effort] 是发给 API 的 reasoning_effort；OFF 不发该字段。 */
enum class ThinkingLevel(val id: String, val effort: String?) {
    OFF("off", null),
    LOW("low", "low"),
    MEDIUM("medium", "medium"),
    HIGH("high", "high"),
    MAX("max", "max");

    companion object {
        private val ORDER = listOf("minimal", "low", "medium", "high", "max", "xhigh")

        fun fromId(id: String?): ThinkingLevel = values().firstOrNull { it.id == id } ?: OFF

        /**
         * 把想要的档位对到模型实际支持的档位上：支持就原样，不支持就取最接近的（同样近取高的）。
         * [supported] 为空 = 不知道，原样发，失败时 AiClient 会去掉该字段重试。
         */
        fun resolveEffort(wanted: String?, supported: List<String>): String? {
            if (wanted == null) return null
            if (supported.isEmpty() || wanted in supported) return wanted
            val w = ORDER.indexOf(wanted)
            val ranked = supported.filter { it in ORDER }
            if (w < 0 || ranked.isEmpty()) return supported.first()
            return ranked.minWith(compareBy<String>({ kotlin.math.abs(ORDER.indexOf(it) - w) }, { -ORDER.indexOf(it) }))
        }
    }
}
