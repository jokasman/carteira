package pt.carteira.app

import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import kotlin.math.abs

// Sincronização com o banco: chaves dos movimentos e deteção de repetidos (sem Android, testado).
//
// Cada movimento do banco fica com importKey "eb:<uid>:<resumo>" (lançado) ou "ebp:<uid>:<resumo>" (pendente). O uid
// é o da conta na sessão da Enable Banking e muda quando se desliga e volta a ligar o banco; o resumo (SHA-256 do id
// do movimento no banco, ou da data, valor e descrição) não muda. Por isso os repetidos comparam-se pela identidade
// (prefixo + resumo, sem o uid). Quando um movimento é dividido, as outras partes ficam com a mesma chave e um sufixo
// "#…" (splitPartKey): a identidade é a mesma e o valor do movimento é a soma das partes.

private const val DAY_MS = 86_400_000L

internal data class PreparedBankTransaction(val tx: BankTransaction, val signedCents: Long, val key: String, val pendingTwin: String?)

/** O que a sincronização vai fazer: movimentos novos, pendentes confirmados pelo banco e quantos já existiam. */
internal data class BankImportPlan(val fresh: List<PreparedBankTransaction>, val confirmations: List<FinanceTransaction>, val duplicates: Int)

private fun sha256(text: String) =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }

private fun bankCents(value: Double): Long = BigDecimal.valueOf(abs(value)).setScale(2, RoundingMode.HALF_UP).movePointRight(2).toLong()

/** Identidade de um movimento importado: a chave sem o uid da sessão do banco e sem o sufixo das partes de uma divisão. */
internal fun importIdentity(key: String?): String? {
    val base = key?.substringBefore('#')?.takeIf { it.isNotBlank() } ?: return null
    return if (base.startsWith("eb:") || base.startsWith("ebp:")) base.substringBefore(':') + ":" + base.substringAfterLast(':') else base
}

/** Chave da nova parte de um movimento dividido (null se o movimento não foi importado). */
internal fun splitPartKey(key: String?, suffix: String = java.util.UUID.randomUUID().toString().take(8)): String? =
    key?.takeIf { it.isNotBlank() }?.let { it.substringBefore('#') + "#" + suffix }

/** Chaves dos movimentos recebidos (o mesmo formato desde a 1.x: não mudar, senão os movimentos já importados voltam a entrar). */
internal fun bankImportKeys(incoming: List<BankTransaction>, uid: String): List<PreparedBankTransaction> {
    val occurrences = HashMap<String, Int>()
    return incoming.map { t ->
        val signed = if (t.amount < 0) -bankCents(t.amount) else bankCents(t.amount)
        val base = (if (t.pending) "P|" else "") + (t.id ?: "${t.date}|$signed|${normalizeMovementKey(t.description)}")
        val n = (occurrences[base] ?: 0) + 1
        occurrences[base] = n
        // Identidade que o mesmo movimento tinha quando estava pendente (só quando o banco lhe dá um id).
        val twin = if (!t.pending && t.id != null) "ebp:" + sha256("P|${t.id}|$n") else null
        PreparedBankTransaction(t, signed, (if (t.pending) "ebp:" else "eb:") + "$uid:" + sha256("$base|$n"), twin)
    }
}

/**
 * Compara os movimentos recebidos com os que já existem na conta (existing: da conta, desde alguns dias antes do mais
 * antigo recebido). Pela ordem:
 * 1. a mesma identidade (mesmo com outro uid, ou dividido) → repetido;
 * 2. um lançado que confirma um pendente já gravado (o mesmo id do banco, ou o mesmo valor até 7 dias de diferença):
 *    atualiza-se o mesmo registo (e as partes, se foi dividido), que mantém o orçamento escolhido;
 * 3. um movimento existente com o mesmo valor (a soma das partes, se foi dividido) até 4 dias de diferença → repetido
 *    (movimentos do CSV, manuais ou do banco com outro id). Cada existente só corresponde a um recebido.
 */
internal fun planBankImport(prepared: List<PreparedBankTransaction>, existing: List<FinanceTransaction>, accountId: Long): BankImportPlan {
    fun signedCents(t: FinanceTransaction): Long {
        val c = bankCents(t.amount)
        return when (t.kind) {
            "Despesa" -> -c
            "Receita" -> c
            "Transferência" -> if (t.accountId == accountId) -c else c
            else -> if (t.amount < 0) -c else c
        }
    }
    class Group(val identity: String?, val rows: List<FinanceTransaction>) {
        val signed = rows.sumOf { signedCents(it) }
        val date = rows.minOf { it.date }
        val pending = identity?.startsWith("ebp:") == true
    }
    // Só os movimentos desta conta contam pela chave (as transferências recebidas vêm do banco de outra conta).
    val own = existing.filter { it.accountId == accountId && importIdentity(it.importKey) != null }
    val groups = own.groupBy { importIdentity(it.importKey)!! }
        .map { (identity, rows) -> Group(identity, rows.sortedWith(compareBy<FinanceTransaction> { it.importKey!!.contains('#') }.thenBy { it.id })) } +
        (existing - own.toSet()).map { Group(null, listOf(it)) }
    val byIdentity = groups.filter { it.identity != null }.associateBy { it.identity!! }
    val pending = groups.filter { it.pending }.toMutableList()
    val pool = groups.filter { !it.pending }.toMutableList()
    var duplicates = 0
    val remaining = prepared.filter { p ->
        val group = byIdentity[importIdentity(p.key)] ?: return@filter true
        duplicates++
        pending.remove(group)
        pool.remove(group)
        false
    }
    val confirmations = mutableListOf<FinanceTransaction>()
    val fresh = remaining.filter { p ->
        if (!p.tx.pending) {
            val booked = bankDayToMillis(p.tx.date) ?: return@filter true
            val match = p.pendingTwin?.let { twin -> pending.firstOrNull { it.identity == twin } }
                ?: pending.filter { it.signed == p.signedCents && abs(it.date - booked) <= 7 * DAY_MS }.minByOrNull { abs(it.date - booked) }
            if (match != null) {
                pending.remove(match)
                confirmations += match.rows.mapIndexed { i, row ->
                    val key = if (i == 0) p.key else p.key + "#" + row.importKey!!.substringAfter('#', "parte$i")
                    // Sem divisão, fica o valor lançado (pode diferir do pendente, ex.: câmbio).
                    val amount = if (match.rows.size == 1 && (signedCents(row) < 0) == (p.signedCents < 0)) abs(p.signedCents) / 100.0 else row.amount
                    row.copy(importKey = key, date = booked, amount = amount)
                }
                return@filter false
            }
        }
        val days = listOfNotNull(bankDayToMillis(p.tx.date), bankDayToMillis(p.tx.bookingDate)).distinct()
        val match = pool.filter { g -> g.signed == p.signedCents && days.any { d -> abs(g.date - d) <= 4 * DAY_MS } }
            .minByOrNull { g -> days.minOf { d -> abs(g.date - d) } }
        if (match != null) { pool.remove(match); duplicates++; false } else true
    }
    return BankImportPlan(fresh, confirmations, duplicates)
}
