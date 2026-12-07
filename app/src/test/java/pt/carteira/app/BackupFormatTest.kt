package pt.carteira.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Validação das cópias de segurança (ficheiro SQLite da base de dados). */
class BackupFormatTest {
    private fun header(userVersion: Int, magic: String = "SQLite format 3\u0000"): ByteArray {
        val bytes = ByteArray(100)
        magic.toByteArray(Charsets.US_ASCII).copyInto(bytes)
        bytes[60] = (userVersion ushr 24).toByte()
        bytes[61] = (userVersion ushr 16).toByte()
        bytes[62] = (userVersion ushr 8).toByte()
        bytes[63] = userVersion.toByte()
        return bytes
    }

    @Test
    fun `lê a versão do cabeçalho SQLite`() {
        assertEquals(17, sqliteUserVersion(header(17)))
        assertEquals(258, sqliteUserVersion(header(258)))
        assertNull(sqliteUserVersion(header(17, "SQLite format 2\u0000")))
        assertNull(sqliteUserVersion(ByteArray(50)))
        assertNull(sqliteUserVersion("Data;Descrição;Valor\n".toByteArray()))
    }

    @Test
    fun `aceita cópias desta versão e de versões antigas`() {
        assertNull(backupProblem(header(17), 4096, 17))
        assertNull(backupProblem(header(9), 4096, 17))
    }

    @Test
    fun `recusa outros ficheiros, versões mais recentes e ficheiros enormes`() {
        assertTrue(backupProblem(ByteArray(100), 4096, 17)!!.contains("não é uma cópia"))
        assertTrue(backupProblem(header(0), 4096, 17)!!.contains("não é uma cópia"))
        assertTrue(backupProblem(header(18), 4096, 17)!!.contains("mais recente"))
        assertTrue(backupProblem(header(17), BACKUP_MAX_BYTES + 1, 17)!!.contains("grande"))
    }

    @Test
    fun `nome do ficheiro com a data`() {
        val name = backupFileName(System.currentTimeMillis())
        assertTrue(Regex("carteira-copia-\\d{4}-\\d{2}-\\d{2}\\.db").matches(name))
    }

    @Test
    fun `cópias semanais, ficam as 8 mais recentes e os outros ficheiros não se tocam`() {
        assertTrue(Regex("carteira-semanal-\\d{4}-\\d{2}-\\d{2}\\.db").matches(weeklyBackupFileName(System.currentTimeMillis())))
        val weekly = (1..10).map { "carteira-semanal-2026-%02d-07.db".format(it) }
        val others = listOf("carteira-copia-2026-01-01.db", "notas.txt", "carteira-semanal-2026-01-07 (1).db")
        val delete = weeklyBackupsToDelete((others + weekly).shuffled())
        assertEquals(listOf("carteira-semanal-2026-02-07.db", "carteira-semanal-2026-01-07.db"), delete)
        assertEquals(emptyList<String>(), weeklyBackupsToDelete(weekly.take(8)))
    }
}
