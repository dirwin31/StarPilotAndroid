package com.starpilot.galaxy

/** Main-thread state for the Bluetooth route, separate from phone pairing and GPS. */
internal class BluetoothAttempt {
    enum class Action { CONNECT, REQUEST_PERMISSION, FALLBACK }

    private var connecting = false
    var automatic = false
        private set

    fun begin(automatic: Boolean, permitted: Boolean): Action {
        connecting = permitted
        this.automatic = permitted && automatic
        return when {
            permitted -> Action.CONNECT
            automatic -> Action.FALLBACK
            else -> Action.REQUEST_PERMISSION
        }
    }

    fun keepOnTap(): Boolean {
        if (!connecting) return false
        automatic = false
        return true
    }

    fun clear() {
        connecting = false
        automatic = false
    }
}
