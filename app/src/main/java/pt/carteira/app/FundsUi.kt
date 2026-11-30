package pt.carteira.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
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
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class FundsModel(private val dao: FinanceDao) : ViewModel() {
    private val mutex = Mutex()
    val funds = dao.funds().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val operations = dao.fundOperations().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Executa uma alteração em série; onDone recebe null em caso de sucesso ou a mensagem de erro. */
    private fun change(onDone: (String?) -> Unit, block: suspend () -> String?) = viewModelScope.launch {
        val result = try { mutex.withLock { block() } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { error.message ?: "Não foi possível guardar." }
        onDone(result)
    }

    private suspend fun activeFunds() = dao.allFunds().filter { !it.deleted }
    private suspend fun activeOperations() = dao.allFundOperations().filter { !it.deleted }

    fun saveFund(id: String?, name: String, note: String, onDone: (String?) -> Unit) = change(onDone) {
        val clean = name.trim().replace(Regex("\\s+"), " ")
        if (clean.isEmpty() || clean.length > 60) return@change "Indica um nome com até 60 caracteres."
        val funds = activeFunds()
        if (funds.any { it.id != id && it.name.equals(clean, ignoreCase = true) }) return@change "Já existe um fundo com esse nome."
        val now = System.currentTimeMillis()
        val current = id?.let { dao.fundById(it) }?.takeIf { !it.deleted }
        if (id != null && current == null) return@change "Este fundo já não existe."
        dao.saveFund(current?.copy(name = clean, note = note.trim().take(200), updatedAt = now)
            ?: Fund(id = UUID.randomUUID().toString(), name = clean, note = note.trim().take(200), createdAt = now, updatedAt = now))
        null
    }

    fun setFundArchived(id: String, archived: Boolean, onDone: (String?) -> Unit) = change(onDone) {
        val fund = dao.fundById(id)?.takeIf { !it.deleted } ?: return@change "Este fundo já não existe."
        if (archived) {
            val balance = computeFundLedger(activeFunds(), activeOperations()).balance(id)
            if (balance.cashCents != 0L) return@change "Só podes arquivar um fundo com saldo real de 0,00 €."
            if (balance.toPayCents != 0L || balance.toReceiveCents != 0L) return@change "Liquida primeiro as dívidas deste fundo."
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
        val candidate = (current ?: value.copy(id = UUID.randomUUID().toString(), createdAt = now, sourceRef = null, movesMoney = true)).copy(
            kind = value.kind,
            fromFundId = value.fromFundId,
            toFundId = value.toFundId,
            amountCents = value.amountCents,
            date = value.date,
            note = value.note.trim().take(200),
            updatedAt = now,
            deleted = false
        )
        val next = operations.filter { it.id != candidate.id } + candidate
        validateFundOperations(funds, next)?.let { return@change it }
        dao.saveFundOperation(candidate)
        null
    }

    fun deleteOperation(id: String, onDone: (String?) -> Unit) = change(onDone) {
        val operations = activeOperations()
        val current = operations.firstOrNull { it.id == id } ?: return@change "Esta operação já não existe."
        validateFundOperations(activeFunds(), operations.filter { it.id != id })?.let { return@change "Não é possível eliminar: $it" }
        dao.saveFundOperation(current.copy(deleted = true, updatedAt = System.currentTimeMillis()))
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

    internal fun importDebtMate(data: DebtMateExport, initialBalances: Map<String, Long>, onDone: (String?) -> Unit) = change(onDone) {
        val funds = dao.allFunds()
        val operations = dao.allFundOperations()
        val plan = planDebtMateImport(data, funds, operations, initialBalances)
        val activeFundsAfter = funds.filter { !it.deleted } + plan.newFunds
        validateFundOperations(activeFundsAfter, operations.filter { !it.deleted } + plan.operations)?.let { return@change "Importação recusada: $it" }
        dao.saveFundsAndOperations(plan.newFunds, plan.operations)
        null
    }
}

internal fun parseCentsInput(value: String): Long? = runCatching {
    BigDecimal(value.trim().replace(" ", "").replace("€", "").replace(',', '.')).setScale(2, RoundingMode.HALF_UP).movePointRight(2).longValueExact()
}.getOrNull()

internal fun centsInput(cents: Long): String = BigDecimal.valueOf(cents, 2).toPlainString().replace('.', ',')

private fun fundDate(timestamp: Long) = SimpleDateFormat("dd/MM/yyyy", Locale("pt", "PT")).format(Date(timestamp))

private fun kindIcon(kind: String): ImageVector = when (kind) {
    FundKind.ENTRADA -> Icons.Default.ArrowDownward
    FundKind.SAIDA -> Icons.Default.ArrowUpward
    FundKind.EMPRESTIMO -> Icons.Default.SwapHoriz
    else -> Icons.Default.Payments
}

@Composable internal fun FundsPage(
    modifier: Modifier, funds: List<Fund>, ledger: FundLedger, showArchived: Boolean, onShowArchivedChange: (Boolean) -> Unit,
    openFund: (Fund) -> Unit, addFund: () -> Unit, settle: (FundDebt) -> Unit, importDebtMate: () -> Unit
) {
    val names = funds.associate { it.id to it.name }
    val activeFunds = funds.filter { !it.archived }
    val archivedFunds = funds.filter { it.archived }
    val totalCash = activeFunds.sumOf { ledger.balance(it.id).cashCents }
    val totalDebts = ledger.debts.sumOf { it.amountCents }
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Column(Modifier.fillMaxWidth().background(Ink, RoundedCornerShape(19.dp)).padding(14.dp)) {
                Text("TOTAL NOS FUNDOS", color = Color.White.copy(.72f), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                Text(formatCents(totalCash), color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 2.dp, bottom = 10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DarkStat("Fundos ativos", activeFunds.size.toString(), Color.White, Modifier.weight(1f))
                    DarkStat("Empréstimos por liquidar", formatCents(totalDebts), if (totalDebts > 0) Color(0xFFFFC9BE) else Color(0xFFB5E7C7), Modifier.weight(1f))
                }
            }
        }
        if (activeFunds.isEmpty()) item {
            EmptyCard("Ainda não tens fundos", "Cria um fundo para cada fim (ex.: manutenção do carro) ou importa o teu grupo do DebtMate.", "Criar fundo", addFund)
        }
        items(activeFunds, key = { it.id }) { fund -> FundRow(fund, ledger.balance(fund.id)) { openFund(fund) } }
        if (ledger.debts.isNotEmpty()) {
            item { Text("Dívidas entre fundos", style = MaterialTheme.typography.titleMedium, color = Ink, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp)) }
            items(ledger.debts, key = { "${it.debtorId}>${it.creditorId}" }) { debt -> FundDebtRow(debt, names) { settle(debt) } }
        }
        if (archivedFunds.isNotEmpty()) item {
            TextButton(onClick = { onShowArchivedChange(!showArchived) }) {
                Text(if (showArchived) "Esconder arquivados" else "Mostrar arquivados (${archivedFunds.size})", color = Green)
            }
        }
        if (showArchived) items(archivedFunds, key = { it.id }) { fund -> FundRow(fund, ledger.balance(fund.id)) { openFund(fund) } }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = addFund, modifier = Modifier.weight(1f)) { Icon(Icons.Default.Add, null); Spacer(Modifier.width(6.dp)); Text("Novo fundo") }
                OutlinedButton(onClick = importDebtMate, modifier = Modifier.weight(1f)) { Icon(Icons.Default.FileOpen, null); Spacer(Modifier.width(6.dp)); Text("DebtMate") }
            }
        }
    }
}

@Composable private fun DarkStat(label: String, value: String, valueColor: Color, modifier: Modifier) {
    Column(modifier.background(Color.White.copy(.09f), RoundedCornerShape(13.dp)).padding(horizontal = 10.dp, vertical = 8.dp)) {
        Text(label, color = Color.White.copy(.72f), style = MaterialTheme.typography.labelSmall, maxLines = 1)
        Text(value, color = valueColor, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
    }
}

private fun balanceSummary(balance: FundBalance): String = buildList {
    add("Líquido ${formatCents(balance.netCents)}")
    if (balance.toReceiveCents > 0) add("a receber ${formatCents(balance.toReceiveCents)}")
    if (balance.toPayCents > 0) add("deve ${formatCents(balance.toPayCents)}")
}.joinToString(" · ")

@Composable private fun FundRow(fund: Fund, balance: FundBalance, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).background(if (fund.archived) Color(0xFFE9ECEA) else Color.White, RoundedCornerShape(17.dp))
            .alpha(if (fund.archived) 0.6f else 1f).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Default.Savings, null, tint = Green, modifier = Modifier.size(32.dp))
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(fund.name + if (fund.archived) " · Arquivado" else "", color = Ink, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(balanceSummary(balance), color = if (balance.toPayCents > 0) Coral else Muted, style = MaterialTheme.typography.labelSmall)
        }
        Text(formatCents(balance.cashCents), color = Ink, fontWeight = FontWeight.Bold, textAlign = TextAlign.End)
    }
}

@Composable private fun FundDebtRow(debt: FundDebt, names: Map<String, String>, settle: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth().background(Color.White, RoundedCornerShape(15.dp)).padding(start = 14.dp, top = 8.dp, bottom = 8.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("${names[debt.debtorId] ?: "?"} deve a ${names[debt.creditorId] ?: "?"}", color = Ink, fontWeight = FontWeight.SemiBold)
            Text(formatCents(debt.amountCents), color = Coral, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
        }
        if (settle != null) TextButton(onClick = settle) { Text("Liquidar", color = Green, fontWeight = FontWeight.Bold) }
    }
}

@Composable internal fun FundDetailPage(
    modifier: Modifier, fund: Fund?, funds: List<Fund>, operations: List<FundOperation>, ledger: FundLedger,
    newOperation: (kind: String) -> Unit, editOperation: (FundOperation) -> Unit, settle: (FundDebt) -> Unit,
    editFund: () -> Unit, setArchived: (Boolean) -> Unit, deleteFund: () -> Unit, back: () -> Unit
) {
    if (fund == null) { Column(modifier.padding(16.dp)) { EmptyCard("Fundo indisponível", "Este fundo já não existe.", "Voltar aos fundos", back) }; return }
    val names = funds.associate { it.id to it.name }
    fun name(id: String?) = id?.let { names[it] } ?: "?"
    val balance = ledger.balance(fund.id)
    val history = operations.filter { it.fromFundId == fund.id || it.toFundId == fund.id }
    val debts = ledger.debts.filter { it.debtorId == fund.id || it.creditorId == fund.id }
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Column(Modifier.fillMaxWidth().background(Ink, RoundedCornerShape(19.dp)).padding(14.dp)) {
                Text("SALDO REAL", color = Color.White.copy(.72f), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                Text(formatCents(balance.cashCents), color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 2.dp, bottom = 10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DarkStat("Líquido", formatCents(balance.netCents), Color.White, Modifier.weight(1f))
                    DarkStat("A receber", formatCents(balance.toReceiveCents), Color(0xFFB5E7C7), Modifier.weight(1f))
                    DarkStat("A pagar", formatCents(balance.toPayCents), if (balance.toPayCents > 0) Color(0xFFFFC9BE) else Color.White, Modifier.weight(1f))
                }
            }
        }
        if (fund.note.isNotBlank()) item { Text(fund.note, color = Muted, style = MaterialTheme.typography.bodySmall) }
        if (!fund.archived) item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FundActionButton("Entrada", Icons.Default.ArrowDownward, Modifier.weight(1f)) { newOperation(FundKind.ENTRADA) }
                    FundActionButton("Saída", Icons.Default.ArrowUpward, Modifier.weight(1f)) { newOperation(FundKind.SAIDA) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FundActionButton("Emprestar", Icons.Default.SwapHoriz, Modifier.weight(1f)) { newOperation(FundKind.EMPRESTIMO) }
                    FundActionButton("Liquidar", Icons.Default.Payments, Modifier.weight(1f)) { newOperation(FundKind.LIQUIDACAO) }
                }
            }
        }
        if (debts.isNotEmpty()) {
            item { Text("Dívidas", style = MaterialTheme.typography.titleMedium, color = Ink, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 4.dp)) }
            items(debts, key = { "${it.debtorId}>${it.creditorId}" }) { debt -> FundDebtRow(debt, names) { settle(debt) } }
        }
        item {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Histórico", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = Ink, fontWeight = FontWeight.Bold)
                Text(history.size.toString(), color = Muted)
            }
        }
        if (history.isEmpty()) item { Text("Sem operações. Começa por registar uma entrada.", color = Muted, modifier = Modifier.padding(vertical = 12.dp)) }
        else {
            item { Text("Toca numa operação para a editar ou eliminar.", color = Muted, style = MaterialTheme.typography.labelSmall) }
            items(history, key = { it.id }) { op -> FundOperationRow(op, fund.id, ::name) { editOperation(op) } }
        }
        item {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = editFund) { Icon(Icons.Default.Edit, null); Spacer(Modifier.width(4.dp)); Text("Editar") }
                if (fund.archived) TextButton(onClick = { setArchived(false) }) { Icon(Icons.Default.Unarchive, null, tint = Green); Spacer(Modifier.width(4.dp)); Text("Reativar", color = Green) }
                else TextButton(onClick = { setArchived(true) }) { Icon(Icons.Default.Archive, null, tint = Coral); Spacer(Modifier.width(4.dp)); Text("Arquivar", color = Coral) }
                if (history.isEmpty()) TextButton(onClick = deleteFund) { Icon(Icons.Default.Delete, null, tint = Coral); Spacer(Modifier.width(4.dp)); Text("Eliminar", color = Coral) }
            }
        }
    }
}

@Composable private fun FundActionButton(label: String, icon: ImageVector, modifier: Modifier, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, modifier = modifier, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
        Icon(icon, null, tint = Green, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(label, color = Green)
    }
}

@Composable private fun FundOperationRow(op: FundOperation, fundId: String, name: (String?) -> String, onClick: () -> Unit) {
    val effect = fundCashEffect(op, fundId)
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).background(Color.White, RoundedCornerShape(15.dp)).padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(kindIcon(op.kind), null, tint = if (effect < 0) Coral else Green, modifier = Modifier.size(22.dp))
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Text(describeFundOperation(op, fundId, name), color = Ink, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(listOfNotNull(fundDate(op.date), op.note.takeIf { it.isNotBlank() }, if (!op.movesMoney) "Importado (só dívida)" else null).joinToString(" · "),
                color = Muted, style = MaterialTheme.typography.labelSmall, maxLines = 2)
        }
        Text(
            when { !op.movesMoney -> formatCents(op.amountCents); effect >= 0 -> "+" + formatCents(effect); else -> "−" + formatCents(-effect) },
            color = when { !op.movesMoney -> Muted; effect >= 0 -> Green; else -> Coral }, fontWeight = FontWeight.Bold
        )
    }
}

internal data class FundOperationDraft(val initial: FundOperation?, val kind: String, val fromFundId: String?, val toFundId: String?, val amountCents: Long? = null)

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun FundSelector(label: String, funds: List<Fund>, selectedId: String?, enabled: Boolean = true, onSelect: (String) -> Unit) {
    var expanded by remember(label) { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { if (enabled) expanded = !expanded }) {
        OutlinedTextField(
            funds.firstOrNull { it.id == selectedId }?.name ?: "Escolher fundo", {}, readOnly = true, enabled = enabled, label = { Text(label) },
            modifier = Modifier.menuAnchor().fillMaxWidth(), trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) }
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            funds.forEach { fund -> DropdownMenuItem(text = { Text(fund.name) }, onClick = { onSelect(fund.id); expanded = false }) }
        }
    }
}

@Composable internal fun FundOperationDialog(
    draft: FundOperationDraft, funds: List<Fund>, ledger: FundLedger,
    save: (FundOperation, (String?) -> Unit) -> Unit, delete: (String, (String?) -> Unit) -> Unit, close: () -> Unit
) {
    val initial = draft.initial
    val key = initial?.id ?: "new"
    var kind by remember(key) { mutableStateOf(draft.kind) }
    var fromId by remember(key) { mutableStateOf(draft.fromFundId) }
    var toId by remember(key) { mutableStateOf(draft.toFundId) }
    var amount by remember(key) { mutableStateOf(draft.amountCents?.let(::centsInput) ?: initial?.amountCents?.let(::centsInput).orEmpty()) }
    var date by remember(key) { mutableLongStateOf(initial?.date ?: System.currentTimeMillis()) }
    var note by remember(key) { mutableStateOf(initial?.note.orEmpty()) }
    var showDate by remember(key) { mutableStateOf(false) }
    var saving by remember(key) { mutableStateOf(false) }
    var confirmDelete by remember(key) { mutableStateOf(false) }
    var error by remember(key) { mutableStateOf("") }
    val imported = initial?.movesMoney == false
    val involved = listOfNotNull(initial?.fromFundId, initial?.toFundId).toSet()
    val usable = funds.filter { !it.archived || it.id in involved }
    // Para liquidações: quanto o devedor deve agora ao credor (somando de volta o valor desta operação, se for uma edição do mesmo par).
    val owed = if (kind == FundKind.LIQUIDACAO && fromId != null && toId != null) {
        ledger.owed(fromId!!, toId!!) + (if (initial != null && initial.kind == FundKind.LIQUIDACAO && initial.fromFundId == fromId && initial.toFundId == toId) initial.amountCents else 0L)
    } else 0L
    AlertDialog(
        onDismissRequest = { if (!saving) close() },
        title = { Text(if (initial == null) "Nova operação" else "Editar operação", color = Ink, fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                if (imported) Text("Registo importado do DebtMate: conta só para as dívidas e não mexe nos saldos.", color = Muted, style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    FundKind.all.forEach { option ->
                        FilterChip(selected = kind == option, enabled = !imported, onClick = {
                            kind = option
                            if (option == FundKind.ENTRADA) { if (toId == null) toId = fromId; fromId = null }
                            if (option == FundKind.SAIDA) { if (fromId == null) fromId = toId; toId = null }
                        }, label = { Text(FundKind.label(option), style = MaterialTheme.typography.labelSmall) })
                    }
                }
                Text(when (kind) {
                    FundKind.ENTRADA -> "Dinheiro que entra no fundo (ex.: os 80 € do mês)."
                    FundKind.SAIDA -> "Dinheiro gasto a partir do fundo."
                    FundKind.EMPRESTIMO -> "Passa dinheiro de um fundo para outro. O fundo que recebe fica a dever ao que empresta."
                    else -> "O fundo devedor devolve dinheiro ao credor e a dívida diminui."
                }, color = Muted, style = MaterialTheme.typography.bodySmall)
                when (kind) {
                    FundKind.ENTRADA -> FundSelector("Fundo", usable, toId, !imported) { toId = it }
                    FundKind.SAIDA -> FundSelector("Fundo", usable, fromId, !imported) { fromId = it }
                    FundKind.EMPRESTIMO -> {
                        FundSelector("Fundo que empresta", usable, fromId, !imported) { fromId = it }
                        FundSelector("Fundo que recebe (fica a dever)", usable.filter { it.id != fromId }, toId, !imported) { toId = it }
                    }
                    else -> {
                        FundSelector("Fundo que devolve (devedor)", usable, fromId, !imported) { fromId = it }
                        FundSelector("Fundo que recebe (credor)", usable.filter { it.id != fromId }, toId, !imported) { toId = it }
                        if (fromId != null && toId != null && !imported) Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(if (owed > 0) "Em dívida: ${formatCents(owed)}" else "Não há dívida entre estes fundos.", color = if (owed > 0) Coral else Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            if (owed > 0) TextButton(onClick = { amount = centsInput(owed) }) { Text("Valor total", color = Green) }
                        }
                    }
                }
                OutlinedTextField(amount, { amount = it }, label = { Text("Montante (€)") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth())
                OutlinedButton(onClick = { showDate = true }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.CalendarMonth, null, tint = Green); Spacer(Modifier.width(8.dp)); Text("Data: ${fundDate(date)}", color = Green)
                }
                OutlinedTextField(note, { note = it }, label = { Text("Nota (opcional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (initial != null) {
                    if (!confirmDelete) TextButton(onClick = { confirmDelete = true }, enabled = !saving) { Icon(Icons.Default.Delete, null, tint = Coral); Spacer(Modifier.width(4.dp)); Text("Eliminar operação", color = Coral) }
                    else Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Eliminar mesmo?", color = Coral, modifier = Modifier.weight(1f))
                        TextButton(onClick = { confirmDelete = false }) { Text("Não", color = Muted) }
                        TextButton(enabled = !saving, onClick = {
                            saving = true
                            delete(initial.id) { result -> saving = false; if (result == null) close() else { error = result; confirmDelete = false } }
                        }) { Text("Sim, eliminar", color = Coral, fontWeight = FontWeight.Bold) }
                    }
                }
                if (error.isNotBlank()) Text(error, color = Coral, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(enabled = !saving, onClick = {
                val cents = parseCentsInput(amount)
                val from = if (kind == FundKind.ENTRADA) null else fromId
                val to = if (kind == FundKind.SAIDA) null else toId
                when {
                    cents == null || cents < 1 -> error = "Indica um montante válido, mínimo de 0,01 €."
                    (kind != FundKind.ENTRADA && from == null) || (kind != FundKind.SAIDA && to == null) -> error = "Escolhe os fundos da operação."
                    from != null && from == to -> error = "Escolhe dois fundos diferentes."
                    else -> {
                        error = ""; saving = true
                        val base = initial ?: FundOperation(id = "", kind = kind, fromFundId = from, toFundId = to, amountCents = cents, date = date, createdAt = 0, updatedAt = 0)
                        save(base.copy(kind = kind, fromFundId = from, toFundId = to, amountCents = cents, date = date, note = note)) { result ->
                            saving = false
                            if (result == null) close() else error = result
                        }
                    }
                }
            }) { Text(if (saving) "A guardar…" else "Guardar", color = Green, fontWeight = FontWeight.Bold) }
        },
        dismissButton = { TextButton(onClick = close, enabled = !saving) { Text("Cancelar", color = Muted) } }
    )
    if (showDate) MovementDatePickerDialog(date, { date = it; showDate = false }, { showDate = false })
}

@Composable internal fun FundDialog(initial: Fund?, save: (String, String, (String?) -> Unit) -> Unit, close: () -> Unit) {
    var name by remember(initial?.id) { mutableStateOf(initial?.name.orEmpty()) }
    var note by remember(initial?.id) { mutableStateOf(initial?.note.orEmpty()) }
    var error by remember(initial?.id) { mutableStateOf("") }
    var saving by remember(initial?.id) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!saving) close() },
        title = { Text(if (initial == null) "Novo fundo" else "Editar fundo", color = Ink, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (initial == null) Text("O fundo começa com saldo 0,00 €. Depois regista uma entrada com o dinheiro que lá tens.", color = Muted, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(name, { name = it }, label = { Text("Nome (ex.: Manutenção do carro)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(note, { note = it }, label = { Text("Nota (opcional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (error.isNotBlank()) Text(error, color = Coral, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(enabled = !saving, onClick = {
                saving = true
                save(name, note) { result -> saving = false; if (result == null) close() else error = result }
            }) { Text(if (saving) "A guardar…" else "Guardar", color = Green, fontWeight = FontWeight.Bold) }
        },
        dismissButton = { TextButton(onClick = close, enabled = !saving) { Text("Cancelar", color = Muted) } }
    )
}

@Composable internal fun DebtMateImportDialog(data: DebtMateExport, existingFunds: List<Fund>, import: (Map<String, Long>, (String?) -> Unit) -> Unit, close: () -> Unit) {
    val existingRefs = existingFunds.mapNotNull { it.sourceRef }.toSet()
    val balances = remember(data) { mutableStateMapOf<String, String>() }
    var importing by remember(data) { mutableStateOf(false) }
    var error by remember(data) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (!importing) close() },
        title = { Text("Importar do DebtMate", color = Ink, fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Grupo: ${data.groupName}", color = Ink, fontWeight = FontWeight.SemiBold)
                Text("${data.entities.size} fundos · ${data.debts.size} dívidas · ${data.payments.size} pagamentos", color = Muted, style = MaterialTheme.typography.bodySmall)
                if (data.skipped > 0) Text("${data.skipped} registos inválidos serão ignorados.", color = Coral, style = MaterialTheme.typography.bodySmall)
                Text("As dívidas e os pagamentos entram como histórico e só contam para o que cada fundo deve. Indica o saldo real atual de cada fundo novo (pode ser 0).", color = Muted, style = MaterialTheme.typography.bodySmall)
                data.entities.forEach { entity ->
                    if (debtMateEntityRef(entity.id) in existingRefs) Text("${entity.name}: já importado", color = Muted, style = MaterialTheme.typography.bodySmall)
                    else OutlinedTextField(
                        balances[entity.id].orEmpty(), { balances[entity.id] = it }, label = { Text("${entity.name} · saldo real (€)") }, placeholder = { Text("0,00") },
                        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth()
                    )
                }
                Text("Importar outra vez o mesmo ficheiro não duplica registos.", color = Muted, style = MaterialTheme.typography.labelSmall)
                if (error.isNotBlank()) Text(error, color = Coral, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(enabled = !importing, onClick = {
                val parsed = balances.mapValues { (_, text) -> if (text.isBlank()) 0L else parseCentsInput(text) }
                val invalid = parsed.filterValues { it == null || it < 0 }.keys
                if (invalid.isNotEmpty()) error = "Saldo inválido em: ${data.entities.filter { it.id in invalid }.joinToString { it.name }}."
                else {
                    error = ""; importing = true
                    import(parsed.mapValues { it.value!! }) { result -> importing = false; if (result == null) close() else error = result }
                }
            }) { Text(if (importing) "A importar…" else "Importar", color = Green, fontWeight = FontWeight.Bold) }
        },
        dismissButton = { TextButton(onClick = close, enabled = !importing) { Text("Cancelar", color = Muted) } }
    )
}
