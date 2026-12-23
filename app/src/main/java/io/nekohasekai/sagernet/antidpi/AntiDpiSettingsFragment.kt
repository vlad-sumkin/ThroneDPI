package io.nekohasekai.sagernet.antidpi

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Settings › ANTI-DPI: enable toggle, Golden strategy picker (manual & auto), and ADB activation. */
class AntiDpiSettingsFragment : SettingsScreenFragment(R.xml.settings_antidpi) {

    private val handler = Handler(Looper.getMainLooper())
    private var statusPref: Preference? = null
    private var strategyPref: ListPreference? = null
    private var autoPickJob: Job? = null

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
        val strategy = pref<ListPreference>("anti_dpi_strategy")
        strategyPref = strategy
        val port = pref<EditTextPreference>("anti_dpi_port")
        val udp = pref<SwitchPreference>("anti_dpi_udp")
        val pair = pref<Preference>("anti_dpi_wireless_pair")
        val activate = pref<Preference>("anti_dpi_activate")
        val usb = pref<Preference>("anti_dpi_usb_activate")
        val restart = pref<Preference>("anti_dpi_restart")

        populateGoldenStrategies(strategy)
        strategy.isEnabled = !DataStore.antiDpiAutoSelect

        enabled.setOnPreferenceChangeListener { _, newValue ->
            val on = newValue as Boolean
            if (on) {
                if (!AntiDpiEngine.isModulePermitted()) {
                    toastText("Сначала активируйте модуль Anti-DPI (Wi-Fi или USB ADB)")
                    return@setOnPreferenceChangeListener false
                }
                if (DataStore.antiDpiAutoSelect) {
                    runAutoPickDialog()
                } else if (DataStore.serviceState.connected) {
                    AntiDpiManager.start(requireContext(), DataStore.antiDpiStrategy)
                } else {
                    toastText("Anti-DPI включён и запустится автоматически при подключении или обновлении подписок")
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
            if (auto && DataStore.antiDpiEnabled && AntiDpiEngine.isModulePermitted()) {
                runAutoPickDialog()
            }
            true
        }

        autoPickNow.setOnPreferenceClickListener {
            runAutoPickDialog()
            true
        }

        strategy.setOnPreferenceChangeListener { _, newValue ->
            val chosen = newValue?.toString().orEmpty().ifBlank { "T1" }
            DataStore.antiDpiStrategy = chosen
            updateStrategySummary(strategy, chosen)
            if (DataStore.antiDpiEnabled && AntiDpiEngine.isModulePermitted()) {
                AntiDpiManager.start(requireContext(), chosen)
                needReload()
            }
            true
        }

        port.setOnBindEditTextListener(EditTextPreferenceModifiers.Number)
        port.setOnPreferenceChangeListener { _, newValue ->
            val parsed = newValue?.toString()?.trim()?.toIntOrNull()
            if (parsed == null || parsed !in 1024..65535) {
                toastText("Порт должен быть от 1024 до 65535")
                return@setOnPreferenceChangeListener false
            }
            if (DataStore.antiDpiEnabled && AntiDpiEngine.isModulePermitted()) {
                AntiDpiManager.start(requireContext(), DataStore.antiDpiStrategy)
            }
            needReload()
            true
        }

        udp.setOnPreferenceChangeListener { _, _ ->
            if (DataStore.antiDpiEnabled && AntiDpiEngine.isModulePermitted()) {
                handler.postDelayed({ AntiDpiManager.start(requireContext(), DataStore.antiDpiStrategy) }, 150L)
            }
            needReload()
            true
        }

        pair.setOnPreferenceClickListener {
            showWirelessPairingDialog()
            true
        }

        activate.setOnPreferenceClickListener {
            if (!AntiDpiEngine.isPaired()) {
                toastText("Сначала выполните сопряжение по Wi-Fi или активацию по USB")
            } else {
                AntiDpiEngine.activateModule(requireContext())
                toastText("Запускаю сетевой модуль Anti-DPI…")
            }
            true
        }

        usb.setOnPreferenceClickListener {
            showUsbActivationDialog()
            true
        }

        restart.setOnPreferenceClickListener {
            if (!AntiDpiEngine.isModulePermitted()) {
                toastText("Модуль не активирован — сначала выполните активацию")
            } else {
                AntiDpiManager.start(requireContext(), DataStore.antiDpiStrategy)
                needReload()
                toastText("Перезапуск Anti-DPI (${DataStore.antiDpiStrategy})…")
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
        super.onDestroyView()
    }

    private fun populateGoldenStrategies(pref: ListPreference) {
        val golden = AntiDpiEngine.goldenStrategies(requireContext())
        pref.entries = golden.map { "${it.id} [${it.processing}] — ${it.name}" }.toTypedArray()
        pref.entryValues = golden.map { it.id }.toTypedArray()
        val current = DataStore.antiDpiStrategy.ifBlank { "T1" }
        pref.value = current
        updateStrategySummary(pref, current)
    }

    private fun updateStrategySummary(pref: ListPreference, id: String) {
        val info = AntiDpiEngine.findStrategy(requireContext(), id)
        pref.summary = if (info != null) {
            "${info.id} [${info.processing}] · ${info.name}"
        } else {
            id
        }
    }

    private fun updateStatus() {
        val s = AntiDpiEngine.status()
        val lines = buildString {
            append(if (s.running) "Работает: ${s.activeProfile} · 127.0.0.1:${s.port}" else "Остановлен (${s.proxyState})")
            append('\n')
            append(when {
                s.workerActive -> "Модуль: активен (UID 2000 TAP)"
                s.paired -> "Модуль: остановлен (сопряжение сохранено — нужен Wi-Fi или USB)"
                else -> "Модуль: не активирован · ${s.adbStatus}"
            })
            if (s.proxyFailure.isNotBlank()) {
                append("\nОшибка: ").append(s.proxyFailure)
            }
        }
        statusPref?.summary = lines
        strategyPref?.let { updateStrategySummary(it, DataStore.antiDpiStrategy) }
    }

    private fun runAutoPickDialog() {
        if (autoPickJob?.isActive == true) return
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle("Автоподбор стратегии")
            .setMessage("Подготовка проверки 45 стратегий (T1–T45)…")
            .setCancelable(false)
            .setNegativeButton("Отмена") { _, _ ->
                AntiDpiManager.cancelAutoPick()
                autoPickJob?.cancel()
            }
            .show()

        autoPickJob = viewLifecycleOwner.lifecycleScope.launch {
            val result = AntiDpiManager.autoPickBestGolden(requireContext()) { p ->
                handler.post {
                    val bestText = p.currentBest?.let {
                        val ms = if (it.medianLatencyMs == Long.MAX_VALUE) "—" else "${it.medianLatencyMs} ms"
                        "\nЛучшая: ${it.id} (${it.passed}/${p.currentBest.total}, $ms)"
                    }.orEmpty()
                    dialog.setMessage("Батч ${p.batchIndex}/${p.totalBatches} · проверено ${p.testedCount}/${p.totalCount}$bestText")
                }
            }
            dialog.dismiss()
            result.onSuccess { winner ->
                strategyPref?.value = winner.id
                updateStatus()
                val ms = if (winner.medianLatencyMs == Long.MAX_VALUE) "—" else "${winner.medianLatencyMs} ms"
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle("Подбор завершён")
                    .setMessage("Лучшая стратегия: ${winner.id}\n${winner.name}\n\nРезультат: ${winner.passed}/${winner.total} · $ms")
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }.onFailure { err ->
                toastText(err.message ?: "Ошибка автоподбора")
                updateStatus()
            }
        }
    }

    private fun showWirelessPairingDialog() {
        val ctx = requireContext()
        AntiDpiEngine.startWirelessPairing(ctx)
        val input = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "6 цифр из окна сопряжения Android"
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle("Беспроводная отладка")
            .setMessage("1. Откройте «Для разработчиков → Отладка по Wi-Fi».\n2. Нажмите «Сопряжение с помощью кода».\n3. Введите 6-значный код здесь (или прямо в уведомлении).")
            .setView(input)
            .setNeutralButton("Открыть настройки") { _, _ ->
                runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
            }
            .setNegativeButton("Отмена") { _, _ ->
                AntiDpiEngine.cancelActivation(ctx)
            }
            .setPositiveButton("Сопрячь") { _, _ ->
                val code = input.text?.toString()?.trim().orEmpty()
                if (code.length != 6) {
                    toastText("Введите ровно 6 цифр")
                } else {
                    AntiDpiEngine.submitPairingCode(ctx, AntiDpiEngine.status().pairPort, code)
                    toastText("Выполняю сопряжение и активацию…")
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
            .setTitle("Активация через USB ADB")
            .setMessage("Выполните на ПК (ожидание 3 минуты):\n\nLinux/macOS:\n$unixCmd\n\nWindows:\n$winCmd")
            .setNeutralButton("Копировать Unix") { _, _ -> copyText(unixCmd) }
            .setPositiveButton("Копировать Win") { _, _ -> copyText(winCmd) }
            .setNegativeButton("Отмена") { _, _ -> AntiDpiEngine.cancelActivation(ctx) }
            .show()
    }

    private fun copyText(text: String) {
        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("ADB command", text))
        toastText("Команда скопирована")
    }

    private fun toastText(text: String) {
        Toast.makeText(requireContext(), text, Toast.LENGTH_LONG).show()
    }
}
