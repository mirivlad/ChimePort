package top.mirv.chimeport

import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow

@Composable
internal fun UpdateCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var auto by remember { mutableStateOf(AppUpdates.automatic(context)) }
    var release by remember { mutableStateOf(AppUpdates.cached(context)) }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var notes by remember { mutableStateOf(false) }
    val transfer = remember { MutableStateFlow<Pair<Long, Long>?>(null) }
    val progress by transfer.collectAsState()
    DisposableEffect(context) {
        val prefs = AppUpdates.prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "code" || key == "version" || key == "notes") {
                if (!busy) release = AppUpdates.cached(context)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun check() {
        busy = true
        status = "Проверяем обновления…"
        scope.launch {
            try {
                release = AppUpdates.check(context)
                status = if (release == null) "Установлена последняя версия." else "Доступно обновление."
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { status = "Не удалось проверить обновления: ${e.message ?: "ошибка сети"}" }
            finally { busy = false }
        }
    }

    fun downloadAndInstall() {
        val update = release ?: return
        if (busy) return
        busy = true
        status = "Скачиваем и проверяем APK…"
        scope.launch {
            try {
                // Re-download after each new explicit request, unless returning from permission settings.
                val file = AppUpdates.download(context, update) { done, total -> transfer.value = done to total }
                status = "APK проверен. Подтвердите установку в Android."
                AppUpdates.install(context, file)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { status = "Не удалось установить: ${e.message ?: "ошибка"}" }
            finally { transfer.value = null; busy = false }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (context.packageManager.canRequestPackageInstalls()) downloadAndInstall()
        else status = "Установка из ChimePort не разрешена. Можно повторить позже."
    }
    ElevatedCard(shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Обновление приложения", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text("Установленная версия: ${AppUpdates.version(context)}")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Автоматическая проверка")
                    Text("Раз в сутки через GitHub. Без передачи данных аккаунтов.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = auto, onCheckedChange = { auto = it; AppUpdates.configure(context, it) })
            }
            OutlinedButton(onClick = { check() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text("Проверить обновления")
            }
            if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodySmall)
            release?.let { update ->
                HorizontalDivider()
                Text("Доступна версия ${update.version}", fontWeight = FontWeight.Bold)
                TextButton(onClick = { notes = true }) { Text("Список изменений") }
                Button(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                    if (!context.packageManager.canRequestPackageInstalls()) {
                        try {
                            permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
                        } catch (_: Exception) { status = "Разрешите установку из ChimePort в настройках Android." }
                    } else downloadAndInstall()
                }) { Text("Скачать и установить") }
            }
            if (busy) {
                val value = progress
                if (value != null && value.second > 0) {
                    LinearProgressIndicator(progress = { (value.first.toFloat()/value.second).coerceIn(0f,1f) },
                        modifier = Modifier.fillMaxWidth())
                    Text("${value.first / 1024} / ${value.second / 1024} КБ", style = MaterialTheme.typography.bodySmall)
                } else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
    }
    if (notes) AlertDialog(onDismissRequest = { notes = false },
        title = { Text("Что нового в ${release?.version.orEmpty()}") },
        text = {
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                Text(release?.notes?.ifBlank { "Описание изменений отсутствует." }.orEmpty())
            }
        },
        confirmButton = { TextButton(onClick = { notes = false }) { Text("Закрыть") } })
}

