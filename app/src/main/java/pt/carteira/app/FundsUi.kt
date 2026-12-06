package pt.carteira.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Blue = Color(0xFF3B6FB6)
private val PositiveBg = Color(0xFFE3F2E8)
private val NegativeBg = Color(0xFFF8E3DF)

internal fun parseCentsInput(value: String): Long? = runCatching {
    BigDecimal(value.trim().replace(" ", "").replace("€", "").replace(',', '.')).setScale(2, RoundingMode.HALF_UP).movePointRight(2).longValueExact()
}.getOrNull()

internal fun centsInput(cents: Long): String = BigDecimal.valueOf(cents, 2).toPlainString().replace('.', ',')

private fun fundDate(timestamp: Long) = SimpleDateFormat("dd/MM/yyyy", Locale("pt", "PT")).format(Date(timestamp))
private fun fundDateTime(timestamp: Long) = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale("pt", "PT")).format(Date(timestamp))
private fun signedCents(cents: Long) = (if (cents > 0) "+" else if (cents < 0) "−" else "") + formatCents(kotlin.math.abs(cents))

private fun kindIcon(kind: String): ImageVector = when (kind) {
    FundKind.ENTRADA -> Icons.Default.ArrowDownward
    FundKind.SAIDA -> Icons.Default.ArrowUpward
    FundKind.EMPRESTIMO -> Icons.Default.Receipt
    FundKind.LIQUIDACAO -> Icons.Default.Payments
    else -> Icons.Default.SwapHoriz
}

/** Totais de um grupo, como nos cartões do DebtMate: (a pagar, a receber). */
private fun groupTotals(groupFunds: List<Fund>, ledger: FundLedger): Pair<Long, Long> {
    val nets = groupFunds.map { ledger.balance(it.id).netCents }
    return nets.filter { it < 0 }.sumOf { -it } to nets.filter { it > 0 }.sumOf { it }
}

@Composable private fun Avatar(name: String, background: Color = Mint, foreground: Color = Green, size: Int = 38) {
    Box(Modifier.size(size.dp).clip(CircleShape).background(background), contentAlignment = Alignment.Center) {
        Text(name.trim().take(1).uppercase(), color = foreground, fontWeight = FontWeight.Bold, fontSize = (size / 2.4).sp)
    }
}

@Composable private fun DarkStat(label: String, value: String, valueColor: Color, modifier: Modifier) {
    Column(modifier.background(Color.White.copy(.09f), RoundedCornerShape(13.dp)).padding(horizontal = 10.dp, vertical = 8.dp)) {
        Text(label, color = Color.White.copy(.72f), style = MaterialTheme.typography.labelSmall, maxLines = 1)
        Text(value, color = valueColor, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
    }
}

@Composable private fun CenterCard(icon: ImageVector, title: String, body: String, iconTint: Color = Muted) {
    Column(Modifier.fillMaxWidth().background(Color.White, RoundedCornerShape(18.dp)).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, null, tint = iconTint, modifier = Modifier.size(44.dp))
        Text(title, color = Ink, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
        Text(body, color = Muted, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
    }
}

// ---------------------------------------------------------------- Lista de grupos (Dashboard do DebtMate)

@Composable internal fun FundGroupsPage(
    modifier: Modifier, menu: @Composable () -> Unit, groups: List<FundGroup>, funds: List<Fund>, ledger: FundLedger, showInactive: Boolean, onShowInactiveChange: (Boolean) -> Unit,
    openGroup: (FundGroup) -> Unit, addGroup: () -> Unit, importDebtMate: () -> Unit,
    mirror: MirrorStatus, mirrorSyncing: Boolean, openMirror: () -> Unit
) {
    val visible = groups.filter { it.archived == showInactive }
    val activeFunds = funds.filter { fund -> groups.any { it.id == fund.groupId && !it.archived } }
    val totalDebts = activeFunds.sumOf { ledger.balance(it.id).toPayCents }
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f).background(Ink, RoundedCornerShape(19.dp)).padding(14.dp)) {
                Text("DÍVIDAS POR SALDAR", color = Color.White.copy(.72f), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                Text(formatCents(totalDebts), color = if (totalDebts > 0) Color(0xFFFFC9BE) else Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 2.dp, bottom = 10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DarkStat("Grupos ativos", groups.count { !it.archived }.toString(), Color.White, Modifier.weight(1f))
                    DarkStat("Fundos", activeFunds.count { !it.archived }.toString(), Color.White, Modifier.weight(1f))
                }
            }
            menu()
        } }
        item {
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Os meus grupos", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = Ink, fontWeight = FontWeight.Bold)
                Icon(Icons.Default.Archive, null, tint = Muted, modifier = Modifier.size(14.dp))
                Text(" Inativos", color = Muted, style = MaterialTheme.typography.labelSmall)
                Spacer(Modifier.width(6.dp))
                Switch(checked = showInactive, onCheckedChange = onShowInactiveChange)
            }
        }
        if (visible.isEmpty()) item {
            if (showInactive) CenterCard(Icons.Default.Archive, "Sem grupos", "Não tens grupos inativos.")
            else EmptyCard("Sem grupos", "Cria um grupo para organizar os teus fundos ou importa o teu grupo do DebtMate.", "Criar primeiro grupo", addGroup)
        }
        items(visible, key = { it.id }) { group ->
            val groupFunds = funds.filter { it.groupId == group.id }
            val (toPay, toReceive) = groupTotals(groupFunds, ledger)
            Row(
                Modifier.fillMaxWidth().clickable { openGroup(group) }.background(Color.White, RoundedCornerShape(17.dp)).alpha(if (group.archived) .6f else 1f).padding(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(if (group.archived) Color(0xFFE9ECEA) else Mint), contentAlignment = Alignment.Center) {
                    Icon(if (group.archived) Icons.Default.Archive else Icons.Default.Groups, null, tint = if (group.archived) Muted else Green)
                }
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    Text(group.name + if (group.archived) " · Inativo" else "", color = Ink, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    Text("${groupFunds.size} ${if (groupFunds.size == 1) "fundo" else "fundos"}", color = Muted, style = MaterialTheme.typography.labelSmall)
                }
                Column(horizontalAlignment = Alignment.End) {
                    if (toPay > 0) Row(verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Default.TrendingDown, null, tint = Coral, modifier = Modifier.size(16.dp)); Text(" " + formatCents(toPay), color = Coral, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold) }
                    if (toReceive > 0) Row(verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Default.TrendingUp, null, tint = Green, modifier = Modifier.size(16.dp)); Text(" " + formatCents(toReceive), color = Green, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold) }
                    if (toPay == 0L && toReceive == 0L) Text("Equilibrado", color = Muted, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        item {
            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp).clickable(onClick = openMirror).background(Color.White, RoundedCornerShape(17.dp)).padding(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(if (mirror.linked) Icons.Default.CloudDone else Icons.Default.CloudOff, null, tint = if (mirror.linked && mirror.lastError == null) Green else Muted)
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    Text("Espelho no DebtMate", color = Ink, fontWeight = FontWeight.SemiBold)
                    Text(
                        when {
                            !mirror.linked -> "Partilha os fundos e os orçamentos em modo de consulta."
                            mirrorSyncing -> "A atualizar…"
                            mirror.lastError != null -> mirror.lastError
                            mirror.lastSync != null -> "Atualizado em ${fundDateTime(mirror.lastSync)}"
                            else -> "Ligado; à espera da primeira atualização."
                        },
                        color = if (mirror.linked && mirror.lastError != null) Coral else Muted, style = MaterialTheme.typography.labelSmall
                    )
                }
                Icon(Icons.Default.ChevronRight, null, tint = Muted)
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                OutlinedButton(onClick = addGroup, modifier = Modifier.weight(1f)) { Icon(Icons.Default.Add, null); Spacer(Modifier.width(6.dp)); Text("Novo grupo") }
                OutlinedButton(onClick = importDebtMate, modifier = Modifier.weight(1f)) { Icon(Icons.Default.FileOpen, null); Spacer(Modifier.width(6.dp)); Text("DebtMate") }
            }
        }
    }
}

// ---------------------------------------------------------------- Página do grupo (separadores do DebtMate)

internal val FundGroupTabs = listOf("Saldos", "Envios", "Histórico")

internal data class FundHistoryState(val created: Boolean = false, val updated: Boolean = false, val deleted: Boolean = false, val newestFirst: Boolean = true) {
    val anyFilter get() = created || updated || deleted
    fun accepts(action: String) = !anyFilter || (created && action == FundAuditAction.CREATED) || (updated && action == FundAuditAction.UPDATED) || (deleted && action == FundAuditAction.DELETED)
}

@Composable internal fun FundGroupPage(
    modifier: Modifier, group: FundGroup?, funds: List<Fund>, operations: List<FundOperation>, audit: List<FundAudit>, ledger: FundLedger,
    tab: Int, onTabChange: (Int) -> Unit, simplified: Boolean, onSimplifiedChange: (Boolean) -> Unit,
    history: FundHistoryState, onHistoryChange: (FundHistoryState) -> Unit,
    openFund: (Fund) -> Unit, editFund: (Fund) -> Unit, addFund: () -> Unit,
    newOperation: () -> Unit, editOperation: (FundOperation) -> Unit, deleteOperation: (FundOperation) -> Unit, settle: (FundDebt) -> Unit,
    back: () -> Unit
) {
    if (group == null) { Column(modifier.padding(16.dp)) { EmptyCard("Grupo indisponível", "Este grupo já não existe.", "Voltar aos grupos", back) }; return }
    val groupFunds = funds.filter { it.groupId == group.id }
    val ids = groupFunds.map { it.id }.toSet()
    val names = groupFunds.associate { it.id to it.name }
    fun name(id: String?) = id?.let { names[it] } ?: "?"
    val groupOps = operations.filter { it.kind == FundKind.ENVIO && (it.fromFundId ?: it.toFundId) in ids }
    Column(modifier.fillMaxSize()) {
        if (group.archived) Row(Modifier.fillMaxWidth().background(Color(0xFFFFF4D6)).padding(8.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Archive, null, tint = Color(0xFF9A6B00), modifier = Modifier.size(16.dp)); Text(" Este grupo está arquivado", color = Color(0xFF9A6B00), style = MaterialTheme.typography.bodySmall)
        }
        TabRow(selectedTabIndex = tab, containerColor = Paper, contentColor = Green) {
            FundGroupTabs.forEachIndexed { index, label ->
                Tab(selected = tab == index, onClick = { onTabChange(index) }, text = { Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1, color = if (tab == index) Green else Muted) })
            }
        }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (tab) {
                0 -> balancesTab(group, groupFunds, ledger, simplified, onSimplifiedChange, openFund, editFund, addFund, settle, ::name)
                1 -> operationsTab(groupOps, !group.archived, newOperation, ::name, editOperation, deleteOperation)
                else -> historyTab(audit.filter { it.groupId == group.id }, history, onHistoryChange)
            }
        }
    }
}

private fun LazyListScope.balancesTab(
    group: FundGroup, groupFunds: List<Fund>, ledger: FundLedger, simplified: Boolean, onSimplifiedChange: (Boolean) -> Unit,
    openFund: (Fund) -> Unit, editFund: (Fund) -> Unit, addFund: () -> Unit, settle: (FundDebt) -> Unit, name: (String?) -> String
) {
    val (toPay, _) = groupTotals(groupFunds, ledger)
    item {
        Row(Modifier.fillMaxWidth().background(Ink, RoundedCornerShape(17.dp)).padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("DÍVIDAS POR SALDAR", color = Color.White.copy(.72f), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Text(formatCents(toPay), color = if (toPay > 0) Color(0xFFFFC9BE) else Color(0xFFB5E7C7), fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
        }
    }
    if (group.description.isNotBlank()) item { Text(group.description, color = Muted, style = MaterialTheme.typography.bodySmall) }
    item {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = !simplified, onClick = { onSimplifiedChange(false) }, label = { Text("Modo bruto") })
            FilterChip(selected = simplified, onClick = { onSimplifiedChange(true) }, label = { Text("Simplificado") })
        }
    }
    if (!simplified) {
        if (groupFunds.isEmpty()) item { EmptyCard("Sem fundos", "Adiciona fundos para começar a registar envios.", "Adicionar fundo", addFund) }
        items(groupFunds.sortedWith(compareBy<Fund> { it.archived }.thenBy { it.name.lowercase() }), key = { it.id }) { fund ->
            val b = ledger.balance(fund.id)
            val net = b.netCents
            Row(
                Modifier.fillMaxWidth().clickable { openFund(fund) }.background(if (fund.archived) Color(0xFFE9ECEA) else Color.White, RoundedCornerShape(17.dp))
                    .alpha(if (fund.archived) .6f else 1f).padding(start = 12.dp, top = 10.dp, bottom = 10.dp, end = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Avatar(fund.name)
                Column(Modifier.weight(1f).padding(start = 10.dp)) {
                    Text(fund.name + if (fund.archived) " · Arquivado" else "", color = Ink, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    if (b.toPayCents > 0) Text("A pagar: ${formatCents(b.toPayCents)}", color = Coral, style = MaterialTheme.typography.labelSmall)
                    if (b.toReceiveCents > 0) Text("A receber: ${formatCents(b.toReceiveCents)}", color = Green, style = MaterialTheme.typography.labelSmall)
                    if (b.toPayCents == 0L && b.toReceiveCents == 0L) Text("Equilibrado", color = Muted, style = MaterialTheme.typography.labelSmall)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text("Saldo", color = Muted, style = MaterialTheme.typography.labelSmall)
                    Text(signedCents(net), color = when { net > 0 -> Green; net < 0 -> Coral; else -> Muted }, fontWeight = FontWeight.Bold)
                }
                IconButton(onClick = { editFund(fund) }, modifier = Modifier.size(36.dp)) { Icon(Icons.Default.Edit, "Editar ${fund.name}", tint = Muted, modifier = Modifier.size(18.dp)) }
            }
        }
    } else {
        val transfers = simplifyFundDebts(groupFunds, ledger)
        if (transfers.isEmpty()) item { CenterCard(Icons.Default.CheckCircle, "Tudo equilibrado!", "Não há dívidas por saldar.", Green) }
        items(transfers, key = { "${it.debtorId}>${it.creditorId}" }) { t ->
            Row(Modifier.fillMaxWidth().background(Color.White, RoundedCornerShape(17.dp)).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(72.dp)) {
                    Avatar(name(t.debtorId), NegativeBg, Coral, 44); Text(name(t.debtorId), color = Ink, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                }
                Icon(Icons.Default.ArrowForward, null, tint = Muted, modifier = Modifier.padding(horizontal = 4.dp))
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(72.dp)) {
                    Avatar(name(t.creditorId), PositiveBg, Green, 44); Text(name(t.creditorId), color = Ink, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                }
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                    Text(formatCents(t.amountCents), color = Ink, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                    if (!group.archived) TextButton(onClick = { settle(t) }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("Saldar", color = Green, fontWeight = FontWeight.Bold) }
                }
            }
        }
    }
    if (!group.archived) item {
        OutlinedButton(onClick = addFund, modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) { Icon(Icons.Default.PersonAdd, null); Spacer(Modifier.width(6.dp)); Text("Adicionar fundo") }
    }
}

private fun LazyListScope.operationsTab(
    ops: List<FundOperation>, canAdd: Boolean, add: () -> Unit, name: (String?) -> String, edit: (FundOperation) -> Unit, delete: (FundOperation) -> Unit
) {
    if (canAdd) item {
        Button(onClick = add, modifier = Modifier.fillMaxWidth().height(48.dp), colors = ButtonDefaults.buttonColors(containerColor = Green)) {
            Icon(Icons.Default.Add, null); Spacer(Modifier.width(6.dp)); Text("Registar envio")
        }
    }
    if (ops.isEmpty()) item { CenterCard(Icons.Default.SwapHoriz, "Sem envios", "Quando um fundo envia a outro, quem recebe fica a dever a quem enviou.") }
    items(ops, key = { it.id }) { op ->
        Row(Modifier.fillMaxWidth().clickable { edit(op) }.background(Color.White, RoundedCornerShape(15.dp)).padding(start = 10.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(38.dp).clip(CircleShape).background(Mint), contentAlignment = Alignment.Center) { Icon(Icons.Default.SwapHoriz, null, tint = Green, modifier = Modifier.size(20.dp)) }
            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                Text("${name(op.fromFundId)} enviou a ${name(op.toFundId)}", color = Ink, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                Text(listOfNotNull(fundDate(op.date), op.note.takeIf { it.isNotBlank() }).joinToString(" • "), color = Muted, style = MaterialTheme.typography.labelSmall)
            }
            Text(formatCents(op.amountCents), color = Ink, fontWeight = FontWeight.Bold)
            IconButton(onClick = { edit(op) }, modifier = Modifier.size(36.dp)) { Icon(Icons.Default.Edit, "Editar", tint = Muted, modifier = Modifier.size(18.dp)) }
            IconButton(onClick = { delete(op) }, modifier = Modifier.size(36.dp)) { Icon(Icons.Default.Delete, "Eliminar", tint = Coral, modifier = Modifier.size(18.dp)) }
        }
    }
}

private fun auditTitle(entry: FundAudit): String {
    val noun = FundKind.label(entry.kind)
    val feminine = entry.kind == FundKind.EMPRESTIMO || entry.kind == FundKind.ENTRADA || entry.kind == FundKind.SAIDA
    val verb = when (entry.action) {
        FundAuditAction.CREATED -> if (feminine) "registada" else "registado"
        FundAuditAction.UPDATED -> if (feminine) "editada" else "editado"
        else -> if (feminine) "eliminada" else "eliminado"
    }
    return "$noun $verb"
}

private fun LazyListScope.historyTab(entries: List<FundAudit>, state: FundHistoryState, onChange: (FundHistoryState) -> Unit) {
    item {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                FilterChip(selected = state.created, onClick = { onChange(state.copy(created = !state.created)) }, label = { Text("Criações") }, leadingIcon = { Icon(Icons.Default.AddCircleOutline, null, Modifier.size(16.dp)) })
                FilterChip(selected = state.updated, onClick = { onChange(state.copy(updated = !state.updated)) }, label = { Text("Edições") }, leadingIcon = { Icon(Icons.Default.Edit, null, Modifier.size(16.dp)) })
                FilterChip(selected = state.deleted, onClick = { onChange(state.copy(deleted = !state.deleted)) }, label = { Text("Eliminações") }, leadingIcon = { Icon(Icons.Default.Delete, null, Modifier.size(16.dp)) })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (state.anyFilter) TextButton(onClick = { onChange(state.copy(created = false, updated = false, deleted = false)) }) { Text("Limpar filtros", color = Muted, textDecoration = TextDecoration.Underline) }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { onChange(state.copy(newestFirst = !state.newestFirst)) }) {
                    Icon(Icons.Default.SwapVert, null, tint = Green, modifier = Modifier.size(16.dp)); Text(if (state.newestFirst) " Mais recente primeiro" else " Mais antigo primeiro", color = Green)
                }
            }
        }
    }
    val filtered = entries.filter { state.accepts(it.action) }.let { list -> if (state.newestFirst) list.sortedByDescending { it.createdAt } else list.sortedBy { it.createdAt } }
    if (filtered.isEmpty()) item {
        CenterCard(Icons.Default.History, "Histórico vazio", if (state.anyFilter) "Nenhum registo encontrado com os filtros selecionados." else "Ainda não há registos no histórico.")
    }
    items(filtered, key = { it.id }) { entry ->
        val accent = when (entry.action) { FundAuditAction.CREATED -> Green; FundAuditAction.UPDATED -> Blue; else -> Coral }
        val positive = entry.kind != FundKind.EMPRESTIMO && entry.kind != FundKind.SAIDA
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).clip(RoundedCornerShape(15.dp)).background(Color.White)) {
            Box(Modifier.width(4.dp).fillMaxHeight().background(accent))
            Row(Modifier.weight(1f).padding(10.dp), verticalAlignment = Alignment.Top) {
                Box(Modifier.size(36.dp).clip(CircleShape).background(if (positive) PositiveBg else NegativeBg), contentAlignment = Alignment.Center) {
                    Icon(kindIcon(entry.kind), null, tint = if (positive) Green else Coral, modifier = Modifier.size(18.dp))
                }
                Column(Modifier.weight(1f).padding(start = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(auditTitle(entry), color = accent, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Text(formatCents(entry.amountCents), color = if (positive) Green else Coral, fontWeight = FontWeight.Bold)
                    }
                    Text(listOf(entry.fromName, entry.toName).filter { it.isNotBlank() }.joinToString(" → "), color = Ink, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
                    val changes = parseFundChanges(entry.changes)
                    if (changes.isNotEmpty()) Column(Modifier.fillMaxWidth().background(Color(0xFFEAF1FB), RoundedCornerShape(8.dp)).padding(6.dp)) {
                        changes.forEach { (field, from, to) ->
                            Row {
                                Text("${field.replaceFirstChar { it.uppercase() }}: ", color = Blue, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                                Text(from.ifBlank { "(vazio)" }, color = Muted, style = MaterialTheme.typography.labelSmall, textDecoration = TextDecoration.LineThrough)
                                Text(" → " + to.ifBlank { "(vazio)" }, color = Blue, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                    if (entry.note.isNotBlank()) Text("Nota: ${entry.note}", color = Muted, style = MaterialTheme.typography.labelSmall)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Schedule, null, tint = Muted, modifier = Modifier.size(12.dp))
                        Text(" ${entry.author.ifBlank { "Eu" }} • ${fundDateTime(entry.createdAt)}", color = Muted, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Página do fundo (página da entidade do DebtMate)

@Composable internal fun FundDetailPage(
    modifier: Modifier, fund: Fund?, groupFunds: List<Fund>, operations: List<FundOperation>, ledger: FundLedger, groupArchived: Boolean,
    send: () -> Unit, receive: () -> Unit, editOperation: (FundOperation) -> Unit, settle: (FundDebt) -> Unit,
    editFund: () -> Unit, setArchived: (Boolean) -> Unit, deleteFund: () -> Unit, back: () -> Unit
) {
    if (fund == null) { Column(modifier.padding(16.dp)) { EmptyCard("Fundo indisponível", "Este fundo já não existe.", "Voltar", back) }; return }
    val names = groupFunds.associate { it.id to it.name }
    fun name(id: String?) = id?.let { names[it] } ?: "?"
    val balance = ledger.balance(fund.id)
    val net = balance.netCents
    val history = operations.filter { it.kind == FundKind.ENVIO && (it.fromFundId == fund.id || it.toFundId == fund.id) }
    val counterparts = ledger.debts.filter { it.debtorId == fund.id || it.creditorId == fund.id }
    val running = remember(fund.id, operations) { fundRunningBalances(fund.id, operations) }
    val canAct = !fund.archived && !groupArchived
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Avatar(fund.name, size = 32)
                Text("  ${FundEntityType.label(fund.entityType)}" + if (fund.archived) " · Arquivado" else "", color = Muted, style = MaterialTheme.typography.labelMedium)
            }
        }
        item {
            Column(Modifier.fillMaxWidth().background(Ink, RoundedCornerShape(19.dp)).padding(14.dp)) {
                Text("SALDO", color = Color.White.copy(.72f), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                Text(signedCents(net), color = when { net > 0 -> Color(0xFFB5E7C7); net < 0 -> Color(0xFFFFC9BE); else -> Color.White }, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(when { net > 0 -> "A receber"; net < 0 -> "A pagar"; else -> "Equilibrado" }, color = Color.White.copy(.72f), style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(bottom = 10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DarkStat("A receber", formatCents(balance.toReceiveCents), Color(0xFFB5E7C7), Modifier.weight(1f))
                    DarkStat("A pagar", formatCents(balance.toPayCents), if (balance.toPayCents > 0) Color(0xFFFFC9BE) else Color.White, Modifier.weight(1f))
                }
            }
        }
        if (fund.note.isNotBlank()) item { Text(fund.note, color = Muted, style = MaterialTheme.typography.bodySmall) }
        if (canAct) item {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FundActionButton("Enviar", Icons.Default.ArrowUpward, Modifier.weight(1f), send)
                FundActionButton("Receber", Icons.Default.ArrowDownward, Modifier.weight(1f), receive)
            }
        }
        item { Text("Saldos por fundo", style = MaterialTheme.typography.titleMedium, color = Ink, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 4.dp)) }
        if (counterparts.isEmpty()) item { CenterCard(Icons.Default.AccountBalanceWallet, "Tudo equilibrado", "Não existem saldos pendentes com outros fundos.") }
        items(counterparts, key = { "${it.debtorId}>${it.creditorId}" }) { debt ->
            val owedToUs = debt.creditorId == fund.id
            val other = if (owedToUs) debt.debtorId else debt.creditorId
            Row(Modifier.fillMaxWidth().background(Color.White, RoundedCornerShape(15.dp)).padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Avatar(name(other), if (owedToUs) PositiveBg else NegativeBg, if (owedToUs) Green else Coral)
                Column(Modifier.weight(1f).padding(start = 10.dp)) {
                    Text(name(other), color = Ink, fontWeight = FontWeight.SemiBold)
                    Text(if (owedToUs) "Deve a ${fund.name}" else "${fund.name} deve", color = if (owedToUs) Green else Coral, style = MaterialTheme.typography.labelSmall)
                }
                Text(formatCents(debt.amountCents), color = if (owedToUs) Green else Coral, fontWeight = FontWeight.Bold)
                if (!groupArchived) Button(onClick = { settle(debt) }, colors = ButtonDefaults.buttonColors(containerColor = Green), contentPadding = PaddingValues(horizontal = 12.dp), modifier = Modifier.padding(start = 6.dp).height(34.dp)) { Text("Saldar") }
            }
        }
        item {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Histórico", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = Ink, fontWeight = FontWeight.Bold)
                Text(history.size.toString(), color = Muted)
            }
        }
        if (history.isEmpty()) item { Text("Sem envios. Usa Enviar ou Receber para registar o primeiro.", color = Muted, modifier = Modifier.padding(vertical = 12.dp)) }
        else {
            item { Text("Toca num envio para o editar ou eliminar.", color = Muted, style = MaterialTheme.typography.labelSmall) }
            items(history.sortedWith(compareByDescending<FundOperation> { it.date }.thenByDescending { it.createdAt }.thenByDescending { it.id }), key = { it.id }) { op ->
                FundOperationRow(op, fund.id, ::name, running[op.id]) { editOperation(op) }
            }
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

@Composable private fun FundOperationRow(op: FundOperation, fundId: String, name: (String?) -> String, balanceAfter: Long?, onClick: () -> Unit) {
    val effect = fundBalanceEffect(op, fundId)
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).background(Color.White, RoundedCornerShape(15.dp)).padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(if (effect >= 0) Icons.Default.ArrowUpward else Icons.Default.ArrowDownward, null, tint = if (effect >= 0) Green else Coral, modifier = Modifier.size(22.dp))
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Text(describeFundOperation(op, fundId, name), color = Ink, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(listOfNotNull(fundDate(op.date), op.note.takeIf { it.isNotBlank() }).joinToString(" · "), color = Muted, style = MaterialTheme.typography.labelSmall, maxLines = 2)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(signedCents(effect), color = if (effect >= 0) Green else Coral, fontWeight = FontWeight.Bold)
            // Saldo do fundo logo após este envio.
            if (balanceAfter != null) Text("Saldo ${signedCents(balanceAfter)}", color = when { balanceAfter > 0 -> Green; balanceAfter < 0 -> Coral; else -> Muted }, style = MaterialTheme.typography.labelSmall)
        }
    }
}

// ---------------------------------------------------------------- Diálogos

/** lockFunds = "Saldar": os fundos ficam fixos e só o valor pode mudar (liquidação parcial). */
internal data class FundOperationDraft(
    val initial: FundOperation?, val fromFundId: String?, val toFundId: String?, val amountCents: Long? = null,
    val groupId: String?, val lockFunds: Boolean = false
)

private fun searchKey(value: String) =
    java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").lowercase(Locale("pt", "PT")).trim()

/** Seletor de fundo com pesquisa: escrever filtra a lista (sem distinguir maiúsculas nem acentos). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun FundSelector(label: String, funds: List<Fund>, selectedId: String?, enabled: Boolean = true, onSelect: (String) -> Unit) {
    val selectedName = funds.firstOrNull { it.id == selectedId }?.name.orEmpty()
    var query by remember(label, selectedId) { mutableStateOf(selectedName) }
    var expanded by remember(label) { mutableStateOf(false) }
    val filtered = if (query == selectedName) funds else funds.filter { searchKey(it.name).contains(searchKey(query)) }
    ExposedDropdownMenuBox(expanded = expanded && enabled, onExpandedChange = { if (enabled) expanded = it }) {
        OutlinedTextField(
            value = query, onValueChange = { query = it; expanded = true }, enabled = enabled, singleLine = true,
            label = { Text(label) }, placeholder = { Text("Escreve para procurar") },
            modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryEditable, enabled).fillMaxWidth(),
            trailingIcon = { if (enabled) ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) }
        )
        ExposedDropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false; query = selectedName }) {
            if (filtered.isEmpty()) DropdownMenuItem(text = { Text("Sem resultados", color = Muted) }, onClick = {}, enabled = false)
            filtered.forEach { fund -> DropdownMenuItem(text = { Text(fund.name) }, onClick = { query = fund.name; expanded = false; onSelect(fund.id) }) }
        }
    }
}

@Composable internal fun FundOperationDialog(
    draft: FundOperationDraft, funds: List<Fund>, ledger: FundLedger,
    save: (FundOperation, (String?) -> Unit) -> Unit, delete: (String, (String?) -> Unit) -> Unit, close: () -> Unit
) {
    val initial = draft.initial
    val key = initial?.id ?: "new"
    var fromId by remember(key) { mutableStateOf(draft.fromFundId) }
    var toId by remember(key) { mutableStateOf(draft.toFundId) }
    var amount by remember(key) { mutableStateOf(draft.amountCents?.let(::centsInput) ?: initial?.amountCents?.let(::centsInput).orEmpty()) }
    var date by remember(key) { mutableLongStateOf(initial?.date ?: System.currentTimeMillis()) }
    var note by remember(key) { mutableStateOf(initial?.note.orEmpty()) }
    var showDate by remember(key) { mutableStateOf(false) }
    var saving by remember(key) { mutableStateOf(false) }
    var confirmDelete by remember(key) { mutableStateOf(false) }
    var error by remember(key) { mutableStateOf("") }
    val imported = initial?.sourceRef != null
    val involved = listOfNotNull(initial?.fromFundId, initial?.toFundId).toSet()
    val usable = funds.filter { !it.archived || it.id in involved }
    val locked = draft.lockFunds
    // Quanto quem envia deve a quem recebe antes deste envio (sem contar com ele, se for uma edição).
    val owedBefore = if (fromId != null && toId != null) {
        val signed = ledger.owed(fromId!!, toId!!) - ledger.owed(toId!!, fromId!!)
        when {
            initial == null -> signed
            initial.fromFundId == fromId && initial.toFundId == toId -> signed + initial.amountCents
            initial.fromFundId == toId && initial.toFundId == fromId -> signed - initial.amountCents
            else -> signed
        }
    } else 0L
    fun fundName(id: String?) = funds.firstOrNull { it.id == id }?.name ?: "?"
    AlertDialog(
        onDismissRequest = { if (!saving) close() },
        title = { Text(when { locked -> "Saldar"; initial == null -> "Registar envio"; else -> "Editar envio" }, color = Ink, fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                if (imported) Text("Registo importado do DebtMate.", color = Muted, style = MaterialTheme.typography.bodySmall)
                Text("Quem recebe fica a dever o valor a quem enviou.", color = Muted, style = MaterialTheme.typography.bodySmall)
                FundSelector("Quem envia?", usable.filter { it.id != toId }, fromId, !locked) { fromId = it }
                FundSelector("Quem recebe?", usable.filter { it.id != fromId }, toId, !locked) { toId = it }
                if (fromId != null && toId != null) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        when {
                            owedBefore > 0 -> "${fundName(fromId)} deve ${formatCents(owedBefore)} a ${fundName(toId)}."
                            owedBefore < 0 -> "${fundName(toId)} deve ${formatCents(-owedBefore)} a ${fundName(fromId)}."
                            else -> "Não há dívida entre estes fundos."
                        },
                        color = if (owedBefore != 0L) Coral else Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f)
                    )
                    if (owedBefore > 0) TextButton(onClick = { amount = centsInput(owedBefore) }) { Text("Saldar tudo", color = Green) }
                }
                OutlinedTextField(amount, { amount = it }, label = { Text("Valor (€)") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth(),
                    supportingText = { if (locked) Text("Pode ajustar o valor para liquidação parcial.") })
                OutlinedButton(onClick = { showDate = true }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.CalendarMonth, null, tint = Green); Spacer(Modifier.width(8.dp)); Text("Data: ${fundDate(date)}", color = Green)
                }
                OutlinedTextField(note, { note = it }, label = { Text("Nota (opcional)") }, placeholder = { Text("Ex: Transferência bancária") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (initial != null) {
                    if (!confirmDelete) TextButton(onClick = { confirmDelete = true }, enabled = !saving) { Icon(Icons.Default.Delete, null, tint = Coral); Spacer(Modifier.width(4.dp)); Text("Eliminar", color = Coral) }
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
                val from = fromId; val to = toId
                when {
                    cents == null || cents < 1 -> error = "Indica um valor válido, mínimo de 0,01 €."
                    from == null || to == null -> error = "Escolhe quem envia e quem recebe."
                    from == to -> error = "Escolhe dois fundos diferentes."
                    else -> {
                        error = ""; saving = true
                        val base = initial ?: FundOperation(id = "", fromFundId = from, toFundId = to, amountCents = cents, date = date, createdAt = 0, updatedAt = 0)
                        save(base.copy(kind = FundKind.ENVIO, fromFundId = from, toFundId = to, amountCents = cents, date = date, note = note)) { result ->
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun FundDialog(initial: Fund?, save: (String, String, String, (String?) -> Unit) -> Unit, close: () -> Unit) {
    var name by remember(initial?.id) { mutableStateOf(initial?.name.orEmpty()) }
    var type by remember(initial?.id) { mutableStateOf(initial?.entityType ?: "account") }
    var note by remember(initial?.id) { mutableStateOf(initial?.note.orEmpty()) }
    var typeMenu by remember { mutableStateOf(false) }
    var error by remember(initial?.id) { mutableStateOf("") }
    var saving by remember(initial?.id) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!saving) close() },
        title = { Text(if (initial == null) "Novo fundo" else "Editar fundo", color = Ink, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (initial == null) Text("O fundo começa com saldo 0,00 €. O saldo muda com os envios e receções.", color = Muted, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(name, { name = it }, label = { Text("Nome") }, placeholder = { Text("Ex: Manutenção do carro") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                ExposedDropdownMenuBox(expanded = typeMenu, onExpandedChange = { typeMenu = !typeMenu }) {
                    OutlinedTextField(FundEntityType.label(type), {}, readOnly = true, label = { Text("Tipo") }, modifier = Modifier.menuAnchor().fillMaxWidth(), trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = typeMenu) })
                    ExposedDropdownMenu(expanded = typeMenu, onDismissRequest = { typeMenu = false }) {
                        FundEntityType.all.forEach { option -> DropdownMenuItem(text = { Text(FundEntityType.label(option)) }, onClick = { type = option; typeMenu = false }) }
                    }
                }
                OutlinedTextField(note, { note = it }, label = { Text("Nota (opcional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (error.isNotBlank()) Text(error, color = Coral, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(enabled = !saving, onClick = {
                saving = true
                save(name, type, note) { result -> saving = false; if (result == null) close() else error = result }
            }) { Text(if (saving) "A guardar…" else "Guardar", color = Green, fontWeight = FontWeight.Bold) }
        },
        dismissButton = { TextButton(onClick = close, enabled = !saving) { Text("Cancelar", color = Muted) } }
    )
}

@Composable internal fun FundGroupDialog(initial: FundGroup?, save: (String, String, (String?) -> Unit) -> Unit, close: () -> Unit) {
    var name by remember(initial?.id) { mutableStateOf(initial?.name.orEmpty()) }
    var description by remember(initial?.id) { mutableStateOf(initial?.description.orEmpty()) }
    var error by remember(initial?.id) { mutableStateOf("") }
    var saving by remember(initial?.id) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!saving) close() },
        title = { Text(if (initial == null) "Criar novo grupo" else "Editar grupo", color = Ink, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Nome do grupo") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(description, { description = it }, label = { Text("Descrição (opcional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (error.isNotBlank()) Text(error, color = Coral, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(enabled = !saving, onClick = {
                saving = true
                save(name, description) { result -> saving = false; if (result == null) close() else error = result }
            }) { Text(if (saving) "A guardar…" else if (initial == null) "Criar grupo" else "Guardar", color = Green, fontWeight = FontWeight.Bold) }
        },
        dismissButton = { TextButton(onClick = close, enabled = !saving) { Text("Cancelar", color = Muted) } }
    )
}

@Composable internal fun DebtMateImportDialog(data: DebtMateExport, existingFunds: List<Fund>, import: ((String?) -> Unit) -> Unit, close: () -> Unit) {
    val existingRefs = existingFunds.mapNotNull { it.sourceRef }.toSet()
    var importing by remember(data) { mutableStateOf(false) }
    var error by remember(data) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (!importing) close() },
        title = { Text("Importar do DebtMate", color = Ink, fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Grupo: ${data.groupName}", color = Ink, fontWeight = FontWeight.SemiBold)
                Text("${data.entities.size} fundos · ${data.debts.size} dívidas · ${data.payments.size} pagamentos · ${data.audit.size} registos de histórico", color = Muted, style = MaterialTheme.typography.bodySmall)
                if (data.skipped > 0) Text("${data.skipped} registos inválidos serão ignorados.", color = Coral, style = MaterialTheme.typography.bodySmall)
                Text("Cada dívida \"X deve a Y\" passa a envio de Y para X e cada pagamento \"X pagou a Y\" passa a envio de X para Y. Os saldos ficam iguais aos do DebtMate.", color = Muted, style = MaterialTheme.typography.bodySmall)
                data.entities.forEach { entity ->
                    Text("• ${entity.name}" + if (debtMateEntityRef(entity.id) in existingRefs) " (já importado)" else "", color = Ink, style = MaterialTheme.typography.bodySmall)
                }
                Text("Importar outra vez não duplica registos; acrescenta só o que for novo.", color = Muted, style = MaterialTheme.typography.labelSmall)
                if (error.isNotBlank()) Text(error, color = Coral, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(enabled = !importing, onClick = {
                error = ""; importing = true
                import { result -> importing = false; if (result == null) close() else error = result }
            }) { Text(if (importing) "A importar…" else "Importar", color = Green, fontWeight = FontWeight.Bold) }
        },
        dismissButton = { TextButton(onClick = close, enabled = !importing) { Text("Cancelar", color = Muted) } }
    )
}

@Composable internal fun MirrorDialog(
    status: MirrorStatus, syncing: Boolean, connect: (String, (String?) -> Unit) -> Unit, syncNow: () -> Unit, disconnect: () -> Unit, close: () -> Unit
) {
    var code by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var confirmDisconnect by remember { mutableStateOf(false) }
    // Servidor do código colado, mostrado para confirmação antes de ligar (um código falso enviaria os dados para outro sítio).
    var confirmHost by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text("Espelho no DebtMate", color = Ink, fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text("O DebtMate mostra, só em consulta, os teus fundos (saldos, envios e histórico de alterações) e o resumo dos orçamentos de cada mês, sem os movimentos. Só os emails que convidares no DebtMate conseguem ver.", color = Muted, style = MaterialTheme.typography.bodySmall)
                if (!status.linked) {
                    Text("No DebtMate, abre Carteira → Partilha → Gerar código de ligação e cola aqui o código.", color = Muted, style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(code, { code = it; confirmHost = null }, label = { Text("Código de ligação") }, placeholder = { Text("https://…#…") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    confirmHost?.let { host ->
                        Text("Os teus fundos e o resumo dos orçamentos vão ser enviados para:", color = Ink, style = MaterialTheme.typography.bodySmall)
                        Text(host, color = Ink, fontWeight = FontWeight.Bold)
                        Text("Confirma só se este for o endereço do teu DebtMate. Se recebeste o código de outra pessoa, não ligues.", color = Coral, style = MaterialTheme.typography.bodySmall)
                    }
                } else {
                    status.host?.let { Text("Servidor: $it", color = Muted, style = MaterialTheme.typography.bodySmall) }
                    Text(
                        when {
                            syncing -> "A atualizar…"
                            status.lastSync != null -> "Última atualização: ${fundDateTime(status.lastSync)}"
                            else -> "Ainda sem atualizações."
                        }, color = Ink, fontWeight = FontWeight.SemiBold
                    )
                    status.lastError?.let { Text(it, color = Coral, style = MaterialTheme.typography.bodySmall) }
                    Text("A app atualiza o espelho automaticamente sempre que algo muda, enquanto está aberta.", color = Muted, style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = syncNow, enabled = !syncing, modifier = Modifier.fillMaxWidth()) { Icon(Icons.Default.Sync, null, tint = Green); Spacer(Modifier.width(6.dp)); Text("Atualizar agora", color = Green) }
                    if (!confirmDisconnect) TextButton(onClick = { confirmDisconnect = true }) { Text("Desligar desta app", color = Coral) }
                    else Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Desligar? O DebtMate mantém a última cópia.", color = Coral, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = { confirmDisconnect = false }) { Text("Não", color = Muted) }
                        TextButton(onClick = { disconnect(); close() }) { Text("Sim", color = Coral, fontWeight = FontWeight.Bold) }
                    }
                }
                if (error.isNotBlank()) Text(error, color = Coral, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            if (!status.linked) TextButton(enabled = !busy, onClick = {
                error = ""
                if (confirmHost == null) {
                    val link = parseMirrorCode(code)
                    if (link == null) error = "Código inválido. Copia o código completo do DebtMate (começa por https://)." else confirmHost = link.host
                } else {
                    busy = true
                    connect(code) { result -> busy = false; if (result == null) close() else error = result }
                }
            }) { Text(if (busy) "A ligar…" else if (confirmHost == null) "Continuar" else "Confirmar e ligar", color = Green, fontWeight = FontWeight.Bold) }
            else TextButton(onClick = close) { Text("Fechar", color = Green, fontWeight = FontWeight.Bold) }
        },
        dismissButton = { if (!status.linked) TextButton(onClick = close, enabled = !busy) { Text("Cancelar", color = Muted) } }
    )
}
