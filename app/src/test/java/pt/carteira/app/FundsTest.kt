package pt.carteira.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Fundos: saldos (a receber − a pagar), compensação entre pares, modo simplificado e validação dos envios. */
class FundsTest {
    private var sequence = 0

    private fun fund(id: String, group: String = "g", deleted: Boolean = false) =
        Fund(id = id, name = id.uppercase(), createdAt = 0, updatedAt = 0, groupId = group, deleted = deleted)

    private fun envio(
        from: String?, to: String?, cents: Long, date: Long = 0, kind: String = FundKind.ENVIO, deleted: Boolean = false
    ): FundOperation {
        sequence++
        return FundOperation(
            id = "op$sequence", kind = kind, fromFundId = from, toFundId = to, amountCents = cents, date = date,
            createdAt = sequence.toLong(), updatedAt = sequence.toLong(), deleted = deleted
        )
    }

    @Test
    fun `quem recebe fica a dever a quem enviou`() {
        val ledger = computeFundLedger(listOf(fund("a"), fund("b")), listOf(envio("a", "b", 1000)))
        assertEquals(listOf(FundDebt("b", "a", 1000)), ledger.debts)
        assertEquals(FundBalance("a", toReceiveCents = 1000, toPayCents = 0), ledger.balance("a"))
        assertEquals(-1000L, ledger.balance("b").netCents)
        assertEquals(1000L, ledger.owed("b", "a"))
        assertEquals(0L, ledger.owed("a", "b"))
    }

    @Test
    fun `envios nos dois sentidos compensam-se`() {
        val funds = listOf(fund("a"), fund("b"))
        val partial = computeFundLedger(funds, listOf(envio("a", "b", 1000), envio("b", "a", 400)))
        assertEquals(listOf(FundDebt("b", "a", 600)), partial.debts)

        val settled = computeFundLedger(funds, listOf(envio("a", "b", 1000), envio("b", "a", 400), envio("b", "a", 600)))
        assertTrue(settled.debts.isEmpty())
        assertEquals(0L, settled.balance("a").netCents)
        assertEquals(0L, settled.balance("b").netCents)

        val reversed = computeFundLedger(funds, listOf(envio("a", "b", 1000), envio("b", "a", 1500)))
        assertEquals(listOf(FundDebt("a", "b", 500)), reversed.debts)
    }

    @Test
    fun `envios apagados, para o próprio fundo, incompletos ou de tipos antigos não contam`() {
        val ops = listOf(
            envio("a", "b", 1000, deleted = true),
            envio("a", "a", 500),
            envio(null, "b", 300),
            envio("a", null, 300),
            envio("a", "b", 700, kind = FundKind.EMPRESTIMO)
        )
        val ledger = computeFundLedger(listOf(fund("a"), fund("b")), ops)
        assertTrue(ledger.debts.isEmpty())
        assertEquals(0L, ledger.balance("a").netCents)
    }

    @Test
    fun `cada fundo tem saldo igual à soma dos efeitos dos seus envios e o total é zero`() {
        val random = Random(42)
        val funds = (1..6).map { fund("f$it") }
        repeat(50) {
            val ops = (1..random.nextInt(1, 40)).map {
                val from = funds.random(random).id
                val to = funds.random(random).id
                envio(from, to, random.nextLong(1, 100_000), deleted = random.nextInt(10) == 0)
            }
            val ledger = computeFundLedger(funds, ops)
            assertEquals(0L, funds.sumOf { ledger.balance(it.id).netCents })
            funds.forEach { f ->
                val expected = ops.filter { !it.deleted && it.fromFundId != it.toFundId }.sumOf { fundBalanceEffect(it, f.id) }
                assertEquals("saldo de ${f.id}", expected, ledger.balance(f.id).netCents)
            }
            // Entre cada par só fica uma dívida, num único sentido.
            val pairs = ledger.debts.map { setOf(it.debtorId, it.creditorId) }
            assertEquals(pairs.size, pairs.toSet().size)
            assertTrue(ledger.debts.all { it.amountCents > 0 })
        }
    }

    @Test
    fun `modo simplificado junta envios em cadeia`() {
        val funds = listOf(fund("a"), fund("b"), fund("c"))
        val ledger = computeFundLedger(funds, listOf(envio("a", "b", 1000), envio("b", "c", 1000)))
        assertEquals(listOf(FundDebt("c", "a", 1000)), simplifyFundDebts(funds, ledger))
    }

    @Test
    fun `modo simplificado mantém os saldos de todos os fundos`() {
        val random = Random(7)
        val funds = (1..7).map { fund("f$it") }
        repeat(50) {
            val ops = (1..random.nextInt(1, 30)).map { envio(funds.random(random).id, funds.random(random).id, random.nextLong(1, 50_000)) }
            val ledger = computeFundLedger(funds, ops)
            val simplified = simplifyFundDebts(funds, ledger)
            funds.forEach { f ->
                val net = simplified.filter { it.creditorId == f.id }.sumOf { it.amountCents } -
                    simplified.filter { it.debtorId == f.id }.sumOf { it.amountCents }
                assertEquals(ledger.balance(f.id).netCents, net)
            }
            val nonZero = funds.count { ledger.balance(it.id).netCents != 0L }
            assertTrue(simplified.size <= maxOf(0, nonZero - 1))
            assertTrue(simplified.all { it.amountCents > 0 })
        }
    }

    @Test
    fun `saldo acumulado segue a data e depois a ordem de registo`() {
        val day1 = 1_000L
        val day2 = 2_000L
        val first = envio("a", "b", 1000, date = day2)
        val second = envio("b", "a", 300, date = day1)
        val third = envio("b", "a", 200, date = day2)
        val other = envio("b", "c", 999, date = day1)
        val running = fundRunningBalances("a", listOf(first, second, third, other))
        assertEquals(listOf(second.id, first.id, third.id), running.keys.toList())
        assertEquals(listOf(-300L, 700L, 500L), running.values.toList())
    }

    @Test
    fun `validação dos envios`() {
        val funds = listOf(fund("a"), fund("b"), fund("x", group = "outro"), fund("apagado", deleted = true))
        assertNull(validateFundOperations(funds, listOf(envio("a", "b", 1))))
        assertNull(validateFundOperations(funds, listOf(envio("a", "x", 0, deleted = true))))
        assertEquals("O valor tem de ser pelo menos 0,01 €.", validateFundOperations(funds, listOf(envio("a", "b", 0))))
        assertEquals("Escolhe dois fundos diferentes.", validateFundOperations(funds, listOf(envio("a", "a", 100))))
        assertEquals("Escolhe dois fundos diferentes.", validateFundOperations(funds, listOf(envio("a", null, 100))))
        assertEquals("Um dos fundos escolhidos já não existe.", validateFundOperations(funds, listOf(envio("a", "apagado", 100))))
        assertEquals("A e X pertencem a grupos diferentes.", validateFundOperations(funds, listOf(envio("a", "x", 100))))
        assertEquals("Operação inválida.", validateFundOperations(funds, listOf(envio("a", "b", 100, kind = FundKind.SAIDA))))
    }

    @Test
    fun `histórico regista só os campos alterados e lê-se de volta`() {
        val before = envio("a", "b", 1000, date = 0)
        val after = before.copy(amountCents = 1250, note = "com gorjeta")
        val changes = describeFundChanges(before, after) { it?.uppercase() ?: "?" }
        val parsed = parseFundChanges(changes)
        assertEquals(listOf("valor", "nota"), parsed.map { it.first })
        assertEquals(Triple("nota", "", "com gorjeta"), parsed[1])
        assertTrue(parsed[0].second.startsWith("10,00") && parsed[0].third.startsWith("12,50"))
        assertEquals("", describeFundChanges(before, before.copy()) { it.orEmpty() })
    }

    @Test
    fun `descrição de um envio vista de cada fundo`() {
        val op = envio("a", "b", 100)
        val name: (String?) -> String = { it?.uppercase() ?: "?" }
        assertEquals("Enviou a B", describeFundOperation(op, "a", name))
        assertEquals("Recebeu de A", describeFundOperation(op, "b", name))
        assertEquals("A enviou a B", describeFundOperation(op, null, name))
    }
}
