package pt.carteira.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/** Importação de extratos CSV (Millennium e formatos parecidos): colunas, codificações, valores e sinais. */
class BankCsvImportTest {
    private val millennium = """
        Movimentos da conta 0000000000
        Data lançamento;Data valor;Descrição;Montante;Tipo;Saldo
        02-11-2026;02-11-2026;COMPRA 1234 CONTINENTE LISBOA;-42,50;Débito;1.957,50
        03-11-2026;03-11-2026;TRF DE ANA;1.000,00;Crédito;2.957,50
        04-11-2026;04-11-2026;'PAGAMENTO; SERVIÇOS ''ÁGUA''';12,30;Débito;2.945,20
        data inválida;;X;1,00;;
        05-11-2026;05-11-2026;ZERO;0,00;;
    """.trimIndent().replace('\'', '"') // aspas do CSV escritas como ' (""" fecharia a string)

    private fun day(millis: Long): Triple<Int, Int, Int> {
        val c = Calendar.getInstance().apply { timeInMillis = millis }
        assertEquals("movimentos ao meio-dia", 12, c.get(Calendar.HOUR_OF_DAY))
        return Triple(c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))
    }

    @Test
    fun `extrato do Millennium com cabeçalho depois de linhas de introdução`() {
        val parsed = parseMillenniumCsv(millennium.toByteArray(Charsets.UTF_8))
        assertEquals(3, parsed.movements.size)
        assertEquals(2, parsed.skippedRows)
        assertEquals(2, parsed.expenses)
        assertEquals(1, parsed.income)

        val (compra, transferencia, servicos) = parsed.movements
        assertEquals(Triple(2026, 11, 2), day(compra.date))
        assertEquals("COMPRA 1234 CONTINENTE LISBOA", compra.description)
        assertEquals(-42.5, compra.signedAmount, 0.0)
        assertEquals(1957.5, compra.balance!!, 0.0)
        assertEquals(1000.0, transferencia.signedAmount, 0.0)
        // O tipo "Débito" manda no sinal, mesmo com o montante positivo.
        assertEquals(-12.3, servicos.signedAmount, 0.0)
        assertEquals("PAGAMENTO; SERVIÇOS \"ÁGUA\"", servicos.description)
    }

    @Test
    fun `aceita UTF-8 com BOM, UTF-16 e Windows-1252`() {
        val expected = parseMillenniumCsv(millennium.toByteArray(Charsets.UTF_8)).movements
        val encodings = listOf(
            byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + millennium.toByteArray(Charsets.UTF_8),
            byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + millennium.toByteArray(Charsets.UTF_16LE),
            byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + millennium.toByteArray(Charsets.UTF_16BE),
            millennium.toByteArray(Charsets.UTF_16LE),
            millennium.toByteArray(charset("windows-1252"))
        )
        encodings.forEachIndexed { index, bytes ->
            assertEquals("codificação $index", expected, parseMillenniumCsv(bytes).movements)
        }
    }

    @Test
    fun `formatos de valores portugueses e estrangeiros`() {
        val csv = """
            Data,Descrição,Valor
            01/11/2026,A,'1.234,56'
            01/11/2026,B,'-1,234.56'
            01/11/2026,C,1.234
            01/11/2026,D,'(12,50)'
            01/11/2026,E,'−7,00 €'
            01/11/2026,F,12.5
            01/11/2026,G,'1 000,10 EUR'
        """.trimIndent().replace('\'', '"')
        val amounts = parseMillenniumCsv(csv.toByteArray()).movements.map { it.description to it.signedAmount }
        assertEquals(
            listOf("A" to 1234.56, "B" to -1234.56, "C" to 1234.0, "D" to -12.5, "E" to -7.0, "F" to 12.5, "G" to 1000.1),
            amounts
        )
    }

    @Test
    fun `datas em vários formatos e só datas completas`() {
        val csv = """
            Data;Descrição;Montante
            2026-11-03;ISO;1,00
            03.11.2026;Pontos;1,00
            03/11/2026;Barras;1,00
            3/11/26 extra;Lixo;1,00
            31-02-2026;Inexistente;1,00
        """.trimIndent()
        val parsed = parseMillenniumCsv(csv.toByteArray())
        assertEquals(listOf("ISO", "Pontos", "Barras"), parsed.movements.map { it.description })
        assertTrue(parsed.movements.all { day(it.date) == Triple(2026, 11, 3) })
        assertEquals(2, parsed.skippedRows)
        assertNull(parsed.movements.first().balance)
    }

    @Test
    fun `linhas repetidas ficam numeradas para não se perderem como duplicados`() {
        val csv = """
            Data;Descrição;Montante
            03-11-2026;CAFE;-0,80
            03-11-2026;CAFE;-0,80
            03-11-2026;CAFÉ;-0,80
            03-11-2026;CAFE;-0,90
        """.trimIndent()
        val occurrences = parseMillenniumCsv(csv.toByteArray()).movements.map { it.occurrence }
        assertEquals(listOf(0, 1, 2, 0), occurrences)
    }

    @Test
    fun `erros compreensíveis`() {
        assertEquals("O ficheiro está vazio.", assertThrows(IllegalArgumentException::class.java) {
            parseMillenniumCsv(ByteArray(0))
        }.message)
        assertEquals("Não encontrei as colunas de descrição e montante neste CSV.", assertThrows(IllegalArgumentException::class.java) {
            parseMillenniumCsv("a;b;c\n1;2;3".toByteArray())
        }.message)
        assertEquals("O CSV não contém uma coluna de data reconhecida.", assertThrows(IllegalArgumentException::class.java) {
            parseMillenniumCsv("Descrição;Montante\nX;1,00".toByteArray())
        }.message)
        assertEquals("Não encontrei movimentos válidos no CSV.", assertThrows(IllegalArgumentException::class.java) {
            parseMillenniumCsv("Data;Descrição;Montante\nontem;X;abc".toByteArray())
        }.message)
    }

    @Test
    fun `chave de comparação ignora acentos, pontuação e referências longas`() {
        assertEquals("COMPRA CAFE PONTO LDA", normalizeMovementKey("  Compra 12345678 Café-Ponto, Lda. "))
        assertEquals("COMPRA 1234 CONTINENTE", normalizeMovementKey("compra 1234 continente"))
        assertEquals("", normalizeMovementKey(" -- "))
    }
}
