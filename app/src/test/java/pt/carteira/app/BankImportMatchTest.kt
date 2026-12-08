package pt.carteira.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/** Repetidos na sincronização com o banco: novas ligações (outro uid), movimentos divididos e pendentes. */
class BankImportMatchTest {
    private val account = 1L
    private fun day(d: String) = bankDayToMillis(d)!!
    private fun sha(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun bank(id: String?, date: String, amount: Double, description: String = "Continente", pending: Boolean = false) =
        BankTransaction(id, date, amount, description, pending)

    /** Importa como a app: movimento gravado com a chave da sincronização. */
    private fun stored(p: PreparedBankTransaction, id: Long) = FinanceTransaction(
        id = id, title = p.tx.description, amount = kotlin.math.abs(p.signedCents) / 100.0, kind = if (p.signedCents < 0) "Despesa" else "Receita",
        category = "Outros", accountId = account, date = day(p.tx.date), importKey = p.key
    )

    /** Divide como a app (MainActivity.splitTransaction): a primeira parte fica com a chave, a segunda com splitPartKey. */
    private fun split(row: FinanceTransaction, first: Double, newId: Long, newStyle: Boolean = true) = listOf(
        row.copy(amount = first),
        row.copy(id = newId, amount = row.amount - first, importKey = if (newStyle) splitPartKey(row.importKey) else null)
    )

    @Test
    fun `as chaves continuam no mesmo formato`() {
        val p = bankImportKeys(listOf(bank("ref-1", "2026-12-01", -12.5), bank(null, "2026-12-02", 3.0, "Transf. Ana"), bank("ref-2", "2026-12-03", -4.0, pending = true)), "uid-a")
        assertEquals("eb:uid-a:" + sha("ref-1|1"), p[0].key)
        assertEquals("eb:uid-a:" + sha("2026-12-02|300|${normalizeMovementKey("Transf. Ana")}|1"), p[1].key)
        assertEquals("ebp:uid-a:" + sha("P|ref-2|1"), p[2].key)
        assertEquals(-1250L, p[0].signedCents)
        assertEquals("ebp:" + sha("P|ref-1|1"), p[0].pendingTwin)
        assertNull(p[1].pendingTwin)
    }

    @Test
    fun `identidade sem o uid nem o sufixo das partes`() {
        assertEquals("eb:abc", importIdentity("eb:uid-1:abc"))
        assertEquals("eb:abc", importIdentity("eb:outro-uid:abc#1a2b3c4d"))
        assertEquals("ebp:abc", importIdentity("ebp:uid:abc"))
        assertEquals("f00d", importIdentity("f00d#x")) // CSV
        assertNull(importIdentity(null))
        assertEquals("eb:u:abc#xy", splitPartKey("eb:u:abc#old", "xy"))
        assertNull(splitPartKey(null))
    }

    @Test
    fun `nova ligação ao banco não volta a importar, mesmo os divididos à moda antiga`() {
        val incoming = listOf(bank("r1", "2026-12-01", -50.0), bank("r2", "2026-12-02", -20.0), bank(null, "2026-12-03", -8.0, "Padaria"))
        val first = bankImportKeys(incoming, "uid-antigo")
        val existing = split(stored(first[0], 1), 30.0, 10, newStyle = false) + stored(first[1], 2) + split(stored(first[2], 3), 5.0, 11, newStyle = false)
        val plan = planBankImport(bankImportKeys(incoming, "uid-novo"), existing, account)
        assertEquals(emptyList<PreparedBankTransaction>(), plan.fresh)
        assertEquals(3, plan.duplicates)
    }

    @Test
    fun `dividido e o banco muda o id do movimento - reconhece pela soma das partes`() {
        val old = bankImportKeys(listOf(bank("id-antigo", "2026-12-01", -50.0)), "uid")
        val existing = split(stored(old[0], 1), 30.0, 10)
        val plan = planBankImport(bankImportKeys(listOf(bank("id-novo", "2026-12-02", -50.0)), "uid"), existing, account)
        assertEquals(0, plan.fresh.size)
        assertEquals(1, plan.duplicates)
    }

    @Test
    fun `pendente dividido confirmado pelo banco atualiza as duas partes`() {
        val pend = bankImportKeys(listOf(bank("r9", "2026-12-04", -40.0, pending = true)), "uid-a")
        val existing = split(stored(pend[0], 5).copy(budgetId = 7), 25.0, 6)
        val booked = bankImportKeys(listOf(bank("r9", "2026-12-06", -40.0)), "uid-b")
        val plan = planBankImport(booked, existing, account)
        assertEquals(0, plan.fresh.size)
        assertEquals(2, plan.confirmations.size)
        val (a, b) = plan.confirmations
        assertEquals(booked[0].key, a.importKey)
        assertTrue(b.importKey!!.startsWith(booked[0].key + "#"))
        assertEquals(listOf(5L, 6L), plan.confirmations.map { it.id })
        assertEquals(listOf(25.0, 15.0), plan.confirmations.map { it.amount })
        assertTrue(plan.confirmations.all { it.date == day("2026-12-06") && it.budgetId == 7L })
    }

    @Test
    fun `pendente confirmado pelo mesmo id fica com o valor lançado`() {
        val pend = bankImportKeys(listOf(bank("fx", "2026-12-04", -10.0, pending = true)), "uid")
        val plan = planBankImport(bankImportKeys(listOf(bank("fx", "2026-12-05", -10.37)), "uid"), listOf(stored(pend[0], 3)), account)
        assertEquals(1, plan.confirmations.size)
        assertEquals(10.37, plan.confirmations[0].amount, 0.0)
        assertEquals(0, plan.fresh.size)
    }

    @Test
    fun `pendente de uma ligação antiga confirmado pelo valor`() {
        val pend = bankImportKeys(listOf(bank("p-ref", "2026-12-04", -9.99, pending = true)), "uid-antigo")
        val plan = planBankImport(bankImportKeys(listOf(bank("b-ref", "2026-12-07", -9.99)), "uid-novo"), listOf(stored(pend[0], 3)), account)
        assertEquals(1, plan.confirmations.size)
        assertTrue(plan.confirmations[0].importKey!!.startsWith("eb:uid-novo:"))
        assertEquals(0, plan.fresh.size)
    }

    @Test
    fun `movimento manual ou do CSV com o mesmo valor e data próxima é repetido, uma vez`() {
        val manual = FinanceTransaction(id = 1, title = "Compra", amount = 12.0, kind = "Despesa", category = "Outros", accountId = account, date = day("2026-12-02"))
        val plan = planBankImport(bankImportKeys(listOf(bank("a", "2026-12-03", -12.0), bank("b", "2026-12-03", -12.0)), "uid"), listOf(manual), account)
        assertEquals(1, plan.duplicates)
        assertEquals(listOf("b"), plan.fresh.map { it.tx.id })
    }

    @Test
    fun `movimento novo com o mesmo valor mas longe na data entra`() {
        val manual = FinanceTransaction(id = 1, title = "Compra", amount = 12.0, kind = "Despesa", category = "Outros", accountId = account, date = day("2026-11-20"))
        val plan = planBankImport(bankImportKeys(listOf(bank("a", "2026-12-03", -12.0)), "uid"), listOf(manual), account)
        assertEquals(1, plan.fresh.size)
    }

    @Test
    fun `a chave de outra conta (transferência recebida) não conta como o mesmo movimento`() {
        val other = bankImportKeys(listOf(bank("1234", "2026-12-01", -100.0)), "uid-outra")[0]
        val transferIn = stored(other, 1).copy(accountId = 2, kind = "Transferência", toAccountId = account)
        // A outra conta do mesmo banco tem um movimento com o mesmo número, mas de outro valor.
        val plan = planBankImport(bankImportKeys(listOf(bank("1234", "2026-12-10", -3.0)), "uid-esta"), listOf(transferIn), account)
        assertEquals(1, plan.fresh.size)
    }
}
