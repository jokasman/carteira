package pt.carteira.app

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

// Resumo semanal por e-mail (sem Android, testado): orçamentos (previsto e usado), saldo de cada fundo e os
// movimentos dos orçamentos e dos fundos desde o último resumo. A app só prepara o e-mail; quem o envia é a
// aplicação de e-mail do telemóvel. A cópia semanal e a notificação estão em WeeklyBackup.kt.

/**
 * O que existia quando o último resumo foi preparado. [budgetMovements] são os ids dos movimentos dos orçamentos
 * com data a partir do mês anterior: um movimento que não esteja lá é novo (ou só agora foi posto num orçamento),
 * mesmo que tenha uma data antiga (movimentos importados do banco dias depois). [maxTransactionId] apanha os novos
 * com data ainda mais antiga.
 */
internal data class SummaryState(val sentAt: Long, val maxTransactionId: Long, val budgetMovements: Set<Long>) {
    fun toJson(): String = JSONObject().put("sentAt", sentAt).put("maxTransactionId", maxTransactionId)
        .put("budgetMovements", JSONArray(budgetMovements.sorted())).toString()

    companion object {
        fun fromJson(text: String?): SummaryState? = runCatching {
            val o = JSONObject(text ?: return null)
            val ids = o.optJSONArray("budgetMovements") ?: JSONArray()
            SummaryState(o.getLong("sentAt"), o.optLong("maxTransactionId", 0), (0 until ids.length()).map { ids.getLong(it) }.toSet())
        }.getOrNull()
    }
}

internal data class WeeklySummary(val subject: String, val body: String, val next: SummaryState, val movementCount: Int)

internal const val SUMMARY_FIRST_DAYS = 7
internal const val SUMMARY_MAX_LINES = 300
private const val DAY_MS = 24L * 60 * 60 * 1000

private val pt = Locale("pt", "PT")
private fun format(pattern: String, millis: Long) = SimpleDateFormat(pattern, pt).format(Date(millis))
private fun cents(value: Double): Long = BigDecimal.valueOf(value).movePointRight(2).setScale(0, RoundingMode.HALF_UP).toLong()
private fun signed(cents: Long) = (if (cents > 0) "+" else "") + formatCents(cents)

private fun previousMonthStart(monthStart: Long): Long = Calendar.getInstance().apply { timeInMillis = monthStart; add(Calendar.MONTH, -1) }.timeInMillis

/** Primeiro dia (00:00) de cada mês entre from e to, do mais recente para o mais antigo, no máximo [max]. */
internal fun monthsBetween(from: Long, to: Long, max: Int = 3): List<Long> {
    val months = mutableListOf<Long>()
    var month = currentMonthStart(to)
    val first = currentMonthStart(minOf(from, to))
    while (month >= first && months.size < max) {
        months.add(month)
        month = previousMonthStart(month)
    }
    return months
}

/** Próximo [dayOfWeek] (Calendar.MONDAY, ...) às [hour]:00 estritamente depois de now, na hora local. */
internal fun nextWeeklyRun(now: Long, dayOfWeek: Int = Calendar.MONDAY, hour: Int = 8): Long {
    val c = Calendar.getInstance().apply {
        timeInMillis = now
        set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }
    while (c.get(Calendar.DAY_OF_WEEK) != dayOfWeek || c.timeInMillis <= now) c.add(Calendar.DAY_OF_MONTH, 1)
    return c.timeInMillis
}

/** Movimentos que contam num orçamento (os mesmos que budgetSpent soma). */
private fun isBudgetMovement(t: FinanceTransaction) = t.active && t.kind == "Despesa" && t.budgetId != null

internal fun buildWeeklySummary(
    now: Long,
    previous: SummaryState?,
    budgets: List<Budget>,
    periods: List<BudgetPeriod>,
    closures: List<BudgetClosure>,
    transactions: List<FinanceTransaction>,
    groups: List<FundGroup>,
    funds: List<Fund>,
    operations: List<FundOperation>,
    notes: List<String> = emptyList()
): WeeklySummary {
    val since = previous?.sentAt ?: (now - SUMMARY_FIRST_DAYS * DAY_MS)
    val lines = mutableListOf<String>()
    lines += "Resumo da Carteira de ${format("dd/MM/yyyy", now)}"
    lines += if (previous == null) "Movimentos dos últimos $SUMMARY_FIRST_DAYS dias (primeiro resumo)."
    else "Movimentos desde o último resumo (${format("dd/MM/yyyy HH:mm", since)})."

    // Orçamentos: previsto e usado em cada mês do período (normalmente só o atual; dois na mudança de mês).
    val closed = closures.map { it.budgetId to it.monthStart }.toSet()
    monthsBetween(since, now).forEach { month ->
        lines += ""
        lines += "ORÇAMENTOS — ${format("MMMM 'de' yyyy", month)}"
        val visible = budgets.filter { budgetVisibleInMonth(it, month) }.sortedBy { it.name.lowercase(pt) }
        if (visible.isEmpty()) lines += "(sem orçamentos)"
        var totalLimit = 0L
        var totalSpent = 0L
        visible.forEach { b ->
            val limit = cents(budgetLimitFor(b, periods, month))
            val spent = cents(budgetSpent(b, transactions, month))
            totalLimit += limit; totalSpent += spent
            val left = limit - spent
            val state = when {
                left < 0 -> "excedido em ${formatCents(-left)}"
                else -> "falta ${formatCents(left)}"
            }
            lines += "• ${b.name}: usado ${formatCents(spent)} de ${formatCents(limit)} previsto ($state)" +
                if ((b.id to month) in closed) " · fechado" else ""
        }
        if (visible.size > 1) lines += "Total: usado ${formatCents(totalSpent)} de ${formatCents(totalLimit)} previsto"
    }

    // Fundos: saldo de cada fundo por grupo (positivo: tem a receber; negativo: deve).
    val ledger = computeFundLedger(funds, operations)
    val activeGroups = groups.filter { !it.deleted && !it.archived }.sortedBy { it.name.lowercase(pt) }
    val groupNames = groups.associate { it.id to it.name }
    val fundNames = funds.associate { it.id to it.name }
    val shownFunds = funds.filter { f -> !f.deleted && (!f.archived || ledger.balance(f.id).netCents != 0L) }
    val fundSections = activeGroups.map { it.id to it.name } +
        listOfNotNull(if (shownFunds.any { it.groupId == null || it.groupId !in groupNames }) null to "Sem grupo" else null)
    lines += ""
    lines += "FUNDOS"
    var anyFund = false
    fundSections.forEach { (groupId, groupName) ->
        val inGroup = shownFunds.filter { if (groupId == null) it.groupId == null || it.groupId !in groupNames else it.groupId == groupId }
            .sortedBy { it.name.lowercase(pt) }
        if (inGroup.isEmpty()) return@forEach
        anyFund = true
        lines += "$groupName:"
        inGroup.forEach { f -> lines += "• ${f.name}: ${signed(ledger.balance(f.id).netCents)}" }
    }
    if (!anyFund) lines += "(sem fundos)"

    // Movimentos dos orçamentos novos desde o último resumo (ver SummaryState).
    val budgetNames = budgets.associate { it.id to it.name }
    val windowStart = previous?.let { previousMonthStart(currentMonthStart(it.sentAt)) }
    val newMovements = transactions.filter { t ->
        isBudgetMovement(t) && if (previous == null) t.date >= since
        else t.id !in previous.budgetMovements && (t.date >= windowStart!! || t.id > previous.maxTransactionId)
    }.sortedWith(compareBy<FinanceTransaction> { it.date }.thenBy { it.id })
    lines += ""
    lines += "MOVIMENTOS NOS ORÇAMENTOS (${newMovements.size})"
    if (newMovements.isEmpty()) lines += "(nenhum)"
    newMovements.take(SUMMARY_MAX_LINES).forEach { t ->
        lines += "${format("dd/MM", t.date)} · ${budgetNames[t.budgetId] ?: "?"} · ${t.title.trim()} · ${formatCents(cents(t.amount))}"
    }
    if (newMovements.size > SUMMARY_MAX_LINES) lines += "… e mais ${newMovements.size - SUMMARY_MAX_LINES} (vê na app)."

    // Envios entre fundos criados, alterados ou eliminados desde o último resumo.
    val changedOps = operations.filter { op ->
        op.kind == FundKind.ENVIO && maxOf(op.createdAt, op.updatedAt) > since && !(op.deleted && op.createdAt > since)
    }.sortedWith(compareBy<FundOperation> { it.date }.thenBy { it.createdAt })
    val fundGroupOf = funds.associate { it.id to it.groupId }
    lines += ""
    lines += "MOVIMENTOS NOS FUNDOS (${changedOps.size})"
    if (changedOps.isEmpty()) lines += "(nenhum)"
    changedOps.take(SUMMARY_MAX_LINES).forEach { op ->
        val group = (op.fromFundId ?: op.toFundId)?.let { fundGroupOf[it] }?.let { groupNames[it] }
        val change = when {
            op.deleted -> " · ELIMINADO"
            op.createdAt <= since -> " · alterado"
            else -> ""
        }
        lines += "${format("dd/MM", op.date)} · " + (group?.let { "$it · " } ?: "") +
            "${fundNames[op.fromFundId] ?: "?"} → ${fundNames[op.toFundId] ?: "?"} · ${formatCents(op.amountCents)}" +
            (op.note.trim().takeIf { it.isNotEmpty() }?.let { " · $it" } ?: "") + change
    }
    if (changedOps.size > SUMMARY_MAX_LINES) lines += "… e mais ${changedOps.size - SUMMARY_MAX_LINES} (vê na app)."

    if (notes.isNotEmpty()) { lines += ""; lines += notes }
    lines += ""
    lines += "Enviado pela app Carteira."

    val keepFrom = previousMonthStart(currentMonthStart(now))
    val next = SummaryState(
        sentAt = now,
        maxTransactionId = maxOf(previous?.maxTransactionId ?: 0L, transactions.maxOfOrNull { it.id } ?: 0L),
        budgetMovements = transactions.filter { isBudgetMovement(it) && it.date >= keepFrom }.map { it.id }.toSet()
    )
    return WeeklySummary(
        subject = "Carteira — resumo de ${format("dd/MM/yyyy", now)}",
        body = lines.joinToString("\n"),
        next = next,
        movementCount = newMovements.size + changedOps.size
    )
}
