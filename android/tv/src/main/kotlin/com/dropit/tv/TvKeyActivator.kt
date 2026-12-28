package com.dropit.tv

/**
 * Pure key-activation state machine for Android TV D-pad remotes.
 * Activates EXACTLY ONCE on release (ACTION_UP) of DPAD_CENTER, ENTER, or NUMPAD_ENTER,
 * ignoring key repeats so holding OK never double-fires.
 */
class TvKeyActivator {
    private var armedKeyCode: Int? = null

    fun onKey(keyCode: Int, action: Int, repeatCount: Int): KeyDecision {
        if (!isActivationKey(keyCode)) return KeyDecision.IGNORED
        return when (action) {
            ACTION_DOWN -> {
                if (repeatCount == 0 && armedKeyCode == null) {
                    armedKeyCode = keyCode
                }
                KeyDecision.CONSUMED
            }
            ACTION_UP -> {
                val shouldActivate = armedKeyCode == keyCode
                if (shouldActivate) armedKeyCode = null
                if (shouldActivate) KeyDecision.ACTIVATE else KeyDecision.CONSUMED
            }
            else -> KeyDecision.IGNORED
        }
    }

    fun reset() {
        armedKeyCode = null
    }

    companion object {
        const val ACTION_DOWN = 0
        const val ACTION_UP = 1
        const val KEYCODE_DPAD_CENTER = 23
        const val KEYCODE_ENTER = 66
        const val KEYCODE_NUMPAD_ENTER = 160

        fun isActivationKey(keyCode: Int): Boolean =
            keyCode == KEYCODE_DPAD_CENTER ||
                keyCode == KEYCODE_ENTER ||
                keyCode == KEYCODE_NUMPAD_ENTER
    }
}

enum class KeyDecision {
    IGNORED,
    CONSUMED,
    ACTIVATE,
}
