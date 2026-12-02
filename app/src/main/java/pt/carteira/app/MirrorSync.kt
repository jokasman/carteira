package pt.carteira.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

// Espelho no DebtMate (só consulta): a app envia uma cópia dos fundos, envios, histórico e do resumo dos
// orçamentos (limite e gasto por mês, sem movimentos). O código de ligação é gerado no DebtMate
// (Carteira → Partilha) e tem a forma "https://servidor#chave". A chave fica cifrada com o Android Keystore.

internal data class MirrorLink(val baseUrl: String, val token: String)

private const val PREFS = "carteira_prefs"
private const val LINK_KEY = "mirror_link"
private const val LAST_SYNC_KEY = "mirror_last_sync"
private const val LAST_ERROR_KEY = "mirror_last_error"
private const val LAST_HASH_KEY = "mirror_last_hash"
private const val MAX_BUDGET_MONTHS = 36

internal fun parseMirrorCode(code: String): MirrorLink? {
    val clean = code.trim()
    val index = clean.lastIndexOf('#')
    if (index <= 0) return null
    val url = clean.substring(0, index).trimEnd('/')
    val token = clean.substring(index + 1).trim()
    if (!url.startsWith("https://") || token.length < 20 || token.any { it.isWhitespace() }) return null
    return MirrorLink(url, token)
}

private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

internal fun loadMirrorLink(context: Context): MirrorLink? =
    prefs(context).getString(LINK_KEY, null)?.let(::decryptToken)?.let(::parseMirrorCode)

internal fun saveMirrorLink(context: Context, link: MirrorLink) {
    prefs(context).edit().putString(LINK_KEY, encryptToken("${link.baseUrl}#${link.token}"))
        .remove(LAST_HASH_KEY).remove(LAST_ERROR_KEY).remove(LAST_SYNC_KEY).apply()
}

internal fun clearMirrorLink(context: Context) {
    prefs(context).edit().remove(LINK_KEY).remove(LAST_HASH_KEY).remove(LAST_ERROR_KEY).remove(LAST_SYNC_KEY).apply()
}

internal data class MirrorStatus(val linked: Boolean, val lastSync: Long?, val lastError: String?)

internal fun mirrorStatus(context: Context): MirrorStatus {
    val p = prefs(context)
    return MirrorStatus(loadMirrorLink(context) != null, p.getLong(LAST_SYNC_KEY, 0L).takeIf { it > 0 }, p.getString(LAST_ERROR_KEY, null))
}

private fun monthKey(monthStart: Long): String = SimpleDateFormat("yyyy-MM", Locale.ROOT).format(java.util.Date(monthStart))

private fun monthStartOf(timestamp: Long): Long = Calendar.getInstance().apply {
    timeInMillis = timestamp
    set(Calendar.DAY_OF_MONTH, 1); set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
}.timeInMillis

private fun nextMonth(monthStart: Long): Long = Calendar.getInstance().apply { timeInMillis = monthStart; add(Calendar.MONTH, 1) }.timeInMillis

private fun cents(value: Double): Long = java.math.BigDecimal.valueOf(value).setScale(2, java.math.RoundingMode.HALF_UP).movePointRight(2).toLong()

/**
 * Constrói a cópia a enviar. Os orçamentos seguem o ecrã Orçamentos: limite do mês (histórico de limites),
 * gasto = despesas ativas associadas ao orçamento nesse mês (das transações indicadas), fechado e arquivado.
 */
internal fun buildMirrorSnapshot(
    groups: List<FundGroup>, funds: List<Fund>, operations: List<FundOperation>, audit: List<FundAudit>,
    budgets: List<Budget>, periods: List<BudgetPeriod>, closures: List<BudgetClosure>, transactions: List<FinanceTransaction>,
    now: Long = System.currentTimeMillis()
): JSONObject {
    val root = JSONObject()
    root.put("format", "carteira-mirror")
    root.put("version", 1)
    root.put("groups", JSONArray().apply {
        groups.filter { !it.deleted }.forEach { put(JSONObject().put("id", it.id).put("name", it.name).put("description", it.description).put("archived", it.archived)) }
    })
    root.put("funds", JSONArray().apply {
        funds.filter { !it.deleted }.forEach {
            put(JSONObject().put("id", it.id).put("group_id", it.groupId ?: JSONObject.NULL).put("name", it.name)
                .put("entity_type", it.entityType).put("note", it.note).put("archived", it.archived))
        }
    })
    root.put("envios", JSONArray().apply {
        operations.filter { !it.deleted && it.kind == FundKind.ENVIO }.sortedBy { it.date }.forEach {
            put(JSONObject().put("id", it.id).put("from", it.fromFundId).put("to", it.toFundId).put("amount_cents", it.amountCents)
                .put("date", it.date).put("created_at", it.createdAt).put("note", it.note))
        }
    })
    root.put("audit", JSONArray().apply {
        audit.sortedBy { it.createdAt }.forEach { a ->
            put(JSONObject().put("id", a.id).put("group_id", a.groupId ?: JSONObject.NULL).put("action", a.action).put("kind", a.kind)
                .put("from_name", a.fromName).put("to_name", a.toName).put("amount_cents", a.amountCents).put("note", a.note)
                .put("changes", JSONArray().apply { parseFundChanges(a.changes).forEach { (f, b, c) -> put(JSONArray().put(f).put(b).put(c)) } })
                .put("author", a.author).put("created_at", a.createdAt))
        }
    })
    root.put("budgets", JSONArray().apply {
        budgets.forEach { put(JSONObject().put("id", it.id.toString()).put("name", it.name).put("type", it.type).put("archived_from", it.archivedFromMonth?.let(::monthKey) ?: JSONObject.NULL)) }
    })
    val currentMonth = monthStartOf(now)
    val oldest = Calendar.getInstance().apply { timeInMillis = currentMonth; add(Calendar.MONTH, -(MAX_BUDGET_MONTHS - 1)) }.timeInMillis
    val spentByKey = HashMap<Pair<Long, Long>, Long>()
    transactions.filter { it.active && it.kind == "Despesa" && it.budgetId != null }.forEach { t ->
        val key = t.budgetId!! to monthStartOf(t.date)
        spentByKey[key] = (spentByKey[key] ?: 0L) + cents(kotlin.math.abs(t.amount))
    }
    val closed = closures.map { it.budgetId to it.monthStart }.toSet()
    root.put("budget_months", JSONArray().apply {
        budgets.forEach { budget ->
            val budgetPeriods = periods.filter { it.budgetId == budget.id }
            val firstUse = listOfNotNull(budgetPeriods.minOfOrNull { it.monthStart }, spentByKey.keys.filter { it.first == budget.id }.minOfOrNull { it.second }).minOrNull() ?: currentMonth
            var month = maxOf(monthStartOf(firstUse), oldest)
            while (month <= currentMonth) {
                val visible = budget.archivedFromMonth?.let { month < it } ?: true
                if (visible) {
                    val limit = budgetPeriods.filter { it.monthStart <= month }.maxByOrNull { it.monthStart }?.limitAmount ?: budget.limitAmount
                    put(JSONObject().put("budget_id", budget.id.toString()).put("month", monthKey(month)).put("limit_cents", cents(limit))
                        .put("spent_cents", spentByKey[budget.id to month] ?: 0L).put("closed", (budget.id to month) in closed))
                }
                month = nextMonth(month)
            }
        }
    })
    return root
}

/** Envia a cópia se mudou desde o último envio com sucesso. Devolve null (sucesso ou sem alterações) ou a mensagem de erro. */
internal fun uploadMirrorSnapshot(context: Context, link: MirrorLink, snapshot: JSONObject, force: Boolean = false): String? {
    val p = prefs(context)
    val content = snapshot.toString()
    val hash = content.hashCode().toString()
    if (!force && p.getString(LAST_HASH_KEY, null) == hash) return null
    val body = JSONObject(content).put("generated_at", isoNow()).toString().toByteArray(Charsets.UTF_8)
    val error = try {
        val connection = (URL("${link.baseUrl}/api/mirror/snapshot").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15000; readTimeout = 30000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Authorization", "Bearer ${link.token}")
        }
        try {
            connection.outputStream.use { it.write(body) }
            when (val code = connection.responseCode) {
                in 200..299 -> null
                401 -> "O código de ligação foi revogado ou substituído. Gera um novo no DebtMate."
                413 -> "Os dados são demasiado grandes para o espelho."
                else -> "O DebtMate respondeu com o erro $code."
            }
        } finally { connection.disconnect() }
    } catch (e: Exception) {
        "Sem ligação ao DebtMate (${e.javaClass.simpleName})."
    }
    p.edit().apply {
        if (error == null) { putString(LAST_HASH_KEY, hash); putLong(LAST_SYNC_KEY, System.currentTimeMillis()); remove(LAST_ERROR_KEY) }
        else putString(LAST_ERROR_KEY, error)
    }.apply()
    return error
}

private fun isoNow(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(java.util.Date())
