package pt.carteira.app

// Validação de uma cópia de segurança (o ficheiro da base de dados SQLite da app). Sem Android, para poder ser testada.

internal const val BACKUP_MAX_BYTES = 200L * 1024 * 1024

private val SQLITE_MAGIC = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

/** Versão guardada no cabeçalho SQLite (user_version, que a Room usa como versão da base de dados), ou null se não for SQLite. */
internal fun sqliteUserVersion(header: ByteArray): Int? {
    if (header.size < 100 || !header.copyOfRange(0, 16).contentEquals(SQLITE_MAGIC)) return null
    return ((header[60].toInt() and 0xff) shl 24) or ((header[61].toInt() and 0xff) shl 16) or
        ((header[62].toInt() and 0xff) shl 8) or (header[63].toInt() and 0xff)
}

/** O que impede restaurar a cópia nesta versão da app, ou null se puder ser restaurada (versões antigas são migradas). */
internal fun backupProblem(header: ByteArray, size: Long, currentDbVersion: Int): String? {
    if (size > BACKUP_MAX_BYTES) return "O ficheiro é demasiado grande para ser uma cópia da Carteira."
    val version = sqliteUserVersion(header)
    if (version == null || version < 1) return "Este ficheiro não é uma cópia de segurança da Carteira."
    if (version > currentDbVersion) return "Esta cópia foi feita numa versão mais recente da Carteira. Atualiza a app antes de a restaurar."
    return null
}

internal fun backupFileName(millis: Long) = "carteira-copia-" + bankDayKey(millis) + ".db"
