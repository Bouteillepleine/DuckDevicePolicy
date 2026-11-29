package com.strawing.duckdevicepolicy

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.app.admin.DevicePolicyManager
import android.content.SharedPreferences
import android.os.Bundle
import android.os.UserManager
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import io.github.libxposed.service.XposedService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var ui: DuckUi
    private lateinit var prefs: SharedPreferences
    private var usingRemotePrefs = false
    private var tab = DuckUi.TAB_STATUS

    private val serviceListener: (XposedService?) -> Unit = { svc ->
        runOnUiThread {
            if ((svc != null) != usingRemotePrefs && !isFinishing) recreate()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        Theming.restore(this)
        super.onCreate(savedInstanceState)
        prefs = resolvePrefs()
        ui = DuckUi(this)
        setContentView(ui.scaffold({ id -> tab = id; render() }, tab))
        render()
    }

    override fun onStart() {
        super.onStart()
        App.addListener(serviceListener)
    }

    override fun onStop() {
        App.removeListener(serviceListener)
        super.onStop()
    }

    private fun render() {
        ui.setHeader(getString(R.string.app_name)) { recreate() }
        ui.content.removeAllViews()
        when (tab) {
            DuckUi.TAB_CATEGORIES -> renderCategories()
            DuckUi.TAB_DIAGNOSTICS -> renderDiagnostics()
            else -> renderStatus()
        }
        ui.content.addView(ui.footer("DuckDevicePolicy • ${BuildConfig.VERSION_NAME}"))
    }

    // ------------------------------------------------------------------ status

    private fun renderStatus() {
        val master = prefs.getBoolean(Prefs.KEY_MASTER, true)
        val scope = moduleScope
        val health = when {
            !usingRemotePrefs -> Health.BAD
            scope.isNullOrEmpty() -> Health.BAD
            !master -> Health.PAUSED
            else -> Health.GOOD
        }
        val detail = when {
            !usingRemotePrefs -> "No Xposed framework bound"
            scope.isNullOrEmpty() -> "Scope is empty, nothing is hooked"
            !master -> getString(R.string.status_inactive)
            else -> "${enabledCount()} of ${Restrictions.CATEGORIES.size} categories on"
        }
        ui.content.addView(
            ui.heroCard(
                getString(R.string.master_toggle),
                detail,
                health,
                if (master) "On" else "Off",
                master,
                usingRemotePrefs,
            ) { checked ->
                write(mapOf(Prefs.KEY_MASTER to checked)) { render() }
            }
        )

        ui.content.addView(ui.sectionLabel("Framework"))
        val fw = ui.outlinedCard()
        val fwCol = ui.column()
        val svc = App.service
        if (svc == null) {
            fwCol.addView(ui.bodyText(getString(R.string.hint_no_framework)))
        } else {
            fwCol.addView(ui.infoRow("Implementation", runCatching { svc.frameworkName }.getOrDefault("?")))
            fwCol.addView(ui.thinDivider())
            fwCol.addView(ui.infoRow("Version", runCatching { svc.frameworkVersion }.getOrDefault("?")))
            fwCol.addView(ui.thinDivider())
            fwCol.addView(ui.infoRow("Xposed API", runCatching { svc.apiVersion.toString() }.getOrDefault("?")))
        }
        fw.addView(fwCol)
        ui.content.addView(fw)

        ui.content.addView(ui.sectionLabel("Scope"))
        val sc = ui.outlinedCard()
        val scCol = ui.column()
        when {
            scope == null -> scCol.addView(ui.bodyText(getString(R.string.hint_no_framework)))
            scope.isEmpty() -> scCol.addView(ui.bodyText(getString(R.string.hint_empty_scope)))
            else -> {
                scope.forEach {
                    scCol.addView(ui.infoRow(it, if (it in FRAMEWORK_SCOPES) "framework" else "app"))
                }
                scCol.addView(
                    ui.noteRow(
                        when {
                            scope.none { it in SYSTEM_SERVER_SCOPES } ->
                                "No system_server entry, so device-wide categories do nothing. Tick system or system_server."
                            "android" in scope -> "Untick android: it hooks nothing and breaks Zygisk."
                            else -> "Proof: \"installed N/M hooks in system_server\" in the LSPosed log."
                        }
                    )
                )
            }
        }
        sc.addView(scCol)
        ui.content.addView(sc)
    }

    // ------------------------------------------------------------------ categories

    private fun renderCategories() {
        val master = prefs.getBoolean(Prefs.KEY_MASTER, true)
        val enabled = master && usingRemotePrefs
        val deviceWide = Restrictions.CATEGORIES.filter { it.deviceWide }
        val appFacing = Restrictions.CATEGORIES.filter { !it.deviceWide }

        ui.content.addView(ui.sectionLabel("Device-wide", allNoneActions(enabled, deviceWide)))
        addCategoryCard(deviceWide, enabled)
        ui.content.addView(
            ui.noteRow("These cover every app without scoping and need the system or system_server entry. Don't tick android, it breaks Zygisk. All skips the device-owner spoof.")
        )

        ui.content.addView(ui.linkRow(exemptLabel()) { if (enabled) pickExemptApps() })
        ui.content.addView(ui.noteRow("The real device or profile owner is told the truth without being listed."))

        ui.content.addView(ui.sectionLabel("App-facing", allNoneActions(enabled, appFacing)))
        addCategoryCard(appFacing, enabled)
        ui.content.addView(
            ui.noteRow("These change what a scoped app sees when it asks. An app that is not in the module scope is unaffected.")
        )
    }

    private fun allNoneActions(
        enabled: Boolean,
        categories: List<Restrictions.Category>,
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        alpha = if (enabled) 1f else 0.45f
        addView(ui.textAction("All") { if (enabled) setAll(categories.filter { it.defaultOn }, true) })
        addView(ui.textAction("None") { if (enabled) setAll(categories, false) })
    }

    private fun addCategoryCard(categories: List<Restrictions.Category>, enabled: Boolean) {
        if (categories.isEmpty()) return
        val card = ui.outlinedCard()
        val col = ui.column(4, 4)
        categories.forEachIndexed { index, cat ->
            if (index > 0) col.addView(ui.thinDivider())
            col.addView(
                ui.toggleRow(
                    iconFor(cat.key),
                    cat.title,
                    cat.subtitle,
                    prefs.getBoolean(Prefs.key(cat.key), cat.defaultOn),
                    enabled,
                ) { value ->
                    write(mapOf(Prefs.key(cat.key) to value))
                }
            )
        }
        card.addView(col)
        ui.content.addView(card)
    }

    private fun exemptList(): List<String> =
        prefs.getString(Prefs.KEY_OWNER_EXCLUDE, "").orEmpty()
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }

    private fun exemptLabel(): String {
        val n = exemptList().size
        return if (n == 0) "Device-owner spoof: no exempt apps" else "Device-owner spoof: $n exempt app" + (if (n == 1) "" else "s")
    }

    /** Launchable apps plus anything already listed; others can be added by package name. */
    private fun pickExemptApps() {
        val pm = packageManager
        val chosen = exemptList().toMutableSet()
        val launchable = runCatching {
            pm.getInstalledApplications(0)
                .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
                .associate { it.packageName to pm.getApplicationLabel(it).toString() }
        }.getOrDefault(emptyMap())
        val apps = (launchable + (chosen - launchable.keys).associateWith { it })
            .toList()
            .sortedBy { it.second.lowercase() }
        val labels = apps.map { "${it.second}\n${it.first}" }.toTypedArray()
        val checked = apps.map { it.first in chosen }.toBooleanArray()
        AlertDialog.Builder(this)
            .setTitle("Answer these apps truthfully")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                if (isChecked) chosen.add(apps[which].first) else chosen.remove(apps[which].first)
            }
            .setPositiveButton("Save") { _, _ -> saveExempt(chosen) }
            .setNeutralButton("Add package") { _, _ -> addExemptPackage(chosen) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun addExemptPackage(chosen: MutableSet<String>) {
        val input = EditText(this).apply {
            hint = "com.example.dpc"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val frame = FrameLayout(this).apply {
            setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("Package name")
            .setView(frame)
            .setPositiveButton("Add") { _, _ ->
                // IMEs auto-space after "."
                val name = input.text.filterNot { it.isWhitespace() }.toString()
                if (PACKAGE_NAME.matches(name)) {
                    chosen.add(name)
                    saveExempt(chosen)
                } else {
                    Toast.makeText(this, "Not a package name: $name", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun saveExempt(chosen: Set<String>) =
        write(mapOf(Prefs.KEY_OWNER_EXCLUDE to chosen.sorted().joinToString(","))) { render() }

    private fun setAll(categories: List<Restrictions.Category>, value: Boolean) {
        if (!prefs.getBoolean(Prefs.KEY_MASTER, true) || categories.isEmpty()) return
        write(categories.associate { Prefs.key(it.key) to value }) { render() }
    }

    /** Commits off the main thread; a refused write is rolled back and reported. */
    private fun write(changes: Map<String, Any>, after: () -> Unit = {}) {
        val target = prefs
        val before = changes.keys.associateWith { target.all[it] }
        WRITER.execute {
            val ok = commit(target, changes)
            if (!ok) commit(target, before)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (ok) {
                    after()
                } else {
                    Toast.makeText(this, R.string.settings_read_only, Toast.LENGTH_LONG).show()
                    render()
                }
            }
        }
    }

    private fun commit(target: SharedPreferences, values: Map<String, Any?>): Boolean = runCatching {
        val edit = target.edit()
        for ((key, value) in values) {
            when (value) {
                null -> edit.remove(key)
                is Boolean -> edit.putBoolean(key, value)
                is String -> edit.putString(key, value)
            }
        }
        edit.commit()
    }.getOrDefault(false)

    private fun enabledCount(): Int =
        Restrictions.CATEGORIES.count { prefs.getBoolean(Prefs.key(it.key), it.defaultOn) }

    // ------------------------------------------------------------------ diagnostics

    private fun renderDiagnostics() {
        ui.content.addView(ui.sectionLabel("What an app sees right now"))
        val state = ui.outlinedCard()
        val stateCol = ui.column()
        val um = getSystemService(UserManager::class.java)
        var anySet = false
        RESTRICTION_KEYS.forEach { key ->
            val set = runCatching { um?.hasUserRestriction(key) == true }.getOrDefault(false)
            if (set) anySet = true
            stateCol.addView(ui.statRow(key, if (set) "set" else "not set", set))
        }
        val admins = runCatching {
            getSystemService(DevicePolicyManager::class.java)?.activeAdmins?.size ?: 0
        }.getOrDefault(0)
        stateCol.addView(ui.thinDivider())
        stateCol.addView(ui.statRow("active device admins", admins.toString(), admins > 0))
        val master = prefs.getBoolean(Prefs.KEY_MASTER, true)
        fun on(key: String) =
            master && prefs.getBoolean(Prefs.key(key), Restrictions.CATEGORY_BY_KEY[key]?.defaultOn ?: true)
        stateCol.addView(
            ui.noteRow(
                if (on(Restrictions.OWNER_SERVER)) "The device-owner spoof is on, so this app is told 0 like any other."
                else "Only the device-owner spoof changes this count."
            )
        )
        stateCol.addView(
            ui.noteRow(
                if (DEVICE_WIDE_KEYS.any(::on)) {
                    "What an app is told, live. \"not set\" may be the bypass at work; the truth is in adb shell dumpsys user."
                } else {
                    "What an app is told, live. Device-wide categories are off, so these are the real values."
                }
            )
        )
        state.addView(stateCol)
        ui.content.addView(state)

        ui.content.addView(ui.sectionLabel("Where the hook report is"))
        val where = ui.outlinedCard()
        val whereCol = ui.column()
        whereCol.addView(ui.bodyText("In the LSPosed log. A hooked process cannot write to this app."))
        whereCol.addView(ui.thinDivider())
        whereCol.addView(ui.statRow("installed N/M hooks in …", "per process", false))
        whereCol.addView(ui.statRow("first hit: <category> …", "when it fires", false))
        whereCol.addView(
            ui.noteRow("The first names rows that did not resolve. A category with no hit never fired, usually a scope that misses system_server.")
        )
        where.addView(whereCol)
        ui.content.addView(where)
    }

    // ------------------------------------------------------------------ preferences

    private fun resolvePrefs(): SharedPreferences {
        App.service?.let { svc ->
            runCatching { svc.getRemotePreferences(Prefs.NAME) }.getOrNull()?.let { remote ->
                usingRemotePrefs = true
                importLegacyPrefs(remote)
                return remote
            }
        }
        usingRemotePrefs = false
        return getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE)
    }

    private fun importLegacyPrefs(remote: SharedPreferences) {
        if (remote.getBoolean(Prefs.KEY_IMPORTED, false)) return
        @Suppress("DEPRECATION")
        val legacy = runCatching {
            getSharedPreferences(Prefs.NAME, Context.MODE_WORLD_READABLE)
        }.getOrElse {
            runCatching { getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE) }.getOrNull()
        }
        val edit = remote.edit() ?: return
        legacy?.let {
            for (key in Prefs.allKeys()) {
                if (it.contains(key)) edit.putBoolean(key, it.getBoolean(key, Prefs.defaultFor(key)))
            }
        }
        edit.putBoolean(Prefs.KEY_IMPORTED, true).apply()
    }

    private val moduleScope: List<String>? by lazy {
        runCatching { App.service?.scope }.getOrNull()
    }

    private fun iconFor(key: String): Int = when (key) {
        Restrictions.CAMERA -> R.drawable.ic_camera
        Restrictions.SCREEN_CAPTURE, Restrictions.KEYGUARD, Restrictions.MAX_LOCK -> R.drawable.ic_screen
        Restrictions.ADMIN, Restrictions.OWNER, Restrictions.OWNER_SERVER -> R.drawable.ic_shield
        Restrictions.PASSWORD, Restrictions.ENCRYPTION -> R.drawable.ic_key
        Restrictions.PACKAGE_INSTALL -> R.drawable.ic_install
        Restrictions.DEBUGGING -> R.drawable.ic_debug
        Restrictions.OUTLOOK_ENROLLMENT -> R.drawable.ic_mail
        else -> R.drawable.ic_rules
    }

    private companion object {
        val DEVICE_WIDE_KEYS = listOf(Restrictions.PACKAGE_INSTALL, Restrictions.DEBUGGING)
        val RESTRICTION_KEYS = listOf(
            "no_install_unknown_sources",
            "no_install_unknown_sources_globally",
            "no_install_apps",
            "no_uninstall_apps",
            "no_debugging_features",
        )
        val FRAMEWORK_SCOPES = setOf("android", "system", "system_server")
        val SYSTEM_SERVER_SCOPES = setOf("system", "system_server")
        val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
        val WRITER = Executors.newSingleThreadExecutor()
    }
}
