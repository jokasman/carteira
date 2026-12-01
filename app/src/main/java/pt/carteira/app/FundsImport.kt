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

internal data class DebtMateEntity(val id: String, val name: String, val note: String, val type: String = "other")
/** Entrada do histórico do DebtMate; fromName/toName = devedor → credor (dívidas) ou quem paga → quem recebe (pagamentos). */
internal data class DebtMateAudit(
    val id: String, val action: String, val kind: String, val recordId: String?, val fromName: String, val toName: String,
    val amountCents: Long, val note: String, val changes: String, val author: String, val date: Long
)
internal data class DebtMateRecord(val id: String, val fromId: String, val toId: String, val amountCents: Long, val date: Long, val note: String)
internal data class DebtMateExport(
    val groupId: String,
    val groupName: String,
    val groupDescription: String = "",
    val entities: List<DebtMateEntity>,
    /** fromId = devedor, toId = credor */
    val debts: List<DebtMateRecord>,
    /** fromId = quem paga, toId = quem recebe */
    val payments: List<DebtMateRecord>,
    val skipped: Int,
    val audit: List<DebtMateAudit> = emptyList()
)

internal const val DEBTMATE_EXPORT_FORMAT = "debtmate-group-export"

internal fun debtMateGroupRef(id: String) = "debtmate:group:$id"
internal fun debtMateAuditRef(id: String) = "debtmate:audit:$id"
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
        if (id.isBlank() || name.isBlank()) null else DebtMateEntity(id, name.take(60), e.text("note"), FundEntityType.normalize(e.text("entity_type")))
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
    val auditJson = root.optJSONArray("audit") ?: JSONArray()
    val audit = (0 until auditJson.length()).mapNotNull { i ->
        val a = auditJson.optJSONObject(i) ?: return@mapNotNull null
        val id = a.text("audit_id"); val action = a.text("action")
        val kind = when { action.startsWith("debt_") -> FundKind.EMPRESTIMO; action.startsWith("payment_") -> FundKind.LIQUIDACAO; else -> null }
        val verb = when { action.endsWith("_created") -> FundAuditAction.CREATED; action.endsWith("_updated") -> FundAuditAction.UPDATED; action.endsWith("_deleted") -> FundAuditAction.DELETED; else -> null }
        val date = parseDebtMateDate(a.text("created_at")) ?: parseDebtMateDate(a.text("deleted_at"))
        val cents = amountToCents(if (a.isNull("amount")) null else a.opt("amount")) ?: 0L
        if (id.isBlank() || kind == null || verb == null || date == null) return@mapNotNull null
        val changes = a.optJSONObject("changes")?.let { obj ->
            obj.keys().asSequence().mapNotNull { field ->
                val change = obj.optJSONObject(field) ?: return@mapNotNull null
                fun value(name: String): String {
                    if (change.isNull(name)) return ""
                    val v = change.opt(name)
                    return if (v is Number) amountToCents(v)?.let(::formatCents) ?: v.toString() else v.toString()
                }
                "${field.replace('\t', ' ')}\t${value("from").replace('\t', ' ').replace('\n', ' ')}\t${value("to").replace('\t', ' ').replace('\n', ' ')}"
            }.joinToString("\n")
        }.orEmpty()
        DebtMateAudit(id, verb, kind, a.text("record_id").ifBlank { a.text("original_record_id") }.ifBlank { null },
            a.text("entity_from_name"), a.text("entity_to_name"), cents, a.text("note"), changes,
            a.text("created_by_user_name").ifBlank { a.text("deleted_by_user_name") }, date)
    }.distinctBy { it.id }
    return DebtMateExport(group.text("group_id"), group.text("name").ifBlank { "DebtMate" }, group.text("description"), entities, debts, payments, skipped, audit)
}

internal data class DebtMateImportPlan(
    /** Grupo de destino (novo ou existente, já com nome/descrição atualizados). */
    val group: FundGroup,
    val groupIsNew: Boolean,
    val newFunds: List<Fund>,
    /** Fundos já existentes reutilizados (importação repetida), já colocados no grupo de destino. */
    val reusedFunds: List<Fund>,
    val operations: List<FundOperation>,
    val audit: List<FundAudit>,
    val alreadyImported: Int
)

/**
 * Prepara os registos a gravar. initialBalances: entity_id -> saldo real atual (cêntimos), só para fundos novos.
 * Repetir a importação não duplica grupo, fundos, registos nem histórico (sourceRef).
 */
internal fun planDebtMateImport(
    data: DebtMateExport,
    existingGroups: List<FundGroup>,
    existingFunds: List<Fund>,
    existingOperations: List<FundOperation>,
    existingAudit: List<FundAudit>,
    initialBalances: Map<String, Long>,
    now: Long = System.currentTimeMillis(),
    newId: () -> String = { UUID.randomUUID().toString() }
): DebtMateImportPlan {
    val fundsByRef = existingFunds.filter { !it.deleted && it.sourceRef != null }.associateBy { it.sourceRef!! }
    val reusedOriginal = data.entities.mapNotNull { fundsByRef[debtMateEntityRef(it.id)] }
    val groupRef = debtMateGroupRef(data.groupId.ifBlank { data.groupName })
    val activeGroups = existingGroups.filter { !it.deleted }
    // Grupo já importado; senão, o grupo onde estão os fundos importados anteriormente; senão, um grupo novo.
    val existingGroup = activeGroups.firstOrNull { it.sourceRef == groupRef }
        ?: reusedOriginal.firstNotNullOfOrNull { fund -> activeGroups.firstOrNull { it.id == fund.groupId } }
    val group = existingGroup?.copy(name = data.groupName, description = data.groupDescription.ifBlank { existingGroup.description }, sourceRef = groupRef, updatedAt = now)
        ?: FundGroup(id = newId(), name = data.groupName, description = data.groupDescription, sourceRef = groupRef, createdAt = now, updatedAt = now)
    val usedNames = existingFunds.filter { !it.deleted && it.groupId == group.id }.map { it.name.lowercase() }.toMutableSet()
    val newFunds = mutableListOf<Fund>()
    val reused = mutableListOf<Fund>()
    val fundIdByEntity = data.entities.associate { entity ->
        val existing = fundsByRef[debtMateEntityRef(entity.id)]
        if (existing != null) {
            reused += if (existing.groupId == group.id) existing else existing.copy(groupId = group.id, updatedAt = now)
            entity.id to existing.id
        } else {
            var name = entity.name
            var n = 2
            while (name.lowercase() in usedNames) name = "${entity.name} ($n)".also { n++ }
            usedNames += name.lowercase()
            val fund = Fund(id = newId(), name = name, note = entity.note, sourceRef = debtMateEntityRef(entity.id), createdAt = now, updatedAt = now,
                groupId = group.id, entityType = entity.type)
            newFunds += fund
            entity.id to fund.id
        }
    }
    val names = (reused + newFunds).associate { it.id to it.name }
    fun name(id: String?) = id?.let { names[it] }.orEmpty()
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
    val audit = mutableListOf<FundAudit>()
    val existingAuditRefs = existingAudit.mapNotNull { it.sourceRef }.toSet()
    if (data.audit.isNotEmpty()) {
        data.audit.filter { debtMateAuditRef(it.id) !in existingAuditRefs }.forEach { a ->
            audit += FundAudit(id = newId(), groupId = group.id, action = a.action, kind = a.kind, recordId = null, fromName = a.fromName, toName = a.toName,
                amountCents = a.amountCents, note = a.note, changes = a.changes, author = a.author.ifBlank { "DebtMate" }, sourceRef = debtMateAuditRef(a.id), createdAt = a.date)
        }
    } else ops.forEach { op ->
        val (from, to) = fundAuditParties(op)
        audit += FundAudit(id = newId(), groupId = group.id, action = FundAuditAction.CREATED, kind = op.kind, recordId = op.id, fromName = name(from), toName = name(to),
            amountCents = op.amountCents, note = op.note, author = "DebtMate", createdAt = op.date)
    }
    val newByEntity = newFunds.associateBy { fund -> data.entities.first { debtMateEntityRef(it.id) == fund.sourceRef }.id }
    initialBalances.forEach { (entityId, cents) ->
        val fund = newByEntity[entityId] ?: return@forEach
        if (cents > 0) {
            val op = FundOperation(id = newId(), kind = FundKind.ENTRADA, fromFundId = null, toFundId = fund.id,
                amountCents = cents, date = now, note = "Saldo inicial", createdAt = now, updatedAt = now)
            ops += op
            audit += FundAudit(id = newId(), groupId = group.id, action = FundAuditAction.CREATED, kind = op.kind, recordId = op.id, fromName = "", toName = fund.name,
                amountCents = cents, note = op.note, author = "Eu", createdAt = now)
        }
    }
    return DebtMateImportPlan(group, existingGroup == null, newFunds, reused.distinctBy { it.id }, ops, audit, already)
}
