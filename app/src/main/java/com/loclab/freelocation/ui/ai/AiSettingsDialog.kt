package com.loclab.freelocation.ui.ai

import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.loclab.freelocation.R
import com.loclab.freelocation.ai.AiClient
import com.loclab.freelocation.ai.HttpStatusException
import com.loclab.freelocation.ai.AiConfig
import com.loclab.freelocation.ai.AiModelInfo
import com.loclab.freelocation.ai.McpLink
import com.loclab.freelocation.ai.McpServer
import com.loclab.freelocation.ai.McpStore
import com.loclab.freelocation.ai.ThinkingLevel
import com.loclab.freelocation.databinding.DialogAiSettingsBinding
import com.loclab.freelocation.databinding.DialogAiToolBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * AI 设置对话框：服务商 / Base URL / API Key（可明文查看）/ 联网获取并勾选模型 / 当前模型 / 思考等级。
 *
 * 每个服务商的改动先放在草稿里，切换服务商不丢；点「保存」才一起写回 [AiConfig]，点「取消」全部作废。
 */
class AiSettingsDialog(
    private val activity: AppCompatActivity,
    private val onSaved: () -> Unit,
) {
    private val cfg = AiConfig(activity)
    private val b = DialogAiSettingsBinding.inflate(activity.layoutInflater)
    private val providers = AiConfig.PROVIDERS
    private val thinkingLevels = ThinkingLevel.values().toList()
    private val handler = Handler(Looper.getMainLooper())

    private class Draft(
        var baseUrl: String,
        var apiKey: String,
        val enabled: MutableList<String>,
        var model: String,
        var fetched: List<AiModelInfo>,
        var fetchedFresh: Boolean = false,
        var status: String = "",
    )

    private val mcp = McpStore(activity)
    private var servers = mcp.all()

    private val drafts = HashMap<String, Draft>()
    private var currentId = cfg.providerId
    private var fetchSeq = 0
    private var binding = false // 程序改控件时不触发监听
    private val fetchRunnable = Runnable { fetchModels(auto = true) }

    private val current: Draft get() = draftOf(currentId)

    private fun draftOf(id: String): Draft = drafts.getOrPut(id) {
        Draft(
            baseUrl = cfg.baseUrlOf(id),
            apiKey = cfg.apiKeyOf(id),
            enabled = cfg.enabledModelsOf(id).toMutableList(),
            model = cfg.modelOf(id),
            fetched = cfg.fetchedModelsOf(id),
        )
    }

    fun show() {
        setupProvider()
        setupThinking()
        b.cbWebSearch.isChecked = cfg.webSearchEnabled
        b.etBaseUrl.addTextChangedListener(watcher {
            current.baseUrl = it.trim()
            renderWebSearchHint()
            scheduleFetch()
        })
        b.etApiKey.addTextChangedListener(watcher { current.apiKey = it.trim(); scheduleFetch() })
        b.etModelFilter.addTextChangedListener(watcher { renderModels() })
        b.btnFetchModels.setOnClickListener { fetchModels(auto = false) }
        b.btnAddModel.setOnClickListener { addManualModel() }
        b.spModel.onItemSelectedListener = onSelected { pos ->
            val list = modelChoices()
            // Spinner 的选中回调是异步的，重设 adapter 后也会再回调一次：只处理真正变了的情况，避免来回刷新
            if (pos in list.indices && list[pos] != current.model) {
                current.model = list[pos]
                ensureEnabled(current.model)
                renderModels()
                renderThinkingHint()
            }
        }

        b.btnAddTool.setOnClickListener { addServer() }
        renderServers()

        bindProvider()
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.ai_settings)
            .setView(b.root)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_save) { _, _ -> save() }
            .setOnDismissListener { handler.removeCallbacks(fetchRunnable); fetchSeq++ }
            .show()
        // 打开就联网刷新一次模型列表（有 Key 时）
        fetchModels(auto = true)
    }

    // ---------------- 服务商 ----------------

    private fun setupProvider() {
        b.spProvider.adapter = spinnerAdapter(providers.map { it.name })
        b.spProvider.setSelection(providers.indexOfFirst { it.id == currentId }.coerceAtLeast(0))
        b.spProvider.onItemSelectedListener = onSelected { pos ->
            val id = providers[pos].id
            if (id != currentId) {
                currentId = id
                bindProvider()
                fetchModels(auto = true)
            }
        }
    }

    /** 把当前服务商的草稿填进各个输入框。 */
    private fun bindProvider() {
        val d = current
        binding = true
        b.etBaseUrl.setText(d.baseUrl)
        b.etApiKey.setText(d.apiKey)
        b.etModelFilter.setText("")
        binding = false
        b.tvModelsStatus.text = d.status.ifEmpty { cachedStatus(d) }
        renderModels()
        renderWebSearchHint()
    }

    private fun renderWebSearchHint() {
        val kind = AiClient.detectNativeSearchKind(current.baseUrl)
        val resId = if (kind != AiClient.NativeSearchKind.NONE) {
            R.string.ai_web_search_hint_native
        } else {
            R.string.ai_web_search_hint_local
        }
        b.tvWebSearchHint.setText(resId)
    }

    // ---------------- 模型 ----------------

    private fun scheduleFetch() {
        if (binding) return
        handler.removeCallbacks(fetchRunnable)
        handler.postDelayed(fetchRunnable, 900)
    }

    private fun fetchModels(auto: Boolean) {
        handler.removeCallbacks(fetchRunnable)
        val id = currentId
        val d = current
        if (d.baseUrl.isBlank()) {
            if (!auto || d.fetched.isEmpty()) setStatus(id, activity.getString(R.string.ai_models_need_key))
            return
        }
        // 没填 Key 也先试：OpenCode Go 等的 /models 是公开的，选完服务商就能看到模型
        val seq = ++fetchSeq
        b.pbModels.visibility = View.VISIBLE
        setStatus(id, activity.getString(R.string.ai_models_fetching))
        val base = d.baseUrl
        val key = d.apiKey
        activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { AiClient(base, key, "").listModels() }
            }
            if (seq != fetchSeq) return@launch // 已经切了服务商或关了对话框
            b.pbModels.visibility = View.GONE
            result.onSuccess { models ->
                d.fetched = models
                d.fetchedFresh = true
                if (d.enabled.isEmpty()) {
                    // 第一次拉到列表：默认启用预设模型（列表里有的话）
                    val def = AiConfig.providerById(id).defaultModel
                    if (def.isNotEmpty() && models.any { it.id == def }) d.enabled += def
                }
                if (d.model.isBlank() && d.enabled.isNotEmpty()) d.model = d.enabled.first()
                setStatus(id, activity.getString(R.string.ai_models_fetched, models.size, d.enabled.size))
            }.onFailure { e ->
                val authFail = e is HttpStatusException && (e.code == 401 || e.code == 403)
                if (key.isBlank() && authFail) setStatus(id, activity.getString(R.string.ai_models_need_key))
                else setStatus(id, activity.getString(R.string.ai_models_fetch_failed, e.message ?: e.javaClass.simpleName))
            }
            if (id == currentId) renderModels()
        }
    }

    private fun setStatus(id: String, text: String) {
        draftOf(id).status = text
        if (id == currentId) b.tvModelsStatus.text = text
    }

    private fun cachedStatus(d: Draft): String = when {
        d.fetched.isNotEmpty() -> activity.getString(R.string.ai_models_cached, d.fetched.size, d.enabled.size)
        d.apiKey.isBlank() -> activity.getString(R.string.ai_models_need_key)
        else -> activity.getString(R.string.ai_models_none)
    }

    private fun addManualModel() {
        val id = b.etAddModel.text?.toString()?.trim().orEmpty()
        if (id.isEmpty()) return
        ensureEnabled(id)
        if (current.model.isBlank()) current.model = id
        b.etAddModel.setText("")
        renderModels()
    }

    private fun ensureEnabled(id: String) {
        if (id.isNotBlank() && id !in current.enabled) current.enabled += id
    }

    /** 勾选列表：已启用的排前面（含手动添加、不在列表里的），再是联网拿到的其余模型。 */
    private fun renderModels() {
        val d = current
        val filter = b.etModelFilter.text?.toString()?.trim().orEmpty()
        val all = LinkedHashSet<String>().apply {
            addAll(d.enabled)
            d.fetched.forEach { add(it.id) }
        }
        b.etModelFilter.visibility = if (all.size > 10) View.VISIBLE else View.GONE
        b.llModels.removeAllViews()
        all.filter { filter.isEmpty() || it.contains(filter, ignoreCase = true) }.forEach { id ->
            val cb = CheckBox(activity).apply {
                text = labelOf(id)
                textSize = 14f
                isChecked = id in d.enabled
                setOnCheckedChangeListener { _, checked ->
                    if (checked) ensureEnabled(id) else d.enabled.remove(id)
                    if (!checked && d.model == id) d.model = d.enabled.firstOrNull().orEmpty()
                    if (checked && d.model.isBlank()) d.model = id
                    renderModelSpinner()
                    if (d.fetched.isNotEmpty()) {
                        b.tvModelsStatus.text = activity.getString(R.string.ai_models_fetched, d.fetched.size, d.enabled.size)
                    }
                }
            }
            b.llModels.addView(cb)
        }
        renderModelSpinner()
    }

    private fun labelOf(id: String): String {
        val efforts = current.fetched.firstOrNull { it.id == id }?.efforts.orEmpty()
        return if (efforts.isEmpty()) id else "$id  ·  ${efforts.joinToString("/")}"
    }

    private fun modelChoices(): List<String> {
        val d = current
        val list = d.enabled.toMutableList()
        if (d.model.isNotBlank() && d.model !in list) list.add(0, d.model)
        return list
    }

    private fun renderModelSpinner() {
        val list = modelChoices()
        binding = true
        b.spModel.adapter = spinnerAdapter(list.ifEmpty { listOf("—") })
        b.spModel.isEnabled = list.isNotEmpty()
        val idx = list.indexOf(current.model)
        if (idx >= 0) b.spModel.setSelection(idx, false)
        binding = false
        renderThinkingHint()
    }

    // ---------------- 思考等级 ----------------

    private fun setupThinking() {
        val names = thinkingLevels.map { activity.getString(thinkingLabel(it)) }
        b.spThinking.adapter = spinnerAdapter(names)
        b.spThinking.setSelection(thinkingLevels.indexOf(cfg.thinking).coerceAtLeast(0), false)
        b.spThinking.onItemSelectedListener = onSelected { renderThinkingHint() }
    }

    private fun selectedThinking(): ThinkingLevel =
        thinkingLevels.getOrElse(b.spThinking.selectedItemPosition) { ThinkingLevel.OFF }

    private fun renderThinkingHint() {
        val level = selectedThinking()
        if (level == ThinkingLevel.OFF) {
            b.tvThinkingHint.text = ""
            return
        }
        val efforts = current.fetched.firstOrNull { it.id == current.model }?.efforts.orEmpty()
        b.tvThinkingHint.text = if (efforts.isEmpty()) {
            activity.getString(R.string.ai_thinking_unknown)
        } else {
            val actual = ThinkingLevel.resolveEffort(level.effort, efforts)
            val base = activity.getString(R.string.ai_thinking_supported, efforts.joinToString(" / "))
            if (actual != null && actual != level.effort) "$base → $actual" else base
        }
    }

    // ---------------- 外部工具（MCP） ----------------

    private fun renderServers() {
        b.llTools.removeAllViews()
        for (s in servers) {
            val row = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
            row.addView(CheckBox(activity).apply {
                text = if (s.tools.isEmpty()) s.name else activity.getString(R.string.ai_tools_count, s.name, s.tools.size)
                textSize = 14f
                isChecked = s.enabled
                setOnCheckedChangeListener { _, on -> servers = servers.map { if (it.id == s.id) it.copy(enabled = on) else it } }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(ImageButton(activity, null, android.R.attr.borderlessButtonStyle).apply {
                setImageResource(R.drawable.ic_delete)
                contentDescription = activity.getString(R.string.ai_tools_remove, s.name)
                setOnClickListener { servers = servers.filter { it.id != s.id }; renderServers() }
            }, (48 * activity.resources.displayMetrics.density).toInt().let { LinearLayout.LayoutParams(it, it) })
            b.llTools.addView(row)
        }
    }

    /** 添加前先连一次，连不上也允许添加（可能只是现在没网）。 */
    private fun addServer() {
        val v = DialogAiToolBinding.inflate(activity.layoutInflater)
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.ai_tools_add)
            .setView(v.root)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_add, null)
            .create()
        dialog.setCanceledOnTouchOutside(false) // 令牌粘贴到一半，误触外面不该丢
        dialog.show()
        val ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        var failed: List<McpServer>? = null
        v.btnToolGithub.setOnClickListener {
            v.etToolUrl.setText(McpStore.GITHUB_URL)
            v.etToolName.setText("GitHub")
            v.tilToolToken.helperText = activity.getString(R.string.ai_tools_github_help)
            v.etToolToken.requestFocus()
        }
        fun finish(added: List<McpServer>) {
            servers = servers + added
            renderServers()
            dialog.dismiss()
        }
        val reset = watcher {
            failed = null
            v.tilToolUrl.error = null
            v.tvToolStatus.text = ""
            ok.setText(R.string.action_add)
        }
        listOf(v.etToolUrl, v.etToolName, v.etToolToken).forEach { it.addTextChangedListener(reset) }
        ok.setOnClickListener {
            failed?.let { return@setOnClickListener finish(it) }
            val parsed = try {
                McpStore.parse(v.etToolUrl.text.toString(), v.etToolName.text.toString(), v.etToolToken.text.toString())
            } catch (e: IllegalArgumentException) {
                v.tilToolUrl.error = e.message
                return@setOnClickListener
            }
            ok.isEnabled = false
            v.tvToolStatus.setText(R.string.ai_tools_connecting)
            val job = activity.lifecycleScope.launch {
                var problem: String? = null
                val ready = parsed.map { s ->
                    try {
                        withContext(Dispatchers.IO) { s.copy(tools = McpLink.probe(s)) }
                    } catch (e: Exception) {
                        if (e is CancellationException && e !is TimeoutCancellationException) throw e
                        problem = McpLink.explain(e)
                        s
                    }
                }
                ok.isEnabled = true
                val why = problem ?: return@launch finish(ready)
                failed = ready
                v.tvToolStatus.text = activity.getString(R.string.ai_tools_failed, why)
                ok.setText(R.string.ai_tools_add_anyway)
            }
            dialog.setOnDismissListener { job.cancel() }
        }
    }

    // ---------------- 保存 ----------------

    private fun save() {
        for ((id, d) in drafts) {
            cfg.setBaseUrlOf(id, d.baseUrl)
            cfg.setApiKeyOf(id, d.apiKey) // 清空即删除
            if (d.model.isNotBlank()) {
                if (d.model !in d.enabled) d.enabled.add(0, d.model)
                cfg.setModelOf(id, d.model)
            }
            cfg.setEnabledModelsOf(id, d.enabled)
            if (d.fetchedFresh) cfg.setFetchedModelsOf(id, d.fetched)
        }
        cfg.providerId = currentId
        cfg.thinking = selectedThinking()
        cfg.webSearchEnabled = b.cbWebSearch.isChecked
        mcp.save(servers)
        Toast.makeText(activity, R.string.ai_api_key_saved, Toast.LENGTH_SHORT).show()
        onSaved()
    }

    // ---------------- 小工具 ----------------

    private fun spinnerAdapter(items: List<String>) =
        ArrayAdapter(activity, android.R.layout.simple_spinner_item, items).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

    private inline fun watcher(crossinline onChange: (String) -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
            if (!binding) onChange(s?.toString().orEmpty())
        }
    }

    private inline fun onSelected(crossinline onPick: (Int) -> Unit) = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
            if (!binding) onPick(position)
        }
        override fun onNothingSelected(parent: AdapterView<*>?) {}
    }

    companion object {
        fun thinkingLabel(level: ThinkingLevel): Int = when (level) {
            ThinkingLevel.OFF -> R.string.ai_thinking_off
            ThinkingLevel.LOW -> R.string.ai_thinking_low
            ThinkingLevel.MEDIUM -> R.string.ai_thinking_medium
            ThinkingLevel.HIGH -> R.string.ai_thinking_high
            ThinkingLevel.MAX -> R.string.ai_thinking_max
        }
    }
}
