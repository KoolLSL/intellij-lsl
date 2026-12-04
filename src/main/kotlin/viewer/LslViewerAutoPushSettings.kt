package io.github.koollsl.lsl.viewer

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.util.xmlb.XmlSerializerUtil

@Service(Service.Level.PROJECT)
@State(
    name = "LslViewerAutoPushSettings",
    storages = [Storage("workspace.xml")]
)
class LslViewerAutoPushSettings : PersistentStateComponent<LslViewerAutoPushSettings.State> {
    private var state = State()

    var autoPushEnabled: Boolean
        get() = state.autoPushEnabled
        set(value) {
            state.autoPushEnabled = value
        }

    override fun getState(): State = state

    override fun loadState(state: State) {
        XmlSerializerUtil.copyBean(state, this.state)
    }

    class State {
        @Volatile
        @JvmField
        var autoPushEnabled: Boolean = true
    }
}
