package com.duoopen.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.duoopen.overlay.FoldOverlayService
import com.duoopen.settings.DuoSettings
import com.duoopen.shell.HelperLink
import com.duoopen.shell.LogAngles
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

private const val GRANT = "adb shell pm grant sk.freerado.foldduo android.permission.READ_LOGS"
private const val COVER = "~/Downloads/platform-tools/adb shell 'unzip -p $(pm path sk.freerado.foldduo | head -1 | cut -d: -f2) assets/cover.sh > /data/local/tmp/foldduo.sh && sh /data/local/tmp/foldduo.sh start'"
private const val COVER_OFF = "~/Downloads/platform-tools/adb shell sh /data/local/tmp/foldduo.sh stop"
private val Panel = Color.White.copy(alpha = 0.10f)
private val Muted = Color.White.copy(alpha = 0.72f)

private data class Status(val service: Boolean, val permitted: Boolean, val active: Boolean, val proven: Boolean, val helper: Boolean, val inStep: Boolean)

private fun status(context: Context): Status {
    val s = FoldOverlayService.instance
    return Status(s != null, LogAngles.permitted(context), s?.angleFeedActive == true, s?.angleFeedProven == true, HelperLink.running, HelperLink.inStep)
}

@Composable
fun FoldDuoScreen() {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val config by DuoSettings.config.collectAsState()
    var st by remember { mutableStateOf(status(context)) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        // Only while this screen is in front: ask the helper whether it is there.
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var n = 0
            while (true) {
                if (n++ % 6 == 0) HelperLink.send()
                st = status(context)
                delay(500)
            }
        }
    }

    MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF9FC4FF), onPrimary = Color(0xFF0B1B33))) {
        Box(
            Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF101A2C), Color(0xFF07090F)))),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                Modifier.verticalScroll(rememberScrollState()).safeDrawingPadding().widthIn(max = 620.dp).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text("Fold Duo", style = MaterialTheme.typography.headlineLarge, color = Color.White)

                Card("1. Efekt nad všetkými apkami", if (st.service) "Zapnuté" else "Vypnuté") {
                    if (st.service) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = { FoldOverlayService.instance?.playDemo() }) { Text("Vyskúšať") }
                            TextButton(onClick = { openAccessibility(context) }) { Text("Nastavenia") }
                        }
                    } else {
                        Body("Zapni „Fold Duo“ v Dostupnosti. Ak je prepínač sivý, ťukni naň, potom otvor Info o apke → ⋮ → Povoliť obmedzené nastavenia.")
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = { openAccessibility(context) }) { Text("Dostupnosť") }
                            OutlinedButton(onClick = { openAppInfo(context) }) { Text("Info o apke") }
                        }
                    }
                }

                Card(
                    "2. Plynulý režim cez adb",
                    when {
                        !st.permitted -> "Chýba povolenie"
                        !st.service -> "Najprv zapni krok 1"
                        st.proven -> "Funguje, animácia ide s rukou"
                        st.active -> "Čaká na prvý pohyb pántu"
                        else -> "Vypnuté"
                    },
                ) {
                    if (!st.permitted) {
                        Body("Bez neho animácia beží na čas a nesleduje ruku. Raz pripoj telefón k Macu a spusti:")
                        Text(GRANT, color = Color.White, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = { clipboard.setText(AnnotatedString(GRANT)) }) { Text("Kopírovať príkaz") }
                    } else if (st.service && !st.proven) {
                        Body("Keď sa Android spýta na prístup k záznamom, povoľ ho. Potom telefón zavri a otvor. Po reštarte telefónu treba apku raz otvoriť a povoliť to znova.")
                        OutlinedButton(onClick = { FoldOverlayService.instance?.startAngleFeed(restart = true) }) { Text("Skúsiť znova") }
                    }
                }

                Card(
                    "3. Skoršie prepnutie displejov",
                    when {
                        !st.proven -> "Najprv musí fungovať krok 2"
                        !st.helper -> "Pomocník nebeží"
                        !st.inStep -> "Pomocník preberá nové uhly"
                        else -> "Funguje"
                    },
                ) {
                    AngleSetting(
                        "Vonkajší displej pri zatváraní", "až po zavretí", config.coverOnAngle, 40..120, 80,
                        "Viac stupňov = rozsvieti sa skôr",
                    ) { v -> DuoSettings.update { it.copy(coverOnAngle = v) } }
                    AngleSetting(
                        "Vnútorný displej pri otváraní", "ako Samsung, asi 85°", config.innerOnAngle, 30..80, 60,
                        "Menej stupňov = rozsvieti sa skôr",
                    ) { v -> DuoSettings.update { it.copy(innerOnAngle = v) } }
                    if (st.proven && !st.helper) {
                        Body("Uhly začnú platiť, keď pomocník beží. Pripoj telefón k Macu so zapnutým ladením cez USB a spusti príkaz. Stačí raz, znova až po reštarte telefónu.")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onClick = { clipboard.setText(AnnotatedString(COVER)) }) { Text("Kopírovať príkaz") }
                        TextButton(onClick = { clipboard.setText(AnnotatedString(COVER_OFF)) }) { Text("Kopírovať vypnutie") }
                    }
                }

                Card("Vzhľad", null) {
                    Tune("Sila", config.intensity, 0.5f..3f) { v -> DuoSettings.update { it.copy(intensity = v) } }
                    Tune("Rozmazanie", config.blurSpread, 0.02f..0.3f) { v -> DuoSettings.update { it.copy(blurSpread = v) } }
                    Tune("Stmavenie", config.darkening, 0f..0.04f) { v -> DuoSettings.update { it.copy(darkening = v) } }
                    Body("Obraz počas pohybu")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((live, label) in listOf(true to "Živý", false to "Zmrazený")) {
                            FilterChip(
                                selected = config.liveThrough == live,
                                onClick = { DuoSettings.update { it.copy(liveThrough = live) } },
                                label = { Text(label) },
                            )
                        }
                    }
                    Body("Ktorá polovica sa hýbe")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((side, label) in listOf(-1 to "Ľavá", 1 to "Pravá", 0 to "Obe")) {
                            FilterChip(
                                selected = config.movingSide == side,
                                onClick = { DuoSettings.update { it.copy(movingSide = side) } },
                                label = { Text(label) },
                            )
                        }
                    }
                    Row {
                        TextButton(onClick = DuoSettings::resetTuning) { Text("Pôvodný vzhľad") }
                        TextButton(onClick = {
                            clipboard.setText(AnnotatedString(FoldOverlayService.instance?.hingeReport() ?: "Služba nebeží"))
                            Toast.makeText(context, "Správa skopírovaná", Toast.LENGTH_SHORT).show()
                        }) { Text("Kopírovať diagnostiku") }
                    }
                }
                Body("Snímka obrazovky ostáva len v pamäti počas animácie. Apka nemá prístup na internet.")
            }
        }
    }
}

@Composable
private fun Card(title: String, state: String?, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(24.dp)).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = Color.White)
        if (state != null) Text(state, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
        content()
    }
}

@Composable
private fun Body(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = Muted)

@Composable
private fun Tune(label: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    Column {
        Body(label)
        Slider(value = value, onValueChange = onChange, valueRange = range)
    }
}

private fun open(context: Context, intent: Intent) {
    if (runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isFailure) {
        Toast.makeText(context, "Nastavenia sa nepodarilo otvoriť", Toast.LENGTH_SHORT).show()
    }
}

private fun openAccessibility(context: Context) = open(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))

private fun openAppInfo(context: Context) =
    open(context, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))

/** One switch-over angle: on/off, and a slider in the 10° steps Samsung's sensors report. Sent once let go. */
@Composable
private fun AngleSetting(
    label: String, offLabel: String, value: Int, range: IntRange, default: Int, hint: String, onChange: (Int) -> Unit,
) {
    val on = value > 0
    Column {
        Text("$label: ${if (on) "$value°" else offLabel}", style = MaterialTheme.typography.bodyMedium, color = Color.White)
        FilterChip(
            selected = on,
            onClick = { onChange(if (on) 0 else default); HelperLink.send() },
            label = { Text(if (on) "Skôr" else "Pôvodné správanie") },
        )
        if (on) {
            Slider(
                value = value.toFloat(),
                onValueChange = { onChange((it / 10f).roundToInt() * 10) },
                onValueChangeFinished = { HelperLink.send() },
                valueRange = range.first.toFloat()..range.last.toFloat(),
                steps = (range.last - range.first) / 10 - 1,
            )
            Body(hint)
        }
    }
}
