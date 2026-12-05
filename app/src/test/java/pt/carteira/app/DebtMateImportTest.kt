package pt.carteira.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Importação de um grupo do DebtMate: leitura do ficheiro, saldos iguais aos do DebtMate e reimportação sem duplicados. */
class DebtMateImportTest {
    private val export = """
        {
          "format": "debtmate-group-export",
          "version": 1,
          "group": { "group_id": "g1", "name": "Casa", "description": "Despesas da casa" },
          "entities": [
            { "entity_id": "ana", "name": "Ana", "entity_type": "person", "note": "" },
            { "entity_id": "bruno", "name": "Bruno", "entity_type": "person" },
            { "entity_id": "conta", "name": "Conta", "entity_type": "account", "note": "Conta conjunta" },
            { "entity_id": "ana", "name": "Ana repetida" },
            { "entity_id": "sem-nome", "name": "  " }
          ],
          "debts": [
            { "debt_id": "d1", "debtor_id": "ana", "creditor_id": "bruno", "original_amount": 20.5, "created_at": "2026-11-01T10:00:00Z" },
            { "debt_id": "d2", "debtor_id": "ana", "creditor_id": "conta", "original_amount": "10,00", "created_at": "2026-11-02T10:00:00", "note": "luz" },
            { "debt_id": "d3", "debtor_id": "ana", "creditor_id": "bruno", "original_amount": 99, "created_at": "2026-11-02T10:00:00Z", "deleted": true },
            { "debt_id": "d4", "debtor_id": "desconhecido", "creditor_id": "bruno", "original_amount": 5, "created_at": "2026-11-02T10:00:00Z" }
          ],
          "payments": [
            { "payment_id": "p1", "payer_id": "conta", "receiver_id": "bruno", "amount": 10.25, "created_at": "2026-11-03T09:30:00+01:00" },
            { "payment_id": "p2", "payer_id": "conta", "receiver_id": "bruno", "amount": "abc", "created_at": "2026-11-03T09:30:00Z" }
          ],
          "audit": [
            { "audit_id": "a1", "action": "debt_created", "record_id": "d1", "entity_from_name": "Ana", "entity_to_name": "Bruno",
              "amount": 20.5, "created_at": "2026-11-01T10:00:00Z", "created_by_user_name": "Ana" },
            { "audit_id": "a2", "action": "payment_updated", "record_id": "p1", "entity_from_name": "Conta", "entity_to_name": "Bruno",
              "amount": 10.25, "created_at": "2026-11-04T10:00:00Z", "changes": { "note": { "from": null, "to": "acerto" } } },
            { "audit_id": "a3", "action": "debt_deleted", "original_record_id": "d3", "entity_from_name": "Ana", "entity_to_name": "Bruno",
              "amount": 99, "deleted_at": "2026-11-05T10:00:00Z", "deleted_by_user_name": "Bruno" },
            { "audit_id": "a4", "action": "group_created", "created_at": "2026-11-01T09:00:00Z" }
          ]
        }
    """.trimIndent()

    private fun ids(): () -> String {
        var n = 0
        return { "id${++n}" }
    }

    @Test
    fun `lê o ficheiro do DebtMate e conta os registos que não consegue usar`() {
        val data = parseDebtMateExport(export)
        assertEquals("g1", data.groupId)
        assertEquals("Casa", data.groupName)
        assertEquals(listOf("Ana", "Bruno", "Conta"), data.entities.map { it.name })
        assertEquals(listOf("person", "person", "account"), data.entities.map { it.type })
        assertEquals(listOf(DebtMateRecord("d1", "ana", "bruno", 2050, 1_793_527_200_000, "")), data.debts.take(1))
        assertEquals(listOf(2050L, 1000L), data.debts.map { it.amountCents })
        assertEquals(1_793_613_600_000, data.debts[1].date) // sem fuso horário = UTC
        assertEquals(listOf(DebtMateRecord("p1", "conta", "bruno", 1025, 1_793_694_600_000, "")), data.payments)
        // d4 (entidade desconhecida) e p2 (valor inválido); a dívida apagada não conta.
        assertEquals(2, data.skipped)
    }

    @Test
    fun `histórico do DebtMate fica como envio de quem deu para quem recebeu`() {
        val audit = parseDebtMateExport(export).audit
        assertEquals(listOf("a1", "a2", "a3"), audit.map { it.id })
        val (created, updated, deleted) = audit
        // Dívida "Ana deve a Bruno" = Bruno enviou a Ana.
        assertEquals("Bruno" to "Ana", created.fromName to created.toName)
        assertEquals(FundAuditAction.CREATED, created.action)
        assertEquals(2050L, created.amountCents)
        assertEquals("Ana", created.author)
        // Pagamento "Conta pagou a Bruno" = Conta enviou a Bruno.
        assertEquals("Conta" to "Bruno", updated.fromName to updated.toName)
        assertEquals(FundAuditAction.UPDATED, updated.action)
        assertEquals("note\t\tacerto", updated.changes)
        assertEquals(FundAuditAction.DELETED, deleted.action)
        assertEquals("d3", deleted.recordId)
        assertEquals("Bruno", deleted.author)
        assertEquals(1_793_872_800_000, deleted.date)
        assertTrue(audit.all { it.kind == FundKind.ENVIO })
    }

    @Test
    fun `ficheiros que não são exportações do DebtMate são recusados`() {
        fun rejects(raw: String, message: String) {
            try {
                parseDebtMateExport(raw)
                fail("devia recusar: $raw")
            } catch (e: IllegalStateException) {
                assertEquals(message, e.message)
            }
        }
        rejects("isto não é JSON", "O ficheiro não é um JSON válido.")
        rejects("""{"format":"outro","version":1}""", "Este ficheiro não é uma exportação do DebtMate. Usa \"Exportar para a Carteira\" no grupo.")
        rejects("""{"format":"debtmate-group-export","version":2}""", "Versão da exportação do DebtMate não suportada.")
        rejects("""{"format":"debtmate-group-export","version":1}""", "A exportação não indica o grupo.")
    }

    @Test
    fun `saldos dos fundos ficam iguais aos do DebtMate`() {
        val plan = planDebtMateImport(parseDebtMateExport(export), emptyList(), emptyList(), emptyList(), emptyList(), now = 5_000, newId = ids())
        assertTrue(plan.groupIsNew)
        assertEquals("Casa", plan.group.name)
        assertEquals("debtmate:group:g1", plan.group.sourceRef)
        assertEquals(listOf("Ana", "Bruno", "Conta"), plan.newFunds.map { it.name })
        assertTrue(plan.newFunds.all { it.groupId == plan.group.id })
        assertEquals(listOf("debtmate:debt:d1", "debtmate:debt:d2", "debtmate:payment:p1"), plan.operations.map { it.sourceRef })

        val byName = plan.newFunds.associate { it.name to it.id }
        val ledger = computeFundLedger(plan.newFunds, plan.operations)
        // Ana deve 20,50 a Bruno e 10,00 à Conta; a Conta pagou 10,25 a Bruno.
        assertEquals(-3050L, ledger.balance(byName.getValue("Ana")).netCents)
        assertEquals(1025L, ledger.balance(byName.getValue("Bruno")).netCents)
        assertEquals(2025L, ledger.balance(byName.getValue("Conta")).netCents)
        // Por pares (sem modo simplificado): Ana deve 20,50 a Bruno e 10,00 à Conta; Bruno deve 10,25 à Conta.
        assertEquals(2050L, ledger.owed(byName.getValue("Ana"), byName.getValue("Bruno")))
        assertEquals(1000L, ledger.owed(byName.getValue("Ana"), byName.getValue("Conta")))
        assertEquals(1025L, ledger.owed(byName.getValue("Bruno"), byName.getValue("Conta")))

        assertEquals(listOf("debtmate:audit:a1", "debtmate:audit:a2", "debtmate:audit:a3"), plan.audit.map { it.sourceRef })
        assertTrue(plan.audit.all { it.groupId == plan.group.id })
    }

    @Test
    fun `repetir a importação não duplica nada`() {
        val data = parseDebtMateExport(export)
        val first = planDebtMateImport(data, emptyList(), emptyList(), emptyList(), emptyList(), now = 5_000, newId = ids())
        val again = planDebtMateImport(
            data, listOf(first.group), first.newFunds, first.operations, first.audit, now = 9_000, newId = ids()
        )
        assertFalse(again.groupIsNew)
        assertEquals(first.group.id, again.group.id)
        assertTrue(again.newFunds.isEmpty())
        assertEquals(first.newFunds.map { it.id }, again.reusedFunds.map { it.id })
        assertTrue(again.operations.isEmpty())
        assertTrue(again.audit.isEmpty())
        assertEquals(3, again.alreadyImported)
    }

    @Test
    fun `nomes repetidos no grupo de destino ganham um número`() {
        val group = FundGroup(id = "casa", name = "Casa antiga", sourceRef = "debtmate:group:g1", createdAt = 0, updatedAt = 0)
        val manual = Fund(id = "manual", name = "ana", createdAt = 0, updatedAt = 0, groupId = "casa")
        val plan = planDebtMateImport(parseDebtMateExport(export), listOf(group), listOf(manual), emptyList(), emptyList(), newId = ids())
        assertFalse(plan.groupIsNew)
        assertEquals("Casa", plan.group.name)
        assertEquals("Despesas da casa", plan.group.description)
        assertEquals(listOf("Ana (2)", "Bruno", "Conta"), plan.newFunds.map { it.name })
    }

    @Test
    fun `sem histórico no ficheiro, cria-se um a partir dos envios`() {
        val data = parseDebtMateExport(export).copy(audit = emptyList())
        val plan = planDebtMateImport(data, emptyList(), emptyList(), emptyList(), emptyList(), now = 5_000, newId = ids())
        assertEquals(plan.operations.map { it.id }, plan.audit.map { it.recordId })
        assertEquals(listOf("Bruno" to "Ana", "Conta" to "Ana", "Conta" to "Bruno"), plan.audit.map { it.fromName to it.toName })
        assertTrue(plan.audit.all { it.action == FundAuditAction.CREATED && it.author == "DebtMate" })
        assertEquals(plan.operations.map { it.date }, plan.audit.map { it.createdAt })
    }
}
