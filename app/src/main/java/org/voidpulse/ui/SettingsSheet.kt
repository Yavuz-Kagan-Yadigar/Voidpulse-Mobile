package org.voidpulse.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.media3.common.C
import org.voidpulse.audio.AudioProbe
import org.voidpulse.audio.OutputRatePolicy
import org.voidpulse.audio.PreferredMixer
import org.voidpulse.audio.DspSettings
import org.voidpulse.ui.theme.VoidRadius
import org.voidpulse.ui.theme.VoidTheme
import org.voidpulse.ui.theme.rememberShape

/**
 * The SETTINGS panel, laid out as the desktop popup is (settings_popup.py):
 * OVERLAY, VIEW, AUDIO INFO, VISUALIZATION, FETCH, PLAYBACK.
 *
 * On the desktop this is a frameless popup pinned near the settings button;
 * here it is a bottom sheet, which is the same idea on a touch screen -- and
 * the desktop already reparents its popup into the main window rather than
 * floating it (settings_popup.py:803), so nothing is lost.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    audioInfo: AudioInfo,
    sleepRemainingSec: Int = 0,
    onDismiss: () -> Unit,
) {
    val p = VoidTheme.palette
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = p.bg2,
        contentColor = p.fg,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 32.dp),
        ) {
            Text(
                "SETTINGS",
                Modifier.fillMaxWidth().padding(bottom = 12.dp),
                color = p.fg2,
                fontSize = 12.sp,
                textAlign = TextAlign.Center,
            )

            Section("OVERLAY")
            SwitchRow("Görselleştirme", UiSettings.overlayViz)
            SwitchRow("Şarkı sözü", UiSettings.overlayLyrics)
            SwitchRow("Saat", UiSettings.overlayClock)
            IntSlider("Ölçek", UiSettings.overlayScale, 50..200) { "$it%" }
            SwitchRow("Otomatik açılsın", UiSettings.overlayAutoTimeout)
            IntSlider("Süre", UiSettings.overlayTimeoutSec, 10..300) { "${it}s" }

            Section("VIEW")
            Choice(
                "Yerleşim",
                UiSettings.layout,
                UiSettings.Layout.entries,
            ) {
                when (it) {
                    UiSettings.Layout.LIST -> "Liste"
                    UiSettings.Layout.GALLERY -> "Galeri"
                    // Boustrophedon: rows alternate direction, so the eye
                    // carries on from where the previous row ended.
                    UiSettings.Layout.GALLERY_SNAKE -> "Galeri ⇄"
                }
            }
            // Both go well below what the type needs, on purpose: the row and
            // the card centre their text, so past the bottom of the range the
            // list turns into a dense index of titles rather than something
            // unreadable, and that is the view people asked for on a tablet.
            IntSlider("Liste boyu", UiSettings.listSize, 20..80) { "${it}px" }
            IntSlider("Galeri boyu", UiSettings.gallerySize, 48..220) { "${it}px" }
            Choice("Tema", UiSettings.themeMode, UiSettings.ThemeMode.entries) {
                when (it) {
                    UiSettings.ThemeMode.DARK -> "Koyu"
                    UiSettings.ThemeMode.LIGHT -> "Açık"
                    UiSettings.ThemeMode.SYSTEM -> "Sistem"
                }
            }
            Choice("Kapak", UiSettings.coverMode, UiSettings.CoverMode.entries) {
                when (it) {
                    UiSettings.CoverMode.OFF -> "Kapalı"
                    UiSettings.CoverMode.COVER -> "Kapak"
                    UiSettings.CoverMode.ACCENT -> "Accent"
                }
            }
            AccentPicker()
            // The one slider that reshapes everything: cards, covers, buttons,
            // popups. 0 is square, 100 a pill or a circle.
            IntSlider("Köşeler", VoidRadius.percent, 0..100) { "$it%" }
            SwitchRow("Galeride sanatçı", UiSettings.showArtistOnGallery)
            SwitchRow("Galeride albüm", UiSettings.showAlbumsOnGallery)
            SwitchRow("Galeride dosya bilgisi", UiSettings.showFileInfoOnGallery)

            Section("AUDIO INFO")
            InfoRow("Format", audioInfo.format)
            InfoRow("DSP", audioInfo.dsp)
            InfoRow("Cihaz", audioInfo.device)
            OutputDevicePicker()
            SwitchRow("Adaptif örnekleme hızı", UiSettings.adaptiveSampleRate)
            InfoRow("Hız planı", audioInfo.ratePlan)
            // Named for what it delivers rather than for what it aims at.
            // Measured on three devices with a USB DAC: the stream is always
            // SHARED and the mixer behaviour always `default`, so AudioFlinger
            // is never actually out of the path. What the switch really buys
            // is the file's own rate end to end, with nothing resampling --
            // which is what "hi-res output" claims and "bit-perfect" does not.
            SwitchRow("Hi-Res Output", UiSettings.bitPerfectOutput)
            // Shown only under the switch it qualifies: on its own it would
            // read as a way to turn the equaliser off, which it is not.
            val bitPerfectOn by UiSettings.bitPerfectOutput.collectAsState()
            if (bitPerfectOn) {
                SwitchRow("DSP'yi de devre dışı bırak", UiSettings.disableDsp)
                // Off = shared stream in ~20 ms bursts: same rate handling, far
                // fewer CPU wakeups. On = exclusive MMAP, ~2 ms callbacks.
                SwitchRow("Exclusive (daha çok pil harcar)", UiSettings.exclusiveOutput)
                val exclusiveOn by UiSettings.exclusiveOutput.collectAsState()
                if (exclusiveOn) {
                    // The exclusive endpoint runs one rate; this decides what
                    // happens to files at any other.
                    SwitchRow("Exclusive: diğer hızları çevir (soxr)", UiSettings.exclusiveConvert)
                    InfoRow(
                        "",
                        if (UiSettings.exclusiveConvert.collectAsState().value)
                            "Diğer hızdaki dosyalar soxr (VHQ) ile Exclusive'in hızına çevrilir; " +
                                "bit-perfect değildir."
                        else
                            "Diğer hızdaki dosyalar dosya hızında, dönüşümsüz, paylaşımlı çalar.",
                    )
                }
                // Why the switch may do nothing on this output: see
                // [BitPerfectOutput.exclusiveSafeFor].
                val context = androidx.compose.ui.platform.LocalContext.current
                val exclusiveBlocked by produceState(false, context) {
                    value = withContext(kotlinx.coroutines.Dispatchers.IO) {
                        PreferredMixer.routedDevice(context)
                            ?.let { org.voidpulse.audio.BitPerfectOutput.exclusiveRiskyFor(it.type) }
                            ?: false
                    }
                }
                if (exclusiveBlocked) {
                    InfoRow(
                        "",
                        "Kulaklık/USB DAC'ta başka bir uygulamanın sesi açıkken bu telefonun " +
                            "ses sunucusu çökebiliyor. Art arda iki kopmada Exclusive bu " +
                            "oturum için kapanır.",
                    )
                }
            }
            InfoRow("Çıkış yolu", audioInfo.outputPath)

            Section("VISUALIZATION")
            SwitchRow("Açık", DspSettings.vizEnabled)
            SwitchRow("Logaritmik ölçek", DspSettings.vizLogScale)
            Choice("Tür", DspSettings.vizStyle, DspSettings.VizStyle.entries) {
                when (it) {
                    DspSettings.VizStyle.BARS -> "Bars"
                    DspSettings.VizStyle.FILL -> "Fill"
                    DspSettings.VizStyle.LINE -> "Line"
                    DspSettings.VizStyle.LINE_FILL -> "Line+Fill"
                }
            }
            SwitchRow("Arka planda durdur", DspSettings.vizBackgroundOpt)
            IntSlider("Gecikme", DspSettings.vizDelayMs, 0..3000) { "${it}ms" }
            FloatSlider("Atalet", DspSettings.vizInertia, 0.1f..1f) { "%.0f%%".format(it * 100) }
            FloatSlider("Parlaklık", DspSettings.vizBrightness, 0f..1f) {
                "%.0f%%".format(it * 100)
            }

            Section("LIBRARY")
            MusicRootRow()

            Section("FETCH")
            SwitchRow("Otomatik şarkı sözü", UiSettings.autoLyrics)
            LastFmKeyRow()
            // The batch actions themselves (covers, lyrics, tags, gain and the
            // rename) are not settings: they act on the library, so they moved
            // to the sidebar's Library Management menu (Sidebar.kt). What is
            // left here is what configures those jobs.

            Section("PLAYBACK")
            // Hi-Res Output owns both of these; see [UiSettings.fadesLocked].
            // Greyed rather than removed, and the stored values are untouched,
            // so switching Hi-Res Output back off gives the user their own
            // crossfade back rather than a zero.
            IntSlider(
                "Crossfade", UiSettings.crossfadeMs, 0..12000, step = 250,
                enabled = !bitPerfectOn, disabledText = "Hi-Res",
            ) {
                // "Off" rather than "0.0s": zero disables the stage entirely,
                // and %g-style trimming is the desktop's (_fmt_secs).
                if (it <= 0) "Kapalı" else "%s s".format(trimZeros(it / 1000.0))
            }
            IntSlider(
                "Fade", UiSettings.fadeMs, 0..5000, step = 100,
                enabled = !bitPerfectOn, disabledText = "Hi-Res",
            ) {
                if (it <= 0) "Kapalı" else "${it}ms"
            }
            if (bitPerfectOn) {
                Text(
                    "Hi-Res Output açıkken fade ve crossfade devre dışı: iki akış " +
                        "aynı anda cihazın tek saatini paylaşamaz.",
                    color = VoidTheme.palette.fg2,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(start = 112.dp, bottom = 4.dp),
                )
            }
            IntSlider("Uyku zamanlayıcı", UiSettings.sleepTimerMin, 0..360, step = 5) {
                when {
                    it <= 0 -> "Kapalı"
                    it >= 60 -> "%ds%02d".format(it / 60, it % 60)
                    else -> "${it}dk"
                }
            }
            if (sleepRemainingSec > 0) {
                Text(
                    "kalan %d:%02d:%02d".format(
                        sleepRemainingSec / 3600,
                        (sleepRemainingSec % 3600) / 60,
                        sleepRemainingSec % 60,
                    ),
                    color = VoidTheme.palette.accent,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(start = 112.dp),
                )
            }
            IntSlider("Ses", UiSettings.volumePercent, 0..100) { "$it%" }
        }
    }
}

/** What the audio path is actually doing, for the AUDIO INFO block. */
data class AudioInfo(
    val format: String = "—",
    val dsp: String = "—",
    val device: String = "—",
    val ratePlan: String = "—",
    /**
     * What the bit-perfect switch actually bought on this device.
     *
     * Its own line rather than folded into [device] because the two answer
     * different questions: [device] is what a probe stream is granted, this is
     * what the *playing* output was granted, and a device that hands out
     * SHARED to everyone makes the difference between them the whole story.
     */
    val outputPath: String = "—",
)

/**
 * Build the AUDIO INFO strings the desktop shows: the stream's own format, a
 * compact summary of which DSP stages are on, and what the output granted.
 */
@Composable
fun rememberAudioInfo(sampleRate: Int, bitDepth: Int, fileType: String): AudioInfo {
    val context = androidx.compose.ui.platform.LocalContext.current
    val eqOn by DspSettings.eqEnabled.collectAsState()
    val bands by DspSettings.bands.collectAsState()
    val limiter by DspSettings.limiterEnabled.collectAsState()
    val stereo by DspSettings.stereoEnabled.collectAsState()

    val format = remember(sampleRate, bitDepth, fileType) {
        buildList {
            if (sampleRate > 0) add("%.1f kHz".format(sampleRate / 1000f))
            if (bitDepth > 0) add("$bitDepth-bit")
            if (fileType.isNotBlank()) add(fileType)
        }.joinToString(" · ").ifBlank { "—" }
    }

    val dsp = remember(eqOn, bands, limiter, stereo) {
        buildList {
            if (eqOn) add("EQ(${bands.size}b)")
            if (limiter) add("Lim")
            if (stereo) add("Exp")
        }.joinToString(" · ").ifBlank { "bypass" }
    }

    // The device line is the one that costs something: [AudioProbe.probe]
    // opens and closes a real AAudio stream through JNI. Inside a `remember`
    // that ran on the main thread during composition -- and re-ran on every EQ
    // band change while the sheet was open -- which is a stall at best and a
    // stream opened underneath the one playing at worst. It is produced off
    // the main thread instead, and only when the rate it is asked about
    // changes.
    val deviceAndPlan by produceState(initialValue = "—" to "—", sampleRate, bitDepth, context) {
        value = withContext(kotlinx.coroutines.Dispatchers.IO) {
            // Requested vs granted is the whole point here; a device that
            // quietly refuses exclusive access should say so rather than look
            // bit-perfect.
            val probe = runCatching { AudioProbe.probe(sampleRate) }.getOrNull()
            val device = when {
                probe == null || !probe.opened -> "—"
                probe.bypassesMixer -> "${probe.api} · exclusive · bit-perfect"
                else -> "${probe.api} · ${probe.sharingMode.lowercase()} · mixer"
            }
            // What will actually happen to this file's rate. Asked of the
            // policy itself rather than recomputed here: the two disagreeing
            // is how this line came to claim "geçiş" while AudioFlinger was
            // resampling behind it (see OutputRatePolicy).
            val ratePlan = describeRatePlan(context, sampleRate, bitDepth)
            device to ratePlan
        }
    }

    // What the switch is asking for, and -- once something has played -- what
    // the platform answered. Neither one alone is the truth: the request is
    // free, the grant is not.
    // Off the main thread, like the probe above and for the same reason: these
    // are binder calls into AudioService, and while the platform is reopening
    // an output they are slow enough to drop frames.
    val wantBitPerfect by UiSettings.bitPerfectOutput.collectAsState()
    val mixerOffer by produceState("—", context, wantBitPerfect, sampleRate) {
        value = withContext(kotlinx.coroutines.Dispatchers.IO) {
            if (!wantBitPerfect) "kapalı"
            else {
                val device = PreferredMixer.routedDevice(context)
                val rates = device?.let { PreferredMixer.offeredRates(context, it) }.orEmpty()
                when {
                    device == null -> "yönlendirilen cihaz bilinmiyor"
                    rates.isEmpty() -> "cihaz hız seçtirmiyor · paylaşımlı"
                    sampleRate in rates -> "çıkış ${sampleRate / 1000f} kHz açılabiliyor"
                    else -> "cihaz sunuyor: " + rates.sorted().joinToString(",") {
                        "%.1f".format(it / 1000f)
                    }
                }
            }
        }
    }

    return AudioInfo(format, dsp, deviceAndPlan.first, deviceAndPlan.second, mixerOffer)
}

/**
 * The rate line, in short form:
 *
 *     44.1kHz file -> 48kHz soxr -> 48kHz output, 24bit (16bit fallback), no sys resample
 *
 * Every number is read, not written: the file rate and depth come from the
 * playing track, the output rate from the policy that will actually open the
 * stream, and the last rate from the running output itself. The long prose
 * version that used to live here buried exactly those numbers.
 *
 * The depth is the *source's* (from its tags, the same value the Format row
 * shows), because that is the one depth claim that is always true:
 *
 *  - a 16-bit file stays "16bit" whatever the path does to it;
 *  - a 24-bit file is what the sink asks the decoder for float for, and
 *    16-bit is the platform's own answer when it refuses -- so the fallback
 *    is stated beside it (see PlaybackService.buildAudioSink);
 *  - nothing known yet: say what is requested rather than invent a number.
 */
private fun describeRatePlan(
    context: android.content.Context,
    sampleRate: Int,
    bitDepth: Int,
): String {
    fun khz(hz: Int) = "%.1f kHz".format(hz / 1000f)
    val depth = when {
        bitDepth >= 24 -> "24bit (16bit fallback)"
        bitDepth > 0 -> "${bitDepth}bit"
        else -> "24bit req (16bit fallback)"
    }
    val running = OutputRatePolicy.knownOutputRate()

    if (sampleRate <= 0) {
        // Nothing playing: no file rate to draw the chain from.
        val out = if (running > 0) " · output ${khz(running)}" else ""
        return "$depth · soxr ready$out"
    }

    // Asked of the policy itself rather than recomputed here: the two
    // disagreeing is how this line came to claim "geçiş" while AudioFlinger was
    // resampling behind it (see OutputRatePolicy).
    val outRate = OutputRatePolicy.outputRateFor(
        context, sampleRate, C.ENCODING_PCM_16BIT, claimMixer = false,
    )
    val chain = if (outRate == sampleRate) {
        "${khz(sampleRate)} file -> ${khz(outRate)} output"
    } else {
        "${khz(sampleRate)} file -> ${khz(outRate)} soxr -> ${khz(outRate)} output"
    }

    // Opening a stream at a rate and the hardware running at it are two
    // different things, and only the second one is audible. Measured: a stream
    // opened at 96 kHz sat on a 44.1 kHz output thread and AudioFlinger
    // resampled it.
    val real = AudioProbe.nativeOutputRate()
    val sys = if (real > 0 && real != outRate) {
        ", sys resample ${khz(real)}"
    } else {
        ", no sys resample"
    }
    return "$chain, $depth$sys"
}

// ── building blocks ─────────────────────────────────────────────────────────

/**
 * Opens the full HSV picker.
 *
 * In system mode the accent comes from Material You instead, so the row says
 * so rather than offering a control that would be ignored.
 */
@Composable
private fun AccentPicker() {
    val p = VoidTheme.palette
    val current by UiSettings.accentArgb.collectAsState()
    val mode by UiSettings.themeMode.collectAsState()
    val dynamic = mode == UiSettings.ThemeMode.SYSTEM &&
        android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S
    var open by remember { mutableStateOf(false) }
    val shape = rememberShape(16.dp)

    Row(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Accent", Modifier.width(112.dp), color = p.fg2, fontSize = 12.sp)
        if (dynamic) {
            Text("sistem renklerinden", color = p.fg2, fontSize = 11.sp)
        } else {
            Box(
                Modifier
                    .size(32.dp)
                    .clip(shape)
                    .background(androidx.compose.ui.graphics.Color(current))
                    .border(1.dp, p.border, shape)
                    .clickable { open = true },
            )
            Spacer(Modifier.width(10.dp))
            Text("#%06X".format(current and 0xFFFFFF), color = p.fg2, fontSize = 11.sp)
        }
    }

    if (open) {
        AccentColorDialog(
            initial = current,
            onPick = { UiSettings.accentArgb.value = it },
            onDismiss = { open = false },
        )
    }
}

/**
 * Shared with [org.voidpulse.widget.WidgetSettingsActivity]: the widget's
 * configuration screen is the same kind of list of settings, and it should
 * look like one.
 */
@Composable
internal fun Section(title: String) {
    Text(
        title,
        Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 6.dp),
        color = VoidTheme.palette.fg2,
        fontSize = 11.sp,
        textAlign = TextAlign.Center,
    )
    HorizontalDivider(color = VoidTheme.palette.border)
}

@Composable
internal fun SwitchRow(label: String, flow: MutableStateFlow<Boolean>) {
    val value by flow.collectAsState()
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), color = VoidTheme.palette.fg, fontSize = 14.sp)
        VoidSwitch(checked = value, onCheckedChange = { flow.value = it })
    }
}

@Composable
internal fun IntSlider(
    label: String,
    flow: MutableStateFlow<Int>,
    range: IntRange,
    /**
     * Quantisation, as the desktop's `SliderRow(step=, snap=True)` does it: a
     * crossfade in 250 ms steps and a sleep timer in 5-minute ones are easier
     * to land on than the raw pixel resolution of the track.
     */
    step: Int = 1,
    /** Greyed and unmovable; the stored value is left where the user put it. */
    enabled: Boolean = true,
    /** Replaces the read-out while disabled, to say what is overriding it. */
    disabledText: String? = null,
    format: (Int) -> String,
) {
    val value by flow.collectAsState()
    val p = VoidTheme.palette
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            label, Modifier.width(112.dp),
            color = if (enabled) p.fg2 else p.border, fontSize = 12.sp,
        )
        VoidSlider(
            value = value.toFloat(),
            onValueChange = { raw ->
                val snapped =
                    if (step <= 1) raw.toInt()
                    else range.first + Math.round((raw - range.first) / step) * step
                flow.value = snapped.coerceIn(range.first, range.last)
            },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            modifier = Modifier.weight(1f),
            enabled = enabled,
        )
        Text(
            if (enabled) format(value) else disabledText ?: format(value),
            Modifier.width(72.dp),
            color = if (enabled) p.fg else p.border,
            fontSize = 11.sp, textAlign = TextAlign.End,
        )
    }
}

@Composable
private fun FloatSlider(
    label: String,
    flow: MutableStateFlow<Float>,
    range: ClosedFloatingPointRange<Float>,
    format: (Float) -> String,
) {
    val value by flow.collectAsState()
    val p = VoidTheme.palette
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(112.dp), color = p.fg2, fontSize = 12.sp)
        VoidSlider(
            value = value,
            onValueChange = { flow.value = it },
            valueRange = range,
            modifier = Modifier.weight(1f),
        )
        Text(format(value), Modifier.width(72.dp), color = p.fg,
            fontSize = 11.sp, textAlign = TextAlign.End)
    }
}

/** Segmented choice, the desktop's tri-switch strips (DARK/LIGHT/SYS, OFF/COVER/ACC). */
@Composable
internal fun <T> Choice(
    label: String,
    flow: MutableStateFlow<T>,
    options: List<T>,
    labelOf: (T) -> String,
) {
    val value by flow.collectAsState()
    val p = VoidTheme.palette
    val shape = rememberShape(16.dp)
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.width(112.dp), color = p.fg2, fontSize = 12.sp)
        Row(Modifier.weight(1f)) {
            options.forEach { option ->
                val selected = option == value
                Box(
                    Modifier
                        .weight(1f)
                        .padding(end = 4.dp)
                        .clip(shape)
                        .background(if (selected) p.accent else p.bg3)
                        .border(1.dp, if (selected) p.accent else p.border, shape)
                        .clickable { flow.value = option }
                        .padding(vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        labelOf(option),
                        color = if (selected) androidx.compose.ui.graphics.Color.White else p.fg,
                        fontSize = 11.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(label, Modifier.width(112.dp), color = VoidTheme.palette.fg2, fontSize = 12.sp)
        // weight: a long value (the rate plan) wraps instead of running off the row.
        Text(value, Modifier.weight(1f), color = VoidTheme.palette.fg, fontSize = 12.sp)
    }
}


/** `%g`-style trimming, so 0.25 reads "0.25" and 6.0 reads "6". */
private fun trimZeros(v: Double): String =
    if (v == v.toLong().toDouble()) v.toLong().toString()
    else v.toString().trimEnd('0').trimEnd('.')

/**
 * Which output to send audio to.
 *
 * The desktop lists ALSA devices and lets you pin one (settings_popup.py's
 * device combo); here the list comes from `AudioManager` and the choice is a
 * *preference* -- the platform still gets the final say, and says so by what
 * AUDIO INFO reports above.
 */
@Composable
private fun OutputDevicePicker() {
    val p = VoidTheme.palette
    val context = LocalContext.current
    val selectedId by UiSettings.outputDeviceId.collectAsState()
    var menu by remember { mutableStateOf(false) }
    // Re-read when the sheet opens: a headset plugged in while it was closed
    // would otherwise be missing from the list.
    val devices = remember(menu) { org.voidpulse.audio.OutputDevices.list(context) }
    val current = devices.firstOrNull { it.id == selectedId }

    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Çıkış", Modifier.width(112.dp), color = p.fg2, fontSize = 12.sp)
        Box(Modifier.weight(1f)) {
            Text(
                current?.label ?: "Sistem",
                Modifier
                    .fillMaxWidth()
                    .clip(rememberShape(16.dp))
                    .background(p.bg3)
                    .clickable { menu = true }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                color = p.fg,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem(
                    text = { Text("Sistem", color = p.fg, fontSize = 12.sp) },
                    onClick = {
                        UiSettings.outputDeviceId.value = 0
                        UiSettings.outputDeviceType.value = 0
                        menu = false
                    },
                )
                devices.forEach { d ->
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(d.label, color = p.fg, fontSize = 12.sp)
                                if (d.rates.isNotEmpty()) {
                                    Text(
                                        d.rates.joinToString(", ") { "${it / 1000}k" },
                                        color = p.fg2,
                                        fontSize = 10.sp,
                                    )
                                }
                            }
                        },
                        onClick = {
                            UiSettings.outputDeviceId.value = d.id
                            UiSettings.outputDeviceType.value = d.type
                            menu = false
                        },
                    )
                }
            }
        }
    }
}

/**
 * The folder the library is read from, and a way back to the picker.
 *
 * Without this the first-run choice would be final -- picking the wrong folder
 * would mean clearing the app's data to get the question asked again.
 */
@Composable
private fun MusicRootRow() {
    val p = VoidTheme.palette
    val context = LocalContext.current
    val root by UiSettings.musicRoot.collectAsState()
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            context.contentResolver.takePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            org.voidpulse.library.MediaStoreScanner.pathOf(uri)?.let {
                UiSettings.musicRoot.value = it
            }
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Müzik klasörü", Modifier.width(112.dp), color = p.fg2, fontSize = 12.sp)
        Text(
            root.ifBlank { "—" },
            Modifier.weight(1f),
            color = p.fg, fontSize = 12.sp,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.MiddleEllipsis,
        )
        Spacer(Modifier.width(6.dp))
        Box(
            Modifier
                .clip(rememberShape(14.dp))
                .background(p.bg3)
                .clickable { picker.launch(null) }
                .padding(horizontal = 10.dp, vertical = 8.dp),
        ) {
            Text("Değiştir", color = p.fg, fontSize = 11.sp)
        }
    }
}

/**
 * The Last.fm API key, with the desktop's "does it work" check.
 *
 * Last.fm is the third cover and tag source and needs a key; without one it is
 * skipped entirely. The field used to exist only in storage, so there was no
 * way to supply a key at all -- the source was permanently off.
 */
@Composable
private fun LastFmKeyRow() {
    val p = VoidTheme.palette
    val scope = rememberCoroutineScope()
    val key by UiSettings.lastFmApiKey.collectAsState()
    var testing by remember { mutableStateOf(false) }
    var valid by remember { mutableStateOf<Boolean?>(null) }

    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Last.fm key", Modifier.width(112.dp), color = p.fg2, fontSize = 12.sp)
            OutlinedTextField(
                value = key,
                onValueChange = { UiSettings.lastFmApiKey.value = it.trim(); valid = null },
                singleLine = true,
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp),
                shape = rememberShape(16.dp),
                colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                    // Green or red once tested, the way the desktop colours it.
                    focusedBorderColor = when (valid) {
                        true -> androidx.compose.ui.graphics.Color(0xFF44BB44)
                        false -> androidx.compose.ui.graphics.Color(0xFFBB3333)
                        null -> p.accent
                    },
                    unfocusedBorderColor = when (valid) {
                        true -> androidx.compose.ui.graphics.Color(0xFF44BB44)
                        false -> androidx.compose.ui.graphics.Color(0xFFBB3333)
                        null -> p.border
                    },
                ),
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(6.dp))
            Box(
                Modifier
                    .clip(rememberShape(14.dp))
                    .background(p.bg3)
                    .clickable(enabled = !testing && key.isNotBlank()) {
                        testing = true
                        scope.launch {
                            valid = withContext(kotlinx.coroutines.Dispatchers.IO) {
                                org.voidpulse.net.MetadataSources.testLastFmKey(key)
                            }
                            testing = false
                        }
                    }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                Text(if (testing) "…" else "Dene", color = p.fg, fontSize = 11.sp)
            }
        }
        if (valid == false) {
            Text(
                "Anahtar kabul edilmedi",
                color = p.accent, fontSize = 11.sp,
                modifier = Modifier.padding(start = 112.dp),
            )
        }
    }
}
