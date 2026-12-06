package org.voidpulse.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.log10
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.drawText
import kotlin.math.roundToInt
import org.voidpulse.audio.DspSettings
import org.voidpulse.audio.EqProfiles
import org.voidpulse.dsp.EqBand
import org.voidpulse.dsp.EqPresetCodec
import org.voidpulse.dsp.EqType
import org.voidpulse.dsp.Headroom
import org.voidpulse.ui.theme.VoidTheme
import org.voidpulse.ui.theme.rememberShape

private val TYPE_LABELS = linkedMapOf(
    EqType.PEAK to "Peak",
    EqType.LOWSHELF to "Low Shelf",
    EqType.HIGHSHELF to "High Shelf",
    EqType.LOWPASS to "Low Pass",
    EqType.HIGHPASS to "High Pass",
    EqType.NOTCH to "Notch",
)

/**
 * Parametric EQ, laid out as the desktop's EqPopup (eq.py).
 *
 * Profile row on top, then the response graph, then one row per band with
 * type / frequency / gain / Q, then the add-remove-import-export strip. Each
 * band gets its own colour and its own dashed curve on the graph, with the
 * summed response drawn over them -- without that it is guesswork which slider
 * made which bump.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EqScreen(
    onBack: () -> Unit,
    onImportJson: () -> Unit = {},
    onExportJson: () -> Unit = {},
    /**
     * Rate of the track being played, for the headroom and the graph.
     *
     * Both used to assume 48 kHz. The preamp is computed at the track's real
     * rate, and the same profile needs 7.84 dB of headroom at 44.1 kHz but
     * 4.34 dB at 96 kHz -- so a fixed number was wrong by up to 3.5 dB exactly
     * where the display is meant to explain the gain. 0 = nothing playing.
     */
    sampleRate: Int = 0,
) {
    val p = VoidTheme.palette
    val fs = if (sampleRate > 0) sampleRate.toDouble() else 48000.0
    val bands by DspSettings.bands.collectAsState()
    val enabled by DspSettings.eqEnabled.collectAsState()
    val preamp by DspSettings.preampDb.collectAsState()
    val limiter by DspSettings.limiterEnabled.collectAsState()
    val stereoOn by DspSettings.stereoEnabled.collectAsState()
    val width by DspSettings.stereoWidth.collectAsState()
    val loudness by DspSettings.loudnessNorm.collectAsState()
    val trackGain by DspSettings.trackGainDb.collectAsState()
    val balance by DspSettings.balance.collectAsState()
    val profiles by EqProfiles.all.collectAsState()
    val currentProfile by EqProfiles.current.collectAsState()

    val headroom = remember(bands, enabled, fs) {
        Headroom.eqHeadroomDb(bands, fs, enabled)
    }

    Scaffold(
        containerColor = p.bg,
        topBar = {
            TopAppBar(
                title = { Text("PARAMETRIC EQ", fontSize = 14.sp) },
                navigationIcon = {
                    IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Geri") }
                },
                actions = {
                    Text("EQ", color = p.fg2, fontSize = 12.sp)
                    VoidSwitch(
                        checked = enabled,
                        onCheckedChange = { DspSettings.eqEnabled.value = it },
                        modifier = Modifier.padding(horizontal = 6.dp),
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = p.bg2, titleContentColor = p.fg,
                    navigationIconContentColor = p.fg, actionIconContentColor = p.fg,
                ),
            )
        },
    ) { padding ->
        // Fill first, then inset. The other order sizes this column to the
        // whole window and *adds* the scaffold's padding around it, so the
        // column ends up taller than what it is being drawn into.
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding)) {
            // The output rows, the profile picker and the graph are pinned
            // above the band list on a screen tall enough to hold both -- the
            // curve is the feedback for every slider below it, and a graph you
            // have to scroll back to is no feedback at all.
            //
            // On a phone there is no "both": that block is some 640 dp, which
            // is the whole window, and pinning it left nothing for the band
            // list and pushed the add/remove/import/export strip off the
            // bottom entirely. There it scrolls with the bands instead.
            val pinHeader = maxHeight >= PIN_HEADER_HEIGHT

            val header: @Composable () -> Unit = {
                // Everything that is not the equaliser sits above it and is
                // labelled as such. Balance, stereo width, the limiter and
                // loudness normalisation are separate stages in the chain
                // (DspChain) that happen to share this screen; mixing them into
                // the band list made them read as EQ settings.
                OutputSection(
                    balance = balance,
                    stereoOn = stereoOn,
                    width = width,
                    limiter = limiter,
                    loudness = loudness,
                    trackGain = trackGain,
                )

                SectionHeader("EQUALIZER")
                ProfileRow(profiles.map { it.name }, currentProfile)

                EqGraph(
                    bands = bands,
                    enabled = enabled,
                    fs = fs,
                    modifier = Modifier.fillMaxWidth().height(190.dp)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
                if (headroom > 0.0) {
                    // The staging applies this whether or not the limiter is
                    // on (player.py commit 2151123); the limiter only pads its
                    // own ceiling on top.
                    Text(
                        "Otomatik tavan payı: −%.1f dB".format(headroom) +
                            if (limiter) "  (+1 dB limiter tavanı)" else "",
                        color = p.fg2,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 14.dp),
                    )
                }
                HorizontalDivider(color = p.border)
            }

        Column(Modifier.fillMaxSize()) {
            if (pinHeader) header()

            LazyColumn(
                Modifier.weight(1f),

                contentPadding = PaddingValues(bottom = 8.dp),
            ) {
                if (!pinHeader) item { header() }
                item { BandsHeader() }
                itemsIndexed(bands) { i, band -> BandRow(i, bands.size, band) }
                if (bands.isEmpty()) {
                    item {
                        Text(
                            "Bant yok — \"+ Add Band\" ile ekleyin",
                            color = p.fg2,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp),
                        )
                    }
                }
                item {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        LabeledSlider(
                            // ±24 dB, as the desktop's preamp slider is
                            // (eq.py:353, tenths of a dB over ±240).
                            "Preamp", preamp.toFloat(), -24f..24f, "%+.1f dB".format(preamp),
                        ) { DspSettings.preampDb.value = it.toDouble() }
                    }
                }
            }

            HorizontalDivider(color = p.border)
            ActionStrip(
                canAdd = bands.size < EqPresetCodec.MAX_EQ_BANDS,
                canRemove = bands.isNotEmpty(),
                onImportJson = onImportJson,
                onExportJson = onExportJson,
            )
        }
        }
    }
}

/**
 * Below this much content height the equaliser stops pinning its header.
 *
 * The pinned block measures about 640 dp; a phone's content area is roughly
 * that, so on one the choice is between a pinned graph and a usable screen.
 */
private val PIN_HEADER_HEIGHT = 900.dp

/**
 * The chain stages that are not the equaliser.
 *
 * Balance, stereo width, the limiter and loudness normalisation are separate
 * elements in the desktop pipeline too (player.py's `_make_sink_bin`); they
 * share this screen only because it is where audio settings live.
 */
@Composable
private fun OutputSection(
    balance: Int,
    stereoOn: Boolean,
    width: Int,
    limiter: Boolean,
    loudness: Boolean,
    trackGain: Double,
) {
    val p = VoidTheme.palette
    SectionHeader("OUTPUT")
    Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
        LabeledSlider(
            "Balance", balance.toFloat(), -100f..100f,
            when {
                balance == 0 -> "C"
                balance > 0 -> "R$balance"
                else -> "L${-balance}"
            },
        ) { DspSettings.balance.value = it.toInt() }
        ToggleRow("Stereo Enhance", stereoOn) { DspSettings.stereoEnabled.value = it }
        if (stereoOn) {
            LabeledSlider("Width", width.toFloat(), -100f..100f, "%+d".format(width)) {
                DspSettings.stereoWidth.value = it.toInt()
            }
        }
        ToggleRow("Limiter (−1 dBFS duvar)", limiter) {
            DspSettings.limiterEnabled.value = it
        }
        ToggleRow("Loudness Normalization", loudness) { DspSettings.setLoudnessNorm(it) }
        if (loudness) {
            // Without this the switch looks broken on untagged files: it is
            // doing exactly what it should, which is nothing, and only the tag
            // can say so.
            Text(
                if (trackGain != 0.0)
                    "Bu parça: %+.2f dB (ReplayGain etiketi)".format(trackGain)
                else "Bu parçada ReplayGain etiketi yok — kazanç uygulanmıyor",
                color = p.fg2,
                fontSize = 11.sp,
                modifier = Modifier.padding(start = 4.dp, bottom = 6.dp),
            )
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    val p = VoidTheme.palette
    Text(
        title,
        color = p.fg2,
        fontSize = 11.sp,
        modifier = Modifier.fillMaxWidth().background(p.bg3)
            .padding(horizontal = 12.dp, vertical = 5.dp),
    )
}

/** Profile combo with Save / Delete / Set Default, as the desktop has. */
@Composable
private fun ProfileRow(names: List<String>, current: String) {
    val p = VoidTheme.palette
    var menu by remember { mutableStateOf(false) }
    var nameField by remember(current) { mutableStateOf(current) }
    val shape = rememberShape(16.dp)

    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            OutlinedTextField(
                value = nameField,
                onValueChange = { nameField = it },
                singleLine = true,
                placeholder = { Text("profil adı", fontSize = 12.sp) },
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 13.sp),
                shape = shape,
                modifier = Modifier.fillMaxWidth(),
                trailingIcon = {
                    // A caret, not a plus: this opens a list of profiles, and
                    // a plus said "this creates one".
                    IconButton({ menu = true }) {
                        Icon(Icons.Default.ArrowDropDown, "Profiller", tint = p.fg2)
                    }
                },
            )
            DropdownMenu(menu, { menu = false }) {
                // Always offered, so the list is never a dead end when every
                // profile is a saved one and you want a fresh name.
                DropdownMenuItem(
                    text = { Text("Yeni profil…") },
                    onClick = { nameField = ""; EqProfiles.startNew(); menu = false },
                )
                if (names.isNotEmpty()) HorizontalDivider(color = p.border)
                names.forEach { n ->
                    DropdownMenuItem(
                        text = { Text(n) },
                        onClick = { EqProfiles.load(n); nameField = n; menu = false },
                    )
                }
            }
        }
        Spacer(Modifier.width(6.dp))
        SmallButton("Save") { EqProfiles.save(nameField) }
        Spacer(Modifier.width(4.dp))
        SmallButton("Delete") { EqProfiles.delete(nameField) }
        Spacer(Modifier.width(4.dp))
        SmallButton("Set Default") { EqProfiles.setDefault(nameField) }
    }
}

/**
 * Response graph: one dashed curve per band in its own colour, the summed
 * curve over the top.
 *
 * Colours come from [EqPresetCodec.bandColorArgb], the same hue ramp the
 * desktop draws with and writes into exported presets, so a band is the same
 * colour here, on the desktop, and in the JSON.
 */
@Composable
private fun EqGraph(bands: List<EqBand>, enabled: Boolean, fs: Double, modifier: Modifier) {
    val p = VoidTheme.palette
    val freqs = remember(fs) { Headroom.graphFrequencies(200, fs) }
    val perBand = remember(bands, enabled) {
        if (!enabled) emptyList()
        else bands.map { Headroom.responseDb(listOf(it), fs, freqs) }
    }
    val total = remember(bands, enabled) {
        if (enabled) Headroom.responseDb(bands, fs, freqs) else DoubleArray(freqs.size)
    }

    // Where the finger is, or null when it is not on the graph. The desktop
    // reads the curve out under the cursor (eq.py's `_on_graph_hover`); a
    // touchscreen has no hover, so the readout lives for as long as the touch
    // does and follows it.
    var probeX by remember { mutableStateOf<Float?>(null) }
    val measurer = rememberTextMeasurer()

    // Held across frames rather than built inside the draw. A band drag
    // redraws this at the panel's frame rate, and the draw below allocated a
    // Path per band plus two dash effects every time -- a dozen throwaway
    // native-backed objects a frame for shapes whose *contents* change but
    // whose storage does not. The two paths are rewound and refilled, which is
    // what [org.voidpulse.viz.SpectrumVisualizer] does for the same reason.
    val bandPath = remember { Path() }
    val sumPath = remember { Path() }
    val bandDash = remember { PathEffect.dashPathEffect(floatArrayOf(6f, 6f)) }
    val probeDash = remember { PathEffect.dashPathEffect(floatArrayOf(3f, 3f)) }

    Canvas(
        modifier
            .background(p.bg2)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    probeX = down.position.x
                    do {
                        val event = awaitPointerEvent()
                        event.changes.firstOrNull()?.let { probeX = it.position.x }
                    } while (event.changes.any { it.pressed })
                    probeX = null
                }
            }
    ) {
        val maxDb = 10f
        fun yOf(db: Double) = (size.height / 2f - (db / maxDb * (size.height / 2f)))
            .toFloat().coerceIn(0f, size.height)

        val lo = log10(freqs.first())
        val hi = log10(freqs.last())
        fun xOf(f: Double) = ((log10(f) - lo) / (hi - lo) * size.width).toFloat()

        // dB grid
        for (db in listOf(-8, -4, 0, 4, 8)) {
            val y = yOf(db.toDouble())
            drawLine(
                if (db == 0) p.border2 else p.border,
                Offset(0f, y), Offset(size.width, y), strokeWidth = 1f,
            )
        }
        // decade grid
        for (f in listOf(50.0, 100.0, 200.0, 500.0, 1000.0, 2000.0, 5000.0, 10000.0)) {
            val x = xOf(f)
            drawLine(p.border, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1f)
        }

        perBand.forEachIndexed { i, curve ->
            bandPath.rewind()
            for (k in freqs.indices) {
                val x = xOf(freqs[k]); val y = yOf(curve[k])
                if (k == 0) bandPath.moveTo(x, y) else bandPath.lineTo(x, y)
            }
            drawPath(
                bandPath,
                color = Color(EqPresetCodec.bandColorArgb(i, bands.size)),
                style = Stroke(width = 2f, pathEffect = bandDash),
            )
        }

        sumPath.rewind()
        for (k in freqs.indices) {
            val x = xOf(freqs[k]); val y = yOf(total[k])
            if (k == 0) sumPath.moveTo(x, y) else sumPath.lineTo(x, y)
        }
        drawPath(sumPath, color = if (enabled) p.fg else p.fg2, style = Stroke(width = 3f))

        // ── readout under the finger ──────────────────────────────────────
        val px = probeX ?: return@Canvas
        val x = px.coerceIn(0f, size.width)
        // The nearest sample of the curve rather than an interpolation: the
        // grid is 200 points across three decades, which is finer than a pixel
        // at this width, so there is nothing to gain from the extra arithmetic.
        val k = ((x / size.width) * (freqs.size - 1))
            .roundToInt().coerceIn(0, freqs.size - 1)
        val f = freqs[k]
        val db = total[k]
        val y = yOf(db)

        drawLine(
            p.fg2.copy(alpha = 0.5f),
            Offset(x, 0f), Offset(x, size.height),
            strokeWidth = 1f,
            pathEffect = probeDash,
        )
        drawCircle(if (enabled) p.fg else p.fg2, radius = 5f, center = Offset(x, y))

        val label =
            (if (f >= 1000.0) "%.1fkHz".format(f / 1000.0) else "%.0fHz".format(f)) +
                "  %+.1fdB".format(db)
        val laid = measurer.measure(label, style = TextStyle(fontSize = 11.sp))
        val padX = 6f
        val padY = 3f
        val boxW = laid.size.width + padX * 2
        val boxH = laid.size.height + padY * 2
        // Kept inside the graph, and below the point unless that would run off
        // the bottom -- a readout clipped by its own edge is worse than none.
        val boxX = (x + 10f).coerceIn(0f, size.width - boxW)
        val boxY = (y + 10f).coerceIn(0f, size.height - boxH)
        drawRoundRect(
            color = p.bg.copy(alpha = 0.85f),
            topLeft = Offset(boxX, boxY),
            size = Size(boxW, boxH),
            cornerRadius = CornerRadius(3f, 3f),
        )
        drawText(laid, color = p.fg, topLeft = Offset(boxX + padX, boxY + padY))
    }
}

@Composable
private fun BandsHeader() {
    val p = VoidTheme.palette
    Row(
        Modifier.fillMaxWidth().background(p.bg3).padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        Text("Bands", color = p.fg2, fontSize = 11.sp)
    }
}

@Composable
private fun BandRow(index: Int, count: Int, band: EqBand) {
    val p = VoidTheme.palette
    val color = Color(EqPresetCodec.bandColorArgb(index, count))
    var typeMenu by remember { mutableStateOf(false) }
    val shape = rememberShape(14.dp)
    val gainDisabled = band.type == EqType.LOWPASS ||
        band.type == EqType.HIGHPASS || band.type == EqType.NOTCH

    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // The band's colour, matching its curve -- this is the only link
            // between a row and the bump it makes.
            Box(Modifier.size(10.dp).clip(rememberShape(5.dp)).background(color))
            Spacer(Modifier.width(8.dp))
            Box {
                Box(
                    Modifier.clip(shape).border(1.dp, p.border, shape)
                        .clickable { typeMenu = true }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(TYPE_LABELS[band.type] ?: "Peak", color = p.fg, fontSize = 11.sp)
                }
                DropdownMenu(typeMenu, { typeMenu = false }) {
                    TYPE_LABELS.forEach { (type, label) ->
                        DropdownMenuItem(
                            text = { Text(label) },
                            onClick = {
                                DspSettings.updateBand(index) { it.copy(type = type) }
                                typeMenu = false
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            IconButton({ DspSettings.removeBand(index) }, Modifier.size(26.dp)) {
                Icon(Icons.Default.Remove, "Bandı kaldır", tint = p.fg2,
                    modifier = Modifier.size(15.dp))
            }
        }
        // Frequency is logarithmic: a linear slider would give the bottom two
        // octaves about a millimetre of travel.
        LabeledSlider(
            "Frequency", log10(band.f0).toFloat(),
            log10(20.0).toFloat()..log10(22000.0).toFloat(),
            "%.0f Hz".format(band.f0),
        ) { v -> DspSettings.updateBand(index) { it.copy(f0 = Math.pow(10.0, v.toDouble())) } }
        if (!gainDisabled) {
            LabeledSlider(
                "Gain", band.gainDb.toFloat(), -10f..10f, "%+.1f dB".format(band.gainDb),
            ) { v -> DspSettings.updateBand(index) { it.copy(gainDb = v.toDouble()) } }
        }
        LabeledSlider("Q", band.q.toFloat(), 0.1f..10f, "%.2f".format(band.q)) { v ->
            DspSettings.updateBand(index) { it.copy(q = v.toDouble()) }
        }
        HorizontalDivider(color = p.border)
    }
}

@Composable
private fun ActionStrip(
    canAdd: Boolean,
    canRemove: Boolean,
    onImportJson: () -> Unit,
    onExportJson: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StripButton("+ Add Band", Icons.Default.Add, canAdd) { DspSettings.addBand() }
        Spacer(Modifier.width(6.dp))
        StripButton("− Remove", Icons.Default.Remove, canRemove) { DspSettings.removeLastBand() }
        Spacer(Modifier.width(6.dp))
        StripButton("Import JSON", Icons.Default.FileDownload, true, onImportJson)
        Spacer(Modifier.width(6.dp))
        StripButton("Export JSON", Icons.Default.FileUpload, true, onExportJson)
    }
}

@Composable
private fun RowScope.StripButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val p = VoidTheme.palette
    val shape = rememberShape(16.dp)
    Row(
        Modifier
            .weight(1f)
            .clip(shape)
            .background(p.bg3)
            .border(1.dp, p.border, shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 9.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = if (enabled) p.fg2 else p.border2,
            modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(5.dp))
        Text(label, color = if (enabled) p.fg else p.border2, fontSize = 11.sp)
    }
}

@Composable
private fun SmallButton(label: String, onClick: () -> Unit) {
    val p = VoidTheme.palette
    val shape = rememberShape(14.dp)
    Box(
        Modifier.clip(shape).background(p.bg3).border(1.dp, p.border, shape)
            .clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 7.dp),
    ) {
        Text(label, color = p.fg, fontSize = 11.sp)
    }
}

@Composable
private fun LabeledSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    display: String,
    onChange: (Float) -> Unit,
) {
    val p = VoidTheme.palette
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(78.dp), color = p.fg2, fontSize = 11.sp)
        // Thinner than the settings panel's: this screen stacks a slider per
        // EQ band plus the output rows, and at the settings weight the ink
        // swamps the numbers beside it.
        VoidSlider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            modifier = Modifier.weight(1f),
            trackHeight = 3.dp,
            thumbWidth = 5.dp,
            thumbHeight = 14.dp,
        )
        Text(display, Modifier.width(76.dp), color = p.fg,
            fontSize = 11.sp, textAlign = TextAlign.End)
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), color = VoidTheme.palette.fg, fontSize = 13.sp)
        VoidSwitch(checked = checked, onCheckedChange = onChange)
    }
}
