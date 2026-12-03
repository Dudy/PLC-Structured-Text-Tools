package de.podolak.tools.twincat.st.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SettingsCategory
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.util.xmlb.XmlSerializerUtil

/**
 * Application-level persistent settings service for TwinCAT 3.1 Structured Text plugin
 * configuration, stored in `twincat-st-plugin.xml`.
 */
@Service(Service.Level.APP)
@State(
    name = "TwinCatStSettings",
    storages = [Storage("twincat-st-plugin.xml")],
    category = SettingsCategory.TOOLS,
)
class TcSettingsService : PersistentStateComponent<TcSettingsState> {

    private var internalState: TcSettingsState = TcSettingsState()

    /**
     * Convenience accessor returning the active mutable [TcSettingsState] instance.
     */
    val currentState: TcSettingsState
        get() = internalState

    override fun getState(): TcSettingsState = internalState

    override fun loadState(state: TcSettingsState) {
        XmlSerializerUtil.copyBean(state, internalState)
    }

    /**
     * Mutates the persisted settings state in place.
     */
    fun updateState(mutator: TcSettingsState.() -> Unit) {
        internalState.mutator()
    }

    /**
     * Restores all settings properties to their TwinCAT 3.1.4026 defaults.
     */
    fun resetToDefaults() {
        XmlSerializerUtil.copyBean(TcSettingsState(), internalState)
    }

    companion object {
        @JvmStatic
        fun getInstance(): TcSettingsService =
            ApplicationManager.getApplication().getService(TcSettingsService::class.java)
    }
}
