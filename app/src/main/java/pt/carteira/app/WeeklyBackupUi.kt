package pt.carteira.app

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** Definições da cópia e do resumo semanais (WeeklyBackup.kt). Tudo fica guardado logo que se muda. */
@Composable internal fun WeeklyBackupDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(WeeklyBackup.enabled(context)) }
    var email by remember { mutableStateOf(WeeklyBackup.email(context)) }
    var folder by remember { mutableStateOf(WeeklyBackup.folder(context)) }
    var refresh by remember { mutableIntStateOf(0) }
    var canNotify by remember { mutableStateOf(WeeklyBackup.canNotify(context)) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val lastBackup = remember(refresh) { WeeklyBackup.lastBackup(context) }
    val lastError = remember(refresh) { WeeklyBackup.lastError(context) }
    val lastSummary = remember(refresh) { WeeklyBackup.lastSummary(context) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { canNotify = WeeklyBackup.canNotify(context) }
    fun askNotifications() { if (!canNotify && Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS) }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try { WeeklyBackup.setFolder(context, uri); folder = uri; refresh++ }
            catch (e: Exception) { message = "Não foi possível usar esta pasta. Escolhe outra (por exemplo, Documentos/Carteira)." }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text("Cópia e resumo semanais", color = Ink, fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Todas as segundas-feiras, por volta das 8:00, a Carteira guarda uma cópia de todos os dados na pasta " +
                    "escolhida (ficam as últimas $WEEKLY_BACKUPS_KEPT) e mostra uma notificação. Ao tocar nela, abre-se o e-mail " +
                    "com o resumo pronto: orçamentos, saldo dos fundos e movimentos desde o último resumo. Só tens de carregar em Enviar.",
                    color = Muted, style = MaterialTheme.typography.bodySmall)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Ativar", color = Ink, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    Switch(checked = enabled, onCheckedChange = {
                        enabled = it
                        WeeklyBackup.setEnabled(context, it)
                        if (it) askNotifications()
                    })
                }
                OutlinedTextField(email, { email = it; WeeklyBackup.setEmail(context, it) }, label = { Text("Enviar o resumo para (e-mail)") },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email), modifier = Modifier.fillMaxWidth())
                Text("Pasta das cópias: " + (folder?.let { WeeklyBackup.folderLabel(it) } ?: "nenhuma (só o resumo)"), color = Ink)
                OutlinedButton(onClick = { folderPicker.launch(folder) }, enabled = !busy) { Text(if (folder == null) "Escolher pasta" else "Mudar pasta", color = Green) }
                Text("Dica: escolhe uma pasta que vá para outro sítio (por exemplo, sincronizada com o Google Drive). Uma pasta só " +
                    "no telemóvel não ajuda se o telemóvel se perder.", color = Muted, style = MaterialTheme.typography.bodySmall)
                if (enabled && !canNotify) {
                    Text("As notificações da Carteira estão desligadas: sem elas não recebes o lembrete do resumo.", color = Coral)
                    if (Build.VERSION.SDK_INT >= 33) OutlinedButton(onClick = { askNotifications() }) { Text("Permitir notificações", color = Green) }
                }
                HorizontalDivider()
                if (enabled) Text("Próxima: ${WeeklyBackup.describe(WeeklyBackup.nextRun())}", color = Muted, style = MaterialTheme.typography.bodySmall)
                Text("Última cópia semanal: " + (lastBackup?.let { WeeklyBackup.describe(it) } ?: "ainda nenhuma"), color = Muted, style = MaterialTheme.typography.bodySmall)
                lastError?.let { Text(it, color = Coral, style = MaterialTheme.typography.bodySmall) }
                Text("Último resumo: " + (lastSummary?.let { WeeklyBackup.describe(it) } ?: "ainda nenhum"), color = Muted, style = MaterialTheme.typography.bodySmall)
                message?.let { Text(it, color = Ink) }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Green)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = {
                        busy = true; message = null
                        scope.launch {
                            message = runCatching { WeeklyBackup.openSummaryEmail(context) }.getOrElse { it.message ?: "Não foi possível preparar o resumo." }
                            busy = false; refresh++
                        }
                    }, enabled = !busy) { Text("Enviar resumo agora", color = Green) }
                    if (folder != null) OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = {
                        busy = true; message = null
                        scope.launch {
                            message = WeeklyBackup.backupNow(context)
                            busy = false; refresh++
                        }
                    }, enabled = !busy) { Text("Guardar cópia agora", color = Green) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose, enabled = !busy) { Text("Fechar", color = Green) } }
    )
}
