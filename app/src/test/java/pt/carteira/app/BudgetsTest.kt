package pt.carteira.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/** Saldos das contas, somas ao cêntimo e contas dos orçamentos por mês. */
class BudgetsTest {
    private fun at(year: Int, month: Int, day: Int, hour: Int = 12, minute: Int = 0, second: Int = 0): Long =
        Calendar.getInstance().apply {
            clear()
            set(year, month - 1, day, hour, minute, second)
        }.timeInMillis

    private val november = at(2026, 11, 1, 0)

    private fun tx(
        amount: Double, kind: String = "Despesa", account: Long = 1, to: Long? = null, budget: Long? = null,
        date: Long = at(2026, 11, 10), active: Boolean = true
    ) = FinanceTransaction(
        title = "$kind $amount", amount = amount, kind = kind, category = "", accountId = account, date = date,
        toAccountId = to, budgetId = budget, active = active
    )

    @Test
    fun `saldo da conta soma receitas, ajustes e transferências e só movimentos ativos`() {
        val conta = Account(id = 1, name = "Ordem", openingBalance = 100.0)
        val poupanca = Account(id = 2, name = "Poupança")
        val movimentos = listOf(
            tx(50.0, "Receita"),
            tx(30.25),
            tx(-4.75, "Ajuste"),
            tx(20.0, "Transferência", account = 1, to = 2),
            tx(30.0, "Transferência", account = 2, to = 1),
            tx(999.0, active = false),
            tx(10.0, account = 2)
        )
        assertEquals(125.0, accountBalance(conta, movimentos), 0.0)
        assertEquals(-20.0, accountBalance(poupanca, movimentos), 0.0)
        assertEquals(0.0, accountBalance(Account(id = 3, name = "Vazia"), movimentos), 0.0)
    }

    @Test
    fun `somas ao cêntimo sem erros de vírgula flutuante`() {
        assertEquals(0.3, moneySum(listOf(0.1, 0.2)), 0.0)
        assertEquals(1.0, moneySum(List(10) { 0.1 }), 0.0)
        assertEquals(1.01, moneySum(listOf(1.005)), 0.0)
        assertEquals(2.5, moneySum(listOf(2.5, Double.NaN, Double.POSITIVE_INFINITY)), 0.0)
        assertEquals(0.0, moneySum(emptyList()), 0.0)
    }

    @Test
    fun `gasto do orçamento conta só despesas ativas desse orçamento e desse mês`() {
        val budget = Budget(id = 5, name = "Supermercado", limitAmount = 200.0)
        val movimentos = listOf(
            tx(10.0, budget = 5, date = at(2026, 11, 1, 0)),
            tx(20.0, budget = 5, date = at(2026, 11, 30, 23, 59, 59)),
            tx(5.0, budget = 5, date = at(2026, 10, 31, 23, 59, 59)),
            tx(7.0, budget = 5, date = at(2026, 12, 1, 0)),
            tx(100.0, "Receita", budget = 5),
            tx(3.0, budget = 6),
            tx(4.0, budget = 5, active = false)
        )
        assertEquals(30.0, budgetSpent(budget, movimentos, november), 0.0)
        assertEquals(listOf(10.0, 20.0, 4.0), budgetTransactions(budget, movimentos, november).map { it.amount })
        assertEquals(5.0, budgetSpent(budget, movimentos, at(2026, 10, 1, 0)), 0.0)
    }

    @Test
    fun `limite do orçamento é o do último período que já começou`() {
        val budget = Budget(id = 5, name = "Casa", limitAmount = 200.0)
        val periods = listOf(
            BudgetPeriod(5, at(2026, 10, 1, 0), 150.0),
            BudgetPeriod(5, at(2026, 12, 1, 0), 250.0),
            BudgetPeriod(6, november, 999.0)
        )
        assertEquals(200.0, budgetLimitFor(budget, periods, at(2026, 9, 1, 0)), 0.0)
        assertEquals(150.0, budgetLimitFor(budget, periods, at(2026, 10, 1, 0)), 0.0)
        assertEquals(150.0, budgetLimitFor(budget, periods, november), 0.0)
        assertEquals(250.0, budgetLimitFor(budget, periods, at(2026, 12, 1, 0)), 0.0)
        assertEquals(250.0, budgetLimitFor(budget, periods, at(2027, 1, 1, 0)), 0.0)
    }

    @Test
    fun `orçamento arquivado deixa de aparecer a partir do mês do arquivo`() {
        val archived = Budget(id = 5, name = "Ginásio", limitAmount = 30.0, archivedFromMonth = at(2026, 12, 1, 0))
        assertTrue(budgetVisibleInMonth(archived, november))
        assertFalse(budgetVisibleInMonth(archived, at(2026, 12, 1, 0)))
        assertFalse(budgetVisibleInMonth(archived, at(2027, 1, 1, 0)))
        assertTrue(budgetVisibleInMonth(archived.copy(archivedFromMonth = null), at(2030, 1, 1, 0)))
    }

    @Test
    fun `palavra-chave mais comprida ganha e só conta em orçamentos permitidos`() {
        val keywords = listOf(
            BudgetKeyword(budgetId = 1, keyword = "continente"),
            BudgetKeyword(budgetId = 2, keyword = "CONTINENTE BOM DIA"),
            BudgetKeyword(budgetId = 3, keyword = "café"),
            BudgetKeyword(budgetId = 4, keyword = "farmácia"),
            BudgetKeyword(budgetId = 5, keyword = "  ")
        )
        val allowed: (Long) -> Boolean = { it != 4L }
        assertEquals(2L, keywordBudgetFor("Compra Continente Bom Dia Lisboa", keywords, allowed))
        assertEquals(1L, keywordBudgetFor("COMPRA 4512 CONTINENTE MODELO", keywords, allowed))
        assertEquals(3L, keywordBudgetFor("PAG CAFE CENTRAL", keywords, allowed))
        assertNull(keywordBudgetFor("FARMACIA SAUDE", keywords, allowed))
        assertNull(keywordBudgetFor("", keywords, allowed))
        assertNull(keywordBudgetFor("Sem correspondência", keywords, allowed))
    }

    @Test
    fun `pesquisa ignora acentos e maiúsculas`() {
        assertEquals("acao e cafe", movementSearchKey("  Ação É Café "))
    }

    @Test
    fun `início do mês é o dia 1 à meia-noite`() {
        assertEquals(november, currentMonthStart(at(2026, 11, 15, 13, 45, 30)))
        assertEquals(november, currentMonthStart(november))
        assertEquals(at(2027, 1, 1, 0), currentMonthStart(at(2027, 1, 31, 23, 59, 59)))
    }
}
