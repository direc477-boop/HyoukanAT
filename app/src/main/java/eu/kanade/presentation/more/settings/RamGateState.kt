package eu.kanade.presentation.more.settings

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object RamGateState {

    private const val PREF_NAME = "hyoukan_ram_gate"
    private const val KEY_DISABLED = "ram_gate_disabled"

    private val _isDisabled = MutableStateFlow(true)

    val isDisabled: StateFlow<Boolean> = _isDisabled.asStateFlow()

    fun seed(context: Context) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        _isDisabled.value = prefs.getBoolean(KEY_DISABLED, true)
    }

    fun setDisabled(context: Context, disabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_DISABLED, disabled)
            .apply()
        _isDisabled.value = disabled
    }
}
