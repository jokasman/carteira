package pt.carteira.app

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import java.math.BigDecimal
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

// Fundos: dinheiro posto de parte para um fim (ex.: manutenção do carro), separado dos movimentos do banco.
// Os identificadores são UUID e cada registo guarda updatedAt/deleted para poder ser espelhado noutro serviço.

@Entity(tableName = "funds")
data class Fund(
    @PrimaryKey val id: String,
    val name: String,
    val note: String = "",
    val archived: Boolean = false,
    val sourceRef: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val deleted: Boolean = false
)

/**
 * ENTRADA: toFundId recebe dinheiro de fora.
 * SAIDA: fromFundId gasta dinheiro.
 * EMPRESTIMO: fromFundId empresta a toFundId; toFundId fica a dever a fromFundId.
 * LIQUIDACAO: fromFundId (devedor) devolve a toFundId (credor).
 * movesMoney=false: registo importado que só conta para as dívidas, sem mexer nos saldos.
 */
@Entity(
    tableName = "fund_operations",
    indices = [Index(value = ["fromFundId"]), Index(value = ["toFundId"]), Index(value = ["sourceRef"], unique = true)]
)
data class FundOperation(
    @PrimaryKey val id: String,
    val kind: String,
    val fromFundId: String?,
    val toFundId: String?,
    val amountCents: Long,
    val date: Long,
    val note: String = "",
    val movesMoney: Boolean = true,
    val sourceRef: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val deleted: Boolean = false
)

object FundKind {
    const val ENTRADA = "ENTRADA"
    const val SAIDA = "SAIDA"
    const val EMPRESTIMO = "EMPRESTIMO"
    const val LIQUIDACAO = "LIQUIDACAO"
    val all = listOf(ENTRADA, SAIDA, EMPRESTIMO, LIQUIDACAO)
    fun label(kind: String) = when (kind) {
        ENTRADA -> "Entrada"
        SAIDA -> "Saída"
        EMPRESTIMO -> "Empréstimo"
        LIQUIDACAO -> "Liquidação"
        else -> kind
    }
}

data class FundBalance(val fundId: String, val cashCents: Long, val toReceiveCents: Long, val toPayCents: Long) {
    val netCents: Long get() = cashCents + toReceiveCents - toPayCents
}

/** debtorId deve amountCents a creditorId (já compensado entre os dois fundos). */
data class FundDebt(val debtorId: String, val creditorId: String, val amountCents: Long)

data class FundLedger(val balances: Map<String, FundBalance>, val debts: List<FundDebt>) {
    fun balance(fundId: String) = balances[fundId] ?: FundBalance(fundId, 0, 0, 0)
    /** Quanto debtorId deve atualmente a creditorId (0 se nada). */
    fun owed(debtorId: String, creditorId: String) =
        debts.firstOrNull { it.debtorId == debtorId && it.creditorId == creditorId }?.amountCents ?: 0L
}

private fun pairKey(a: String, b: String) = if (a < b) a to b else b to a

/** Valor com sinal do par: positivo = first deve a second. */
private fun MutableMap<Pair<String, String>, Long>.addOwed(debtor: String, creditor: String, cents: Long) {
    val key = pairKey(debtor, creditor)
    val signed = if (key.first == debtor) cents else -cents
    this[key] = (this[key] ?: 0L) + signed
}

private fun Map<Pair<String, String>, Long>.owedBetween(debtor: String, creditor: String): Long {
    val key = pairKey(debtor, creditor)
    val value = this[key] ?: 0L
    return if (key.first == debtor) value else -value
}

/** Efeito de uma operação nas dívidas: quem passa a dever (ou deixa de dever) a quem. */
private fun applyDebt(pairs: MutableMap<Pair<String, String>, Long>, op: FundOperation) {
    val from = op.fromFundId ?: return
    val to = op.toFundId ?: return
    when (op.kind) {
        FundKind.EMPRESTIMO -> pairs.addOwed(debtor = to, creditor = from, cents = op.amountCents)
        FundKind.LIQUIDACAO -> pairs.addOwed(debtor = from, creditor = to, cents = -op.amountCents)
    }
}

private fun applyCash(cash: MutableMap<String, Long>, op: FundOperation) {
    if (!op.movesMoney) return
    op.fromFundId?.let { cash[it] = (cash[it] ?: 0L) - op.amountCents }
    op.toFundId?.let { cash[it] = (cash[it] ?: 0L) + op.amountCents }
}

fun computeFundLedger(funds: List<Fund>, operations: List<FundOperation>): FundLedger {
    val cash = HashMap<String, Long>()
    val pairs = HashMap<Pair<String, String>, Long>()
    operations.filter { !it.deleted }.forEach { op ->
        applyCash(cash, op)
        applyDebt(pairs, op)
    }
    val debts = pairs.mapNotNull { (key, value) ->
        when {
            value > 0 -> FundDebt(key.first, key.second, value)
            value < 0 -> FundDebt(key.second, key.first, -value)
            else -> null
        }
    }.sortedWith(compareByDescending<FundDebt> { it.amountCents }.thenBy { it.debtorId }.thenBy { it.creditorId })
    val ids = funds.filter { !it.deleted }.map { it.id }.toSet() + cash.keys + debts.flatMap { listOf(it.debtorId, it.creditorId) }
    val balances = ids.associateWith { id ->
        FundBalance(
            fundId = id,
            cashCents = cash[id] ?: 0L,
            toReceiveCents = debts.filter { it.creditorId == id }.sumOf { it.amountCents },
            toPayCents = debts.filter { it.debtorId == id }.sumOf { it.amountCents }
        )
    }
    return FundLedger(balances, debts)
}

internal fun fundDayStart(timestamp: Long): Long = Calendar.getInstance().apply {
    timeInMillis = timestamp
    set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
}.timeInMillis

internal fun formatCents(cents: Long): String =
    NumberFormat.getCurrencyInstance(Locale("pt", "PT")).format(BigDecimal.valueOf(cents, 2))

private fun formatDay(timestamp: Long) = SimpleDateFormat("dd/MM/yyyy", Locale("pt", "PT")).format(Date(timestamp))

/** Ordem dentro do mesmo dia: primeiro o que entra, depois empréstimos, liquidações e por fim as saídas. */
private fun kindOrder(kind: String) = when (kind) {
    FundKind.ENTRADA -> 0
    FundKind.EMPRESTIMO -> 1
    FundKind.LIQUIDACAO -> 2
    else -> 3
}

/**
 * Valida o conjunto completo de operações. Devolve null se estiver tudo certo ou a mensagem de erro.
 * Regras: estrutura de cada operação, fundos existentes, saldo real nunca negativo no fim de cada dia
 * e liquidações nunca superiores ao que o devedor deve ao credor nesse momento.
 */
fun validateFundOperations(funds: List<Fund>, operations: List<FundOperation>): String? {
    val names = funds.filter { !it.deleted }.associate { it.id to it.name }
    fun name(id: String?) = id?.let { names[it] } ?: "?"
    val active = operations.filter { !it.deleted }
    active.forEach { op ->
        if (op.amountCents <= 0) return "O montante tem de ser pelo menos 0,01 €."
        val structureOk = when (op.kind) {
            FundKind.ENTRADA -> op.fromFundId == null && op.toFundId != null
            FundKind.SAIDA -> op.fromFundId != null && op.toFundId == null
            FundKind.EMPRESTIMO, FundKind.LIQUIDACAO -> op.fromFundId != null && op.toFundId != null && op.fromFundId != op.toFundId
            else -> false
        }
        if (!structureOk) return "Operação inválida: escolhe fundos diferentes e adequados ao tipo de operação."
        listOfNotNull(op.fromFundId, op.toFundId).forEach { if (it !in names) return "Um dos fundos escolhidos já não existe." }
    }
    val cash = HashMap<String, Long>()
    val pairs = HashMap<Pair<String, String>, Long>()
    active.groupBy { fundDayStart(it.date) }.toSortedMap().forEach { (day, dayOps) ->
        dayOps.sortedWith(compareBy<FundOperation> { kindOrder(it.kind) }.thenBy { it.createdAt }.thenBy { it.id }).forEach { op ->
            if (op.kind == FundKind.LIQUIDACAO && op.movesMoney) {
                val owed = pairs.owedBetween(op.fromFundId!!, op.toFundId!!)
                if (op.amountCents > owed) {
                    return if (owed <= 0) "Em ${formatDay(day)}, ${name(op.fromFundId)} não devia nada a ${name(op.toFundId)}."
                    else "Em ${formatDay(day)}, ${name(op.fromFundId)} só devia ${formatCents(owed)} a ${name(op.toFundId)}."
                }
            }
            applyCash(cash, op)
            applyDebt(pairs, op)
        }
        cash.entries.firstOrNull { it.value < 0 }?.let { (fundId, cents) ->
            return "${name(fundId)} ficaria com saldo negativo em ${formatDay(day)} (${formatCents(cents)})."
        }
    }
    return null
}

/** Descrição de uma operação vista a partir de um fundo (ex.: "Empréstimo para Férias"). */
fun describeFundOperation(op: FundOperation, perspectiveFundId: String?, fundName: (String?) -> String): String = when (op.kind) {
    FundKind.ENTRADA -> if (perspectiveFundId == null) "Entrada em ${fundName(op.toFundId)}" else "Entrada"
    FundKind.SAIDA -> if (perspectiveFundId == null) "Saída de ${fundName(op.fromFundId)}" else "Saída"
    FundKind.EMPRESTIMO -> when (perspectiveFundId) {
        op.fromFundId -> "Empréstimo a ${fundName(op.toFundId)}"
        op.toFundId -> "Empréstimo de ${fundName(op.fromFundId)}"
        else -> "${fundName(op.fromFundId)} emprestou a ${fundName(op.toFundId)}"
    }
    FundKind.LIQUIDACAO -> when (perspectiveFundId) {
        op.fromFundId -> "Devolução a ${fundName(op.toFundId)}"
        op.toFundId -> "Devolução de ${fundName(op.fromFundId)}"
        else -> "${fundName(op.fromFundId)} devolveu a ${fundName(op.toFundId)}"
    }
    else -> op.kind
}

/** Efeito no saldo real do fundo (0 para registos importados ou operações de outros fundos). */
fun fundCashEffect(op: FundOperation, fundId: String): Long = when {
    !op.movesMoney -> 0L
    op.toFundId == fundId -> op.amountCents
    op.fromFundId == fundId -> -op.amountCents
    else -> 0L
}
