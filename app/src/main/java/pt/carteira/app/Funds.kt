package pt.carteira.app

import androidx.room.ColumnInfo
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

/** Grupo de fundos (equivalente ao grupo do DebtMate). As dívidas só existem entre fundos do mesmo grupo. */
@Entity(tableName = "fund_groups")
data class FundGroup(
    @PrimaryKey val id: String,
    val name: String,
    val description: String = "",
    val archived: Boolean = false,
    val sourceRef: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val deleted: Boolean = false
)

@Entity(tableName = "funds", indices = [Index(value = ["groupId"])])
data class Fund(
    @PrimaryKey val id: String,
    val name: String,
    val note: String = "",
    val archived: Boolean = false,
    val sourceRef: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val deleted: Boolean = false,
    val groupId: String? = null,
    /** Como no DebtMate: person, account, company ou other. */
    @ColumnInfo(defaultValue = "account") val entityType: String = "account"
)

object FundEntityType {
    val all = listOf("person", "account", "company", "other")
    fun label(type: String) = when (type) {
        "person" -> "Pessoa"
        "account" -> "Conta"
        "company" -> "Empresa"
        else -> "Outro"
    }
    fun normalize(type: String?) = type?.takeIf { it in all } ?: "other"
}

/**
 * Histórico imutável (como o audit log do DebtMate): uma linha por criação, edição ou eliminação.
 * fromName/toName seguem o DebtMate: devedor → credor nas dívidas, quem paga → quem recebe nos pagamentos.
 * changes: uma alteração por linha, "campo\tantes\tdepois".
 */
@Entity(tableName = "fund_audit", indices = [Index(value = ["groupId"]), Index(value = ["sourceRef"], unique = true)])
data class FundAudit(
    @PrimaryKey val id: String,
    val groupId: String?,
    val action: String,
    val kind: String,
    val recordId: String?,
    val fromName: String,
    val toName: String,
    val amountCents: Long,
    val note: String = "",
    val changes: String = "",
    val author: String = "",
    val sourceRef: String? = null,
    val createdAt: Long
)

object FundAuditAction {
    const val CREATED = "created"
    const val UPDATED = "updated"
    const val DELETED = "deleted"
}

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
        EMPRESTIMO -> "Dívida"
        LIQUIDACAO -> "Pagamento"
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
    val byId = funds.filter { !it.deleted }.associateBy { it.id }
    fun name(id: String?) = id?.let { byId[it]?.name } ?: "?"
    val active = operations.filter { !it.deleted }
    active.forEach { op ->
        if (op.amountCents <= 0) return "O montante tem de ser pelo menos 0,01 €."
        val structureOk = when (op.kind) {
            FundKind.ENTRADA -> op.fromFundId == null && op.toFundId != null && op.movesMoney
            FundKind.SAIDA -> op.fromFundId != null && op.toFundId == null && op.movesMoney
            FundKind.EMPRESTIMO, FundKind.LIQUIDACAO -> op.fromFundId != null && op.toFundId != null && op.fromFundId != op.toFundId
            else -> false
        }
        if (!structureOk) return "Operação inválida: escolhe fundos diferentes e adequados ao tipo de operação."
        listOfNotNull(op.fromFundId, op.toFundId).forEach { if (it !in byId) return "Um dos fundos escolhidos já não existe." }
        if (op.fromFundId != null && op.toFundId != null && byId[op.fromFundId]?.groupId != byId[op.toFundId]?.groupId)
            return "${name(op.fromFundId)} e ${name(op.toFundId)} pertencem a grupos diferentes."
    }
    val cash = HashMap<String, Long>()
    val pairs = HashMap<Pair<String, String>, Long>()
    active.groupBy { fundDayStart(it.date) }.toSortedMap().forEach { (day, dayOps) ->
        dayOps.sortedWith(compareBy<FundOperation> { kindOrder(it.kind) }.thenBy { it.createdAt }.thenBy { it.id }).forEach { op ->
            // Pagamentos que movimentam saldos não podem exceder a dívida; os que só contam para a dívida seguem o DebtMate (sem limite).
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

/**
 * Modo simplificado do DebtMate: a partir do saldo de dívidas de cada fundo (a receber − a pagar),
 * propõe o menor número de pagamentos (maiores devedores pagam aos maiores credores).
 */
fun simplifyFundDebts(funds: List<Fund>, ledger: FundLedger): List<FundDebt> {
    val net = funds.associate { it.id to ledger.balance(it.id).let { b -> b.toReceiveCents - b.toPayCents } }
    val debtors = net.filter { it.value < 0 }.map { it.key to -it.value }.sortedWith(compareByDescending<Pair<String, Long>> { it.second }.thenBy { it.first }).toMutableList()
    val creditors = net.filter { it.value > 0 }.map { it.key to it.value }.sortedWith(compareByDescending<Pair<String, Long>> { it.second }.thenBy { it.first }).toMutableList()
    val result = mutableListOf<FundDebt>()
    var i = 0; var j = 0
    while (i < debtors.size && j < creditors.size) {
        val amount = minOf(debtors[i].second, creditors[j].second)
        if (amount > 0) result += FundDebt(debtors[i].first, creditors[j].first, amount)
        debtors[i] = debtors[i].first to debtors[i].second - amount
        creditors[j] = creditors[j].first to creditors[j].second - amount
        if (debtors[i].second == 0L) i++
        if (creditors[j].second == 0L) j++
    }
    return result
}

/** Partes no estilo do DebtMate: (devedor ou quem paga, credor ou quem recebe). */
fun fundAuditParties(op: FundOperation): Pair<String?, String?> = when (op.kind) {
    FundKind.EMPRESTIMO -> op.toFundId to op.fromFundId
    else -> op.fromFundId to op.toFundId
}

/** Alterações entre duas versões de uma operação, no formato de FundAudit.changes. */
fun describeFundChanges(before: FundOperation, after: FundOperation, fundName: (String?) -> String): String {
    val lines = mutableListOf<Triple<String, String, String>>()
    fun add(field: String, a: String, b: String) { if (a != b) lines += Triple(field, a, b) }
    add("tipo", FundKind.label(before.kind), FundKind.label(after.kind))
    val (bFrom, bTo) = fundAuditParties(before)
    val (aFrom, aTo) = fundAuditParties(after)
    val firstLabel = when (after.kind) { FundKind.EMPRESTIMO -> "devedor"; FundKind.LIQUIDACAO -> "quem pagou"; else -> "fundo" }
    val secondLabel = when (after.kind) { FundKind.EMPRESTIMO -> "credor"; else -> "quem recebeu" }
    add(firstLabel, bFrom?.let(fundName) ?: bTo?.let(fundName).orEmpty(), aFrom?.let(fundName) ?: aTo?.let(fundName).orEmpty())
    if (after.kind == FundKind.EMPRESTIMO || after.kind == FundKind.LIQUIDACAO) add(secondLabel, bTo?.let(fundName).orEmpty(), aTo?.let(fundName).orEmpty())
    add("valor", formatCents(before.amountCents), formatCents(after.amountCents))
    add("data", formatDay(before.date), formatDay(after.date))
    add("nota", before.note, after.note)
    add("movimenta saldos", if (before.movesMoney) "sim" else "não", if (after.movesMoney) "sim" else "não")
    return lines.joinToString("\n") { (f, a, b) -> "$f\t$a\t$b" }
}

fun parseFundChanges(changes: String): List<Triple<String, String, String>> =
    changes.lines().mapNotNull { line -> line.split('\t').takeIf { it.size == 3 }?.let { Triple(it[0], it[1], it[2]) } }

/** Descrição de uma operação vista a partir de um fundo (ex.: "Deve a Carro"). */
fun describeFundOperation(op: FundOperation, perspectiveFundId: String?, fundName: (String?) -> String): String = when (op.kind) {
    FundKind.ENTRADA -> if (perspectiveFundId == null) "Entrada em ${fundName(op.toFundId)}" else "Entrada"
    FundKind.SAIDA -> if (perspectiveFundId == null) "Saída de ${fundName(op.fromFundId)}" else "Saída"
    // Como no DebtMate: "X deve a Y" e "X pagou a Y".
    FundKind.EMPRESTIMO -> when (perspectiveFundId) {
        op.toFundId -> "Deve a ${fundName(op.fromFundId)}"
        op.fromFundId -> "${fundName(op.toFundId)} deve"
        else -> "${fundName(op.toFundId)} deve a ${fundName(op.fromFundId)}"
    }
    FundKind.LIQUIDACAO -> when (perspectiveFundId) {
        op.fromFundId -> "Pagou a ${fundName(op.toFundId)}"
        op.toFundId -> "${fundName(op.fromFundId)} pagou"
        else -> "${fundName(op.fromFundId)} pagou a ${fundName(op.toFundId)}"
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
