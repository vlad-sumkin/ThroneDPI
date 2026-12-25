package io.nekohasekai.sagernet.antidpi

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.SwitchPreference
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.igareck.antidpi.AntiDpiEngine
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.preference.EditTextPreferenceModifiers
import io.nekohasekai.sagernet.ktx.needReload
import io.nekohasekai.sagernet.ui.settings.SettingsScreenFragment
import io.nekohasekai.sagernet.utils.BatteryOptimizations
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/** Settings › ANTI-DPI: lifecycle toggle, 2-stage tournament picker, top-5 results, QUIC profile, and ADB setup. */
class AntiDpiSettingsFragment : SettingsScreenFragment(R.xml.settings_antidpi) {

    private val handler = Handler(Looper.getMainLooper())
    private var statusPref: Preference? = null
    private var strategyPref: ListPreference? = null
    private var quicPref: ListPreference? = null
    private var batteryPref: Preference? = null
    private var activeJob: Job? = null

    private val refreshTick = object : Runnable {
        override fun run() {
            updateStatus()
            handler.postDelayed(this, 1000L)
        }
    }

    override fun bind() {
        AntiDpiEngine.init(requireContext())
        statusPref = pref("anti_dpi_status")
        val enabled = pref<SwitchPreference>("anti_dpi_enabled")
        val autoSelect = pref<SwitchPreference>("anti_dpi_auto_select")
        val autoPickNow = pref<Preference>("anti_dpi_auto_pick_now")
        val quickCheck = pref<Preference>("anti_dpi_quick_check")
        val lastTop = pref<Preference>("anti_dpi_last_top")
        val strategy = pref<ListPreference>("anti_dpi_strategy")
        val port = pref<EditTextPreference>("anti_dpi_port")
        val udp = pref<SwitchPreference>("anti_dpi_udp")
        val quic = pref<ListPreference>("anti_dpi_quic_profile")
        val pair = pref<Preference>("anti_dpi_wireless_pair")
        val activate = pref<Preference>("anti_dpi_activate")
        val usb = pref<Preference>("anti_dpi_usb_activate")
        val battery = pref<Preference>("anti_dpi_battery")
        val restart = pref<Preference>("anti_dpi_restart")
        strategyPref = strategy
        quicPref = quic
        batteryPref = battery

        populateStrategies(strategy)
        populateQuicProfiles(quic)
        strategy.isEnabled = !DataStore.antiDpiAutoSelect
        quic.isEnabled = DataStore.antiDpiUdp

        enabled.setOnPreferenceChangeListener { _, newValue ->
            val on = newValue as Boolean
            if (on) {
                if (!AntiDpiEngine.isModulePermitted()) {
                    toastText(getString(R.string.antidpi_err_need_activation))
                    return@setOnPreferenceChangeListener false
                }
                if (DataStore.antiDpiAutoSelect) {
                    confirmThenRunAutoPick()
                } else if (DataStore.serviceState.connected) {
                    AntiDpiManager.start(requireContext(), AntiDpiManager.currentStrategy(requireContext()))
                } else {
                    toastText(getString(R.string.antidpi_enabled_deferred))
                }
            } else {
                AntiDpiManager.stop(requireContext())
            }
            needReload()
            handler.postDelayed(::updateStatus, 400L)
            true
        }

        autoSelect.setOnPreferenceChangeListener { _, newValue ->
            val auto = newValue as Boolean
            strategy.isEnabled = !auto
            if (auto && DataStore.antiDpiEnabled && AntiDpiEngine.hasActiveWorker()) {
                confirmThenRunAutoPick()
            }
            true
        }

        autoPickNow.setOnPreferenceClickListener {
            confirmThenRunAutoPick()
            true
        }

        quickCheck.setOnPreferenceClickListener {
            runQuickCheckDialog()
            true
        }

        lastTop.setOnPreferenceClickListener {
            val saved = AntiDpiManager.loadTopStrategies()
            if (saved.isEmpty()) {
                toastText(getString(R.string.antidpi_top_empty))
            } else {
                showTopStrategiesDialog(saved, baseline = null, networkKey = DataStore.antiDpiLastProbeNetwork.ifBlank { AntiDpiManager.detectNetworkKey(requireContext()) })
            }
            true
        }

        strategy.setOnPreferenceChangeListener { _, newValue ->
            val chosen = newValue?.toString().orEmpty().ifBlank { "T1" }
            applyStrategy(chosen)
            true
        }

        port.setOnBindEditTextListener(EditTextPreferenceModifiers.Number)
        port.setOnPreferenceChangeListener { _, newValue ->
            val parsed = newValue?.toString()?.trim()?.toIntOrNull()
            if (parsed == null || parsed !in 1024..65535) {
                toastText(getString(R.string.antidpi_err_port))
                return@setOnPreferenceChangeListener false
            }
            if (DataStore.antiDpiEnabled && AntiDpiEngine.isRunning()) {
                AntiDpiManager.start(requireContext(), AntiDpiManager.currentStrategy(requireContext()))
            }
            needReload()
            true
        }

        udp.setOnPreferenceChangeListener { _, newValue ->
            val on = newValue as Boolean
            quic.isEnabled = on
            if (DataStore.antiDpiEnabled && AntiDpiEngine.isRunning()) {
                handler.postDelayed({ AntiDpiManager.start(requireContext(), AntiDpiManager.currentStrategy(requireContext())) }, 150L)
            }
            needReload()
            true
        }

        quic.setOnPreferenceChangeListener { _, newValue ->
            val profile = newValue?.toString().orEmpty().ifBlank { "Q1" }
            DataStore.antiDpiQuicProfile = profile
            quic.summary = quicLabel(profile)
            if (DataStore.antiDpiEnabled && DataStore.antiDpiUdp && AntiDpiEngine.isRunning()) {
                AntiDpiManager.start(requireContext(), AntiDpiManager.currentStrategy(requireContext()))
                needReload()
            }
            true
        }

        pair.setOnPreferenceClickListener { showWirelessPairingDialog(); true }
        activate.setOnPreferenceClickListener {
            if (!AntiDpiEngine.isPaired()) {
                toastText(getString(R.string.antidpi_err_need_pair))
            } else {
                AntiDpiEngine.activateModule(requireContext())
                toastText(getString(R.string.antidpi_activate_started))
            }
            true
        }
        usb.setOnPreferenceClickListener { showUsbActivationDialog(); true }
        battery.setOnPreferenceClickListener {
            BatteryOptimizations.launch(requireContext(), BatteryOptimizations.actionIntent(requireContext()))
            true
        }
        restart.setOnPreferenceClickListener {
            if (!AntiDpiEngine.isModulePermitted()) {
                toastText(getString(R.string.antidpi_err_need_activation))
            } else {
                val active = AntiDpiManager.currentStrategy(requireContext())
                AntiDpiManager.start(requireContext(), active)
                needReload()
                toastText(getString(R.string.antidpi_restarting, active))
            }
            true
        }

        updateStatus()
    }

    override fun onResume() {
        super.onResume()
        AntiDpiEngine.onSettingsVisible(requireContext())
        handler.post(refreshTick)
    }

    override fun onPause() {
        handler.removeCallbacks(refreshTick)
        super.onPause()
    }

    override fun onDestroyView() {
        handler.removeCallbacks(refreshTick)
        statusPref = null
        strategyPref = null
        quicPref = null
        batteryPref = null
        super.onDestroyView()
    }

    private fun applyStrategy(id: String) {
        AntiDpiManager.saveStrategyForCurrentNetwork(requireContext(), id)
        strategyPref?.value = id
        strategyPref?.let { updateStrategySummary(it, id) }
        if (DataStore.antiDpiEnabled && AntiDpiEngine.hasActiveWorker() && (DataStore.serviceState.connected || AntiDpiEngine.isRunning())) {
            AntiDpiManager.start(requireContext(), id)
            needReload()
        }
        toastText(getString(R.string.antidpi_strategy_applied, id, networkLabel(AntiDpiManager.detectNetworkKey(requireContext()))))
    }

    private fun populateStrategies(pref: ListPreference) {
        val list = AntiDpiEngine.goldenStrategies(requireContext())
        pref.entries = list.map { "${it.id} [${it.processing}] — ${it.name}" }.toTypedArray()
        pref.entryValues = list.map { it.id }.toTypedArray()
        val current = AntiDpiManager.currentStrategy(requireContext())
        pref.value = current
        updateStrategySummary(pref, current)
    }

    private fun populateQuicProfiles(pref: ListPreference) {
        val ids = listOf("Q1", "Q2", "Q3", "Q4", "Q5")
        pref.entries = ids.map(::quicLabel).toTypedArray()
        pref.entryValues = ids.toTypedArray()
        val current = AntiDpiManager.effectiveQuic()
        pref.value = current
        pref.summary = quicLabel(current)
    }

    private fun quicLabel(id: String): String = when (id) {
        "Q2" -> getString(R.string.antidpi_quic_q2)
        "Q3" -> getString(R.string.antidpi_quic_q3)
        "Q4" -> getString(R.string.antidpi_quic_q4)
        "Q5" -> getString(R.string.antidpi_quic_q5)
        else -> getString(R.string.antidpi_quic_q1)
    }

    private fun networkLabel(key: String): String = when (key) {
        AntiDpiManager.NET_WIFI -> getString(R.string.antidpi_net_wifi)
        AntiDpiManager.NET_MOBILE -> getString(R.string.antidpi_net_mobile)
        else -> getString(R.string.antidpi_net_other)
    }

    private fun updateStrategySummary(pref: ListPreference, id: String) {
        val info = AntiDpiEngine.findStrategy(requireContext(), id)
        pref.summary = if (info != null) "${info.id} [${info.processing}] · ${info.name}" else id
    }

    private fun updateStatus() {
        val s = AntiDpiEngine.status()
        val netKey = AntiDpiManager.detectNetworkKey(requireContext())
        val currentId = AntiDpiManager.currentStrategy(requireContext())
        val lines = buildString {
            append(
                if (s.running) getString(R.string.antidpi_status_running, s.activeProfile, s.port)
                else getString(R.string.antidpi_status_stopped, s.proxyState)
            )
            append('\n')
            append(
                when {
                    s.workerActive -> getString(R.string.antidpi_status_worker_active)
                    s.paired -> getString(R.string.antidpi_status_worker_saved)
                    else -> getString(R.string.antidpi_status_worker_off, s.adbStatus)
                }
            )
            append('\n')
            append(getString(R.string.antidpi_status_network, networkLabel(netKey), currentId))
            val lastAt = DataStore.antiDpiLastProbeAt
            if (lastAt > 0L) {
                val formatted = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(lastAt))
                append('\n')
                append(getString(R.string.antidpi_status_last_probe, formatted, networkLabel(DataStore.antiDpiLastProbeNetwork)))
            }
            if (s.proxyFailure.isNotBlank()) {
                append('\n')
                append(getString(R.string.antidpi_status_error, s.proxyFailure))
            }
        }
        statusPref?.summary = lines
        strategyPref?.let { updateStrategySummary(it, currentId) }
        batteryPref?.summary = when (BatteryOptimizations.state(requireContext())) {
            BatteryOptimizations.State.UNRESTRICTED -> getString(R.string.antidpi_battery_unrestricted)
            BatteryOptimizations.State.RESTRICTED -> getString(R.string.antidpi_battery_restricted)
            BatteryOptimizations.State.OPTIMIZED -> getString(R.string.antidpi_battery_optimized)
        }
    }

    private fun confirmThenRunAutoPick() {
        if (activeJob?.isActive == true) return
        if (DataStore.serviceState.connected) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.antidpi_vpn_warn_title)
                .setMessage(R.string.antidpi_vpn_warn_msg)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok) { _, _ -> runAutoPickDialog() }
                .show()
        } else {
            runAutoPickDialog()
        }
    }

    private fun runAutoPickDialog() {
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.antidpi_pick_title)
            .setMessage(R.string.antidpi_pick_preparing)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                AntiDpiManager.cancelAutoPick()
                activeJob?.cancel()
            }
            .show()

        activeJob = viewLifecycleOwner.lifecycleScope.launch {
            val result = AntiDpiManager.runTournament(requireContext()) { p ->
                handler.post {
                    val bestText = p.currentBest?.let {
                        "\n" + getString(R.string.antidpi_pick_best, it.id, it.passed, it.total, fmtMs(it.medianLatencyMs))
                    }.orEmpty()
                    dialog.setMessage(getString(R.string.antidpi_pick_progress, p.stage, p.batchIndex, p.totalBatches, p.testedCount, p.totalCount) + bestText)
                }
            }
            dialog.dismiss()
            result.onSuccess { tr ->
                strategyPref?.value = tr.winner.id
                updateStatus()
                showTopStrategiesDialog(tr.ranked, tr.baseline, tr.networkKey)
            }.onFailure { err ->
                toastText(err.message ?: getString(R.string.antidpi_err_no_results))
                updateStatus()
            }
        }
    }

    private fun runQuickCheckDialog() {
        if (activeJob?.isActive == true) return
        val currentId = AntiDpiManager.currentStrategy(requireContext())
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.antidpi_quick_title, currentId))
            .setMessage(getString(R.string.antidpi_quick_running, currentId))
            .setCancelable(false)
            .show()
        activeJob = viewLifecycleOwner.lifecycleScope.launch {
            val res = AntiDpiManager.checkCurrentStrategy(requireContext())
            dialog.dismiss()
            res.onSuccess { q ->
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle(getString(R.string.antidpi_quick_title, q.strategy.id))
                    .setMessage(
                        getString(
                            R.string.antidpi_quick_msg,
                            q.baseline.passed, q.baseline.total, fmtMs(q.baseline.medianLatencyMs),
                            q.strategy.id, q.strategy.passed, q.strategy.total, fmtMs(q.strategy.medianLatencyMs),
                        )
                    )
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }.onFailure { toastText(it.message ?: getString(R.string.antidpi_err_no_results)) }
        }
    }

    private fun showTopStrategiesDialog(
        ranked: List<AntiDpiManager.StrategyScore>,
        baseline: AntiDpiManager.StrategyScore?,
        networkKey: String,
    ) {
        val header = baseline?.let {
            getString(R.string.antidpi_top_baseline, it.passed, it.total, fmtMs(it.medianLatencyMs)) + "\n\n"
        }.orEmpty()
        val items = ranked.mapIndexed { idx, s ->
            val pct = if (s.total > 0) (s.passed * 100 / s.total) else 0
            val jitter = if (s.jitterMs > 0 && s.jitterMs < Long.MAX_VALUE) " ±${s.jitterMs}ms" else ""
            "#${idx + 1} ${s.id} · ${s.passed}/${s.total} ($pct%) · ${fmtMs(s.medianLatencyMs)}$jitter"
        }.toTypedArray()

        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.antidpi_top_title, networkLabel(networkKey)))
            .setItems(items) { _, which -> applyStrategy(ranked[which].id) }
            .setPositiveButton(android.R.string.ok, null)
            .also { if (header.isNotEmpty()) toastText(header.trim()) }
            .show()
    }

    private fun showWirelessPairingDialog() {
        val ctx = requireContext()
        AntiDpiEngine.startWirelessPairing(ctx)
        val input = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = getString(R.string.antidpi_pair_hint)
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.antidpi_pair_title)
            .setMessage(R.string.antidpi_pair_msg)
            .setView(input)
            .setNeutralButton(R.string.antidpi_pair_open_settings) { _, _ ->
                runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> AntiDpiEngine.cancelActivation(ctx) }
            .setPositiveButton(R.string.antidpi_pair_button) { _, _ ->
                val code = input.text?.toString()?.trim().orEmpty()
                if (code.length != 6) {
                    toastText(getString(R.string.antidpi_err_code))
                } else {
                    AntiDpiEngine.submitPairingCode(ctx, AntiDpiEngine.status().pairPort, code)
                    toastText(getString(R.string.antidpi_pair_started))
                }
            }
            .show()
    }

    private fun showUsbActivationDialog() {
        val ctx = requireContext()
        val unixCmd = AntiDpiEngine.usbActivationCommand(false)
        val winCmd = AntiDpiEngine.usbActivationCommand(true)
        AntiDpiEngine.waitForUsbActivation(ctx)
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.antidpi_usb_title)
            .setMessage(getString(R.string.antidpi_usb_msg, unixCmd, winCmd))
            .setNeutralButton(R.string.antidpi_copy_unix) { _, _ -> copyText(unixCmd) }
            .setPositiveButton(R.string.antidpi_copy_win) { _, _ -> copyText(winCmd) }
            .setNegativeButton(android.R.string.cancel) { _, _ -> AntiDpiEngine.cancelActivation(ctx) }
            .show()
    }

    private fun fmtMs(ms: Long): String = if (ms == Long.MAX_VALUE) "—" else "${ms} ms"

    private fun copyText(text: String) {
        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("ADB command", text))
        toastText(getString(R.string.antidpi_copied))
    }

    private fun toastText(text: String) {
        Toast.makeText(requireContext(), text, Toast.LENGTH_LONG).show()
    }
}
