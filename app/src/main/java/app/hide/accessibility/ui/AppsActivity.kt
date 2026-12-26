/*
 * Copyright (C) 2026 yuuki324 <https://github.com/yuuki324/HideAccessibility>
 * Copyright (C) Nitsuya <https://github.com/Nitsuya/DoNotTryAccessibility>
 *
 * This file is part of HideAccessibility, a port of DoNotTryAccessibility.
 *
 * This program is free software: you can redistribute it and/or modify it under the
 * terms of the GNU General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
 * PARTICULAR PURPOSE. See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with this
 * program. If not, see <https://www.gnu.org/licenses/>.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package app.hide.accessibility.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import app.hide.accessibility.R
import app.hide.accessibility.data.ConfigStore
import app.hide.accessibility.utils.Activation
import app.hide.accessibility.utils.AppCatalog
import app.hide.accessibility.utils.AppRow
import app.hide.accessibility.utils.InstalledApp
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 应用列表：勾选谁，谁就会以为本机没开无障碍。
 *
 * ## 效率与可靠性设计
 *  - **两级加载**：设备已安装应用元数据只在进入页面、授权返回或手动点击「刷新」时扫描一次；
 *    搜索输入、筛选切换、勾选应用全部基于内存缓存即时重算（< 1ms），彻底消除每次按键重扫 500 个 APK 的卡顿，
 *    并用代数序号（[queryGeneration]）替代原先会吞掉后续搜索输入的布尔锁。
 *  - **写入异步化与送达确认**：配置写入与 `system_server` 探针催促在单线程执行器内按序执行，
 *    不阻塞 UI 线程，且导入配置时同样严格校验框架通道是否真正写入成功。
 */
class AppsActivity : BaseActivity() {

    private lateinit var adapter: AppsAdapter
    private lateinit var listView: ListView
    private lateinit var progress: ProgressBar
    private lateinit var empty: TextView
    private lateinit var countText: TextView
    private lateinit var filterButton: TextView

    private val executor = Executors.newSingleThreadExecutor()
    private val queryGeneration = AtomicInteger(0)

    @Volatile
    private var cachedInstalled: List<InstalledApp>? = null

    private var filter = AppCatalog.Filter.ALL
    private var keyword = ""
    private var firstResume = true

    override fun onCreate() {
        setContentView(R.layout.activity_apps)
        title = getString(R.string.title_apps)

        listView = findViewById(R.id.list_apps)
        progress = findViewById(R.id.progress)
        empty = findViewById(R.id.text_empty)
        countText = findViewById(R.id.text_count)

        adapter = AppsAdapter(this) { row -> toggle(row) }
        listView.adapter = adapter

        findViewById<TextView>(R.id.button_back).setOnClickListener { finish() }
        findViewById<TextView>(R.id.button_refresh).setOnClickListener { reload(rescanPackages = true) }
        filterButton = findViewById(R.id.button_filter)
        filterButton.setOnClickListener { showFilterDialog() }
        updateFilterButtonLabel()
        findViewById<TextView>(R.id.button_export).setOnClickListener { exportConfig() }
        findViewById<TextView>(R.id.button_import).setOnClickListener { importConfig() }

        val search = findViewById<EditText>(R.id.edit_search)
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                keyword = s?.toString().orEmpty()
                reload(rescanPackages = false)
            }
        })
        search.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                keyword = v.text?.toString().orEmpty()
                reload(rescanPackages = false)
                true
            } else {
                false
            }
        }

        reload(rescanPackages = true)
    }

    override fun onResume() {
        super.onResume()
        // 首次进入会弹「读取应用列表」授权对话框，对话框关闭后回到前台时重新扫描一次以立即显示结果
        if (firstResume) {
            firstResume = false
        } else {
            reload(rescanPackages = cachedInstalled.isNullOrEmpty())
        }
    }

    override fun onDestroy() {
        adapter.shutdown()
        executor.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 数据加载与勾选

    private fun reload(rescanPackages: Boolean) {
        val gen = queryGeneration.incrementAndGet()
        val currentFilter = filter
        val currentKeyword = keyword
        val existingCache = if (rescanPackages) null else cachedInstalled

        if (existingCache == null) {
            progress.visibility = View.VISIBLE
            empty.visibility = View.GONE
            countText.text = getString(R.string.loading)
        }

        executor.execute {
            if (gen != queryGeneration.get() && existingCache != null) return@execute
            val installed = existingCache ?: runCatching {
                AppCatalog.fetchInstalled(applicationContext)
            }.getOrElse { emptyList() }.also {
                cachedInstalled = it
            }
            // 若在扫描期间用户又改了搜索词，用最新快照计算，不丢弃最后一次输入
            val latestGen = queryGeneration.get()
            if (gen < latestGen && existingCache != null) return@execute

            val totalInstalledCount = installed.size
            val blockedSnapshot = ConfigStore.read(applicationContext)
            val rows = runCatching {
                AppCatalog.buildRows(installed, blockedSnapshot, currentFilter, currentKeyword)
            }.getOrElse { emptyList() }

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (gen < queryGeneration.get() && existingCache != null) return@runOnUiThread
                adapter.submit(rows)
                progress.visibility = View.GONE
                if (rows.isEmpty()) {
                    val likelyPermissionDenied = totalInstalledCount <= 3 &&
                        currentKeyword.isBlank() &&
                        currentFilter != AppCatalog.Filter.SYSTEM
                    empty.text = getString(
                        if (likelyPermissionDenied) R.string.apps_permission_hint else R.string.no_data,
                    )
                    empty.visibility = View.VISIBLE
                } else {
                    empty.visibility = View.GONE
                }
                listView.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
                countText.text = getString(R.string.count_result, rows.size, blockedSnapshot.size)
            }
        }
    }

    private fun toggle(row: AppRow) {
        val blocked = ConfigStore.read(this).toMutableSet()
        val nowBlocked = if (blocked.contains(row.packageName)) {
            blocked.remove(row.packageName)
            false
        } else {
            blocked.add(row.packageName)
            true
        }
        val snapshotToSave = HashSet(blocked)
        executor.execute {
            val delivered = ConfigStore.write(applicationContext, snapshotToSave) &&
                ConfigStore.read(applicationContext).contains(row.packageName) == nowBlocked
            if (delivered) {
                // 催促 system_server 侧立即按最新配置刷新，无需等兜底 TTL
                Activation.probeSystemSide(applicationContext)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                Toast.makeText(
                    this,
                    when {
                        !delivered -> getString(R.string.blocked_not_delivered)
                        nowBlocked -> getString(R.string.blocked_toast, row.label)
                        else -> getString(R.string.unblocked_toast, row.label)
                    },
                    if (delivered) Toast.LENGTH_SHORT else Toast.LENGTH_LONG,
                ).show()
                reload(rescanPackages = false)
            }
        }
    }

    private fun showFilterDialog() {
        val options = arrayOf(
            getString(R.string.filter_all),
            getString(R.string.filter_user),
            getString(R.string.filter_system),
        )
        val checked = when (filter) {
            AppCatalog.Filter.ALL -> 0
            AppCatalog.Filter.USER -> 1
            AppCatalog.Filter.SYSTEM -> 2
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.action_filter)
            .setSingleChoiceItems(options, checked) { dialog, which ->
                filter = when (which) {
                    1 -> AppCatalog.Filter.USER
                    2 -> AppCatalog.Filter.SYSTEM
                    else -> AppCatalog.Filter.ALL
                }
                updateFilterButtonLabel()
                dialog.dismiss()
                reload(rescanPackages = false)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun updateFilterButtonLabel() {
        val name = when (filter) {
            AppCatalog.Filter.ALL -> getString(R.string.filter_all)
            AppCatalog.Filter.USER -> getString(R.string.filter_user)
            AppCatalog.Filter.SYSTEM -> getString(R.string.filter_system)
        }
        filterButton.text = getString(R.string.filter_button_fmt, name)
    }

    // ------------------------------------------------------------------ 导入导出

    private val requestCreate = 1001
    private val requestOpen = 1002

    private fun exportConfig() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/xml"
            putExtra(Intent.EXTRA_TITLE, "hideaccessibility.xml")
        }
        runCatching { startActivityForResult(intent, requestCreate) }
            .onFailure { toast(getString(R.string.export_failed)) }
    }

    private fun importConfig() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/xml", "text/xml"))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            startActivityForResult(Intent.createChooser(intent, getString(R.string.action_import)), requestOpen)
        }.onFailure { toast(getString(R.string.import_failed)) }
    }

    @Deprecated("framework Activity 没有 ActivityResult API，这里必须用 onActivityResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != Activity.RESULT_OK) return
        val uri: Uri = data?.data ?: return
        when (requestCode) {
            requestCreate -> executor.execute {
                val ok = writeTo(uri)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        toast(getString(if (ok) R.string.export_success else R.string.export_failed))
                    }
                }
            }
            requestOpen -> executor.execute {
                val result = readFrom(uri)
                if (result == ImportOutcome.DELIVERED) {
                    Activation.probeSystemSide(applicationContext)
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    when (result) {
                        ImportOutcome.DELIVERED -> {
                            toast(getString(R.string.import_success))
                            reload(rescanPackages = false)
                        }
                        ImportOutcome.CHANNEL_UNAVAILABLE -> {
                            Toast.makeText(this, getString(R.string.blocked_not_delivered), Toast.LENGTH_LONG).show()
                            reload(rescanPackages = false)
                        }
                        ImportOutcome.PARSE_FAILED -> {
                            toast(getString(R.string.import_failed))
                        }
                    }
                }
            }
        }
    }

    private enum class ImportOutcome { DELIVERED, CHANNEL_UNAVAILABLE, PARSE_FAILED }

    private fun writeTo(uri: Uri): Boolean = runCatching {
        val xml = ConfigStore.exportXml(ConfigStore.read(applicationContext))
        contentResolver.openOutputStream(uri)?.use { it.write(xml.toByteArray(Charsets.UTF_8)) }
            ?: return false
        true
    }.getOrDefault(false)

    private fun readFrom(uri: Uri): ImportOutcome = runCatching {
        contentResolver.openInputStream(uri)?.use { input ->
            val parser = ConfigStore.newParser().apply { setInput(input, "UTF-8") }
            val imported = ConfigStore.parseXml(parser)
            if (ConfigStore.write(applicationContext, imported)) {
                ImportOutcome.DELIVERED
            } else {
                ImportOutcome.CHANNEL_UNAVAILABLE
            }
        } ?: ImportOutcome.PARSE_FAILED
    }.getOrDefault(ImportOutcome.PARSE_FAILED)

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}
