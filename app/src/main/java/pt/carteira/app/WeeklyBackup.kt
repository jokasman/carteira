package pt.carteira.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Cópia e resumo semanais (sem servidor; iguais nas duas versões). Todas as segundas-feiras por volta das 8:00
 * (WorkManager: o Android pode atrasar um pouco), a app guarda uma cópia de segurança na pasta escolhida pela pessoa
 * (ficam as últimas WEEKLY_BACKUPS_KEPT) e mostra uma notificação. Tocar na notificação abre a aplicação de e-mail com
 * o resumo (WeeklySummary.kt) já escrito; a pessoa só carrega em Enviar. As definições ficam em carteira_prefs.
 */
internal object WeeklyBackup {
    private const val WORK = "copia_resumo_semanal"
    private const val CHANNEL = "resumo_semanal"
    private const val NOTIFICATION_ID = 7001
    const val ACTION_SUMMARY = "pt.carteira.app.RESUMO_SEMANAL"
    private const val ENABLED = "weekly_enabled"
    private const val EMAIL = "weekly_email"
    private const val FOLDER = "weekly_folder"
    private const val LAST_BACKUP = "weekly_last_backup"
    private const val LAST_ERROR = "weekly_last_backup_error"
    private const val STATE = "weekly_summary_state"

    /** A notificação foi tocada: o CarteiraApp abre o e-mail. */
    val openRequest = MutableStateFlow(false)

    private fun prefs(context: Context) = context.getSharedPreferences("carteira_prefs", Context.MODE_PRIVATE)
    private fun dateTime(millis: Long) = SimpleDateFormat("dd/MM/yyyy 'às' HH:mm", Locale("pt", "PT")).format(Date(millis))

    fun enabled(context: Context) = prefs(context).getBoolean(ENABLED, false)
    fun email(context: Context) = prefs(context).getString(EMAIL, null).orEmpty()
    fun folder(context: Context) = prefs(context).getString(FOLDER, null)?.let(Uri::parse)
    fun lastBackup(context: Context) = prefs(context).getLong(LAST_BACKUP, 0L).takeIf { it > 0 }
    fun lastError(context: Context) = prefs(context).getString(LAST_ERROR, null)
    fun lastSummary(context: Context) = SummaryState.fromJson(prefs(context).getString(STATE, null))?.sentAt
    fun nextRun() = nextWeeklyRun(System.currentTimeMillis())
    fun describe(millis: Long) = dateTime(millis)

    fun setEmail(context: Context, value: String) = prefs(context).edit().putString(EMAIL, value.trim()).apply()

    fun setEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(ENABLED, value).apply()
        schedule(context, replace = true)
    }

    /** Pasta escolhida com ACTION_OPEN_DOCUMENT_TREE; a autorização fica guardada para as cópias seguintes. */
    fun setFolder(context: Context, tree: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val resolver = context.contentResolver
        resolver.takePersistableUriPermission(tree, flags)
        folder(context)?.takeIf { it != tree }?.let { old -> runCatching { resolver.releasePersistableUriPermission(old, flags) } }
        prefs(context).edit().putString(FOLDER, tree.toString()).remove(LAST_ERROR).apply()
    }

    /** Nome legível da pasta (ex.: "Documents/Carteira"). */
    fun folderLabel(tree: Uri): String = runCatching { DocumentsContract.getTreeDocumentId(tree).substringAfter(':').ifBlank { "Armazenamento interno" } }
        .getOrDefault(tree.lastPathSegment.orEmpty())

    /** Marca a próxima execução (segunda-feira às 8:00). replace=false mantém a que já estiver marcada. */
    fun schedule(context: Context, replace: Boolean) {
        val work = WorkManager.getInstance(context)
        if (!enabled(context)) { work.cancelUniqueWork(WORK); return }
        work.enqueueUniqueWork(WORK, if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, request())
    }

    private fun request() = OneTimeWorkRequestBuilder<WeeklyWorker>()
        .setInitialDelay((nextRun() - System.currentTimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS).build()

    /** Chamado pela própria tarefa: a seguinte só fica à espera depois de esta acabar. */
    fun scheduleFollowing(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request())
    }

    /** Guarda a cópia semanal na pasta escolhida e apaga as antigas. Devolve o texto para a pessoa, ou null sem pasta. */
    suspend fun backupNow(context: Context): String? = withContext(Dispatchers.IO) {
        val tree = folder(context) ?: return@withContext null
        val now = System.currentTimeMillis()
        try {
            val resolver = context.contentResolver
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val cursor = resolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
                ?: error("a pasta não está disponível")
            val files = mutableListOf<Pair<String, Uri>>()
            cursor.use { c -> while (c.moveToNext()) files.add(c.getString(1).orEmpty() to DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))) }
            val name = weeklyBackupFileName(now)
            // No mesmo dia, a cópia nova substitui a desse dia.
            val target = files.firstOrNull { it.first == name }?.second
                ?: DocumentsContract.createDocument(resolver, parent, "application/octet-stream", name)
                ?: error("não foi possível criar o ficheiro")
            var attempt = 0
            while (true) {
                try { Backup.export(context, target); break } catch (e: IllegalStateException) {
                    if (++attempt >= 3) throw e
                    delay(3000) // base de dados ocupada: tenta de novo
                }
            }
            weeklyBackupsToDelete(files.map { it.first } + name).forEach { old ->
                files.filter { it.first == old }.forEach { runCatching { DocumentsContract.deleteDocument(resolver, it.second) } }
            }
            prefs(context).edit().putLong(LAST_BACKUP, now).remove(LAST_ERROR).apply()
            "Cópia de segurança guardada em ${folderLabel(tree)}/$name."
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = "A cópia de segurança semanal falhou (${e.message ?: "erro desconhecido"}). Abre a Carteira e escolhe outra vez a pasta."
            prefs(context).edit().putString(LAST_ERROR, message).apply()
            message
        }
    }

    fun canNotify(context: Context) = Build.VERSION.SDK_INT < 33 ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun notifySummary(context: Context, backupMessage: String?) {
        if (!canNotify(context)) return
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Resumo semanal", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "Lembrete de segunda-feira para enviar o resumo por e-mail."
        })
        val open = Intent(context, MainActivity::class.java).setAction(ACTION_SUMMARY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pending = PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text = "Toca para enviar o resumo da semana por e-mail." + (backupMessage?.let { "\n$it" } ?: "")
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle("Resumo semanal da Carteira")
            .setContentText(text.substringBefore('\n'))
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        manager.notify(NOTIFICATION_ID, notification)
    }

    private suspend fun summary(context: Context): WeeklySummary {
        val dao = FinanceDb.get(context).dao()
        val notes = buildList {
            if (folder(context) != null) {
                val error = lastError(context)
                val last = lastBackup(context)
                when {
                    error != null -> add(error)
                    last != null -> add("Última cópia de segurança semanal: ${dateTime(last)}.")
                }
            }
        }
        return buildWeeklySummary(
            System.currentTimeMillis(), SummaryState.fromJson(prefs(context).getString(STATE, null)),
            dao.allBudgets(), dao.allBudgetPeriods(), dao.allBudgetClosures(), dao.allTransactions(),
            dao.allFundGroups(), dao.allFunds(), dao.allFundOperations(), notes
        )
    }

    /**
     * Abre a aplicação de e-mail com o resumo escrito. Conta como enviado a partir daqui (o próximo resumo começa
     * agora): a app não consegue saber se a pessoa carregou em Enviar. Devolve uma mensagem de erro, ou null.
     */
    suspend fun openSummaryEmail(context: Context): String? {
        val summary = withContext(Dispatchers.IO) { summary(context) }
        val address = email(context)
        val send = Intent(Intent.ACTION_SEND).apply {
            if (address.isNotBlank()) putExtra(Intent.EXTRA_EMAIL, arrayOf(address))
            putExtra(Intent.EXTRA_SUBJECT, summary.subject)
            putExtra(Intent.EXTRA_TEXT, summary.body)
            // Só aplicações de e-mail (as que abrem links mailto:).
            selector = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"))
            if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(send)
        } catch (e: ActivityNotFoundException) {
            return "Não foi encontrada nenhuma aplicação de e-mail neste telemóvel."
        }
        prefs(context).edit().putString(STATE, summary.next.toJson()).apply()
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        return null
    }
}

/** Tarefa de segunda-feira: marca já a seguinte, guarda a cópia e mostra a notificação. Nunca falha (senão a cadeia parava). */
class WeeklyWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val context = applicationContext
        if (!WeeklyBackup.enabled(context)) return Result.success()
        runCatching { WeeklyBackup.scheduleFollowing(context) }
        val message = runCatching { WeeklyBackup.backupNow(context) }.getOrNull()
        runCatching { WeeklyBackup.notifySummary(context, message) }
        return Result.success()
    }
}
