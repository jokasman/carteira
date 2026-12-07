package pt.carteira.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/** Resumo semanal por e-mail: orçamentos, saldos dos fundos e movimentos novos desde o último resumo. */
class WeeklySummaryTest {
    private fun at(year: Int, month: Int, day: Int, hour: Int = 12, minute: Int = 0): Long = Calendar.getInstance().apply {
        clear(); set(year, month - 1, day, hour, minute)
    }.timeInMillis

    private val food = Budget(id = 1, name = "Supermercado", limitAmount = 300.0)
    private val rent = Budget(id = 2, name = "Renda", limitAmount = 700.0, type = BudgetType.PAGAR)
    private val old = Budget(id = 3, name = "Ginásio", limitAmount = 30.0, archivedFromMonth = at(2026, 11, 1, 0))

    private fun expense(id: Long, budget: Long?, amount: Double, date: Long, title: String = "Compra $id", active: Boolean = true) =
        FinanceTransaction(id = id, title = title, amount = amount, kind = "Despesa", category = "Outros", accountId = 1, date = date, budgetId = budget, active = active)

    private val group = FundGroup(id = "g", name = "Casa", createdAt = 0, updatedAt = 0)
    private val ana = Fund(id = "a", name = "Ana", groupId = "g", createdAt = 0, updatedAt = 0)
    private val rui = Fund(id = "r", name = "Rui", groupId = "g", createdAt = 0, updatedAt = 0)
    private fun send(id: String, from: Fund, to: Fund, cents: Long, created: Long, updated: Long = created, deleted: Boolean = false, note: String = "") =
        FundOperation(id = id, fromFundId = from.id, toFundId = to.id, amountCents = cents, date = created, note = note, createdAt = created, updatedAt = updated, deleted = deleted)

    // O formato de moeda português usa espaços especiais (sem quebra) antes do €.
    private val WeeklySummary.text get() = body.replace('\u00a0', ' ').replace('\u202f', ' ')

    private fun summary(
        now: Long, previous: SummaryState?, tx: List<FinanceTransaction>, ops: List<FundOperation> = emptyList(),
        periods: List<BudgetPeriod> = emptyList(), closures: List<BudgetClosure> = emptyList()
    ) = buildWeeklySummary(now, previous, listOf(food, rent, old), periods, closures, tx, listOf(group), listOf(ana, rui), ops)

    @Test
    fun `próxima segunda-feira às 8h`() {
        val monday = at(2026, 12, 7, 8)
        assertEquals(Calendar.MONDAY, Calendar.getInstance().apply { timeInMillis = monday }.get(Calendar.DAY_OF_WEEK))
        assertEquals(monday, nextWeeklyRun(at(2026, 12, 7, 7, 59)))
        assertEquals(at(2026, 12, 14, 8), nextWeeklyRun(monday))
        assertEquals(at(2026, 12, 14, 8), nextWeeklyRun(at(2026, 12, 9, 23)))
        assertEquals(at(2027, 1, 4, 8), nextWeeklyRun(at(2026, 12, 28, 9)))
        // Mudança de hora (último domingo de março e de outubro): continua às 8h locais.
        assertEquals(at(2027, 3, 29, 8), nextWeeklyRun(at(2027, 3, 27, 10)))
        assertEquals(at(2027, 11, 1, 8), nextWeeklyRun(at(2027, 10, 30, 10)))
    }

    @Test
    fun `meses do período, do mais recente para o mais antigo`() {
        assertEquals(listOf(at(2026, 12, 1, 0)), monthsBetween(at(2026, 12, 2), at(2026, 12, 7)))
        assertEquals(listOf(at(2026, 12, 1, 0), at(2026, 11, 1, 0)), monthsBetween(at(2026, 11, 30), at(2026, 12, 7)))
        assertEquals(3, monthsBetween(at(2026, 1, 1), at(2026, 12, 7)).size)
    }

    @Test
    fun `primeiro resumo com orçamentos, fundos e movimentos dos últimos 7 dias`() {
        val now = at(2026, 12, 7, 8)
        val tx = listOf(
            expense(1, 1, 120.5, at(2026, 12, 2), "Continente"),
            expense(2, 1, 20.0, at(2026, 11, 28)), // antes dos 7 dias, mas conta no mês de novembro
            expense(3, 2, 750.0, at(2026, 12, 1, 9), "Renda dezembro"),
            expense(4, null, 15.0, at(2026, 12, 3)), // sem orçamento: não entra
            expense(5, 1, 99.0, at(2026, 12, 4), active = false) // inativo: não conta
        )
        val ops = listOf(send("o1", ana, rui, 2500, at(2026, 12, 5), note = "jantar"), send("o0", rui, ana, 1000, at(2026, 10, 1)))
        val s = summary(now, null, tx, ops, closures = listOf(BudgetClosure(2, at(2026, 12, 1, 0))))
        val body = s.text
        assertTrue(body, body.contains("primeiro resumo"))
        assertTrue(body, body.contains("ORÇAMENTOS — dezembro de 2026"))
        assertTrue(body, body.contains("• Supermercado: usado 120,50 € de 300,00 € previsto (falta 179,50 €)"))
        assertTrue(body, body.contains("• Renda: usado 750,00 € de 700,00 € previsto (excedido em 50,00 €) · fechado"))
        assertFalse("arquivado não aparece em dezembro", body.contains("Ginásio"))
        assertTrue(body, Regex("Total: usado 870,50 € de 1[ .]?000,00 € previsto").containsMatchIn(body))
        assertTrue(body, body.contains("Casa:\n• Ana: +15,00 €\n• Rui: -15,00 €"))
        assertTrue(body, body.contains("MOVIMENTOS NOS ORÇAMENTOS (2)"))
        assertTrue(body, body.contains("01/12 · Renda · Renda dezembro · 750,00 €\n02/12 · Supermercado · Continente · 120,50 €"))
        assertTrue(body, body.contains("MOVIMENTOS NOS FUNDOS (1)\n05/12 · Casa · Ana → Rui · 25,00 € · jantar"))
        assertEquals(3, s.movementCount)
        assertEquals("Carteira — resumo de 07/12/2026", s.subject)
        // Estado para o próximo: tudo o que já existe nos orçamentos desde o mês anterior.
        assertEquals(now, s.next.sentAt)
        assertEquals(5L, s.next.maxTransactionId)
        assertEquals(setOf(1L, 2L, 3L), s.next.budgetMovements)
    }

    @Test
    fun `resumo seguinte mostra só o que é novo, mesmo com data antiga`() {
        val first = at(2026, 12, 7, 8)
        val base = listOf(expense(1, 1, 10.0, at(2026, 12, 2)), expense(2, null, 30.0, at(2026, 12, 3)), expense(3, 1, 5.0, at(2026, 10, 10)))
        val state = summary(first, null, base).next
        val now = at(2026, 12, 14, 8)
        val tx = listOf(
            expense(1, 1, 10.0, at(2026, 12, 2)), // já enviado
            expense(2, 1, 30.0, at(2026, 12, 3)), // antigo, só agora posto num orçamento
            expense(3, 1, 5.0, at(2026, 10, 10)), // antigo e fora da janela: não volta a aparecer
            expense(4, 1, 7.0, at(2026, 12, 10)), // novo
            expense(5, 2, 8.0, at(2026, 9, 1)) // importado agora com data muito antiga (id novo)
        )
        val s = summary(now, state, tx)
        assertTrue(s.text, s.text.contains("desde o último resumo (07/12/2026 08:00)"))
        assertTrue(s.text, s.text.contains("MOVIMENTOS NOS ORÇAMENTOS (3)"))
        assertTrue(s.text, s.text.contains("01/09 · Renda · Compra 5 · 8,00 €"))
        assertTrue(s.text, s.text.contains("03/12 · Supermercado · Compra 2 · 30,00 €"))
        assertTrue(s.text, s.text.contains("10/12 · Supermercado · Compra 4 · 7,00 €"))
        assertFalse(s.text, s.text.contains("Compra 1 "))
        assertFalse(s.text, s.text.contains("Compra 3 "))
        // Sem nada novo, o terceiro resumo não repete nada.
        val third = summary(at(2026, 12, 21, 8), s.next, tx)
        assertTrue(third.text, third.text.contains("MOVIMENTOS NOS ORÇAMENTOS (0)\n(nenhum)"))
        assertEquals(0, third.movementCount)
    }

    @Test
    fun `na mudança de mês mostra os dois meses`() {
        val state = SummaryState(at(2026, 11, 30, 8), 0, emptySet())
        val s = summary(at(2026, 12, 7, 8), state, listOf(expense(1, 1, 40.0, at(2026, 11, 30, 18))),
            periods = listOf(BudgetPeriod(1, at(2026, 12, 1, 0), 350.0)))
        assertTrue(s.text, s.text.contains("ORÇAMENTOS — dezembro de 2026"))
        assertTrue(s.text, s.text.contains("• Supermercado: usado 0,00 € de 350,00 € previsto"))
        assertTrue(s.text, s.text.contains("ORÇAMENTOS — novembro de 2026"))
        assertTrue(s.text, s.text.contains("• Supermercado: usado 40,00 € de 300,00 € previsto"))
        assertTrue(s.text, s.text.contains("• Ginásio: usado 0,00 € de 30,00 €").not()) // arquivado a partir de novembro
        assertTrue(s.text.indexOf("dezembro de 2026") < s.text.indexOf("novembro de 2026"))
    }

    @Test
    fun `envios alterados e eliminados desde o último resumo`() {
        val last = at(2026, 12, 7, 8)
        val state = SummaryState(last, 0, emptySet())
        val ops = listOf(
            send("a", ana, rui, 1000, at(2026, 12, 1), updated = at(2026, 12, 8)), // alterado
            send("b", ana, rui, 2000, at(2026, 12, 2), updated = at(2026, 12, 9), deleted = true), // eliminado
            send("c", rui, ana, 300, at(2026, 12, 10), updated = at(2026, 12, 11), deleted = true), // criado e eliminado: não aparece
            send("d", rui, ana, 400, at(2026, 12, 3)) // sem alterações
        )
        val s = summary(at(2026, 12, 14, 8), state, emptyList(), ops)
        assertTrue(s.text, s.text.contains("MOVIMENTOS NOS FUNDOS (2)"))
        assertTrue(s.text, s.text.contains("01/12 · Casa · Ana → Rui · 10,00 € · alterado"))
        assertTrue(s.text, s.text.contains("02/12 · Casa · Ana → Rui · 20,00 € · ELIMINADO"))
        assertFalse(s.text, s.text.contains("3,00 €"))
        assertFalse(s.text, s.text.contains("4,00 €"))
    }

    @Test
    fun `estado guardado e lido`() {
        val state = SummaryState(123L, 45L, setOf(3L, 1L, 2L))
        assertEquals(state, SummaryState.fromJson(state.toJson()))
        assertNull(SummaryState.fromJson(null))
        assertNull(SummaryState.fromJson("lixo"))
    }

    @Test
    fun `muitos movimentos são cortados`() {
        val now = at(2026, 12, 7, 8)
        val tx = (1..SUMMARY_MAX_LINES + 5L).map { expense(it, 1, 1.0, at(2026, 12, 6)) }
        val s = summary(now, null, tx)
        assertTrue(s.text.contains("… e mais 5 (vê na app)."))
        assertEquals(SUMMARY_MAX_LINES + 5, s.movementCount)
    }
}
