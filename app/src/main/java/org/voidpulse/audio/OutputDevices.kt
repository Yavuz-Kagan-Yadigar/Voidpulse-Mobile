package org.voidpulse.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import org.voidpulse.ui.UiSettings

/**
 * The outputs the platform will route audio to.
 *
 * This is the Android counterpart of `alsa.py`'s device enumeration and the
 * settings popup's device combo: same question -- where should the sound go --
 * asked of `AudioManager` instead of `aplay -l`.
 *
 * Ids are not stable across reboots or replugs, so a saved choice is matched by
 * type first and id second; otherwise unplugging a headset and plugging it back
 * in would silently fall back to the speaker with the setting still showing the
 * headset.
 */
object OutputDevices {

    data class Entry(val id: Int, val type: Int, val label: String, val rates: List<Int>)

    /** "System" plus every output the platform reports. */
    fun list(context: Context): List<Entry> {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return emptyList()
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { d ->
            Entry(
                id = d.id,
                type = d.type,
                label = buildString {
                    append(typeName(d.type))
                    val product = d.productName?.toString().orEmpty()
                    // The product name is the model on USB and Bluetooth and
                    // the phone's own name on the built-ins, where it is noise.
                    if (product.isNotBlank() && !isBuiltIn(d.type)) append(" · $product")
                },
                rates = d.sampleRates.toList().sorted(),
            )
        }
    }

    /** The saved choice, re-resolved against what is plugged in right now. */
    fun preferred(context: Context): AudioDeviceInfo? {
        val id = UiSettings.outputDeviceId.value
        if (id == 0) return null
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return null
        val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return devices.firstOrNull { it.id == id }
            ?: devices.firstOrNull { it.type == UiSettings.outputDeviceType.value }
    }

    private fun isBuiltIn(type: Int) =
        type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
            type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE

    fun typeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Speaker"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Earpiece"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Headphones"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Headset (with microphone)"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB headset"
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB accessory"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth (SCO)"
        AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        AudioDeviceInfo.TYPE_AUX_LINE -> "Line out"
        else -> "Output $type"
    }
}
