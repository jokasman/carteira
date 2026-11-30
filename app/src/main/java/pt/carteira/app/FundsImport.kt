package pt.carteira.app

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

// Importação única de um grupo do DebtMate (ficheiro "Exportar para a Carteira").
// Entidades -> fundos; dívidas -> empréstimos; pagamentos -> liquidações.
// Os registos importados só contam para as dívidas: os saldos reais começam no "saldo inicial" indicado.

internal data class DebtMateEntity(val id: String, val name: String, val note: String)
internal data class DebtMateRecord(val id: String, val fromId: String, val toId: String, val amountCents: Long, val date: Long, val note: String)
internal data class DebtMateExport(
    val groupId: String,
    val groupName: String,
    val entities: List<DebtMateEntity>,
    /** fromId = devedor, toId = credor */
    val debts: List<DebtMateRecord>,
    /** fromId = quem paga, toId = quem recebe */
    val payments: List<DebtMateRecord>,
    val skipped: Int
)

internal const val DEBTMATE_EXPORT_FORMAT = "debtmate-group-export"

internal fun debtMateEntityRef(id: String) = "debtmate:entity:$id"
internal fun debtMateDebtRef(id: String) = "debtmate:debt:$id"
internal fun debtMatePaymentRef(id: String) = "debtmate:payment:$id"

internal fun parseDebtMateDate(value: String?): Long? {
    if (value.isNullOrBlank()) return null
    return runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }.getOrNull()
        ?: runCatching { LocalDateTime.parse(value).toInstant(ZoneOffset.UTC).toEpochMilli() }.getOrNull()
}

private fun amountToCents(value: Any?): Long? {
    val decimal = when (value) {
        is Number -> runCatching { BigDecimal(value.toString()) }.getOrNull()
        is String -> value.replace(',', '.').toBigDecimalOrNull()
        else -> null
    } ?: return null
    return runCatching { decimal.setScale(2, RoundingMode.HALF_UP).movePointRight(2).longValueExact() }.getOrNull()
}

private fun JSONObject.text(name: String): String = if (isNull(name)) "" else optString(name, "").trim()

internal fun parseDebtMateExport(raw: String): DebtMateExport {
    val root = runCatching { JSONObject(raw) }.getOrElse { error("O ficheiro não é um JSON válido.") }
    if (root.optString("format") != DEBTMATE_EXPORT_FORMAT) error("Este ficheiro não é uma exportação do DebtMate. Usa \"Exportar para a Carteira\" no grupo.")
    if (root.optInt("version", 0) != 1) error("Versão da exportação do DebtMate não suportada.")
    val group = root.optJSONObject("group") ?: error("A exportação não indica o grupo.")
    val entitiesJson = root.optJSONArray("entities") ?: JSONArray()
    val entities = (0 until entitiesJson.length()).mapNotNull { i ->
        val e = entitiesJson.optJSONObject(i) ?: return@mapNotNull null
        val id = e.text("entity_id"); val name = e.text("name")
        if (id.isBlank() || name.isBlank()) null else DebtMateEntity(id, name.take(60), e.text("note"))
    }.distinctBy { it.id }
    val entityIds = entities.map { it.id }.toSet()
    var skipped = 0
    fun records(name: String, idField: String, fromField: String, toField: String, amountField: String): List<DebtMateRecord> {
        val array = root.optJSONArray(name) ?: JSONArray()
        return (0 until array.length()).mapNotNull { i ->
            val r = array.optJSONObject(i)
            if (r == null || r.optBoolean("deleted", false)) return@mapNotNull null
            val id = r.text(idField); val from = r.text(fromField); val to = r.text(toField)
            val cents = amountToCents(if (r.isNull(amountField)) null else r.opt(amountField))
            val date = parseDebtMateDate(r.text("created_at"))
            if (id.isBlank() || from !in entityIds || to !in entityIds || from == to || cents == null || cents <= 0 || date == null) {
                skipped++; null
            } else DebtMateRecord(id, from, to, cents, date, r.text("note"))
        }.distinctBy { it.id }
    }
    val debts = records("debts", "debt_id", "debtor_id", "creditor_id", "original_amount")
    val payments = records("payments", "payment_id", "payer_id", "receiver_id", "amount")
    return DebtMateExport(group.text("group_id"), group.text("name").ifBlank { "DebtMate" }, entities, debts, payments, skipped)
}

internal data class DebtMateImportPlan(
    val newFunds: List<Fund>,
    /** Fundos já existentes reutilizados (importação repetida). */
    val reusedFunds: List<Fund>,
    val operations: List<FundOperation>,
    val alreadyImported: Int
)

/**
 * Prepara os registos a gravar. initialBalances: entity_id -> saldo real atual (cêntimos), só para fundos novos.
 * Repetir a importação não duplica fundos nem registos (sourceRef).
 */
internal fun planDebtMateImport(
    data: DebtMateExport,
    existingFunds: List<Fund>,
    existingOperations: List<FundOperation>,
    initialBalances: Map<String, Long>,
    now: Long = System.currentTimeMillis(),
    newId: () -> String = { UUID.randomUUID().toString() }
): DebtMateImportPlan {
    val byRef = existingFunds.filter { !it.deleted && it.sourceRef != null }.associateBy { it.sourceRef!! }
    val usedNames = existingFunds.filter { !it.deleted }.map { it.name.lowercase() }.toMutableSet()
    val newFunds = mutableListOf<Fund>()
    val reused = mutableListOf<Fund>()
    val fundIdByEntity = data.entities.associate { entity ->
        val existing = byRef[debtMateEntityRef(entity.id)]
        if (existing != null) { reused += existing; entity.id to existing.id }
        else {
            var name = entity.name
            var n = 2
            while (name.lowercase() in usedNames) name = "${entity.name} ($n)".also { n++ }
            usedNames += name.lowercase()
            val fund = Fund(id = newId(), name = name, note = entity.note, sourceRef = debtMateEntityRef(entity.id), createdAt = now, updatedAt = now)
            newFunds += fund
            entity.id to fund.id
        }
    }
    val existingRefs = existingOperations.mapNotNull { it.sourceRef }.toSet()
    var already = 0
    val ops = mutableListOf<FundOperation>()
    data.debts.forEach { d ->
        val ref = debtMateDebtRef(d.id)
        if (ref in existingRefs) { already++; return@forEach }
        // Devedor deve ao credor: o credor "emprestou" ao devedor.
        ops += FundOperation(id = newId(), kind = FundKind.EMPRESTIMO, fromFundId = fundIdByEntity[d.toId], toFundId = fundIdByEntity[d.fromId],
            amountCents = d.amountCents, date = d.date, note = d.note, movesMoney = false, sourceRef = ref, createdAt = now, updatedAt = now)
    }
    data.payments.forEach { p ->
        val ref = debtMatePaymentRef(p.id)
        if (ref in existingRefs) { already++; return@forEach }
        ops += FundOperation(id = newId(), kind = FundKind.LIQUIDACAO, fromFundId = fundIdByEntity[p.fromId], toFundId = fundIdByEntity[p.toId],
            amountCents = p.amountCents, date = p.date, note = p.note, movesMoney = false, sourceRef = ref, createdAt = now, updatedAt = now)
    }
    val newByEntity = newFunds.associateBy { fund -> data.entities.first { debtMateEntityRef(it.id) == fund.sourceRef }.id }
    initialBalances.forEach { (entityId, cents) ->
        val fund = newByEntity[entityId] ?: return@forEach
        if (cents > 0) ops += FundOperation(id = newId(), kind = FundKind.ENTRADA, fromFundId = null, toFundId = fund.id,
            amountCents = cents, date = now, note = "Saldo inicial", createdAt = now, updatedAt = now)
    }
    return DebtMateImportPlan(newFunds, reused.distinctBy { it.id }, ops, already)
}
