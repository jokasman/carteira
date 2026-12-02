package pt.carteira.app

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import java.math.BigDecimal
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Fundos: contas virtuais entre as quais se fazem envios. Quem recebe fica a dever a quem enviou;
// o saldo de cada fundo é o que tem a receber menos o que deve (pode ser negativo). Não há valor "real".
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
 * fromName → toName: quem enviou → quem recebeu (as entradas antigas podem ter outros tipos).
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

/** Envio: fromFundId envia amountCents a toFundId, que passa a dever esse valor a fromFundId. */
@Entity(
    tableName = "fund_operations",
    indices = [Index(value = ["fromFundId"]), Index(value = ["toFundId"]), Index(value = ["sourceRef"], unique = true)]
)
data class FundOperation(
    @PrimaryKey val id: String,
    val kind: String = FundKind.ENVIO,
    val fromFundId: String?,
    val toFundId: String?,
    val amountCents: Long,
    val date: Long,
    val note: String = "",
    /** Sem uso desde que os fundos deixaram de ter valor real; mantido por compatibilidade da base de dados. */
    val movesMoney: Boolean = true,
    val sourceRef: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val deleted: Boolean = false
)

object FundKind {
    const val ENVIO = "ENVIO"
    // Tipos antigos (até 1.11.0), convertidos na migração 14→15 e ainda presentes em histórico antigo.
    const val ENTRADA = "ENTRADA"
    const val SAIDA = "SAIDA"
    const val EMPRESTIMO = "EMPRESTIMO"
    const val LIQUIDACAO = "LIQUIDACAO"
    fun label(kind: String) = when (kind) {
        ENVIO -> "Envio"
        ENTRADA -> "Entrada"
        SAIDA -> "Saída"
        EMPRESTIMO -> "Dívida"
        LIQUIDACAO -> "Pagamento"
        else -> kind
    }
}

/** Saldo = a receber − a pagar (já compensado entre cada par de fundos). */
data class FundBalance(val fundId: String, val toReceiveCents: Long, val toPayCents: Long) {
    val netCents: Long get() = toReceiveCents - toPayCents
}

/** debtorId deve amountCents a creditorId (já compensado entre os dois fundos). */
data class FundDebt(val debtorId: String, val creditorId: String, val amountCents: Long)

data class FundLedger(val balances: Map<String, FundBalance>, val debts: List<FundDebt>) {
    fun balance(fundId: String) = balances[fundId] ?: FundBalance(fundId, 0, 0)
    /** Quanto debtorId deve atualmente a creditorId (0 se nada). */
    fun owed(debtorId: String, creditorId: String) =
        debts.firstOrNull { it.debtorId == debtorId && it.creditorId == creditorId }?.amountCents ?: 0L
}

private fun pairKey(a: String, b: String) = if (a < b) a to b else b to a

fun computeFundLedger(funds: List<Fund>, operations: List<FundOperation>): FundLedger {
    // Valor com sinal do par: positivo = first deve a second.
    val pairs = HashMap<Pair<String, String>, Long>()
    operations.filter { !it.deleted && it.kind == FundKind.ENVIO }.forEach { op ->
        val from = op.fromFundId ?: return@forEach
        val to = op.toFundId ?: return@forEach
        if (from == to) return@forEach
        val key = pairKey(to, from)
        pairs[key] = (pairs[key] ?: 0L) + if (key.first == to) op.amountCents else -op.amountCents
    }
    val debts = pairs.mapNotNull { (key, value) ->
        when {
            value > 0 -> FundDebt(key.first, key.second, value)
            value < 0 -> FundDebt(key.second, key.first, -value)
            else -> null
        }
    }.sortedWith(compareByDescending<FundDebt> { it.amountCents }.thenBy { it.debtorId }.thenBy { it.creditorId })
    val ids = funds.filter { !it.deleted }.map { it.id }.toSet() + debts.flatMap { listOf(it.debtorId, it.creditorId) }
    val balances = ids.associateWith { id ->
        FundBalance(
            fundId = id,
            toReceiveCents = debts.filter { it.creditorId == id }.sumOf { it.amountCents },
            toPayCents = debts.filter { it.debtorId == id }.sumOf { it.amountCents }
        )
    }
    return FundLedger(balances, debts)
}

internal fun formatCents(cents: Long): String =
    NumberFormat.getCurrencyInstance(Locale("pt", "PT")).format(BigDecimal.valueOf(cents, 2))

private fun formatDay(timestamp: Long) = SimpleDateFormat("dd/MM/yyyy", Locale("pt", "PT")).format(Date(timestamp))

/**
 * Valida o conjunto de envios. Devolve null se estiver tudo certo ou a mensagem de erro.
 * Não há limites de saldo: os saldos podem ficar negativos.
 */
fun validateFundOperations(funds: List<Fund>, operations: List<FundOperation>): String? {
    val byId = funds.filter { !it.deleted }.associateBy { it.id }
    fun name(id: String?) = id?.let { byId[it]?.name } ?: "?"
    operations.filter { !it.deleted }.forEach { op ->
        if (op.kind != FundKind.ENVIO) return "Operação inválida."
        if (op.amountCents <= 0) return "O valor tem de ser pelo menos 0,01 €."
        if (op.fromFundId == null || op.toFundId == null || op.fromFundId == op.toFundId) return "Escolhe dois fundos diferentes."
        if (op.fromFundId !in byId || op.toFundId !in byId) return "Um dos fundos escolhidos já não existe."
        if (byId[op.fromFundId]?.groupId != byId[op.toFundId]?.groupId) return "${name(op.fromFundId)} e ${name(op.toFundId)} pertencem a grupos diferentes."
    }
    return null
}

/**
 * Modo simplificado do DebtMate: a partir do saldo de cada fundo,
 * propõe o menor número de envios para acertar tudo (maiores devedores enviam aos maiores credores).
 */
fun simplifyFundDebts(funds: List<Fund>, ledger: FundLedger): List<FundDebt> {
    val net = funds.associate { it.id to ledger.balance(it.id).netCents }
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

/** Alterações entre duas versões de um envio, no formato de FundAudit.changes. */
fun describeFundChanges(before: FundOperation, after: FundOperation, fundName: (String?) -> String): String {
    val lines = mutableListOf<Triple<String, String, String>>()
    fun add(field: String, a: String, b: String) { if (a != b) lines += Triple(field, a, b) }
    add("enviou", fundName(before.fromFundId), fundName(after.fromFundId))
    add("recebeu", fundName(before.toFundId), fundName(after.toFundId))
    add("valor", formatCents(before.amountCents), formatCents(after.amountCents))
    add("data", formatDay(before.date), formatDay(after.date))
    add("nota", before.note, after.note)
    return lines.joinToString("\n") { (f, a, b) -> "$f\t$a\t$b" }
}

fun parseFundChanges(changes: String): List<Triple<String, String, String>> =
    changes.lines().mapNotNull { line -> line.split('\t').takeIf { it.size == 3 }?.let { Triple(it[0], it[1], it[2]) } }

/** Descrição de um envio vista a partir de um fundo. */
fun describeFundOperation(op: FundOperation, perspectiveFundId: String?, fundName: (String?) -> String): String = when (perspectiveFundId) {
    op.fromFundId -> "Enviou a ${fundName(op.toFundId)}"
    op.toFundId -> "Recebeu de ${fundName(op.fromFundId)}"
    else -> "${fundName(op.fromFundId)} enviou a ${fundName(op.toFundId)}"
}

/**
 * Saldo do fundo logo a seguir a cada envio (id do envio -> saldo), por ordem cronológica:
 * data, depois ordem de registo. Envios na mesma data contam pela ordem em que foram registados.
 */
fun fundRunningBalances(fundId: String, operations: List<FundOperation>): Map<String, Long> {
    var balance = 0L
    return operations.filter { !it.deleted && it.kind == FundKind.ENVIO && (it.fromFundId == fundId || it.toFundId == fundId) }
        .sortedWith(compareBy<FundOperation> { it.date }.thenBy { it.createdAt }.thenBy { it.id })
        .associate { op -> balance += fundBalanceEffect(op, fundId); op.id to balance }
}

/** Efeito de um envio no saldo de um fundo: quem envia fica a receber (+), quem recebe fica a dever (−). */
fun fundBalanceEffect(op: FundOperation, fundId: String): Long = when {
    op.kind != FundKind.ENVIO -> 0L
    op.fromFundId == fundId -> op.amountCents
    op.toFundId == fundId -> -op.amountCents
    else -> 0L
}
