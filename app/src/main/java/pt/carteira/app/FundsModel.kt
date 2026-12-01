package pt.carteira.app

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

class FundsModel(private val dao: FinanceDao) : ViewModel() {
    private val mutex = Mutex()
    val groups = dao.fundGroups().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val funds = dao.funds().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val operations = dao.fundOperations().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val audit = dao.fundAudit().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        viewModelScope.launch { mutex.withLock { assignOrphanFunds() } }
    }

    /** Fundos criados antes de existirem grupos: importados do DebtMate vão para um grupo próprio, os restantes para "Os meus fundos". */
    private suspend fun assignOrphanFunds() {
        val orphans = dao.allFunds().filter { !it.deleted && it.groupId == null }
        if (orphans.isEmpty()) return
        val now = System.currentTimeMillis()
        orphans.groupBy { it.sourceRef?.startsWith("debtmate:") == true }.forEach { (imported, list) ->
            val name = if (imported) "DebtMate (importado)" else "Os meus fundos"
            val group = dao.allFundGroups().firstOrNull { !it.deleted && it.name == name }
                ?: FundGroup(id = UUID.randomUUID().toString(), name = name, createdAt = now, updatedAt = now)
            dao.saveFundGroupAndFunds(group, list.map { it.copy(groupId = group.id, updatedAt = now) })
        }
    }

    /** Executa uma alteração em série; onDone recebe null em caso de sucesso ou a mensagem de erro. */
    private fun change(onDone: (String?) -> Unit, block: suspend () -> String?) = viewModelScope.launch {
        val result = try { mutex.withLock { block() } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { error.message ?: "Não foi possível guardar." }
        onDone(result)
    }

    private suspend fun activeFunds() = dao.allFunds().filter { !it.deleted }
    private suspend fun activeOperations() = dao.allFundOperations().filter { !it.deleted }
    private fun cleanText(value: String, max: Int) = value.replace(Regex("[\\t\\r\\n]+"), " ").trim().take(max)

    fun saveGroup(id: String?, name: String, description: String, onDone: (String?) -> Unit) = change(onDone) {
        val clean = cleanText(name, 60).replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) return@change "Indica o nome do grupo."
        val now = System.currentTimeMillis()
        val current = id?.let { gid -> dao.allFundGroups().firstOrNull { it.id == gid && !it.deleted } ?: return@change "Este grupo já não existe." }
        dao.saveFundGroup(current?.copy(name = clean, description = cleanText(description, 200), updatedAt = now)
            ?: FundGroup(id = UUID.randomUUID().toString(), name = clean, description = cleanText(description, 200), createdAt = now, updatedAt = now))
        null
    }

    fun setGroupArchived(id: String, archived: Boolean, onDone: (String?) -> Unit) = change(onDone) {
        val group = dao.allFundGroups().firstOrNull { it.id == id && !it.deleted } ?: return@change "Este grupo já não existe."
        dao.saveFundGroup(group.copy(archived = archived, updatedAt = System.currentTimeMillis()))
        null
    }

    fun saveFund(id: String?, groupId: String, name: String, entityType: String, note: String, onDone: (String?) -> Unit) = change(onDone) {
        val clean = cleanText(name, 60).replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) return@change "Indica um nome com até 60 caracteres."
        if (dao.allFundGroups().none { it.id == groupId && !it.deleted }) return@change "O grupo já não existe."
        val funds = activeFunds()
        if (funds.any { it.id != id && it.groupId == groupId && it.name.equals(clean, ignoreCase = true) }) return@change "Já existe um fundo com esse nome neste grupo."
        val now = System.currentTimeMillis()
        val current = id?.let { dao.fundById(it) }?.takeIf { !it.deleted }
        if (id != null && current == null) return@change "Este fundo já não existe."
        val type = FundEntityType.normalize(entityType)
        dao.saveFund(current?.copy(name = clean, note = cleanText(note, 200), entityType = type, updatedAt = now)
            ?: Fund(id = UUID.randomUUID().toString(), name = clean, note = cleanText(note, 200), createdAt = now, updatedAt = now, groupId = groupId, entityType = type))
        null
    }

    fun setFundArchived(id: String, archived: Boolean, onDone: (String?) -> Unit) = change(onDone) {
        val fund = dao.fundById(id)?.takeIf { !it.deleted } ?: return@change "Este fundo já não existe."
        if (archived) {
            val balance = computeFundLedger(activeFunds(), activeOperations()).balance(id)
            if (balance.cashCents != 0L) return@change "Só podes arquivar um fundo com saldo real de 0,00 €."
            if (balance.toPayCents != 0L || balance.toReceiveCents != 0L) return@change "Salda primeiro as dívidas deste fundo."
        }
        dao.saveFund(fund.copy(archived = archived, updatedAt = System.currentTimeMillis()))
        null
    }

    fun deleteFund(id: String, onDone: (String?) -> Unit) = change(onDone) {
        val fund = dao.fundById(id)?.takeIf { !it.deleted } ?: return@change "Este fundo já não existe."
        if (activeOperations().any { it.fromFundId == id || it.toFundId == id }) return@change "Só podes eliminar um fundo sem operações. Arquiva-o em alternativa."
        dao.saveFund(fund.copy(deleted = true, updatedAt = System.currentTimeMillis()))
        null
    }

    private fun auditFor(op: FundOperation, action: String, funds: List<Fund>, changes: String = "", now: Long): FundAudit {
        val names = funds.associate { it.id to it.name }
        val (from, to) = fundAuditParties(op)
        val groupId = funds.firstOrNull { it.id == (op.toFundId ?: op.fromFundId) }?.groupId
        return FundAudit(id = UUID.randomUUID().toString(), groupId = groupId, action = action, kind = op.kind, recordId = op.id,
            fromName = from?.let { names[it] }.orEmpty(), toName = to?.let { names[it] }.orEmpty(), amountCents = op.amountCents,
            note = op.note, changes = changes, author = "Eu", createdAt = now)
    }

    /** value.id vazio = nova operação. */
    fun saveOperation(value: FundOperation, onDone: (String?) -> Unit) = change(onDone) {
        val funds = activeFunds()
        val operations = activeOperations()
        val now = System.currentTimeMillis()
        val current = value.id.takeIf { it.isNotBlank() }?.let { id -> operations.firstOrNull { it.id == id } ?: return@change "Esta operação já não existe." }
        val archivedIds = funds.filter { it.archived }.map { it.id }.toSet()
        val previousFunds = listOfNotNull(current?.fromFundId, current?.toFundId).toSet()
        if (listOfNotNull(value.fromFundId, value.toFundId).any { it in archivedIds && it !in previousFunds })
            return@change "Não podes usar um fundo arquivado em novas operações."
        val movesMoney = if (value.kind == FundKind.ENTRADA || value.kind == FundKind.SAIDA) true else value.movesMoney
        val candidate = (current ?: value.copy(id = UUID.randomUUID().toString(), createdAt = now, sourceRef = null)).copy(
            kind = value.kind,
            fromFundId = value.fromFundId,
            toFundId = value.toFundId,
            amountCents = value.amountCents,
            date = value.date,
            note = cleanText(value.note, 200),
            movesMoney = movesMoney,
            updatedAt = now,
            deleted = false
        )
        val next = operations.filter { it.id != candidate.id } + candidate
        validateFundOperations(funds, next)?.let { return@change it }
        val names = funds.associate { it.id to it.name }
        val audit = if (current == null) auditFor(candidate, FundAuditAction.CREATED, funds, now = now)
        else describeFundChanges(current, candidate) { id -> id?.let { names[it] }.orEmpty() }.takeIf { it.isNotBlank() }
            ?.let { auditFor(candidate, FundAuditAction.UPDATED, funds, it, now) }
        dao.saveFundOperationWithAudit(candidate, audit)
        null
    }

    fun deleteOperation(id: String, onDone: (String?) -> Unit) = change(onDone) {
        val funds = activeFunds()
        val operations = activeOperations()
        val current = operations.firstOrNull { it.id == id } ?: return@change "Esta operação já não existe."
        validateFundOperations(funds, operations.filter { it.id != id })?.let { return@change "Não é possível eliminar: $it" }
        val now = System.currentTimeMillis()
        dao.saveFundOperationWithAudit(current.copy(deleted = true, updatedAt = now), auditFor(current, FundAuditAction.DELETED, funds, now = now))
        null
    }

    internal fun prepareDebtMateImport(raw: String, onDone: (DebtMateExport?, String?) -> Unit) = viewModelScope.launch {
        try {
            val data = withContext(Dispatchers.Default) { parseDebtMateExport(raw) }
            if (data.entities.isEmpty()) error("A exportação não tem entidades para importar.")
            onDone(data, null)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { onDone(null, error.message ?: "Não foi possível ler a exportação do DebtMate.") }
    }

    /** onDone(groupId, erro). */
    internal fun importDebtMate(data: DebtMateExport, initialBalances: Map<String, Long>, onDone: (String?, String?) -> Unit) = viewModelScope.launch {
        var groupId: String? = null
        val error = try {
            mutex.withLock {
                val funds = dao.allFunds()
                val operations = dao.allFundOperations()
                val plan = planDebtMateImport(data, dao.allFundGroups(), funds, operations, dao.allFundAudit(), initialBalances)
                val changed = (plan.newFunds + plan.reusedFunds).associateBy { it.id }
                val fundsAfter = funds.filter { !it.deleted }.map { changed[it.id] ?: it } + plan.newFunds
                validateFundOperations(fundsAfter, operations.filter { !it.deleted } + plan.operations)?.let { return@withLock "Importação recusada: $it" }
                dao.saveFundImport(plan.group, plan.newFunds + plan.reusedFunds, plan.operations, plan.audit)
                groupId = plan.group.id
                null
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (e: Exception) { e.message ?: "Não foi possível importar." }
        onDone(groupId, error)
    }
}
