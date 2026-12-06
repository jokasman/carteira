package pt.carteira.app

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import java.io.File

/** Cópia escolhida para restaurar, já copiada para a pasta da app e verificada; ainda não substituiu nada. */
internal data class BackupCandidate(val file: File, val accounts: Int, val transactions: Int)

/**
 * Cópia de segurança de todos os dados (o ficheiro da base de dados). Serve para reinstalar a app ou mudar de
 * telemóvel sem perder nada. Não leva as preferências: a ligação ao banco (chave no Keystore, sessões, ID da aplicação
 * Enable Banking) fica no telemóvel e, num telemóvel novo, faz-se outra vez.
 */
internal object Backup {
    fun export(context: Context, uri: Uri) {
        val db = FinanceDb.get(context)
        // Passa para o ficheiro principal o que ainda está no registo WAL (TRUNCATE esvazia o registo).
        db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { c ->
            if (c.moveToFirst() && c.getInt(0) != 0) error("A base de dados está ocupada. Tenta novamente.")
        }
        val source = context.getDatabasePath(FinanceDb.NAME)
        val out = context.contentResolver.openOutputStream(uri, "wt") ?: error("Não foi possível escrever o ficheiro.")
        out.use { o -> source.inputStream().use { it.copyTo(o) } }
    }

    private fun tempFile(context: Context) = File(context.getDatabasePath(FinanceDb.NAME).parentFile, "restauro.db")

    private fun delete(file: File) = listOf("", "-wal", "-shm", "-journal").forEach { File(file.path + it).delete() }

    fun prepareRestore(context: Context, uri: Uri): BackupCandidate {
        val temp = tempFile(context)
        delete(temp)
        temp.parentFile?.mkdirs()
        try {
            val input = context.contentResolver.openInputStream(uri) ?: error("Não foi possível abrir o ficheiro.")
            input.use { i ->
                temp.outputStream().use { o ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = i.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > BACKUP_MAX_BYTES) error("O ficheiro é demasiado grande para ser uma cópia da Carteira.")
                        o.write(buffer, 0, n)
                    }
                }
            }
            val header = ByteArray(100)
            val read = temp.inputStream().use { s -> var off = 0; while (off < 100) { val n = s.read(header, off, 100 - off); if (n < 0) break; off += n }; off }
            backupProblem(if (read == 100) header else ByteArray(0), temp.length(), FinanceDb.VERSION)?.let { error(it) }
            val db = try {
                SQLiteDatabase.openDatabase(temp.path, null, SQLiteDatabase.OPEN_READWRITE)
            } catch (e: android.database.sqlite.SQLiteException) {
                error("Este ficheiro não é uma cópia de segurança da Carteira, ou está danificado.")
            }
            val counts = try { db.use { d ->
                val tables = d.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'", null).use { c ->
                    buildSet { while (c.moveToNext()) add(c.getString(0)) }
                }
                if (!tables.containsAll(listOf("accounts", "transactions", "budgets"))) error("Este ficheiro não é uma cópia de segurança da Carteira.")
                fun count(table: String) = d.rawQuery("SELECT COUNT(*) FROM $table", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
                count("accounts") to count("transactions")
            } } catch (e: android.database.sqlite.SQLiteException) {
                error("Este ficheiro não é uma cópia de segurança da Carteira, ou está danificado.")
            }
            return BackupCandidate(temp, counts.first, counts.second)
        } catch (e: Exception) {
            delete(temp)
            throw e
        }
    }

    fun discard(candidate: BackupCandidate) = delete(candidate.file)

    /**
     * Substitui a base de dados pela cópia. Os dados atuais ficam de lado até a cópia estar no lugar e voltam se algo
     * falhar. Depois disto a app tem de reiniciar (restart), com ou sem erro: a base de dados aberta foi fechada.
     */
    fun restore(context: Context, candidate: BackupCandidate) {
        val target = context.getDatabasePath(FinanceDb.NAME)
        val previous = File(target.parentFile, "antes-do-restauro.db")
        delete(previous)
        runCatching { FinanceDb.get(context).openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").close() }
        FinanceDb.closeInstance()
        if (target.exists() && !target.renameTo(previous)) error("Não foi possível substituir os dados. Nada foi alterado.")
        listOf("-wal", "-shm", "-journal").forEach { File(target.path + it).delete() }
        try {
            if (!candidate.file.renameTo(target)) candidate.file.copyTo(target, overwrite = true)
        } catch (e: Exception) {
            target.delete()
            previous.renameTo(target)
            throw IllegalStateException("Não foi possível restaurar a cópia. Os dados anteriores foram mantidos.", e)
        }
        delete(candidate.file)
        delete(previous)
    }

    /** Reabre a app do zero, para que todos os ecrãs leiam a base de dados restaurada. */
    fun restart(context: Context) {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        if (intent != null) context.startActivity(intent)
        Runtime.getRuntime().exit(0)
    }
}
