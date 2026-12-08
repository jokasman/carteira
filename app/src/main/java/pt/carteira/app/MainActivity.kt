package pt.carteira.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.*

internal val Ink = Color(0xFF18352D)
internal val Green = Color(0xFF3D8A68)
internal val Mint = Color(0xFFE9F3EC)
internal val Paper = Color(0xFFF7F8F5)
internal val Muted = Color(0xFF78827D)
internal val Coral = Color(0xFFC45E50)

class FinanceModel(private val dao: FinanceDao) : ViewModel() {
    private val accountMutex = Mutex()
    val accounts = dao.accounts().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val transactions = dao.transactions().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val budgets = dao.budgets().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val categories = dao.categories().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val budgetPeriods = dao.budgetPeriods().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val budgetRules = dao.budgetRules().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val budgetClosures = dao.budgetClosures().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val budgetKeywords = dao.budgetKeywords().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    fun addBudgetKeyword(budgetId:Long,text:String) = viewModelScope.launch {
        val keyword=text.trim().replace(Regex("\\s+")," ")
        val normalized=normalizeMovementKey(keyword)
        if(keyword.length in 2..60&&normalized.isNotBlank()&&dao.budgetById(budgetId)!=null&&
            dao.allBudgetKeywords().none{it.budgetId==budgetId&&normalizeMovementKey(it.keyword)==normalized})
            dao.addBudgetKeyword(BudgetKeyword(budgetId=budgetId,keyword=keyword))
    }
    fun removeBudgetKeyword(id:Long) = viewModelScope.launch { dao.deleteBudgetKeyword(id) }
    init {
        viewModelScope.launch {
            ensureDefaultAccount()
            dao.addCategories(DefaultCategoryOptions.map { (name, kind) -> Category(name = name, kind = kind) })
            ensureBudgetHistory()
        }
    }
    private suspend fun ensureDefaultAccount(): Account = accountMutex.withLock {
        dao.firstAccount() ?: run {
            dao.addAccount(Account(name = "Dinheiro", type = "Carteira"))
            dao.firstAccount() ?: error("Não foi possível criar a conta inicial")
        }
    }
    private suspend fun ensureBudgetHistory() {
        val currentMonth=currentMonthStart()
        dao.allBudgets().forEach { budget ->
            val history=dao.periodsForBudget(budget.id).sortedBy{it.monthStart}
            var last=history.lastOrNull()
            if(last==null){
                dao.saveBudgetPeriod(BudgetPeriod(budget.id,currentMonth,budget.limitAmount))
                last=BudgetPeriod(budget.id,currentMonth,budget.limitAmount)
            }
            var month=last.monthStart
            while(month<currentMonth){
                month=shiftMonth(month,1)
                if(month<=currentMonth) dao.saveBudgetPeriod(BudgetPeriod(budget.id,month,last.limitAmount))
            }
        }
    }
    fun saveAccount(value: Account) = viewModelScope.launch {
        if(value.name.isNotBlank() && value.openingBalance.isFinite()) {
            val account=value.copy(name=value.name.trim())
            if(account.id==0L) dao.addAccount(account) else dao.updateAccount(account)
        }
    }
    fun saveTransaction(value: FinanceTransaction, rememberBudgetRule:Boolean=false, forgetBudgetRule:Boolean=false, onComplete:(Boolean)->Unit = {}) = viewModelScope.launch {
        val saved = try {
            val current=if(value.id>0)dao.transactionById(value.id)else null
            val settlementLocked=current?.settlementRevenueId!=null||current?.let{it.kind=="Receita"&&dao.settlementExpenses(it.id).isNotEmpty()}==true
            val source = dao.accountById(value.accountId) ?: ensureDefaultAccount()
            val ruleKey=normalizeMovementKey(value.title)
            // O orçamento escolhido (ou a ausência dele) é respeitado; a regra memorizada só serve de sugestão no ecrã.
            val candidate=value
            val staleRuleKey=if(current?.kind=="Despesa"&&current.budgetId!=null&&value.kind=="Despesa"&&value.budgetId==null&&ruleKey.isNotBlank())
                dao.budgetRule(ruleKey)?.takeIf{it.budgetId==current.budgetId}?.merchantKey
                else if(forgetBudgetRule&&ruleKey.isNotBlank()) dao.budgetRule(ruleKey)?.merchantKey else null
            val budget = candidate.budgetId?.let { dao.budgetById(it) }
            val budgetChanged=candidate.budgetId!=null&&(candidate.budgetId!=current?.budgetId||current?.date?.let{currentMonthStart(it)}!=currentMonthStart(candidate.date))
            val closedBudget=budgetChanged&&budgetClosedInMonth(candidate.budgetId!!,currentMonthStart(candidate.date))
            val validBudget = when (candidate.kind) {
                "Despesa" -> (candidate.budgetId == null || budget != null)&&!closedBudget
                else -> candidate.budgetId == null
            }
            val validDestination = candidate.kind != "Transferência" ||
                (candidate.toAccountId != null && candidate.toAccountId != source.id && dao.accountById(candidate.toAccountId) != null)
            val validAmount=candidate.amount.isFinite() && (if(candidate.kind=="Ajuste") kotlin.math.abs(candidate.amount)>=0.01 else candidate.amount>=0.01)
            if (settlementLocked || candidate.kind !in listOf("Despesa", "Receita", "Transferência", "Ajuste") ||
                !validAmount ||
                candidate.category.isBlank() || !dao.categoryExists(candidate.category, candidate.kind) ||
                !validBudget || !validDestination) false
            else {
                val normalized = candidate.copy(
                    title = candidate.title.trim(),
                    amount = BigDecimal.valueOf(candidate.amount).setScale(2, RoundingMode.HALF_UP).toDouble(),
                    accountId = source.id,
                    note = candidate.note.trim()
                )
                val rule=if(rememberBudgetRule&&normalized.kind=="Despesa"&&normalized.budgetId!=null&&ruleKey.isNotBlank())
                    BudgetRule(ruleKey,normalized.title,normalized.budgetId) else null
                dao.saveTransactionAndRule(normalized,rule,staleRuleKey)
                true
            }
        } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { false }
        onComplete(saved)
    }
    internal fun importCsv(accountId:Long,csv:ParsedBankCsv,onComplete:(CsvImportResult?,String?)->Unit)=viewModelScope.launch {
        try {
            if(dao.accountById(accountId)==null) error("Seleciona uma conta válida para importar os movimentos.")
            val rules=dao.allBudgetRules().associateBy{it.merchantKey}
            val allBudgets=dao.allBudgets().associateBy{it.id}
            val closedMonths=dao.allBudgetClosures().map{it.budgetId to it.monthStart}.toSet()
            val keywords=dao.allBudgetKeywords()
            val importedRows=csv.movements.map{movement->
                val expense=movement.signedAmount<0
                val key=normalizeMovementKey(movement.description)
                val rule=if(expense)rules[key] else null
                val budget=rule?.let{allBudgets[it.budgetId]}
                val month=currentMonthStart(movement.date)
                fun usable(id:Long)=allBudgets[id]?.let{b->budgetVisibleInMonth(b,month)&&(b.id to month) !in closedMonths}==true
                val budgetId=budget?.id?.takeIf{usable(it)}
                    ?:(if(expense)keywordBudgetFor(movement.description,keywords,::usable) else null)
                val amount=BigDecimal.valueOf(kotlin.math.abs(movement.signedAmount)).setScale(2,RoundingMode.HALF_UP).toDouble()
                val importKey=csvImportKey(accountId,movement,key)
                FinanceTransaction(
                    title=movement.description,
                    amount=amount,
                    kind=if(expense)"Despesa" else "Receita",
                    category=if(expense)"Outros" else "Outros rendimentos",
                    accountId=accountId,
                    date=movement.date,
                    budgetId=budgetId,
                    importKey=importKey,
                    importedFromCsv=true
                )
            }
            val results=if(importedRows.isEmpty()) emptyList() else dao.importTransactions(importedRows)
            val importedIndices=results.indices.filter{results[it]>=0L}
            val result=CsvImportResult(
                imported=importedIndices.size,
                duplicates=results.count{it<0L},
                unassignedExpenses=importedIndices.count{importedRows[it].kind=="Despesa"&&importedRows[it].budgetId==null},
                skippedRows=csv.skippedRows
            )
            onComplete(result,null)
        } catch(cancelled:CancellationException){throw cancelled}
        catch(error:Exception){onComplete(null,error.message?:"Não foi possível importar o CSV.")}
    }
    // 1.º passo: vai buscar ao banco e prepara a pré-visualização (não grava nada).
    internal fun prepareBankSync(context:android.content.Context,accountId:Long,uid:String,onComplete:(BankSyncPreview?,String?)->Unit)=viewModelScope.launch {
        try {
            if(dao.accountById(accountId)==null) error("Seleciona uma conta válida.")
            val last=bankLastSync(context,accountId)
            val latest=dao.latestAccountMovementDate(accountId)
            // 1.ª vez: desde o próprio dia do último movimento da conta (ex.: último do CSV). Depois: última sincronização menos 5 dias.
            val fromDay=when{
                last!=null->bankDayKey((bankDayToMillis(last)?:System.currentTimeMillis())-5L*86400000)
                latest!=null->bankDayKey(latest)
                else->bankDayKey(System.currentTimeMillis()-90L*86400000)
            }.let{day->bankDayKey(System.currentTimeMillis()).let{today->if(day>today)today else day}}
            val response=withContext(Dispatchers.IO){bankService(context).transactions(uid,fromDay)}
            val incoming=response.transactions
            // Inclui alguns dias antes para reconhecer repetidos cuja data de movimento difere da data de lançamento.
            val existing=dao.accountTransactionsSince(accountId,(bankDayToMillis(fromDay)?:0L)-5L*86400000)
            fun cents(value:Double)=BigDecimal.valueOf(kotlin.math.abs(value)).setScale(2,RoundingMode.HALF_UP).movePointRight(2).toLong()
            fun signedCents(t:FinanceTransaction):Long{
                val c=cents(t.amount)
                return when(t.kind){"Despesa"->-c;"Receita"->c;"Transferência"->if(t.accountId==accountId)-c else c;else->if(t.amount<0)-c else c}
            }
            val existingKeys=existing.mapNotNull{it.importKey}.toSet()
            val pendingPrefix="ebp:$uid:"
            // Movimentos pendentes já gravados: quando o banco os confirma, atualiza-se a mesma linha (mantém o orçamento escolhido).
            val pendingRows=existing.filter{it.importKey?.startsWith(pendingPrefix)==true}.toMutableList()
            // Movimentos já existentes (CSV, manuais ou do banco) por valor; cada um só pode corresponder a um movimento do banco.
            val pool=existing.filter{it.importKey?.startsWith(pendingPrefix)!=true}.groupBy({signedCents(it)},{it}).mapValues{it.value.toMutableList()}.toMutableMap()
            fun consume(signed:Long,days:List<Long>,keyMatch:String?=null):Boolean{
                val list=pool[signed]?:return false
                val candidate=(keyMatch?.let{k->list.firstOrNull{it.importKey==k}})
                    ?:list.filter{r->days.any{d->kotlin.math.abs(r.date-d)<=4L*86400000}}.minByOrNull{r->days.minOf{d->kotlin.math.abs(r.date-d)}}
                    ?:return false
                list.remove(candidate);return true
            }
            val occurrences=HashMap<String,Int>()
            data class Prepared(val tx:BankTransaction,val signed:Long,val key:String)
            val prepared=incoming.map{t->
                val signed=if(t.amount<0)-cents(t.amount) else cents(t.amount)
                val base=(if(t.pending)"P|" else "")+(t.id?:"${t.date}|$signed|${normalizeMovementKey(t.description)}")
                val n=(occurrences[base]?:0)+1;occurrences[base]=n
                val digest=java.security.MessageDigest.getInstance("SHA-256").digest("$base|$n".toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it.toInt() and 0xff)}
                Prepared(t,signed,(if(t.pending)"ebp:" else "eb:")+"$uid:$digest")
            }
            var duplicates=0
            val confirmations=mutableListOf<FinanceTransaction>()
            val remaining=prepared.filter{p->
                if(p.key in existingKeys){
                    duplicates++
                    if(!p.tx.pending) consume(p.signed,emptyList(),p.key)
                    else pendingRows.removeAll{it.importKey==p.key}
                    false
                } else true
            }
            val fresh=remaining.filter{p->
                if(!p.tx.pending){
                    val bookedDay=bankDayToMillis(p.tx.date)!!
                    val match=pendingRows.filter{r->signedCents(r)==p.signed&&kotlin.math.abs(r.date-bookedDay)<=7L*86400000}.minByOrNull{kotlin.math.abs(it.date-bookedDay)}
                    if(match!=null){
                        pendingRows.remove(match)
                        confirmations+=match.copy(importKey=p.key,date=bookedDay)
                        return@filter false
                    }
                }
                val days=listOfNotNull(bankDayToMillis(p.tx.date),bankDayToMillis(p.tx.bookingDate)).distinct()
                if(consume(p.signed,days)){duplicates++;false} else true
            }
            val rules=dao.allBudgetRules().associateBy{it.merchantKey}
            val allBudgets=dao.allBudgets().associateBy{it.id}
            val closedMonths=dao.allBudgetClosures().map{it.budgetId to it.monthStart}.toSet()
            val keywords=dao.allBudgetKeywords()
            val rows=fresh.map{p->
                val date=bankDayToMillis(p.tx.date)!!
                val expense=p.signed<0
                val month=currentMonthStart(date)
                fun usable(id:Long)=allBudgets[id]?.let{b->budgetVisibleInMonth(b,month)&&(b.id to month) !in closedMonths}==true
                val ruleBudget=if(expense)rules[normalizeMovementKey(p.tx.description)]?.budgetId?.takeIf{usable(it)} else null
                val budgetId=ruleBudget?:(if(expense)keywordBudgetFor(p.tx.description,keywords,::usable) else null)
                FinanceTransaction(
                    title=p.tx.description,
                    amount=kotlin.math.abs(p.signed)/100.0,
                    kind=if(expense)"Despesa" else "Receita",
                    category=if(expense)"Outros" else "Outros rendimentos",
                    accountId=accountId,
                    date=date,
                    budgetId=budgetId,
                    importKey=p.key
                )
            }
            onComplete(BankSyncPreview(accountId,uid,fromDay,response.raw,duplicates,rows,confirmations),null)
        } catch(cancelled:CancellationException){throw cancelled}
        catch(error:Exception){onComplete(null,error.message?:"Não foi possível sincronizar com o banco.")}
    }
    // 2.º passo: grava só o que foi validado no ecrã de pré-visualização.
    internal fun applyBankSync(context:android.content.Context,preview:BankSyncPreview,selected:List<FinanceTransaction>,onComplete:(BankSyncResult?,String?)->Unit)=viewModelScope.launch {
        try {
            if(dao.accountById(preview.accountId)==null) error("Seleciona uma conta válida.")
            val allBudgets=dao.allBudgets().associateBy{it.id}
            val closedMonths=dao.allBudgetClosures().map{it.budgetId to it.monthStart}.toSet()
            val allowedKeys=preview.rows.mapNotNull{it.importKey}.toSet()
            val rows=selected.filter{it.importKey in allowedKeys&&it.accountId==preview.accountId}.map{row->
                val month=currentMonthStart(row.date)
                val budgetOk=row.kind=="Despesa"&&row.budgetId?.let{id->allBudgets[id]?.let{b->budgetVisibleInMonth(b,month)&&(b.id to month) !in closedMonths}}==true
                row.copy(budgetId=if(budgetOk)row.budgetId else null)
            }
            preview.confirmations.forEach{dao.updateTransaction(it)}
            val results=if(rows.isEmpty()) emptyList() else dao.importTransactions(rows)
            val inserted=results.indices.filter{results[it]>=0L}
            setBankLastSync(context,preview.accountId,bankDayKey(System.currentTimeMillis()))
            onComplete(BankSyncResult(inserted.size,preview.duplicates+results.count{it<0L},inserted.count{rows[it].kind=="Despesa"&&rows[it].budgetId==null},preview.fromDay,inserted.count{rows[it].importKey?.startsWith("ebp:")==true},preview.confirmations.size,preview.rows.size,preview.raw),null)
        } catch(cancelled:CancellationException){throw cancelled}
        catch(error:Exception){onComplete(null,error.message?:"Não foi possível importar os movimentos.")}
    }
    private fun csvImportKey(accountId:Long,movement:BankCsvMovement,merchantKey:String):String {
        val identity="$accountId|${movement.date}|$merchantKey|${movement.signedAmount}|${movement.balance ?: ""}|${movement.occurrence}"
        val digest=java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        return digest.joinToString(""){byte->"%02x".format(byte.toInt() and 0xff)}
    }
    fun addBudget(name:String, amount:Double, type:String=BudgetType.VARIAVEL) = viewModelScope.launch {
        if(name.isNotBlank() && amount.isFinite() && amount>=0.01) {
            val rounded=BigDecimal.valueOf(amount).setScale(2,RoundingMode.HALF_UP).toDouble()
            val id=dao.addBudget(Budget(name=name.trim(),limitAmount=rounded,type=BudgetType.normalize(type)))
            dao.saveBudgetPeriod(BudgetPeriod(id,currentMonthStart(),rounded))
        }
    }
    fun updateBudgetName(value:Budget) = viewModelScope.launch {
        if(value.id>0 && value.name.isNotBlank() && dao.budgetById(value.id)!=null) {
            dao.updateBudget(value.copy(name=value.name.trim(),type=BudgetType.normalize(value.type)))
        }
    }
    fun archiveBudget(budgetId:Long,fromMonth:Long=currentMonthStart()) = viewModelScope.launch {
        dao.budgetById(budgetId)?.let { budget ->
            if(budget.archivedFromMonth==null) dao.updateBudget(budget.copy(archivedFromMonth=currentMonthStart(fromMonth)))
        }
    }
    fun unarchiveBudget(budgetId:Long) = viewModelScope.launch {
        dao.budgetById(budgetId)?.let { budget ->
            if(budget.archivedFromMonth!=null) dao.updateBudget(budget.copy(archivedFromMonth=null))
        }
    }
    fun setBudgetClosed(budgetId:Long,monthStart:Long,closed:Boolean) = viewModelScope.launch {
        if(dao.budgetById(budgetId)==null) return@launch
        if(closed) dao.closeBudgetMonth(BudgetClosure(budgetId,monthStart)) else dao.reopenBudgetMonth(budgetId,monthStart)
    }
    private suspend fun budgetClosedInMonth(budgetId:Long,monthStart:Long)=dao.budgetClosureCount(budgetId,monthStart)>0
    fun setBudgetLimit(budgetId:Long,monthStart:Long,amount:Double) = viewModelScope.launch {
        if(dao.budgetById(budgetId)!=null && amount.isFinite() && amount>=0.01) {
            dao.saveBudgetPeriod(BudgetPeriod(budgetId,monthStart,BigDecimal.valueOf(amount).setScale(2,RoundingMode.HALF_UP).toDouble()))
        }
    }
    fun setTransactionReviewed(value:FinanceTransaction,reviewed:Boolean) = viewModelScope.launch {
        val current=dao.transactionById(value.id)?:return@launch
        val locked=current.settlementRevenueId!=null||(current.kind=="Receita"&&dao.settlementExpenses(current.id).isNotEmpty())
        if(!locked&&current.kind in listOf("Despesa","Receita")) dao.updateTransaction(current.copy(reviewed=reviewed))
    }
    fun deleteTransaction(value:FinanceTransaction) = viewModelScope.launch { dao.deleteTransactionAndClearSettlement(value) }
    fun deleteTransactions(values:List<FinanceTransaction>) = viewModelScope.launch {
        if(values.isNotEmpty()) dao.deleteTransactionsAndClearSettlement(values)
    }
    fun assignBudget(value:FinanceTransaction,budgetId:Long,rememberForFuture:Boolean=false) = viewModelScope.launch {
        val budget=dao.budgetById(budgetId)
        if(value.kind=="Despesa"&&value.budgetId==null&&budget!=null&&budgetVisibleInMonth(budget,currentMonthStart(value.date))&&!budgetClosedInMonth(budget.id,currentMonthStart(value.date))) {
            val key=normalizeMovementKey(value.title)
            val rule=if(rememberForFuture&&key.isNotBlank())BudgetRule(key,value.title.trim(),budget.id) else null
            dao.saveTransactionAndRule(value.copy(budgetId=budget.id),rule)
        }
    }
    internal fun prepareClassificationImport(context:android.content.Context,rawResponse:String,onComplete:(ClassificationImportPreview?,String?)->Unit) = viewModelScope.launch {
        val result=try {
            val response=parseClassificationResponse(rawResponse)
            val requestFile=classificationRequestFile(context,response.requestId)
            if(!requestFile.isFile) error("Este pedido não está pendente nesta Carteira ou já foi importado. Pede um novo ficheiro de resposta.")
            val request=withContext(Dispatchers.IO){parseClassificationRequest(requestFile.readText(Charsets.UTF_8))}
            val validated=validateClassificationAssignments(request,response)
            validated.preview
        } catch(cancelled:CancellationException){throw cancelled}
        catch(error:Exception){onComplete(null,error.message?:"Não foi possível validar a resposta.");return@launch}
        onComplete(result,null)
    }
    internal fun importClassificationResponse(context:android.content.Context,preview:ClassificationImportPreview,onComplete:(Boolean,String?)->Unit) = viewModelScope.launch {
        try {
            val requestFile=classificationRequestFile(context,preview.requestId)
            if(!requestFile.isFile) error("O pedido original já não está disponível. Cria um pedido novo.")
            val request=withContext(Dispatchers.IO){parseClassificationRequest(requestFile.readText(Charsets.UTF_8))}
            val response=ClassificationResponse(
                preview.requestId,
                preview.assignments.map{ClassificationResponseAssignment(it.transactionId,it.budgetId)}+
                    preview.expenseSplits.mapNotNull{split->split.parts.firstNotNullOfOrNull{part->part.budgetId?.let{ClassificationResponseAssignment(split.transactionId,it)}}},
                preview.settlements.map{ClassificationResponseSettlement(it.incomeId,it.expenseIds,it.expensePartRefs)},
                preview.expenseSplits.map{split->ClassificationResponseExpenseSplit(split.transactionId,split.parts.map{ClassificationResponseExpensePart(it.title,it.amount,it.budgetId)})}
            )
            val validated=validateClassificationAssignments(request,response)
            if(validated.preview!=preview)
                error("A resposta mudou desde a pré-visualização. Importa-a novamente.")
            dao.applyClassificationChanges(validated.budgetUpdates,validated.incomeUpdates,validated.settlementExpenseUpdates,validated.expensePartUpdates)
            withContext(Dispatchers.IO){requestFile.delete()}
            onComplete(true,null)
        } catch(cancelled:CancellationException){throw cancelled}
        catch(error:Exception){onComplete(false,error.message?:"Não foi possível importar a classificação.")}
    }
    private suspend fun validateClassificationAssignments(
        request:ClassificationRequest,response:ClassificationResponse
    ):ValidatedClassificationChanges{
        if(response.requestId!=request.requestId) error("A resposta não corresponde ao pedido original.")
        if(System.currentTimeMillis()-request.createdAt>30L*24*60*60*1000) error("Este pedido expirou. Cria um pedido novo.")
        if(response.assignments.isEmpty()&&response.settlements.isEmpty()&&response.expenseSplits.isEmpty())error("A resposta não contém classificações, divisões nem liquidações.")
        val requestedExpenses=request.expenses.associateBy{it.transactionId}
        val requestedIncomes=request.incomes.associateBy{it.transactionId}
        if(response.assignments.any{it.transactionId !in requestedExpenses}||response.settlements.any{it.incomeId !in requestedIncomes}||response.expenseSplits.any{it.transactionId !in requestedExpenses})
            error("A resposta contém movimentos que não pertencem ao pedido.")
        if(response.settlements.any{settlement->settlement.expenseIds.any{it !in requestedExpenses}})
            error("A liquidação contém despesas que não pertencem ao pedido.")
        if(response.settlements.any{settlement->settlement.expensePartRefs.any{it.transactionId !in requestedExpenses}})
            error("A liquidação contém parcelas que não pertencem ao pedido.")
        val stored=dao.transactionsByIds(request.expenses.map{it.transactionId}+request.incomes.map{it.transactionId}).associateBy{it.id}
        val budgets=dao.allBudgets().associateBy{it.id}
        val closedMonths=dao.allBudgetClosures().map{it.budgetId to it.monthStart}.toSet()
        val splitByExpense=response.expenseSplits.associateBy{it.transactionId}
        val budgetUpdates=mutableListOf<FinanceTransaction>()
        val incomeUpdates=mutableListOf<FinanceTransaction>()
        val settlementExpenseUpdates=mutableListOf<FinanceTransaction>()
        val expensePartUpdates=mutableListOf<FinanceTransaction>()
        val assignmentPreview=mutableListOf<ClassificationImportAssignment>()
        val settlementPreview=mutableListOf<ClassificationImportSettlement>()
        val splitPreview=mutableListOf<ClassificationImportExpenseSplit>()
        response.expenseSplits.forEach{split->
            val item=requestedExpenses[split.transactionId]?:error("Falta uma despesa dividida no pedido.")
            val transaction=stored[item.transactionId]?:error("Uma despesa do pedido já não existe. Cria um pedido novo.")
            if(split.parts.size!=2)error("Uma despesa dividida tem de conter duas partes.")
            val originalAmount=BigDecimal.valueOf(kotlin.math.abs(transaction.amount)).setScale(2,RoundingMode.HALF_UP)
            val requestedAmount=BigDecimal.valueOf(item.amount).setScale(2,RoundingMode.HALF_UP)
            val unchanged=transaction.kind=="Despesa"&&transaction.budgetId==null&&transaction.active&&transaction.settlementRevenueId==null&&
                item.active&&item.settlementIncomeId==null&&transaction.title==item.title&&transaction.date==item.date&&originalAmount.compareTo(requestedAmount)==0
            if(!unchanged)error("A despesa ‘${item.displayTitle}’ foi alterada ou já não pode ser dividida. Cria um pedido novo.")
            var splitTotal=BigDecimal.ZERO
            val previewParts=split.parts.map{part->
                if(part.title.isBlank()||part.title.length>120||!part.amount.isFinite()||part.amount<0.01||kotlin.math.abs(part.amount*100-kotlin.math.round(part.amount*100))>0.000001)
                    error("A resposta contém uma parte de despesa inválida.")
                val partAmount=BigDecimal.valueOf(part.amount).setScale(2,RoundingMode.UNNECESSARY)
                splitTotal=splitTotal.add(partAmount)
                val budgetName=if(part.budgetId==null)null else {
                    if(item.budgets.none{it.id==part.budgetId})error("A resposta escolheu um orçamento que não estava disponível para esta despesa.")
                    val budget=budgets[part.budgetId]?:error("Um orçamento escolhido já não existe. Pede uma nova classificação.")
                    if(!budgetVisibleInMonth(budget,currentMonthStart(transaction.date)))error("O orçamento ‘${budget.name}’ já não está disponível para esta despesa.")
                    if((budget.id to currentMonthStart(transaction.date)) in closedMonths)error("O orçamento ‘${budget.name}’ está fechado neste mês. Reabre-o ou cria um pedido novo.")
                    budget.name
                }
                ClassificationImportExpensePart(part.title.trim(),partAmount.toDouble(),part.budgetId,budgetName)
            }
            if(splitTotal.compareTo(originalAmount)!=0||splitTotal.compareTo(requestedAmount)!=0)
                error("A soma das partes tem de igualar exatamente o valor original da despesa.")
            val firstBudget=split.parts.firstNotNullOfOrNull{it.budgetId}
            val assignment=response.assignments.firstOrNull{it.transactionId==split.transactionId}
            if(if(firstBudget==null)assignment!=null else assignment?.budgetId!=firstBudget)
                error("A classificação da despesa dividida é inconsistente.")
            if(firstBudget!=null&&response.settlements.any{split.transactionId in it.expenseIds})
                error("Uma despesa com orçamento atribuído não pode estar numa liquidação.")
            splitPreview+=ClassificationImportExpenseSplit(split.transactionId,item.displayTitle,previewParts)
        }
        response.assignments.forEach{assignment->
            val item=requestedExpenses[assignment.transactionId]?:error("Falta uma despesa no pedido.")
            if(item.budgets.none{it.id==assignment.budgetId}) error("A resposta escolheu um orçamento que não estava disponível para este movimento.")
            val transaction=stored[item.transactionId]?:error("Um movimento do pedido já não existe. Cria um pedido novo.")
            val amount=BigDecimal.valueOf(kotlin.math.abs(transaction.amount)).setScale(2,RoundingMode.HALF_UP)
            val requestedAmount=BigDecimal.valueOf(item.amount).setScale(2,RoundingMode.HALF_UP)
            val unchanged=transaction.kind=="Despesa"&&transaction.budgetId==null&&transaction.active&&transaction.settlementRevenueId==null&&
                transaction.title==item.title&&transaction.date==item.date&&amount.compareTo(requestedAmount)==0
            if(!unchanged) error("O movimento ‘${item.displayTitle}’ foi alterado ou já não está por classificar. Cria um pedido novo.")
            val budget=budgets[assignment.budgetId]?:error("Um orçamento escolhido já não existe. Pede uma nova classificação.")
            if(!budgetVisibleInMonth(budget,currentMonthStart(transaction.date))) error("O orçamento ‘${budget.name}’ já não está disponível para este movimento.")
            if((budget.id to currentMonthStart(transaction.date)) in closedMonths) error("O orçamento ‘${budget.name}’ está fechado neste mês. Reabre-o ou cria um pedido novo.")
            if(splitByExpense.containsKey(transaction.id)) {
                val expected=splitByExpense.getValue(transaction.id).parts.firstNotNullOfOrNull{it.budgetId}
                if(expected!=budget.id)error("A classificação da despesa dividida é inconsistente.")
            } else {
                budgetUpdates+=transaction.copy(budgetId=budget.id)
                assignmentPreview+=ClassificationImportAssignment(transaction.id,budget.id,item.displayTitle,budget.name)
            }
        }
        val splitExpensesProcessed=mutableSetOf<Long>()
        val partSettlementIncomeIds=response.settlements.flatMap{settlement->
            settlement.expensePartRefs.map{ref->(ref.transactionId to ref.partIndex) to settlement.incomeId}
        }.toMap()
        fun splitTransactions(source:FinanceTransaction,split:ClassificationResponseExpenseSplit,wholeExpenseSettlementIncomeId:Long?):List<FinanceTransaction>{
            val sign=if(source.amount<0)-1 else 1
            return split.parts.mapIndexed{index,part->
                val settlementIncomeId=partSettlementIncomeIds[source.id to index]?:wholeExpenseSettlementIncomeId
                source.copy(
                    id=if(index==0)source.id else 0,
                    title=part.title.trim(),
                    amount=sign*part.amount,
                    budgetId=part.budgetId,
                    importKey=if(index==0)source.importKey else null,
                    active=settlementIncomeId==null,
                    settlementRevenueId=settlementIncomeId
                )
            }
        }
        response.settlements.forEach{settlement->
            val incomeItem=requestedIncomes[settlement.incomeId]?:error("A receita da liquidação não pertence ao pedido.")
            val income=stored[incomeItem.transactionId]?:error("Uma receita do pedido já não existe. Cria um pedido novo.")
            if(!income.amount.isFinite())error("O valor da receita não é válido para liquidar.")
            val previousExpenses=dao.settlementExpenses(income.id)
            if(previousExpenses.map{it.id}.toSet()!=incomeItem.previousExpenseIds.toSet())
                error("A liquidação da receita mudou desde o envio. Cria um pedido novo.")
            val incomeAmount=BigDecimal.valueOf(kotlin.math.abs(income.amount)).setScale(2,RoundingMode.HALF_UP)
            val requestedIncomeAmount=BigDecimal.valueOf(incomeItem.amount).setScale(2,RoundingMode.HALF_UP)
            val expectedIncomeActive=previousExpenses.isEmpty()
            val validIncome=income.kind=="Receita"&&income.active==expectedIncomeActive&&income.active==incomeItem.active&&income.budgetId==null&&
                income.title==incomeItem.title&&income.date==incomeItem.date&&incomeAmount.compareTo(requestedIncomeAmount)==0
            if(!validIncome)
                error("A receita ‘${incomeItem.displayTitle}’ foi alterada ou já não está disponível para liquidar.")
            val expenseItems=settlement.expenseIds.map{id->requestedExpenses[id]?:error("Uma despesa da liquidação não pertence ao pedido.")}
            val expenses=settlement.expenseIds.map{id->stored[id]?:error("Uma despesa da liquidação já não existe. Cria um pedido novo.")}
            val selectedSplitParts=settlement.expensePartRefs.map{ref->
                val item=requestedExpenses[ref.transactionId]?:error("Uma parcela da liquidação não pertence ao pedido.")
                val source=stored[ref.transactionId]?:error("A despesa de uma parcela já não existe. Cria um pedido novo.")
                val split=splitByExpense[ref.transactionId]?:error("Falta uma divisão de despesa referida na liquidação.")
                val part=split.parts.getOrNull(ref.partIndex)?:error("A liquidação refere uma parcela inválida.")
                if(part.budgetId!=null||source.kind!="Despesa"||!source.active||source.settlementRevenueId!=null||!item.active||item.settlementIncomeId!=null)
                    error("Só é possível liquidar parcelas ativas e sem orçamento.")
                Triple(ref,item,part)
            }
            val validExpenses=expenses.zip(expenseItems).all{(expense,item)->
                if(!expense.amount.isFinite())return@all false
                val amount=BigDecimal.valueOf(kotlin.math.abs(expense.amount)).setScale(2,RoundingMode.HALF_UP)
                val requestedAmount=BigDecimal.valueOf(item.amount).setScale(2,RoundingMode.HALF_UP)
                val stateMatches=if(item.settlementIncomeId==null)expense.active&&expense.settlementRevenueId==null
                    else item.settlementIncomeId==income.id&&!expense.active&&expense.settlementRevenueId==income.id
                expense.kind=="Despesa"&&stateMatches&&expense.active==item.active&&expense.budgetId==null&&
                    expense.title==item.title&&expense.date==item.date&&amount.compareTo(requestedAmount)==0
            }
            if(!validExpenses)error("Uma despesa escolhida para liquidar foi alterada, atribuída ou já não está disponível.")
            val regularTotal=expenses.fold(BigDecimal.ZERO){sum,expense->sum.add(BigDecimal.valueOf(kotlin.math.abs(expense.amount)).setScale(2,RoundingMode.HALF_UP))}
            val splitPartTotal=selectedSplitParts.fold(BigDecimal.ZERO){sum,(_,_,part)->sum.add(BigDecimal.valueOf(part.amount).setScale(2,RoundingMode.UNNECESSARY))}
            val total=regularTotal.add(splitPartTotal).setScale(2,RoundingMode.HALF_UP)
            if(total.compareTo(incomeAmount)!=0)error("As despesas escolhidas para ‘${incomeItem.displayTitle}’ não somam exatamente o valor da receita.")
            incomeUpdates+=income.copy(active=false)
            val selectedIds=settlement.expenseIds.toSet()
            settlementExpenseUpdates+=previousExpenses.filter{it.id !in selectedIds}.map{it.copy(active=true,settlementRevenueId=null)}
            expenses.forEach{expense->
                val split=splitByExpense[expense.id]
                if(split==null)settlementExpenseUpdates+=expense.copy(active=false,settlementRevenueId=income.id)
                else{
                    if(split.parts.any{it.budgetId!=null})error("Uma despesa com orçamento atribuído não pode estar numa liquidação.")
                    expensePartUpdates+=splitTransactions(expense,split,income.id)
                    splitExpensesProcessed+=expense.id
                }
            }
            val expenseTitles=expenseItems.mapIndexed{index,item->
                splitByExpense[item.transactionId]?.parts?.map{it.title.trim()}?:listOf(item.displayTitle)
            }.flatten()+selectedSplitParts.map{(_,_,part)->part.title.trim()}
            settlementPreview+=ClassificationImportSettlement(
                incomeId=income.id,
                incomeTitle=incomeItem.displayTitle,
                incomeAmount=incomeAmount.toDouble(),
                expenseIds=expenses.map{it.id},
                expenseTitles=expenseTitles,
                expensePartRefs=settlement.expensePartRefs
            )
        }
        response.expenseSplits.forEach{split->
            if(split.transactionId !in splitExpensesProcessed){
                val transaction=stored[split.transactionId]?:error("Uma despesa do pedido já não existe. Cria um pedido novo.")
                expensePartUpdates+=splitTransactions(transaction,split,null)
            }
        }
        return ValidatedClassificationChanges(
            budgetUpdates,incomeUpdates,settlementExpenseUpdates,expensePartUpdates,
            ClassificationImportPreview(request.requestId,assignmentPreview,settlementPreview,splitPreview)
        )
    }
    fun settleIncome(incomeId:Long,expenseIds:Set<Long>,onComplete:(Boolean)->Unit) = viewModelScope.launch {
        val settled=try {
            val income=dao.transactionById(incomeId)
            val ids=expenseIds.toList()
            val previousExpenses=dao.settlementExpenses(incomeId)
            val expenses=if(ids.isEmpty())emptyList() else dao.transactionsByIds(ids)
            val validIncome=income!=null&&income.kind=="Receita"&&income.amount.isFinite()&&
                (if(previousExpenses.isEmpty()) income.active else !income.active)
            val validExpenses=expenses.size==ids.size&&expenses.isNotEmpty()&&expenses.all{expense->
                expense.kind=="Despesa"&&expense.budgetId==null&&when(expense.settlementRevenueId){
                    incomeId->!expense.active
                    null->expense.active
                    else->false
                }
            }
            val selectedTotal=expenses.fold(BigDecimal.ZERO){total,expense->
                total.add(BigDecimal.valueOf(kotlin.math.abs(expense.amount)).setScale(2,RoundingMode.HALF_UP))
            }.setScale(2,RoundingMode.HALF_UP)
            val target=income?.let{BigDecimal.valueOf(kotlin.math.abs(it.amount)).setScale(2,RoundingMode.HALF_UP)}
            if(validIncome&&validExpenses&&target!=null&&selectedTotal.compareTo(target)==0){
                dao.updateIncomeSettlement(income!!,previousExpenses,expenses);true
            }else false
        } catch(cancelled:CancellationException){throw cancelled}
        catch(_:Exception){false}
        onComplete(settled)
    }
    fun undoIncomeSettlement(incomeId:Long,onComplete:(Boolean)->Unit) = viewModelScope.launch {
        val undone=try {
            val income=dao.transactionById(incomeId)
            val expenses=dao.settlementExpenses(incomeId)
            val valid=income!=null&&income.kind=="Receita"&&!income.active&&expenses.isNotEmpty()&&expenses.all{
                it.kind=="Despesa"&&!it.active&&it.settlementRevenueId==incomeId
            }
            if(valid){dao.undoIncomeSettlement(income!!,expenses);true}else false
        } catch(cancelled:CancellationException){throw cancelled}
        catch(_:Exception){false}
        onComplete(undone)
    }
    fun splitTransaction(
        original:FinanceTransaction,firstAmount:Double,secondAmount:Double,firstTitle:String,secondTitle:String,
        firstBudgetId:Long?,secondBudgetId:Long?,onComplete:(Boolean)->Unit
    ) = viewModelScope.launch {
        val split = try {
            val stored=dao.transactionById(original.id)
            val settlementLocked=stored?.settlementRevenueId!=null||stored?.let{it.kind=="Receita"&&dao.settlementExpenses(it.id).isNotEmpty()}==true
            fun rounded(value:Double)=BigDecimal.valueOf(value).setScale(2,RoundingMode.HALF_UP).toDouble()
            val first=rounded(firstAmount);val second=rounded(secondAmount);val total=rounded(kotlin.math.abs(original.amount))
            suspend fun validBudget(id:Long?):Boolean {
                if(id==null)return true
                val budget=dao.budgetById(id)?:return false
                return budget.id==original.budgetId||(budgetVisibleInMonth(budget,currentMonthStart(original.date))&&!budgetClosedInMonth(budget.id,currentMonthStart(original.date)))
            }
            val validBudgets=if(original.kind=="Despesa") validBudget(firstBudgetId)&&validBudget(secondBudgetId)
                else firstBudgetId==null&&secondBudgetId==null
            val sumMatches=BigDecimal.valueOf(first).add(BigDecimal.valueOf(second)).compareTo(BigDecimal.valueOf(total))==0
            if(settlementLocked||original.id<=0||!first.isFinite()||!second.isFinite()||first<0.01||second<0.01||!sumMatches||!validBudgets) false
            else {
                val sign=if(original.amount<0)-1 else 1
                val firstMovement=original.copy(
                    title=firstTitle.trim(),amount=if(sign<0)-first else first,
                    budgetId=if(original.kind=="Despesa")firstBudgetId else null
                )
                val secondMovement=original.copy(
                    id=0,title=secondTitle.trim(),amount=if(sign<0)-second else second,
                    budgetId=if(original.kind=="Despesa")secondBudgetId else null,
                    importKey=null
                )
                // Keep the source import key only on the first part; re-imports are then ignored by the unique key.
                dao.splitTransaction(firstMovement,secondMovement)
                true
            }
        } catch(cancelled:CancellationException){throw cancelled}
        catch(_:Exception){false}
        onComplete(split)
    }
}

/** Regresso do banco recebido pela atividade, à espera de ser concluído pelo ecrã (CarteiraApp). */
internal object BankReturnInbox { val pending = MutableStateFlow<BankReturn?>(null) }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState)
        // Ao recriar a atividade, o Android volta a entregar o mesmo intent: o regresso do banco só se trata uma vez.
        if (savedInstanceState == null) { receiveBankReturn(intent); receiveSummaryRequest(intent) }
        val dao = FinanceDb.get(this).dao()
        setContent { MaterialTheme(colorScheme = lightColorScheme(primary=Green, background=Paper, surface=Color.White)) {
            val model: FinanceModel = viewModel(factory=object: ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST") override fun <T:ViewModel> create(c:Class<T>):T = FinanceModel(dao) as T
            })
            val fundsModel: FundsModel = viewModel(factory=object: ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST") override fun <T:ViewModel> create(c:Class<T>):T = FundsModel(dao) as T
            })
            CarteiraApp(model, fundsModel)
        } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receiveBankReturn(intent)
        receiveSummaryRequest(intent)
    }

    /** Toque na notificação do resumo semanal: o CarteiraApp abre o e-mail com o resumo (WeeklyBackup). */
    private fun receiveSummaryRequest(intent: Intent?) {
        if (intent?.action == WeeklyBackup.ACTION_SUMMARY) WeeklyBackup.openRequest.value = true
    }

    private fun receiveBankReturn(intent: Intent?) {
        parseBankReturn(intent?.dataString, BuildConfig.APPLICATION_ID)?.let { BankReturnInbox.pending.value = it }
    }
}

@Composable private fun CarteiraApp(model: FinanceModel, fundsModel: FundsModel) {
    val accounts by model.accounts.collectAsState(); val transactions by model.transactions.collectAsState(); val budgets by model.budgets.collectAsState(); val budgetPeriods by model.budgetPeriods.collectAsState()
    val budgetRules by model.budgetRules.collectAsState()
    val budgetClosures by model.budgetClosures.collectAsState()
    val budgetKeywords by model.budgetKeywords.collectAsState()
    val closedKeys=remember(budgetClosures){budgetClosures.map{it.budgetId to it.monthStart}.toSet()}
    val context=LocalContext.current
    val prefs=remember{context.getSharedPreferences("carteira_prefs",android.content.Context.MODE_PRIVATE)}
    var activeAccountId by remember{mutableLongStateOf(prefs.getLong("active_account_id",0L))}
    var bankDialogAccount by remember{mutableStateOf<Account?>(null)}
    // Conclui a ligação ao banco quando a página de regresso devolve a autorização à app (pt.jokasman.carteira://banco).
    var bankLinkVersion by remember{mutableIntStateOf(0)}
    LaunchedEffect(Unit){
        BankReturnInbox.pending.collect{bankReturn->
            if(bankReturn==null)return@collect
            BankReturnInbox.pending.value=null
            val text=try{
                val result=withContext(Dispatchers.IO){completeBankReturn(context,bankReturn)}
                bankLinkVersion++
                "${result.aspsp}: ${result.accounts} conta(s) autorizada(s). Escolhe agora a conta do banco na janela Banco da conta."
            }catch(e:Exception){e.message?:"Não foi possível terminar a ligação ao banco."}
            android.widget.Toast.makeText(context,text,android.widget.Toast.LENGTH_LONG).show()
        }
    }
    val activeAccount=accounts.firstOrNull{it.id==activeAccountId}?:accounts.firstOrNull()
    val accountTx=remember(transactions,activeAccount?.id){
        activeAccount?.let{a->transactions.filter{it.accountId==a.id||it.toAccountId==a.id}}?:transactions
    }
    val coroutineScope=rememberCoroutineScope()
    LaunchedEffect(Unit){withContext(Dispatchers.IO){cleanupExpiredClassificationRequests(context)}}
    var section by remember { mutableStateOf("Orçamentos") }; var dialog by remember { mutableStateOf("") }
    var pendingDelete by remember { mutableStateOf<FinanceTransaction?>(null) }
    var pendingBulkDelete by remember { mutableStateOf<List<FinanceTransaction>?>(null) }
    var pendingBudgetAssignment by remember { mutableStateOf<FinanceTransaction?>(null) }
    var pendingSplit by remember { mutableStateOf<FinanceTransaction?>(null) }
    var pendingSettlementIncome by remember { mutableStateOf<FinanceTransaction?>(null) }
    var pendingSettlementDetails by remember { mutableStateOf<FinanceTransaction?>(null) }
    var pendingUndoSettlement by remember { mutableStateOf<FinanceTransaction?>(null) }
    var selectedMovementIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var pendingEdit by remember { mutableStateOf<FinanceTransaction?>(null) }
    var pendingAccountEdit by remember { mutableStateOf<Account?>(null) }
    var adjustmentAccount by remember { mutableStateOf<Account?>(null) }
    var pendingBudgetLimit by remember { mutableStateOf<BudgetLimitTarget?>(null) }
    var pendingBudgetEdit by remember { mutableStateOf<Budget?>(null) }
    var pendingBudgetArchive by remember { mutableStateOf<Budget?>(null) }
    var archiveFromMonth by remember { mutableLongStateOf(currentMonthStart()) }
    var activeBudgetId by remember { mutableStateOf<Long?>(null) }
    var movementBudgetId by remember { mutableStateOf<Long?>(null) }
    var selectedBudgetMonth by remember { mutableLongStateOf(currentMonthStart()) }
    var budgetSort by remember { mutableStateOf("Maior gasto") }
    var showClosedBudgets by remember { mutableStateOf(false) }
    var showArchivedBudgets by remember { mutableStateOf(false) }
    var budgetTypeFilter by remember { mutableStateOf<String?>(null) }
    var topMenuExpanded by remember { mutableStateOf(false) }
    var showCompareDialog by remember { mutableStateOf(false) }
    var budgetMenuExpanded by remember { mutableStateOf(false) }
    var budgetReportBusy by remember { mutableStateOf(false) }
    var pendingCsvImport by remember { mutableStateOf<ParsedBankCsv?>(null) }
    var csvImportAccountId by remember { mutableLongStateOf(0L) }
    var csvImportError by remember { mutableStateOf<String?>(null) }
    var csvImportResult by remember { mutableStateOf<CsvImportResult?>(null) }
    var csvImporting by remember { mutableStateOf(false) }
    var classificationNotice by remember { mutableStateOf<String?>(null) }
    var pendingClassificationRequest by remember { mutableStateOf<ClassificationRequest?>(null) }
    var pendingClassificationImport by remember { mutableStateOf<ClassificationImportPreview?>(null) }
    var classificationImporting by remember { mutableStateOf(false) }
    var classificationImportedMessage by remember { mutableStateOf<String?>(null) }
    val fundGroups by fundsModel.groups.collectAsState(); val funds by fundsModel.funds.collectAsState()
    val fundOperations by fundsModel.operations.collectAsState(); val fundAudit by fundsModel.audit.collectAsState()
    val fundLedger=remember(funds,fundOperations){computeFundLedger(funds,fundOperations)}
    var activeGroupId by remember { mutableStateOf<String?>(null) }
    var activeFundId by remember { mutableStateOf<String?>(null) }
    var groupTab by remember { mutableIntStateOf(0) }
    var groupSimplified by remember { mutableStateOf(false) }
    var fundHistory by remember { mutableStateOf(FundHistoryState()) }
    var showInactiveGroups by remember { mutableStateOf(false) }
    var groupMenuExpanded by remember { mutableStateOf(false) }
    var fundDraft by remember { mutableStateOf<FundOperationDraft?>(null) }
    var fundDialog by remember { mutableStateOf<Fund?>(null) }
    var showFundDialog by remember { mutableStateOf(false) }
    var groupDialog by remember { mutableStateOf<FundGroup?>(null) }
    var showGroupDialog by remember { mutableStateOf(false) }
    var pendingFundDelete by remember { mutableStateOf<Fund?>(null) }
    var pendingFundOpDelete by remember { mutableStateOf<FundOperation?>(null) }
    var pendingDebtMateImport by remember { mutableStateOf<DebtMateExport?>(null) }
    var fundNotice by remember { mutableStateOf<String?>(null) }
    val activeGroup=fundGroups.firstOrNull{it.id==activeGroupId}
    val activeFund=funds.firstOrNull{it.id==activeFundId}
    val groupFunds=remember(funds,activeGroupId){funds.filter{it.groupId==activeGroupId}}
    val debtMatePicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        if(uri!=null) coroutineScope.launch {
            try {
                val raw=withContext(Dispatchers.IO){
                    val bytes=context.contentResolver.openInputStream(uri)?.use{it.readBytes()}?:error("Não foi possível abrir o ficheiro selecionado.")
                    if(bytes.size>5*1024*1024) error("O ficheiro é demasiado grande (limite: 5 MB).")
                    bytes.toString(Charsets.UTF_8)
                }
                fundsModel.prepareDebtMateImport(raw){data,error-> if(error!=null) fundNotice=error else pendingDebtMateImport=data}
            } catch(cancelled:CancellationException){throw cancelled}
            catch(error:Exception){fundNotice=error.message?:"Não foi possível ler o ficheiro do DebtMate."}
        }
    }
    fun openDebtMatePicker(){fundNotice=null;debtMatePicker.launch(arrayOf("application/json","text/json","text/plain","*/*"))}
    fun openFundGroup(group:FundGroup){activeGroupId=group.id;activeFundId=null;section="GrupoFundos"}
    /** Novo envio: from = fundo que envia, to = fundo que recebe (qualquer um pode ficar por escolher). */
    fun newFundEnvio(from:Fund?,to:Fund?){
        if(groupFunds.count{!it.archived}<2){fundNotice="Precisas de pelo menos dois fundos neste grupo para registar um envio.";return}
        fundDraft=FundOperationDraft(null,from?.id,to?.id,groupId=activeGroupId)
    }
    fun settleFundDebt(debt:FundDebt){fundDraft=FundOperationDraft(null,debt.debtorId,debt.creditorId,debt.amountCents,activeGroupId,lockFunds=true)}
    fun editFundOperation(op:FundOperation){fundDraft=FundOperationDraft(op,op.fromFundId,op.toFundId,groupId=activeGroupId)}
    var mirrorState by remember { mutableStateOf(mirrorStatus(context)) }
    var showMirrorDialog by remember { mutableStateOf(false) }
    var mirrorSyncing by remember { mutableStateOf(false) }
    suspend fun runMirrorSync(force:Boolean):String?{
        val link=loadMirrorLink(context)?:return "Liga primeiro o espelho."
        if(!force&&fundGroups.isEmpty()&&funds.isEmpty()&&budgets.isEmpty()) return null
        mirrorSyncing=true
        val error=try{
            val snapshot=withContext(Dispatchers.Default){buildMirrorSnapshot(fundGroups,funds,fundOperations,fundAudit,budgets,budgetPeriods,budgetClosures,accountTx)}
            withContext(Dispatchers.IO){uploadMirrorSnapshot(context,link,snapshot,force)}
        } finally { mirrorSyncing=false }
        mirrorState=mirrorStatus(context)
        return error
    }
    // Atualiza o espelho alguns segundos depois de cada alteração (fundos ou orçamentos).
    LaunchedEffect(fundGroups,funds,fundOperations,fundAudit,budgets,budgetPeriods,budgetClosures,accountTx,mirrorState.linked){
        if(!mirrorState.linked) return@LaunchedEffect
        kotlinx.coroutines.delay(4000)
        runMirrorSync(false)
    }
    androidx.activity.compose.BackHandler(enabled=section=="DetalheOrçamento"){section="Orçamentos"}
    androidx.activity.compose.BackHandler(enabled=section=="DetalheFundo"||section=="GrupoFundos"){
        if(section=="DetalheFundo"){section="GrupoFundos";activeFundId=null} else {section="Fundos";activeGroupId=null}
    }
    val csvPicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        if(uri!=null) coroutineScope.launch {
            try {
                val parsed=withContext(Dispatchers.IO){
                    val bytes=context.contentResolver.openInputStream(uri)?.use{it.readBytes()}?:error("Não foi possível abrir o ficheiro selecionado.")
                    if(bytes.size>15*1024*1024) error("O CSV é demasiado grande para importar (limite: 15 MB).")
                    parseMillenniumCsv(bytes)
                }
                pendingCsvImport=parsed
                csvImportAccountId=activeAccount?.id?:accounts.firstOrNull()?.id?:0L
                csvImportError=null
            } catch(cancelled:CancellationException){throw cancelled}
            catch(error:Exception){csvImportError=error.message?:"Não foi possível ler o CSV."}
        }
    }
    fun openCsvPicker(){csvImportError=null;csvPicker.launch(arrayOf("text/csv","text/comma-separated-values","application/vnd.ms-excel","text/plain","*/*"))}
    // Cópia de segurança: todos os dados num ficheiro (Backup.kt), para reinstalar a app ou mudar de telemóvel.
    var restoreCandidate by remember{mutableStateOf<BackupCandidate?>(null)}
    var backupBusy by remember{mutableStateOf(false)}
    var showWeeklyBackup by remember{mutableStateOf(false)}
    // Cópia e resumo semanais (WeeklyBackup.kt): volta a marcar a tarefa se se perdeu; abre o e-mail quando a notificação é tocada.
    LaunchedEffect(Unit){
        runCatching{WeeklyBackup.schedule(context,replace=false)}
        WeeklyBackup.openRequest.collect{requested->
            if(!requested)return@collect
            WeeklyBackup.openRequest.value=false
            val error=runCatching{WeeklyBackup.openSummaryEmail(context)}.getOrElse{it.message?:"Não foi possível preparar o resumo."}
            if(error!=null)android.widget.Toast.makeText(context,error,android.widget.Toast.LENGTH_LONG).show()
        }
    }
    fun toast(text:String)=android.widget.Toast.makeText(context,text,android.widget.Toast.LENGTH_LONG).show()
    val backupExporter=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")){uri->
        if(uri!=null) coroutineScope.launch {
            backupBusy=true
            try{
                withContext(Dispatchers.IO){Backup.export(context,uri)}
                toast("Cópia guardada. Tem todos os teus dados: guarda-a num sítio seguro (por exemplo, o teu Google Drive).")
            }catch(cancelled:CancellationException){throw cancelled}
            catch(e:Exception){toast(e.message?:"Não foi possível guardar a cópia.")}
            finally{backupBusy=false}
        }
    }
    val backupPicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        if(uri!=null) coroutineScope.launch {
            backupBusy=true
            try{restoreCandidate=withContext(Dispatchers.IO){Backup.prepareRestore(context,uri)}}
            catch(cancelled:CancellationException){throw cancelled}
            catch(e:Exception){toast(e.message?:"Não foi possível ler a cópia.")}
            finally{backupBusy=false}
        }
    }
    val classificationPicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        if(uri!=null) coroutineScope.launch {
            try {
                val raw=withContext(Dispatchers.IO){
                    val bytes=context.contentResolver.openInputStream(uri)?.use{it.readBytes()}?:error("Não foi possível abrir o ficheiro selecionado.")
                    if(bytes.size>2*1024*1024) error("A resposta é demasiado grande para importar (limite: 2 MB).")
                    bytes.toString(Charsets.UTF_8)
                }
                model.prepareClassificationImport(context,raw){preview,error->
                    if(error!=null) classificationNotice=error else pendingClassificationImport=preview
                }
            } catch(cancelled:CancellationException){throw cancelled}
            catch(error:Exception){classificationNotice=error.message?:"Não foi possível ler a resposta de classificação."}
        }
    }
    fun openClassificationPicker(){classificationNotice=null;classificationPicker.launch(arrayOf("application/json","text/json","*/*"))}
    val classificationRequestExporter=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")){uri->
        val request=pendingClassificationRequest
        pendingClassificationRequest=null
        if(uri==null) classificationNotice="A exportação do pedido foi cancelada."
        else if(request==null) classificationNotice="Não foi possível recuperar o pedido para exportar."
        else coroutineScope.launch {
            try {
                withContext(Dispatchers.IO){
                    saveClassificationRequest(context,request)
                    val bytes=request.toJson().toString().toByteArray(Charsets.UTF_8)
                    context.contentResolver.openOutputStream(uri,"wt")?.use{it.write(bytes)}
                        ?:error("Não foi possível guardar o pedido no local escolhido.")
                }
                classificationNotice="Pedido guardado. Carrega este ficheiro na página Classificar e liquidar para criar a ligação a enviar."
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://jokasman.github.io/carteira/classificacao/")))
                }.onFailure {
                    classificationNotice="Pedido guardado. Abre https://jokasman.github.io/carteira/classificacao/ e carrega o ficheiro para criar a ligação."
                }
            } catch(cancelled:CancellationException){throw cancelled}
            catch(error:Exception){classificationNotice=error.message?:"Não foi possível exportar o pedido de classificação."}
        }
    }
    fun requestMovementClassification(selected:List<FinanceTransaction>){
        val selectedIds=selected.map{it.id}.toSet()
        val selectedIncomes=selected.filter{income->
            income.kind=="Receita"&&settlementIncomeCanBeRequested(income,transactions)&&
                transactions.filter{it.settlementRevenueId==income.id}.all{it.id in selectedIds}
        }
        val selectedExpenses=selected.filter{it.kind=="Despesa"&&it.budgetId==null&&it.active&&it.settlementRevenueId==null&&!it.reviewed}
        val incomeRequests=selectedIncomes.filter{income->
            transactions.any{it.settlementRevenueId==income.id}||selectedExpenses.isNotEmpty()
        }.map{income->
            val previous=selected.filter{it.settlementRevenueId==income.id}
            ClassificationRequestIncome(income.id,income.date,income.title,income.title.ifBlank{"Receita"},
                BigDecimal.valueOf(kotlin.math.abs(income.amount)).setScale(2,RoundingMode.HALF_UP).toDouble(),income.active,previous.map{it.id})
        }
        val incomeIds=incomeRequests.map{it.transactionId}.toSet()
        val candidateExpenses=(selectedExpenses+selected.filter{it.settlementRevenueId?.let(incomeIds::contains)==true}).distinctBy{it.id}
        val expenseRequests=candidateExpenses.mapNotNull{transaction->
            val linkedIncomeId=transaction.settlementRevenueId?.takeIf{it in incomeIds}
            val available=if(linkedIncomeId==null)budgets.filter{budgetVisibleInMonth(it,currentMonthStart(transaction.date))&&(it.id to currentMonthStart(transaction.date)) !in closedKeys}
                .map{ClassificationBudgetOption(it.id,it.name)} else emptyList()
            if(available.isEmpty()&&incomeRequests.isEmpty())null else ClassificationRequestItem(
                transactionId=transaction.id,
                date=transaction.date,
                title=transaction.title,
                displayTitle=transaction.title.ifBlank{"Despesa"},
                amount=BigDecimal.valueOf(kotlin.math.abs(transaction.amount)).setScale(2,RoundingMode.HALF_UP).toDouble(),
                budgets=available,
                active=transaction.active,
                settlementIncomeId=linkedIncomeId
            )
        }
        if(expenseRequests.isEmpty()){
            classificationNotice="Seleciona despesas sem orçamento para classificar ou uma receita e despesas elegíveis para liquidar."
            return
        }
        val request=ClassificationRequest(UUID.randomUUID().toString(),System.currentTimeMillis(),expenseRequests,incomeRequests)
        pendingClassificationRequest=request
        classificationRequestExporter.launch("carteira-pedido-${request.requestId.take(8)}.json")
    }
    fun addMovement(budgetId: Long? = null) { pendingEdit = null; movementBudgetId = budgetId; dialog = "movimento" }
    fun editMovement(value: FinanceTransaction) { pendingEdit = value; movementBudgetId = null; dialog = "movimento" }
    // Relatório PDF a comparar dois meses (formato espelhado: mês A à esquerda, mês B à direita).
    fun shareCompareReport(monthA:Long,monthB:Long,mode:CompareMode){
        if(budgetReportBusy) return
        val rows=budgets.filter{budgetVisibleInMonth(it,monthB)&&(budgetTypeFilter==null||it.type==budgetTypeFilter)}.map{b->
            CompareRow(b.name,budgetLimitFor(b,budgetPeriods,monthA),budgetSpent(b,accountTx,monthA),budgetLimitFor(b,budgetPeriods,monthB),budgetSpent(b,accountTx,monthB))
        }
        fun short(m:Long)=SimpleDateFormat("MMM",Locale("pt","PT")).format(Date(m)).replace(".","").replaceFirstChar{it.titlecase(Locale("pt","PT"))}
        fun long(m:Long)=short(m)+" "+SimpleDateFormat("yyyy",Locale("pt","PT")).format(Date(m))
        budgetReportBusy=true
        coroutineScope.launch {
            try {
                val file=withContext(Dispatchers.IO){buildBudgetsComparePdf(context,activeAccount?.name,long(monthA),long(monthB),short(monthA),short(monthB),mode,rows)}
                sharePdfToWhatsApp(context,file)
            } catch(e:CancellationException){throw e}
            catch(e:Exception){
                android.widget.Toast.makeText(context,"Não foi possível gerar o relatório: ${e.message?:e.javaClass.simpleName}",android.widget.Toast.LENGTH_LONG).show()
            } finally { budgetReportBusy=false }
        }
    }
    fun shareBudgetsReport(){
        if(budgetReportBusy) return
        val month=selectedBudgetMonth
        val rows=visibleSortedBudgets(budgets,closedKeys,accountTx,budgetPeriods,month,budgetSort,showClosedBudgets,showArchivedBudgets,budgetTypeFilter).map{b->
            BudgetReportRow(b.name,budgetLimitFor(b,budgetPeriods,month),budgetSpent(b,accountTx,month),(b.id to month) in closedKeys,!budgetVisibleInMonth(b,month))
        }
        val filterSummary=listOf(
            if(showClosedBudgets)"com fechados" else "sem fechados",
            if(showArchivedBudgets)"com arquivados" else "sem arquivados"
        ).joinToString(", ")
        val label=monthLabel(month)+if(month==currentMonthStart())" · situação atual" else ""
        budgetReportBusy=true
        coroutineScope.launch {
            try {
                val file=withContext(Dispatchers.IO){buildBudgetsReportPdf(context,activeAccount?.name,label,filterSummary,budgetSort,rows)}
                sharePdfToWhatsApp(context,file)
            } catch(e:CancellationException){throw e}
            catch(e:Exception){
                android.widget.Toast.makeText(context,"Não foi possível gerar o relatório: ${e.message?:e.javaClass.simpleName}",android.widget.Toast.LENGTH_LONG).show()
            } finally { budgetReportBusy=false }
        }
    }
    val activeBudget = budgets.firstOrNull { it.id == activeBudgetId }
    val canAddBudgetMovement = activeBudget != null && selectedBudgetMonth == currentMonthStart() && budgetVisibleInMonth(activeBudget, selectedBudgetMonth) && (activeBudget.id to selectedBudgetMonth) !in closedKeys
    val pageTitle = when (section) { "DetalheOrçamento" -> activeBudget?.name ?: "Orçamento"; "GrupoFundos" -> activeGroup?.name ?: "Grupo"; "DetalheFundo" -> activeFund?.name ?: "Fundo"; else -> section }
    // Menu ⋮ com as ações do ecrã em vigor (no topo dos detalhes; na primeira linha de Orçamentos, Fundos e Contas).
    val actionsMenu: @Composable () -> Unit = {
            Box {
                IconButton(onClick={topMenuExpanded=true}){Icon(Icons.Default.MoreVert,"Ações",tint=Green)}
                DropdownMenu(expanded=topMenuExpanded,onDismissRequest={topMenuExpanded=false}){
                    @Composable fun action(label:String,icon:androidx.compose.ui.graphics.vector.ImageVector,enabled:Boolean=true,color:Color=Ink,onClick:()->Unit)=
                        DropdownMenuItem(text={Text(label,color=if(enabled)color else Muted)},leadingIcon={Icon(icon,null,tint=if(enabled)(if(color==Ink)Green else color) else Muted)},enabled=enabled,onClick={topMenuExpanded=false;onClick()})
                    @Composable fun heading(label:String)=Text(label,color=Muted,style=MaterialTheme.typography.labelSmall,fontWeight=FontWeight.SemiBold,modifier=Modifier.padding(horizontal=12.dp,vertical=4.dp))
                    when(section){
                        "Orçamentos"->{
                            action("Novo orçamento",Icons.Default.Add){pendingBudgetLimit=null;pendingBudgetEdit=null;dialog="orçamento"}
                            action("Partilhar relatório PDF",Icons.Default.PictureAsPdf,enabled=!budgetReportBusy){shareBudgetsReport()}
                            action("Comparar meses (PDF)",Icons.Default.CompareArrows,enabled=!budgetReportBusy){showCompareDialog=true}
                            HorizontalDivider();heading("Ordenar")
                            listOf("Maior gasto","Menor gasto","Maior limite","Menor limite","Maior percentagem","Menor percentagem","Nome A–Z","Nome Z–A").forEach{option->
                                DropdownMenuItem(text={Text(option,fontWeight=if(option==budgetSort)FontWeight.Bold else FontWeight.Normal,color=if(option==budgetSort)Green else Ink)},onClick={budgetSort=option;topMenuExpanded=false})
                            }
                            HorizontalDivider();heading("Filtros")
                            DropdownMenuItem(text={Text("Mostrar fechados")},leadingIcon={Checkbox(showClosedBudgets,null)},onClick={showClosedBudgets=!showClosedBudgets})
                            DropdownMenuItem(text={Text("Mostrar arquivados")},leadingIcon={Checkbox(showArchivedBudgets,null)},onClick={showArchivedBudgets=!showArchivedBudgets})
                            HorizontalDivider();heading("Tipo")
                            (listOf<String?>(null)+BudgetType.all).forEach{type->
                                DropdownMenuItem(text={Text(type?.let{BudgetType.label(it)}?:"Todos os tipos",fontWeight=if(type==budgetTypeFilter)FontWeight.Bold else FontWeight.Normal,color=if(type==budgetTypeFilter)Green else Ink)},onClick={budgetTypeFilter=type;topMenuExpanded=false})
                            }
                        }
                        "DetalheOrçamento"->activeBudget?.let{budget->
                            val closed=(budget.id to selectedBudgetMonth) in closedKeys
                            val archivedInMonth=budget.archivedFromMonth?.let{selectedBudgetMonth>=it}?:false
                            action("Novo movimento",Icons.Default.Add,enabled=canAddBudgetMovement){addMovement(budget.id)}
                            action("Editar orçamento",Icons.Default.Edit){pendingBudgetEdit=budget;dialog="editar-orçamento"}
                            action("Alterar limite deste mês",Icons.Default.Tune){pendingBudgetLimit=BudgetLimitTarget(budget.id,selectedBudgetMonth,budgetLimitFor(budget,budgetPeriods,selectedBudgetMonth));dialog="budget-limit"}
                            if(!archivedInMonth) action(if(closed)"Reabrir este mês" else "Fechar este mês",if(closed)Icons.Default.LockOpen else Icons.Default.Lock){model.setBudgetClosed(budget.id,selectedBudgetMonth,!closed)}
                            HorizontalDivider()
                            if(budget.archivedFromMonth==null) action("Arquivar",Icons.Default.Archive,color=Coral){archiveFromMonth=selectedBudgetMonth;pendingBudgetArchive=budget}
                            else action("Desarquivar",Icons.Default.Unarchive){model.unarchiveBudget(budget.id)}
                        }
                        "Fundos"->{
                            action("Novo grupo",Icons.Default.Add){groupDialog=null;showGroupDialog=true}
                            action("Importar do DebtMate",Icons.Default.FileOpen){openDebtMatePicker()}
                            action("Espelho no DebtMate",Icons.Default.CloudUpload){showMirrorDialog=true}
                        }
                        "GrupoFundos"->activeGroup?.let{group->
                            action("Registar envio",Icons.Default.SwapHoriz,enabled=!group.archived){newFundEnvio(null,null)}
                            action("Adicionar fundo",Icons.Default.PersonAdd,enabled=!group.archived){fundDialog=null;showFundDialog=true}
                            action("Editar grupo",Icons.Default.Edit){groupDialog=group;showGroupDialog=true}
                            HorizontalDivider()
                            action(if(group.archived)"Reativar grupo" else "Arquivar grupo",if(group.archived)Icons.Default.Unarchive else Icons.Default.Archive,color=if(group.archived)Ink else Coral){
                                fundsModel.setGroupArchived(group.id,!group.archived){error->fundNotice=error?:if(group.archived)"Grupo reativado." else "Grupo arquivado."}
                            }
                        }
                        "DetalheFundo"->activeFund?.let{fund->
                            val canAct=!fund.archived&&activeGroup?.archived!=true
                            val hasHistory=fundOperations.any{it.fromFundId==fund.id||it.toFundId==fund.id}
                            action("Enviar",Icons.Default.ArrowUpward,enabled=canAct){newFundEnvio(fund,null)}
                            action("Receber",Icons.Default.ArrowDownward,enabled=canAct){newFundEnvio(null,fund)}
                            action("Editar fundo",Icons.Default.Edit){fundDialog=fund;showFundDialog=true}
                            HorizontalDivider()
                            action(if(fund.archived)"Reativar fundo" else "Arquivar fundo",if(fund.archived)Icons.Default.Unarchive else Icons.Default.Archive,color=if(fund.archived)Ink else Coral){
                                fundsModel.setFundArchived(fund.id,!fund.archived){error->if(error!=null)fundNotice=error}
                            }
                            if(!hasHistory) action("Eliminar fundo",Icons.Default.Delete,color=Coral){pendingFundDelete=fund}
                        }
                        "Contas"->{
                            action("Nova conta",Icons.Default.Add){pendingAccountEdit=null;dialog="conta"}
                            HorizontalDivider();heading("Cópia de segurança")
                            action("Guardar cópia de todos os dados",Icons.Default.Backup,enabled=!backupBusy){backupExporter.launch(backupFileName(System.currentTimeMillis()))}
                            action("Restaurar uma cópia",Icons.Default.Restore,enabled=!backupBusy){backupPicker.launch(arrayOf("*/*"))}
                            action("Cópia e resumo semanais",Icons.Default.Schedule){showWeeklyBackup=true}
                        }
                        else->{}
                    }
                }
            }
    }
    Scaffold(containerColor=Paper, topBar={
        // Sem cabeçalho a repetir o nome do separador: só voltar + nome nos ecrãs de detalhe e o menu ⋮ com as ações.
        if(section in listOf("Movimentos","Orçamentos","Fundos","Contas")) Spacer(Modifier.fillMaxWidth().background(Paper).statusBarsPadding())
        else Row(Modifier.fillMaxWidth().background(Paper).statusBarsPadding().padding(start=6.dp,end=4.dp,top=4.dp,bottom=0.dp).heightIn(min=48.dp),verticalAlignment=Alignment.CenterVertically){
            val back:(()->Unit)?=when(section){
                "DetalheOrçamento"->{{section="Orçamentos"}}
                "GrupoFundos"->{{section="Fundos";activeGroupId=null}}
                "DetalheFundo"->{{section="GrupoFundos";activeFundId=null}}
                else->null
            }
            if(back!=null){
                IconButton(onClick=back){Icon(Icons.Default.ArrowBack,"Voltar",tint=Green)}
                Text(pageTitle,style=MaterialTheme.typography.titleLarge,color=Ink,fontWeight=FontWeight.Bold,maxLines=1,modifier=Modifier.weight(1f))
            } else Spacer(Modifier.weight(1f))
            actionsMenu()
        }
    }, bottomBar={ NavigationBar(containerColor=Color.White) {
        listOf("Movimentos" to Icons.Default.ReceiptLong, "Orçamentos" to Icons.Default.PieChart, "Fundos" to Icons.Default.Savings, "Contas" to Icons.Default.AccountBalanceWallet).forEach { (label, icon) ->
            NavigationBarItem(selected=section==label || (section=="DetalheOrçamento" && label=="Orçamentos") || (section in listOf("GrupoFundos","DetalheFundo") && label=="Fundos"), onClick={section=label;selectedMovementIds=emptySet();activeFundId=null;activeGroupId=null}, icon={Icon(icon,label)}, label={Text(label, style=MaterialTheme.typography.labelSmall.copy(fontSize=9.sp,lineHeight=10.sp),maxLines=1,softWrap=false,textAlign=TextAlign.Center)}, colors=NavigationBarItemDefaults.colors(selectedIconColor=Green,selectedTextColor=Green,indicatorColor=Mint))
        }
    } }) { pad ->
        when(section) {
            "Movimentos" -> TransactionsPage(Modifier.padding(pad), accountTx, accounts, budgets, closedKeys, selectedMovementIds, {selectedMovementIds=it}, {pendingBulkDelete=it}, {pendingBudgetAssignment=it;dialog="atribuir-orçamento"}, {editMovement(it)}, {addMovement()}, {openCsvPicker()}, {openClassificationPicker()}, {requestMovementClassification(it)}, {pendingSettlementIncome=it;dialog="liquidar-receita"}, {pendingSettlementDetails=it;dialog="ver-liquidacao"}, activeAccount?.name, {t,reviewed->model.setTransactionReviewed(t,reviewed)}, activeAccount, {account->activeAccountId=account.id;prefs.edit().putLong("active_account_id",account.id).apply();selectedMovementIds=emptySet()})
            "Fundos" -> FundGroupsPage(Modifier.padding(pad), menu=actionsMenu, fundGroups, funds, fundLedger, showInactiveGroups, {showInactiveGroups=it}, {openFundGroup(it)}, {groupDialog=null;showGroupDialog=true}, {openDebtMatePicker()}, mirrorState, mirrorSyncing, {showMirrorDialog=true})
            "GrupoFundos" -> FundGroupPage(Modifier.padding(pad), activeGroup, funds, fundOperations, fundAudit, fundLedger, groupTab, {groupTab=it}, groupSimplified, {groupSimplified=it}, fundHistory, {fundHistory=it},
                {fund->activeFundId=fund.id;section="DetalheFundo"}, {fund->fundDialog=fund;showFundDialog=true}, {fundDialog=null;showFundDialog=true},
                {newFundEnvio(null,null)}, {op->editFundOperation(op)}, {op->pendingFundOpDelete=op}, {debt->settleFundDebt(debt)},
                {section="Fundos";activeGroupId=null})
            "DetalheFundo" -> FundDetailPage(Modifier.padding(pad), activeFund, groupFunds, fundOperations, fundLedger, activeGroup?.archived==true,
                {newFundEnvio(activeFund,null)}, {newFundEnvio(null,activeFund)},
                {op->editFundOperation(op)},
                {debt->settleFundDebt(debt)},
                {fundDialog=activeFund;showFundDialog=true},
                {archived->activeFund?.let{fund->fundsModel.setFundArchived(fund.id,archived){error->if(error!=null)fundNotice=error}}},
                {pendingFundDelete=activeFund},
                {section="GrupoFundos";activeFundId=null})
            "Contas" -> AccountsPage(Modifier.padding(pad), menu=actionsMenu, accounts, transactions, activeAccount?.id, {account->activeAccountId=account.id;prefs.edit().putLong("active_account_id",account.id).apply();selectedMovementIds=emptySet()}, {pendingAccountEdit=null;dialog="conta"}, {pendingAccountEdit=it;dialog="editar-conta"}, {bankDialogAccount=it})
            "Orçamentos" -> BudgetsPage(Modifier.padding(pad), budgets, closedKeys, accountTx, budgetPeriods, selectedBudgetMonth, {selectedBudgetMonth=it}, budgetSort, showClosedBudgets, showArchivedBudgets, {showClosedBudgets=it}, {pendingBudgetLimit=null;pendingBudgetEdit=null;dialog="orçamento"}, {budget->addMovement(budget.id)}, {budget->activeBudgetId=budget.id;section="DetalheOrçamento"}, {budget,closed->model.setBudgetClosed(budget.id,selectedBudgetMonth,closed)}, budgetTypeFilter, menu=actionsMenu)
            "DetalheOrçamento" -> BudgetDetailPage(Modifier.padding(pad), activeBudget, activeBudget?.let{(it.id to selectedBudgetMonth) in closedKeys}?:false, {budget,closed->model.setBudgetClosed(budget.id,selectedBudgetMonth,closed)}, accountTx, accounts, budgetPeriods, selectedBudgetMonth, {selectedBudgetMonth=it}, {addMovement(activeBudget?.id)}, {pendingDelete=it}, {editMovement(it)}, {budget,monthStart,amount->pendingBudgetLimit=BudgetLimitTarget(budget.id,monthStart,amount);dialog="budget-limit"}, {budget->pendingBudgetEdit=budget;dialog="editar-orçamento"}, {budget->archiveFromMonth=selectedBudgetMonth;pendingBudgetArchive=budget}, {budget->model.unarchiveBudget(budget.id)}, budgetKeywords.filter{it.budgetId==activeBudget?.id}, {text->activeBudget?.let{model.addBudgetKeyword(it.id,text)}}, {keyword->model.removeBudgetKeyword(keyword.id)})
        }
    }
    if(dialog.isNotEmpty()) when(dialog) {
        "movimento" -> TransactionDialog(accounts,budgets,closedKeys,budgetRules,budgetKeywords,budgets.firstOrNull{it.id==movementBudgetId},pendingEdit,{value,rememberRule,forgetRule,done->model.saveTransaction(value,rememberRule,forgetRule,done)},{pendingEdit=null;dialog="";movementBudgetId=null},{pendingEdit=null;movementBudgetId=null;dialog="orçamento"},{transaction->pendingSplit=transaction;dialog="dividir-movimento"},defaultAccountId=activeAccount?.id)
        "dividir-movimento" -> pendingSplit?.let{transaction->SplitTransactionDialog(transaction,budgets,closedKeys,{firstAmount,secondAmount,firstTitle,secondTitle,firstBudgetId,secondBudgetId,done->model.splitTransaction(transaction,firstAmount,secondAmount,firstTitle,secondTitle,firstBudgetId,secondBudgetId){success->done(success);if(success){pendingSplit=null;pendingEdit=null;movementBudgetId=null;dialog=""}}},{pendingSplit=null;dialog="movimento"})}
        "liquidar-receita" -> pendingSettlementIncome?.let{income->
            val linked=transactions.filter{it.settlementRevenueId==income.id}
            val candidates=accountTx.filter{(it.kind=="Despesa"&&it.active&&it.budgetId==null&&it.settlementRevenueId==null&&!it.reviewed)}+linked
            SettleIncomeDialog(income,candidates,linked.map{it.id}.toSet(),{selectedIds,done->model.settleIncome(income.id,selectedIds,done)},{pendingSettlementIncome=null;dialog=""})
        }
        "ver-liquidacao" -> pendingSettlementDetails?.let{income->SettledExpensesDialog(income,transactions.filter{it.settlementRevenueId==income.id},{pendingSettlementDetails=null;pendingSettlementIncome=income;dialog="liquidar-receita"},{pendingSettlementDetails=null;pendingUndoSettlement=income;dialog=""},{pendingSettlementDetails=null;dialog=""})}
        "atribuir-orçamento" -> pendingBudgetAssignment?.let{transaction->BudgetAssignmentDialog(transaction,budgets,closedKeys,{value,budgetId,remember->model.assignBudget(value,budgetId,remember);pendingBudgetAssignment=null;dialog=""},{pendingBudgetAssignment=null;dialog=""})}
        "conta" -> AccountDialog(null,0.0, {value->model.saveAccount(value);dialog=""}, {dialog=""}, {})
        "editar-conta" -> AccountDialog(pendingAccountEdit, pendingAccountEdit?.let{accountBalance(it,transactions)}?:0.0, {value->model.saveAccount(value);pendingAccountEdit=null;dialog=""}, {pendingAccountEdit=null;dialog=""}, {account->adjustmentAccount=account;pendingAccountEdit=null;dialog="acerto-conta"})
        "orçamento" -> BudgetDialog(null,500.0,{name,limit,type->model.addBudget(name,limit,type);dialog=""},{dialog=""})
        "editar-orçamento" -> pendingBudgetEdit?.let{budget->BudgetDialog(budget,budgetLimitFor(budget,budgetPeriods,selectedBudgetMonth),{name,_,type->model.updateBudgetName(budget.copy(name=name,type=type));pendingBudgetEdit=null;dialog=""},{pendingBudgetEdit=null;dialog=""})}
        "acerto-conta" -> adjustmentAccount?.let{account->AdjustmentDialog(account,accountBalance(account,transactions),{amount,decrease,note,done->model.saveTransaction(FinanceTransaction(title="Acerto de saldo",amount=if(decrease)-amount else amount,kind="Ajuste",category="Acerto de saldo",accountId=account.id,note=note),false,false,done)},{adjustmentAccount=null;dialog=""})}
        "budget-limit" -> pendingBudgetLimit?.let{target->BudgetLimitDialog(target,{amount->model.setBudgetLimit(target.budgetId,target.monthStart,amount);pendingBudgetLimit=null;dialog=""},{pendingBudgetLimit=null;dialog=""})}
    }
    pendingDelete?.let { transaction ->
        AlertDialog(
            onDismissRequest={pendingDelete=null},
            title={Text("Eliminar movimento?",color=Ink,fontWeight=FontWeight.Bold)},
            text={Text("O movimento ‘${transaction.title.ifBlank{transaction.kind}}’ será removido da carteira.",color=Muted)},
            confirmButton={TextButton(onClick={model.deleteTransaction(transaction);pendingDelete=null}){Text("Eliminar",color=Coral)}},
            dismissButton={TextButton(onClick={pendingDelete=null}){Text("Cancelar",color=Green)}}
        )
    }
    pendingBulkDelete?.let { selected ->
        AlertDialog(
            onDismissRequest={pendingBulkDelete=null},
            title={Text(if(selected.size==1)"Eliminar movimento?" else "Eliminar ${selected.size} movimentos?",color=Ink,fontWeight=FontWeight.Bold)},
            text={Text(if(selected.size==1)"O movimento selecionado será removido da carteira." else "Os ${selected.size} movimentos selecionados serão removidos da carteira.",color=Muted)},
            confirmButton={TextButton(onClick={model.deleteTransactions(selected);selectedMovementIds=emptySet();pendingBulkDelete=null}){Text("Eliminar",color=Coral)}},
            dismissButton={TextButton(onClick={pendingBulkDelete=null}){Text("Cancelar",color=Green)}}
        )
    }
    pendingUndoSettlement?.let { income ->
        var undoing by remember(income.id){mutableStateOf(false)}
        var error by remember(income.id){mutableStateOf("")}
        AlertDialog(
            onDismissRequest={if(!undoing){pendingUndoSettlement=null;dialog=""}},
            title={Text("Desfazer liquidação?",color=Ink,fontWeight=FontWeight.Bold)},
            text={Column(verticalArrangement=Arrangement.spacedBy(6.dp)){
                Text("A receita e as despesas associadas voltarão a ficar ativas e a ligação entre elas será removida.",color=Muted)
                if(error.isNotBlank())Text(error,color=Coral,style=MaterialTheme.typography.bodySmall)
            }},
            confirmButton={TextButton(enabled=!undoing,onClick={
                undoing=true
                model.undoIncomeSettlement(income.id){success->
                    undoing=false
                    if(success){pendingUndoSettlement=null;dialog=""}else error="Não foi possível desfazer esta liquidação."
                }
            }){Text(if(undoing)"A desfazer…" else "Desfazer liquidação",color=Coral,fontWeight=FontWeight.Bold)}},
            dismissButton={TextButton(enabled=!undoing,onClick={pendingUndoSettlement=null;dialog=""}){Text("Cancelar",color=Muted)}}
        )
    }
    fundDraft?.let{draft->
        val draftGroupId=draft.groupId?:funds.firstOrNull{it.id==(draft.fromFundId?:draft.toFundId)}?.groupId
        FundOperationDialog(draft,funds.filter{it.groupId==draftGroupId},fundLedger,{op,done->fundsModel.saveOperation(op,done)},{id,done->fundsModel.deleteOperation(id,done)},{fundDraft=null})
    }
    if(showFundDialog) FundDialog(fundDialog,{name,type,note,done->
        val gid=fundDialog?.groupId?:activeGroupId
        if(gid==null) done("Abre primeiro um grupo.") else fundsModel.saveFund(fundDialog?.id,gid,name,type,note,done)
    },{showFundDialog=false;fundDialog=null})
    if(showGroupDialog) FundGroupDialog(groupDialog,{name,description,done->fundsModel.saveGroup(groupDialog?.id,name,description,done)},{showGroupDialog=false;groupDialog=null})
    pendingFundOpDelete?.let{op->
        AlertDialog(
            onDismissRequest={pendingFundOpDelete=null},
            title={Text("Eliminar envio?",color=Ink,fontWeight=FontWeight.Bold)},
            text={Text("${formatCents(op.amountCents)} de ${SimpleDateFormat("dd/MM/yyyy",Locale("pt","PT")).format(Date(op.date))}. O registo fica no histórico como eliminado.",color=Muted)},
            confirmButton={TextButton(onClick={
                pendingFundOpDelete=null
                fundsModel.deleteOperation(op.id){error->if(error!=null)fundNotice=error}
            }){Text("Eliminar",color=Coral)}},
            dismissButton={TextButton(onClick={pendingFundOpDelete=null}){Text("Cancelar",color=Green)}}
        )
    }
    pendingFundDelete?.let{fund->
        AlertDialog(
            onDismissRequest={pendingFundDelete=null},
            title={Text("Eliminar fundo?",color=Ink,fontWeight=FontWeight.Bold)},
            text={Text("O fundo ‘${fund.name}’ não tem operações e será removido.",color=Muted)},
            confirmButton={TextButton(onClick={
                pendingFundDelete=null
                fundsModel.deleteFund(fund.id){error->if(error!=null)fundNotice=error else {section="GrupoFundos";activeFundId=null}}
            }){Text("Eliminar",color=Coral)}},
            dismissButton={TextButton(onClick={pendingFundDelete=null}){Text("Cancelar",color=Green)}}
        )
    }
    pendingDebtMateImport?.let{data->
        DebtMateImportDialog(data,funds,{done->fundsModel.importDebtMate(data){groupId,error->
            done(error)
            if(error==null){fundNotice="Importação do grupo ${data.groupName} concluída.";activeFundId=null;groupTab=0;if(groupId!=null){activeGroupId=groupId;section="GrupoFundos"} else section="Fundos"}
        }},{pendingDebtMateImport=null})
    }
    if(showCompareDialog) CompareMonthsDialog(selectedBudgetMonth,{monthA,monthB,mode->showCompareDialog=false;shareCompareReport(monthA,monthB,mode)},{showCompareDialog=false})
    if(showMirrorDialog) MirrorDialog(mirrorState,mirrorSyncing,
        {code,done->
            val link=parseMirrorCode(code)
            if(link==null) done("Código inválido. Copia o código completo do DebtMate (começa por https://).")
            else {
                saveMirrorLink(context,link); mirrorState=mirrorStatus(context)
                coroutineScope.launch{ val error=runMirrorSync(true); done(error?.let{"Ligado, mas a primeira atualização falhou: $it"}) }
            }
        },
        {coroutineScope.launch{runMirrorSync(true)}},
        {clearMirrorLink(context);mirrorState=mirrorStatus(context)},
        {showMirrorDialog=false})
    fundNotice?.let{message->
        AlertDialog(onDismissRequest={fundNotice=null},title={Text("Fundos",color=Ink,fontWeight=FontWeight.Bold)},text={Text(message,color=Muted)},confirmButton={TextButton(onClick={fundNotice=null}){Text("OK",color=Green)}})
    }
    if(showWeeklyBackup) WeeklyBackupDialog{showWeeklyBackup=false}
    bankDialogAccount?.let{account->BankDialog(account,model,budgets,closedKeys,bankLinkVersion){bankDialogAccount=null}}
    restoreCandidate?.let{candidate->
        AlertDialog(
            onDismissRequest={if(!backupBusy){Backup.discard(candidate);restoreCandidate=null}},
            title={Text("Restaurar cópia",color=Ink,fontWeight=FontWeight.Bold)},
            text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
                Text("A cópia tem ${candidate.accounts} conta(s) e ${candidate.transactions} movimento(s).",color=Ink)
                Text("Restaurar substitui todos os dados desta app (contas, movimentos, orçamentos e fundos) pelos da cópia. Depois a app reinicia.",color=Coral)
                Text("A ligação ao banco não vem na cópia: num telemóvel novo, liga o banco outra vez.",color=Muted,style=MaterialTheme.typography.bodySmall)
                if(backupBusy) LinearProgressIndicator(Modifier.fillMaxWidth(),color=Green)
            }},
            confirmButton={TextButton(onClick={
                backupBusy=true
                coroutineScope.launch{
                    // Reinicia sempre: a base de dados aberta foi fechada (se falhar, os dados anteriores ficam).
                    runCatching{withContext(Dispatchers.IO){Backup.restore(context,candidate)}}
                    Backup.restart(context)
                }
            },enabled=!backupBusy){Text("Restaurar",color=Coral)}},
            dismissButton={TextButton(onClick={Backup.discard(candidate);restoreCandidate=null},enabled=!backupBusy){Text("Cancelar",color=Green)}}
        )
    }
    pendingBudgetArchive?.let { budget ->
        val affected=transactions.count{it.kind=="Despesa"&&it.budgetId==budget.id&&currentMonthStart(it.date)>=archiveFromMonth}
        AlertDialog(
            onDismissRequest={pendingBudgetArchive=null},
            title={Text("Arquivar orçamento?",color=Ink,fontWeight=FontWeight.Bold)},
            text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
                Text("Escolhe o mês a partir do qual ${budget.name} fica arquivado. Pode ser um mês passado ou futuro.",color=Muted)
                MonthNavigator(archiveFromMonth){archiveFromMonth=it}
                Text("Deixa de aparecer a partir de ${monthLabel(archiveFromMonth)} e continua disponível nos meses anteriores.",color=Muted,style=MaterialTheme.typography.bodySmall)
                if(affected>0) Text("Há $affected despesa(s) associada(s) a este orçamento a partir desse mês. Mantêm a associação, mas o orçamento fica oculto nesses meses.",color=Coral,style=MaterialTheme.typography.bodySmall)
            }},
            confirmButton={TextButton(onClick={model.archiveBudget(budget.id,archiveFromMonth);pendingBudgetArchive=null}){Text("Arquivar",color=Coral)}},
            dismissButton={TextButton(onClick={pendingBudgetArchive=null}){Text("Cancelar",color=Green)}}
        )
    }
    pendingCsvImport?.let{parsed->
        CsvImportDialog(parsed,accounts,csvImportAccountId,csvImporting,{csvImportAccountId=it},{
            csvImporting=true
            model.importCsv(csvImportAccountId,parsed){result,error->
                csvImporting=false
                if(error!=null) csvImportError=error else {pendingCsvImport=null;csvImportResult=result}
            }
        },{if(!csvImporting)pendingCsvImport=null})
    }
    csvImportError?.let{message->
        AlertDialog(onDismissRequest={csvImportError=null},title={Text("Importar CSV",color=Ink,fontWeight=FontWeight.Bold)},text={Text(message,color=Muted)},confirmButton={TextButton(onClick={csvImportError=null}){Text("OK",color=Green)}})
    }
    csvImportResult?.let{result->
        AlertDialog(
            onDismissRequest={csvImportResult=null},
            title={Text("Importação concluída",color=Ink,fontWeight=FontWeight.Bold)},
            text={Text("${result.imported} movimentos importados. ${result.duplicates} duplicados ignorados. ${result.unassignedExpenses} despesas ficaram sem orçamento para poderes revê-las no filtro correspondente.${if(result.skippedRows>0)" ${result.skippedRows} linhas inválidas foram ignoradas." else ""}",color=Muted)},
            confirmButton={TextButton(onClick={csvImportResult=null;section="Movimentos"}){Text("Ver movimentos",color=Green)}}
        )
    }
    classificationNotice?.let{message->
        AlertDialog(
            onDismissRequest={classificationNotice=null},
            title={Text("Classificação de movimentos",color=Ink,fontWeight=FontWeight.Bold)},
            text={Text(message,color=Muted)},
            confirmButton={TextButton(onClick={classificationNotice=null}){Text("OK",color=Green)}}
        )
    }
    pendingClassificationImport?.let{preview->
        AlertDialog(
            onDismissRequest={if(!classificationImporting)pendingClassificationImport=null},
            title={Text("Importar classificação?",color=Ink,fontWeight=FontWeight.Bold)},
            text={
                Column(Modifier.heightIn(max=380.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
                    Text("Confirma as decisões. Cada despesa dividida conserva o valor original; orçamentos e liquidações aplicam-se às partes apresentadas.",color=Muted)
                    preview.assignments.forEach{assignment->
                        Column(Modifier.fillMaxWidth().background(Paper,RoundedCornerShape(12.dp)).padding(10.dp)){
                            Text("Classificar: ${assignment.movementTitle}",color=Ink,fontWeight=FontWeight.SemiBold)
                            Text("→ ${assignment.budgetName}",color=Green,style=MaterialTheme.typography.bodySmall)
                        }
                    }
                    preview.expenseSplits.forEach{split->
                        Column(Modifier.fillMaxWidth().background(Paper,RoundedCornerShape(12.dp)).padding(10.dp),verticalArrangement=Arrangement.spacedBy(4.dp)){
                            Text("Dividir despesa ${split.sourceTitle}",color=Ink,fontWeight=FontWeight.SemiBold)
                            split.parts.forEachIndexed{index,part->
                                Text("Parte ${index+1}: ${part.title} · ${money(part.amount)}",color=Green,style=MaterialTheme.typography.bodySmall)
                                Text("→ ${part.budgetName?:"Sem orçamento"}",color=Muted,style=MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    preview.settlements.forEach{settlement->
                        Column(Modifier.fillMaxWidth().background(Paper,RoundedCornerShape(12.dp)).padding(10.dp),verticalArrangement=Arrangement.spacedBy(4.dp)){
                            Text("Liquidar ${settlement.incomeTitle}",color=Ink,fontWeight=FontWeight.SemiBold)
                            Text("Receita ${money(settlement.incomeAmount)} · ${settlement.expenseTitles.size} despesas",color=Green,style=MaterialTheme.typography.bodySmall)
                            Text(settlement.expenseTitles.joinToString("\n"){"• $it"},color=Muted,style=MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            },
            confirmButton={TextButton(enabled=!classificationImporting,onClick={
                classificationImporting=true
                model.importClassificationResponse(context,preview){success,error->
                    classificationImporting=false
                    if(success){
                        val settledExpenses=preview.settlements.sumOf{it.expenseTitles.size}
                        classificationImportedMessage=listOfNotNull(
                            preview.assignments.size.takeIf{it>0}?.let{"$it despesas classificadas"},
                            preview.expenseSplits.size.takeIf{it>0}?.let{"$it despesas divididas"},
                            preview.settlements.size.takeIf{it>0}?.let{"${preview.settlements.size} receitas liquidadas ($settledExpenses despesas)"}
                        ).joinToString(". ")
                        pendingClassificationImport=null
                    }else{
                        pendingClassificationImport=null
                        classificationNotice=error?:"Não foi possível importar a classificação."
                    }
                }
            }){Text(if(classificationImporting)"A importar…" else "Aplicar decisões",color=Green,fontWeight=FontWeight.Bold)}},
            dismissButton={TextButton(enabled=!classificationImporting,onClick={pendingClassificationImport=null}){Text("Cancelar",color=Muted)}}
        )
    }
    classificationImportedMessage?.let{message->AlertDialog(
        onDismissRequest={classificationImportedMessage=null},
        title={Text("Resposta importada",color=Ink,fontWeight=FontWeight.Bold)},
        text={Text(message,color=Muted)},
        confirmButton={TextButton(onClick={classificationImportedMessage=null;section="Movimentos";selectedMovementIds=emptySet()}){Text("Ver movimentos",color=Green)}}
    )}
}

@Composable private fun TransactionsPage(
    modifier:Modifier,tx:List<FinanceTransaction>,accounts:List<Account>,budgets:List<Budget>,closedKeys:Set<Pair<Long,Long>>,selectedIds:Set<Long>,onSelectionChange:(Set<Long>)->Unit,
    requestDeleteSelected:(List<FinanceTransaction>)->Unit,assignBudget:(FinanceTransaction)->Unit,
    requestEdit:(FinanceTransaction)->Unit,addMovement:()->Unit,importCsv:()->Unit,importClassificationResponse:()->Unit,
    requestClassification:(List<FinanceTransaction>)->Unit,
    requestSettlement:(FinanceTransaction)->Unit,viewSettlement:(FinanceTransaction)->Unit,
    accountName:String?=null,
    markReviewed:(FinanceTransaction,Boolean)->Unit={_,_->},
    activeAccount:Account?=null,selectAccount:(Account)->Unit={}
){
    var query by remember{mutableStateOf("")}
    var menuExpanded by remember{mutableStateOf(false)}
    var accountMenu by remember{mutableStateOf(false)}
    val context=LocalContext.current
    var kindFilter by remember{mutableStateOf("Todos")}
    var budgetFilter by remember{mutableStateOf("Todos")}
    var originFilter by remember{mutableStateOf("Todas")}
    var showInactive by remember{mutableStateOf(false)}
    var pendingView by remember{mutableStateOf(true)}
    val initialMonth=remember{currentMonthStart()}
    var datesBeforePendingView by remember{mutableStateOf<Pair<Long?,Long?>?>(initialMonth to monthEndDay(initialMonth))}
    var dateFrom by remember{mutableStateOf<Long?>(null)}
    var dateTo by remember{mutableStateOf<Long?>(null)}
    var filtersExpanded by remember{mutableStateOf(false)}
    var showDateFilter by remember{mutableStateOf(false)}
    var sort by remember{mutableStateOf("Mais recentes")}
    var sortExpanded by remember{mutableStateOf(false)}
    val filtered=tx.filter{transaction->
        val pendingMatches=transaction.active&&!transaction.reviewed&&(transaction.kind=="Receita"||(transaction.kind=="Despesa"&&transaction.budgetId==null&&transaction.settlementRevenueId==null))
        val typeMatches=kindFilter=="Todos"||transaction.kind==kindFilter
        val budgetMatches=when(budgetFilter){
            "Sem orçamento"->transaction.kind=="Despesa"&&transaction.budgetId==null
            "Com orçamento"->transaction.kind=="Despesa"&&transaction.budgetId!=null
            else->true
        }
        val isCsv=transaction.importedFromCsv||transaction.importKey!=null
        val originMatches=when(originFilter){"CSV"->isCsv;"Manual"->!isCsv;else->true}
        val activeMatches=(!pendingView||pendingMatches)&&(showInactive||transaction.active)
        val dateMatches=(dateFrom==null||transaction.date>=dateFrom!!) && (dateTo==null||transaction.date<=endOfDay(dateTo!!))
        val queryKey=movementSearchKey(query)
        val queryMatches=queryKey.isEmpty()||movementSearchKey(transaction.title).contains(queryKey)||movementSearchKey(transaction.note).contains(queryKey)
        typeMatches&&budgetMatches&&originMatches&&activeMatches&&dateMatches&&queryMatches
    }.let{list->when(sort){
        "Mais antigos"->list.sortedWith(compareBy<FinanceTransaction>{it.date}.thenBy{it.id})
        "Maior valor"->list.sortedWith(compareByDescending<FinanceTransaction>{kotlin.math.abs(it.amount)}.thenByDescending{it.date})
        "Menor valor"->list.sortedWith(compareBy<FinanceTransaction>{kotlin.math.abs(it.amount)}.thenByDescending{it.date})
        else->list.sortedWith(compareByDescending<FinanceTransaction>{it.date}.thenByDescending{it.id})
    }}
    val selectedMovements=tx.filter{it.id in selectedIds}
    val selectionMode=selectedIds.isNotEmpty()
    val selectedUnassignedExpenses=selectedMovements.filter{it.kind=="Despesa"&&it.budgetId==null&&it.active&&it.settlementRevenueId==null&&!it.reviewed}
    val classifiableSelectedCount=selectedMovements.count{transaction->
        transaction in selectedUnassignedExpenses&&
            budgets.any{budgetVisibleInMonth(it,currentMonthStart(transaction.date))&&(it.id to currentMonthStart(transaction.date)) !in closedKeys}
    }
    val requestableIncomeCount=selectedMovements.count{income->
        income.kind=="Receita"&&!income.reviewed&&settlementIncomeCanBeRequested(income,tx)&&
            tx.filter{it.settlementRevenueId==income.id}.all{it.id in selectedIds}&&
            (tx.any{it.settlementRevenueId==income.id}||selectedUnassignedExpenses.isNotEmpty())
    }
    val canSendClassificationRequest=classifiableSelectedCount>0||requestableIncomeCount>0
    val visibleIds=filtered.map{it.id}.toSet()
    val allVisibleSelected=visibleIds.isNotEmpty()&&visibleIds.all{it in selectedIds}
    val dateFormatter=remember{SimpleDateFormat("dd/MM/yyyy",Locale("pt","PT"))}
    val dateFilterLabel=when{
        dateFrom==null&&dateTo==null->"Todas as datas"
        dateFrom!=null&&dateTo!=null&&dateFrom==currentMonthStart(dateFrom!!)&&dateTo==monthEndDay(dateFrom!!)->
            SimpleDateFormat("MMM yyyy",Locale("pt","PT")).format(Date(dateFrom!!)).replace(".","").replaceFirstChar{it.titlecase(Locale("pt","PT"))}
        dateFrom==null->"Até ${dateFormatter.format(Date(dateTo!!))}"
        dateTo==null->"Desde ${dateFormatter.format(Date(dateFrom!!))}"
        else->"${dateFormatter.format(Date(dateFrom!!))} – ${dateFormatter.format(Date(dateTo!!))}"
    }
    Column(modifier.fillMaxSize().padding(horizontal=16.dp)){
        if(selectionMode) Column {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                TextButton(onClick={onSelectionChange(emptySet())}){Text("Cancelar",color=Green)}
                Text("${selectedMovements.size} selecionado(s)",Modifier.weight(1f),color=Muted,style=MaterialTheme.typography.labelMedium,textAlign=TextAlign.Center)
                IconButton(onClick={requestClassification(selectedMovements)},enabled=canSendClassificationRequest,modifier=Modifier.size(42.dp)){
                    Icon(Icons.Default.Share,"Pedir classificação ou liquidação",tint=if(canSendClassificationRequest)Green else Muted,modifier=Modifier.size(20.dp))
                }
                Button(onClick={requestDeleteSelected(selectedMovements)},enabled=selectedMovements.isNotEmpty(),colors=ButtonDefaults.buttonColors(containerColor=Coral),contentPadding=PaddingValues(horizontal=12.dp,vertical=8.dp)){
                    Icon(Icons.Default.Delete,null,modifier=Modifier.size(18.dp));Spacer(Modifier.width(5.dp));Text("Eliminar")
                }
            }
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End){
                TextButton(onClick={onSelectionChange(if(allVisibleSelected)emptySet() else visibleIds)},enabled=visibleIds.isNotEmpty()){
                    Icon(if(allVisibleSelected)Icons.Default.Deselect else Icons.Default.SelectAll,null,tint=Green)
                    Spacer(Modifier.width(5.dp));Text(if(allVisibleSelected)"Desmarcar todos" else "Selecionar todos",color=Green)
                }
            }
        }
        // Cabeçalho compacto: pesquisa (com a conta em vigor) e menu ⋮ com as ações.
        if(!selectionMode) Row(Modifier.fillMaxWidth().padding(top=10.dp,bottom=8.dp),verticalAlignment=Alignment.CenterVertically){
            Row(Modifier.weight(1f).height(46.dp).background(Color.White,RoundedCornerShape(23.dp)).padding(start=14.dp,end=6.dp),verticalAlignment=Alignment.CenterVertically){
                Icon(Icons.Default.Search,null,tint=Muted,modifier=Modifier.size(20.dp))
                Box(Modifier.weight(1f).padding(horizontal=8.dp),contentAlignment=Alignment.CenterStart){
                    if(query.isEmpty()) Text("Procurar",color=Muted,maxLines=1)
                    androidx.compose.foundation.text.BasicTextField(query,{query=it},singleLine=true,textStyle=MaterialTheme.typography.bodyLarge.copy(color=Ink),modifier=Modifier.fillMaxWidth())
                }
                if(query.isNotEmpty()) IconButton(onClick={query=""},modifier=Modifier.size(32.dp)){Icon(Icons.Default.Close,"Limpar pesquisa",tint=Muted,modifier=Modifier.size(18.dp))}
                else if(activeAccount!=null) Box{
                    TextButton(onClick={accountMenu=true},contentPadding=PaddingValues(horizontal=8.dp,vertical=0.dp)){
                        Text(activeAccount.name,color=Green,fontWeight=FontWeight.SemiBold,maxLines=1);Icon(Icons.Default.ArrowDropDown,null,tint=Green)
                    }
                    DropdownMenu(expanded=accountMenu,onDismissRequest={accountMenu=false}){
                        accounts.forEach{account->DropdownMenuItem(text={Text(account.name,fontWeight=if(account.id==activeAccount.id)FontWeight.Bold else FontWeight.Normal,color=if(account.id==activeAccount.id)Green else Ink)},onClick={accountMenu=false;selectAccount(account)})}
                    }
                }
            }
            Box{
                IconButton(onClick={menuExpanded=true}){Icon(Icons.Default.MoreVert,"Mais ações",tint=Green)}
                DropdownMenu(expanded=menuExpanded,onDismissRequest={menuExpanded=false}){
                    DropdownMenuItem(text={Text("Novo movimento")},leadingIcon={Icon(Icons.Default.Add,null,tint=Green)},onClick={menuExpanded=false;addMovement()})
                    DropdownMenuItem(text={Text("Importar CSV")},leadingIcon={Icon(Icons.Default.FileOpen,null,tint=Green)},onClick={menuExpanded=false;importCsv()})
                    DropdownMenuItem(text={Text("Importar resposta")},leadingIcon={Icon(Icons.Default.AssignmentTurnedIn,null,tint=Green)},onClick={menuExpanded=false;importClassificationResponse()})
                    DropdownMenuItem(text={Text("Partilhar no WhatsApp")},leadingIcon={Icon(Icons.Default.Share,null,tint=Green)},enabled=filtered.isNotEmpty(),onClick={
                        menuExpanded=false
                        val summary=listOfNotNull(
                    if(pendingView)"Por classificar" else null,
                    dateFilterLabel,
                    if(kindFilter!="Todos")kindFilter else null,
                    if(budgetFilter!="Todos")budgetFilter else null,
                    if(originFilter!="Todas")"Origem: $originFilter" else null,
                    if(showInactive)"Inclui inativos" else null
                )
                val rows=filtered.map{t->ShareMovement(t.date,t.title,t.kind,t.amount,t.budgetId?.let{id->budgets.firstOrNull{it.id==id}?.name},t.active)}
                shareTextToWhatsApp(context,buildMovementsShareText(accountName,summary,sort,rows,sort=="Mais recentes"||sort=="Mais antigos"))
                    })
                }
            }
        }
        fun togglePending(){
            if(pendingView){
                pendingView=false
                datesBeforePendingView?.let{(from,to)->dateFrom=from;dateTo=to}
                datesBeforePendingView=null
            } else {
                datesBeforePendingView=dateFrom to dateTo
                dateFrom=null;dateTo=null
                pendingView=true
            }
        }
        val activeFilterCount=listOf(kindFilter!="Todos",budgetFilter!="Todos",showInactive,originFilter!="Todas").count{it}
        fun clearFilters(){pendingView=false;datesBeforePendingView=null;kindFilter="Todos";budgetFilter="Todos";showInactive=false;originFilter="Todas";dateFrom=null;dateTo=null}
        // Uma só linha de filtros: Por classificar (com contagem), datas, outros filtros e ordenação.
        Row(Modifier.fillMaxWidth().padding(bottom=4.dp).horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)){
            FilterChip(selected=pendingView,onClick={togglePending()},label={Text(if(pendingView)"Por classificar · ${filtered.size}" else "Por classificar")},
                colors=FilterChipDefaults.filterChipColors(selectedContainerColor=Green,selectedLabelColor=Color.White))
            FilterChip(selected=dateFrom!=null||dateTo!=null,onClick={showDateFilter=true},label={Text(dateFilterLabel)},
                leadingIcon={Icon(Icons.Default.CalendarMonth,null,modifier=Modifier.size(18.dp))},colors=FilterChipDefaults.filterChipColors(selectedContainerColor=Mint))
            FilterChip(selected=filtersExpanded||activeFilterCount>0,onClick={filtersExpanded=!filtersExpanded},
                label={if(activeFilterCount>0)Text("$activeFilterCount",color=Color.White,style=MaterialTheme.typography.labelSmall,modifier=Modifier.background(Coral,RoundedCornerShape(8.dp)).padding(horizontal=6.dp)) else Text("Filtros")},
                leadingIcon={Icon(Icons.Default.FilterList,"Filtros",modifier=Modifier.size(18.dp))},colors=FilterChipDefaults.filterChipColors(selectedContainerColor=Mint))
            Box{
                FilterChip(selected=false,onClick={sortExpanded=true},label={Icon(Icons.Default.SwapVert,"Ordenar: $sort",modifier=Modifier.size(18.dp))})
                DropdownMenu(expanded=sortExpanded,onDismissRequest={sortExpanded=false}){
                    listOf("Mais recentes","Mais antigos","Maior valor","Menor valor").forEach{option->DropdownMenuItem(text={Text(option,fontWeight=if(option==sort)FontWeight.Bold else FontWeight.Normal,color=if(option==sort)Green else Ink)},onClick={sort=option;sortExpanded=false})}
                }
            }
        }
        if(!pendingView&&!selectionMode) Text("${filtered.size} movimentos · ${sort.lowercase()}",color=Muted,style=MaterialTheme.typography.labelSmall,modifier=Modifier.padding(start=4.dp,bottom=4.dp))
        if(filtersExpanded) Column(Modifier.fillMaxWidth().padding(bottom=4.dp).background(Color.White,RoundedCornerShape(14.dp)).padding(10.dp),verticalArrangement=Arrangement.spacedBy(4.dp)){
            @Composable fun group(title:String,content:@Composable ()->Unit){
                Text(title,color=Muted,style=MaterialTheme.typography.labelSmall,fontWeight=FontWeight.SemiBold)
                Row(horizontalArrangement=Arrangement.spacedBy(6.dp),modifier=Modifier.horizontalScroll(rememberScrollState())){content()}
            }
            @Composable fun option(label:String,selected:Boolean,onClick:()->Unit){
                FilterChip(selected=selected,onClick=onClick,label={Text(label)},colors=FilterChipDefaults.filterChipColors(selectedContainerColor=Mint))
            }
            group("Vista"){option("Receitas ativas e despesas sem orçamento",pendingView){togglePending()}}
            group("Tipo"){listOf("Todos","Despesa","Receita","Transferência","Ajuste").forEach{value->option(value,kindFilter==value){kindFilter=value}}}
            group("Orçamento"){listOf("Todos" to "Todos","Com orçamento" to "Com orçamento","Sem orçamento" to "Sem orçamento").forEach{(value,label)->option(label,budgetFilter==value){budgetFilter=value}}}
            group("Estado"){option("Só ativos",!showInactive){showInactive=false};option("Incluir inativos",showInactive){showInactive=true}}
            group("Origem"){listOf("Todas" to "Todas","CSV" to "CSV","Manual" to "Manual").forEach{(value,label)->option(label,originFilter==value){originFilter=value}}}
            Row(verticalAlignment=Alignment.CenterVertically){
                Text("Os filtros combinam-se entre si.",color=Muted,style=MaterialTheme.typography.labelSmall,modifier=Modifier.weight(1f))
                TextButton(onClick={clearFilters();filtersExpanded=false}){Text("Limpar filtros",color=Coral)}
            }
        }
        if(selectionMode) Text("$classifiableSelectedCount despesas classificáveis · $requestableIncomeCount receitas liquidáveis · mantém premido para selecionar mais",color=Muted,style=MaterialTheme.typography.labelSmall,modifier=Modifier.padding(bottom=5.dp))
        if(filtered.isEmpty()) EmptyCard(if(tx.isEmpty())"Sem movimentos" else "Sem resultados",if(tx.isEmpty())"Importa o extrato CSV ou adiciona movimentos manualmente." else "Não há movimentos com estes filtros.","Novo movimento",addMovement)
        else LazyColumn(verticalArrangement=Arrangement.spacedBy(9.dp)){items(filtered,key={it.id}){transaction->
            val isSelected=transaction.id in selectedIds
            val linkedExpenses=if(transaction.kind=="Receita")tx.filter{it.settlementRevenueId==transaction.id} else emptyList()
            val settlementIncome=transaction.settlementRevenueId?.let{id->tx.firstOrNull{it.id==id}}
            val settlementIncomeTitle=transaction.settlementRevenueId?.let{id->tx.firstOrNull{it.id==id}?.title?.takeIf{it.isNotBlank()}?:"Receita"}
            TransactionRow(
                transaction,accounts,{},requestEdit,budgets,
                selectionMode=selectionMode,selected=isSelected,
                onSelect={onSelectionChange(if(isSelected)selectedIds-transaction.id else selectedIds+transaction.id)},
                assignBudget=assignBudget,
                settleIncome=if(transaction.kind=="Receita"&&transaction.active&&!transaction.reviewed)requestSettlement else null,
                settledExpenseCount=linkedExpenses.size,
                viewSettlement=if(linkedExpenses.isNotEmpty()||settlementIncome!=null)viewSettlement else null,
                settlementIncomeTitle=settlementIncomeTitle,
                settlementIncome=settlementIncome
            )
        }}
    }
    if(showDateFilter) DateFilterDialog(dateFrom,dateTo,{from,to->dateFrom=from;dateTo=to;showDateFilter=false},{dateFrom=null;dateTo=null;showDateFilter=false},{showDateFilter=false})
}
@Composable private fun AccountsPage(modifier:Modifier,menu:@Composable ()->Unit,accounts:List<Account>,tx:List<FinanceTransaction>,activeId:Long?,select:(Account)->Unit,add:()->Unit,edit:(Account)->Unit,bank:(Account)->Unit){
    Column(modifier.fillMaxSize().padding(start=20.dp,end=20.dp,top=4.dp,bottom=20.dp).verticalScroll(rememberScrollState())){
        Row(verticalAlignment=Alignment.CenterVertically){
            Text("Toca numa conta para a pôr em vigor. Movimentos e Orçamentos mostram apenas a conta em vigor.",color=Muted,style=MaterialTheme.typography.bodySmall,modifier=Modifier.weight(1f))
            menu()
        }
        Spacer(Modifier.height(8.dp))
        accounts.forEach{account->AccountDetail(account,tx,account.id==activeId,{select(account)},{bank(account)}){edit(account)};Spacer(Modifier.height(10.dp))}
    }
}
@Composable private fun AccountDetail(a:Account,tx:List<FinanceTransaction>,active:Boolean,select:()->Unit,bank:()->Unit,edit:()->Unit){
    val bal=accountBalance(a,tx)
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(if(active)Mint else Color.White).border(if(active)2.dp else 0.dp,if(active)Green else Color.Transparent,RoundedCornerShape(18.dp)).clickable(onClick=select).padding(start=18.dp,top=12.dp,bottom=12.dp,end=8.dp),verticalAlignment=Alignment.CenterVertically){
        Icon(if(active)Icons.Default.CheckCircle else Icons.Default.AccountBalanceWallet,null,tint=Green,modifier=Modifier.size(40.dp))
        Column(Modifier.weight(1f).padding(start=14.dp)){
            Text(a.name,color=Ink,fontWeight=FontWeight.Bold)
            Text(if(active)"${a.type} · Em vigor" else a.type,color=if(active)Green else Muted,style=MaterialTheme.typography.bodySmall,fontWeight=if(active)FontWeight.SemiBold else FontWeight.Normal)
        }
        Text(money(bal),color=Ink,fontWeight=FontWeight.Bold)
        IconButton(onClick=bank){Icon(Icons.Default.AccountBalance,"Ligação ao banco",tint=Green)}
        IconButton(onClick=edit){Icon(Icons.Default.Edit,"Editar conta",tint=Green)}
    }
}

@Composable private fun BankDialog(account:Account,model:FinanceModel,budgets:List<Budget>,closedKeys:Set<Pair<Long,Long>>,linkVersion:Int,close:()->Unit){
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var linked by remember{mutableStateOf(bankLinkedUid(context,account.id))}
    var lastSync by remember{mutableStateOf(bankLastSync(context,account.id))}
    // Modo direto: a app fala com a aplicação Enable Banking da própria pessoa (ver DirectBank.kt).
    var direct by remember{mutableStateOf(bankUsesDirect(context))}
    var step by remember{mutableStateOf(if(bankNeedsSetup(context))"configurar" else if(linked==null)"inicio" else "ligada")}
    var banks by remember{mutableStateOf<List<String>>(emptyList())}
    var bankAccounts by remember{mutableStateOf<List<BankAccountInfo>>(emptyList())}
    var query by remember{mutableStateOf("")}
    var busy by remember{mutableStateOf(false)}
    var message by remember{mutableStateOf("")}
    var preview by remember{mutableStateOf<BankSyncPreview?>(null)}
    val included=remember{mutableStateMapOf<String,Boolean>()}
    val chosenBudget=remember{mutableStateMapOf<String,Long>()}
    val dayFormat=remember{SimpleDateFormat("dd MMM yyyy",Locale("pt","PT"))}
    var certificate by remember{mutableStateOf<String?>(null)}
    var appIdInput by remember{mutableStateOf("")}
    var confirmForget by remember{mutableStateOf(false)}
    val clipboard=androidx.compose.ui.platform.LocalClipboardManager.current
    val certificateSaver=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")){uri->
        val pem=certificate
        if(uri!=null&&pem!=null) scope.launch{
            message=try{
                withContext(Dispatchers.IO){context.contentResolver.openOutputStream(uri)?.use{it.write(pem.toByteArray(Charsets.UTF_8))}?:error("")}
                "Certificado guardado. Carrega-o na Enable Banking ao registar a aplicação."
            }catch(e:Exception){"Não foi possível guardar o certificado."}
        }
    }
    fun shareCertificate(){
        val pem=certificate?:return
        try{
            val dir=java.io.File(context.cacheDir,"certificado").apply{mkdirs()}
            val file=java.io.File(dir,"carteira-enable-banking.pem").apply{writeText(pem)}
            val uri=androidx.core.content.FileProvider.getUriForFile(context,"${context.packageName}.fileprovider",file)
            val send=Intent(Intent.ACTION_SEND).setType("application/x-pem-file").putExtra(Intent.EXTRA_STREAM,uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            context.startActivity(Intent.createChooser(send,"Enviar certificado"))
        }catch(e:Exception){message="Não foi possível partilhar o certificado."}
    }
    // A chave é criada no Keystore na primeira vez (pode demorar um segundo).
    LaunchedEffect(step){
        if((step=="configurar"||step=="configuracao")&&certificate==null){
            certificate=try{withContext(Dispatchers.IO){DirectBank.certificate()}}catch(e:Exception){message="Não foi possível criar a chave neste telemóvel: ${e.message?:e.javaClass.simpleName}";null}
        }
    }
    fun afterModeChange(){
        direct=bankUsesDirect(context)
        linked=bankLinkedUid(context,account.id);lastSync=bankLastSync(context,account.id)
        step=if(bankNeedsSetup(context))"configurar" else if(linked==null)"inicio" else "ligada"
    }
    fun loadAccounts(){
        busy=true;message="";step="contas"
        scope.launch{
            try{
                bankAccounts=withContext(Dispatchers.IO){bankService(context).accounts()}
                if(bankAccounts.isEmpty()) message="Ainda não há contas autorizadas. Toca em Autorizar banco."
            }catch(e:Exception){message=e.message?:"Não foi possível obter as contas."}
            busy=false
        }
    }
    fun loadBanks(){
        busy=true;message="";step="bancos"
        scope.launch{
            try{banks=withContext(Dispatchers.IO){bankService(context).banks("PT")}}catch(e:Exception){message=e.message?:"Não foi possível obter a lista de bancos."}
            busy=false
        }
    }
    // Ligação concluída pelo regresso do banco com esta janela aberta: mostra logo as contas autorizadas.
    val openedAtVersion=remember{linkVersion}
    LaunchedEffect(linkVersion){ if(linkVersion>openedAtVersion&&step!="ligada"&&step!="previa") loadAccounts() }
    AlertDialog(
        onDismissRequest={if(!busy)close()},
        title={Text("Banco · ${account.name}",color=Ink,fontWeight=FontWeight.Bold)},
        text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
            when(step){
                "ligada"->{
                    Text("Esta conta está ligada ao banco.",color=Ink)
                    Text(lastSync?.let{"Última sincronização: $it"}?:"Ainda não sincronizada. A primeira vez traz os movimentos desde o dia do último movimento desta conta.",color=Muted,style=MaterialTheme.typography.bodySmall)
                    Button(onClick={
                        val uid=linked
                        if(uid!=null){
                            busy=true;message=""
                            model.prepareBankSync(context,account.id,uid){result,error->
                                busy=false
                                if(result!=null){
                                    preview=result
                                    included.clear();chosenBudget.clear()
                                    result.rows.forEach{r->val k=r.importKey?:return@forEach;included[k]=true;chosenBudget[k]=r.budgetId?:0L}
                                    step="previa"
                                } else message=error?:"Não foi possível sincronizar."
                            }
                        }
                    },enabled=!busy,modifier=Modifier.fillMaxWidth()){Icon(Icons.Default.Sync,null);Spacer(Modifier.width(6.dp));Text("Sincronizar agora")}
                    TextButton(onClick={loadAccounts()},enabled=!busy){Text("Mudar conta do banco",color=Green)}
                    TextButton(onClick={
                        val uid=linked
                        busy=true;message=""
                        scope.launch{
                            try{
                                val removed=if(uid==null)emptyList() else withContext(Dispatchers.IO){bankService(context).disconnect(uid)}
                                clearBankLinksForUids(context,removed+listOfNotNull(uid))
                                setBankLinkedUid(context,account.id,null)
                                linked=null;lastSync=null;step="inicio"
                                message="Acesso ao banco revogado."+(if(removed.size>1)" Outras contas ligadas à mesma autorização também foram desligadas." else "")
                            }catch(e:Exception){message=e.message?:"Não foi possível revogar o acesso. Tenta novamente."}
                            busy=false
                        }
                    },enabled=!busy){Text("Desligar do banco",color=Coral)}
                    if(direct) TextButton(onClick={confirmForget=false;step="configuracao"},enabled=!busy){Text("A minha aplicação Enable Banking",color=Green)}
                }
                "previa"->{
                    val p=preview
                    if(p!=null){
                        Text("O banco devolveu ${p.raw} movimento(s) desde ${p.fromDay}. ${p.duplicates} repetido(s) já existem na app e não aparecem aqui."+(if(p.confirmations.isNotEmpty())" ${p.confirmations.size} pendente(s) vão ser confirmado(s)." else ""),color=Muted,style=MaterialTheme.typography.bodySmall)
                        if(p.rows.isEmpty()) Text("Não há movimentos novos para importar.",color=Ink)
                        else Text("Revê os movimentos e os orçamentos sugeridos. Desmarca o que não queres importar.",color=Ink)
                        p.rows.forEach{row->
                            val key=row.importKey?:return@forEach
                            val month=currentMonthStart(row.date)
                            val options=budgets.filter{budgetVisibleInMonth(it,month)&&(it.id to month) !in closedKeys}
                            var menu by remember(key){mutableStateOf(false)}
                            Row(Modifier.fillMaxWidth().background(if(included[key]==true)Color.White else Color(0xFFF0F2EF),RoundedCornerShape(12.dp)).padding(6.dp),verticalAlignment=Alignment.Top){
                                Checkbox(included[key]==true,{included[key]=it},enabled=!busy)
                                Column(Modifier.weight(1f)){
                                    Text(row.title,color=Ink,fontWeight=FontWeight.SemiBold,style=MaterialTheme.typography.bodyMedium)
                                    Text("${dayFormat.format(Date(row.date))} · ${if(row.kind=="Despesa")"−" else "+"}${money(row.amount)}"+(if(row.importKey?.startsWith("ebp:")==true)" · pendente" else ""),color=if(row.kind=="Despesa")Coral else Green,style=MaterialTheme.typography.labelSmall)
                                    if(row.kind=="Despesa") Box{
                                        val current=options.firstOrNull{it.id==chosenBudget[key]}
                                        TextButton(onClick={menu=true},enabled=!busy&&included[key]==true,contentPadding=PaddingValues(horizontal=0.dp,vertical=0.dp)){
                                            Text((current?.name?:"Sem orçamento")+" ▾",color=if(current==null)Muted else Green,style=MaterialTheme.typography.labelMedium)
                                        }
                                        DropdownMenu(expanded=menu,onDismissRequest={menu=false}){
                                            DropdownMenuItem(text={Text("Sem orçamento")},onClick={chosenBudget[key]=0L;menu=false})
                                            options.forEach{b->DropdownMenuItem(text={Text(b.name)},onClick={chosenBudget[key]=b.id;menu=false})}
                                        }
                                    }
                                }
                            }
                        }
                        val count=p.rows.count{r->r.importKey?.let{included[it]}==true}
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                            OutlinedButton(onClick={preview=null;step="ligada";message="Importação cancelada. Nada foi gravado."},enabled=!busy,modifier=Modifier.weight(1f)){Text("Cancelar")}
                            Button(onClick={
                                busy=true;message=""
                                val selected=p.rows.filter{r->r.importKey?.let{included[it]}==true}.map{r->r.copy(budgetId=r.importKey?.let{chosenBudget[it]}?.takeIf{it>0L})}
                                model.applyBankSync(context,p,selected){result,error->
                                    busy=false
                                    if(result!=null){
                                        lastSync=bankLastSync(context,account.id)
                                        preview=null;step="ligada"
                                        message="${result.imported} movimento(s) importado(s)"+(if(result.pending>0)" (${result.pending} pendente(s))" else "")+"."+(if(result.confirmed>0)" ${result.confirmed} pendente(s) confirmado(s) pelo banco." else "")+(if(result.unassignedExpenses>0)" ${result.unassignedExpenses} despesa(s) ficaram por classificar." else "")
                                    } else message=error?:"Não foi possível importar."
                                }
                            },enabled=!busy,modifier=Modifier.weight(1f)){Text(if(count>0)"Importar ($count)" else "Concluir")}
                        }
                    }
                }
                "inicio"->{
                    Text("1. Toca em Autorizar banco, escolhe o banco e autoriza no site do banco.",color=Ink)
                    Text("2. No fim, toca em Voltar à Carteira e escolhe a conta do banco que corresponde a ${account.name}.",color=Ink)
                    Button(onClick={loadBanks()},enabled=!busy,modifier=Modifier.fillMaxWidth()){Text("Autorizar banco")}
                    OutlinedButton(onClick={loadAccounts()},enabled=!busy,modifier=Modifier.fillMaxWidth()){Text("Já autorizei: escolher conta")}
                    if(direct) TextButton(onClick={confirmForget=false;step="configuracao"},enabled=!busy){Text("A minha aplicação Enable Banking",color=Green)}
                    else TextButton(onClick={step="configurar"},enabled=!busy){Text("Usar a minha própria aplicação Enable Banking",color=Green)}
                }
                "configurar"->{
                    Text(if(BuildConfig.INDEPENDENTE)"Esta versão liga-se ao banco com a tua própria aplicação Enable Banking (gratuita). A chave fica só neste telemóvel e nada passa por outros servidores."
                        else "Em vez do servidor da Carteira, a app pode ligar-se ao banco com a tua própria aplicação Enable Banking. A chave fica só neste telemóvel.",color=Ink)
                    Text("1. Em enablebanking.com, abre o Control Panel e regista uma aplicação nova (Production). Carrega este certificado:",color=Ink,style=MaterialTheme.typography.bodySmall)
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        OutlinedButton(onClick={certificateSaver.launch("carteira-enable-banking.pem")},enabled=!busy&&certificate!=null,modifier=Modifier.weight(1f)){Text("Guardar")}
                        OutlinedButton(onClick={shareCertificate()},enabled=!busy&&certificate!=null,modifier=Modifier.weight(1f)){Text("Enviar")}
                    }
                    Text("2. Em Allowed redirect URLs, põe exatamente:",color=Ink,style=MaterialTheme.typography.bodySmall)
                    Row(verticalAlignment=Alignment.CenterVertically){
                        androidx.compose.foundation.text.selection.SelectionContainer(Modifier.weight(1f)){Text(DIRECT_REDIRECT_URL,color=Green,style=MaterialTheme.typography.bodySmall)}
                        TextButton(onClick={clipboard.setText(androidx.compose.ui.text.AnnotatedString(DIRECT_REDIRECT_URL));message="Endereço copiado."}){Text("Copiar",color=Green)}
                    }
                    Text("3. Ativa a aplicação com Activate by linking accounts (autorizas lá as tuas contas).",color=Ink,style=MaterialTheme.typography.bodySmall)
                    Text("4. Copia o ID da aplicação (Application ID) e cola-o aqui:",color=Ink,style=MaterialTheme.typography.bodySmall)
                    OutlinedTextField(appIdInput,{appIdInput=it},label={Text("ID da aplicação")},placeholder={Text("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")},singleLine=true,modifier=Modifier.fillMaxWidth())
                    Button(onClick={
                        if(DirectBank.saveAppId(context,appIdInput)){appIdInput="";afterModeChange();message="Aplicação guardada. Toca em Autorizar banco."}
                        else message="Isto não parece um ID de aplicação. Copia o Application ID completo (8-4-4-4-12 carateres)."
                    },enabled=!busy&&appIdInput.isNotBlank(),modifier=Modifier.fillMaxWidth()){Text("Guardar e continuar")}
                    if(!BuildConfig.INDEPENDENTE) TextButton(onClick={afterModeChange()},enabled=!busy){Text("Voltar",color=Muted)}
                }
                "configuracao"->{
                    Text("Aplicação Enable Banking: ${DirectBank.appId(context)?:"—"}",color=Ink,style=MaterialTheme.typography.bodySmall)
                    Text("A chave privada está só neste telemóvel. Se registares outra aplicação, usa este certificado.",color=Muted,style=MaterialTheme.typography.bodySmall)
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        OutlinedButton(onClick={certificateSaver.launch("carteira-enable-banking.pem")},enabled=!busy&&certificate!=null,modifier=Modifier.weight(1f)){Text("Guardar certificado")}
                        OutlinedButton(onClick={shareCertificate()},enabled=!busy&&certificate!=null,modifier=Modifier.weight(1f)){Text("Enviar")}
                    }
                    if(confirmForget) Text("As contas do banco ligadas com esta aplicação deixam de sincronizar e as autorizações são revogadas."+(if(BuildConfig.INDEPENDENTE)" Depois tens de configurar outra aplicação." else " A app volta a usar o servidor da Carteira."),color=Coral,style=MaterialTheme.typography.bodySmall)
                    TextButton(onClick={
                        if(!confirmForget) confirmForget=true
                        else {
                            busy=true;message=""
                            scope.launch{
                                withContext(Dispatchers.IO){DirectBank.forget(context)}
                                confirmForget=false;busy=false;afterModeChange()
                                message="Configuração esquecida."
                            }
                        }
                    },enabled=!busy){Text(if(confirmForget)"Confirmar: esquecer esta aplicação" else "Esquecer esta aplicação",color=Coral)}
                    TextButton(onClick={confirmForget=false;afterModeChange()},enabled=!busy){Text("Voltar",color=Muted)}
                }
                "bancos"->{
                    OutlinedTextField(query,{query=it},label={Text("Procurar banco")},singleLine=true,modifier=Modifier.fillMaxWidth())
                    banks.filter{query.isBlank()||it.contains(query.trim(),ignoreCase=true)}.take(40).forEach{name->
                        TextButton(onClick={
                            busy=true;message=""
                            scope.launch{
                                try{
                                    val url=withContext(Dispatchers.IO){bankService(context).start(name,"PT")}
                                    context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(url)))
                                    step="contas";bankAccounts=emptyList()
                                    message="Depois de autorizares no banco, toca em Voltar à Carteira na página do banco."
                                }catch(e:Exception){message=e.message?:"Não foi possível iniciar a autorização."}
                                busy=false
                            }
                        },enabled=!busy,modifier=Modifier.fillMaxWidth()){Text(name,color=Ink,modifier=Modifier.fillMaxWidth())}
                    }
                    TextButton(onClick={step=if(linked==null)"inicio" else "ligada"}){Text("Voltar",color=Muted)}
                }
                "contas"->{
                    Text("Escolhe a conta do banco que corresponde a ${account.name}:",color=Ink)
                    bankAccounts.forEach{a->
                        OutlinedButton(onClick={setBankLinkedUid(context,account.id,a.uid);linked=a.uid;lastSync=bankLastSync(context,account.id);step="ligada";message="Conta ligada. Toca em Sincronizar agora."},enabled=!busy,modifier=Modifier.fillMaxWidth()){
                            Text("${a.aspsp} · ${a.name}"+(a.iban?.let{" · ••••"+it.takeLast(4)}?:""),color=Ink)
                        }
                    }
                    Row{
                        TextButton(onClick={loadAccounts()},enabled=!busy){Text("Atualizar",color=Green)}
                        TextButton(onClick={loadBanks()},enabled=!busy){Text("Autorizar banco",color=Green)}
                    }
                }
            }
            if(busy) LinearProgressIndicator(Modifier.fillMaxWidth(),color=Green)
            if(message.isNotBlank()) Text(message,color=Muted,style=MaterialTheme.typography.bodySmall)
        }},
        confirmButton={TextButton(onClick=close,enabled=!busy){Text("Fechar",color=Green)}}
    )
}

@Composable private fun BudgetsPage(
    modifier:Modifier,budgets:List<Budget>,closedKeys:Set<Pair<Long,Long>>,tx:List<FinanceTransaction>,budgetPeriods:List<BudgetPeriod>,
    selectedMonth:Long,onMonthChange:(Long)->Unit,sort:String,
    showClosed:Boolean,showArchived:Boolean,onShowClosedChange:(Boolean)->Unit,add:()->Unit,quickAdd:(Budget)->Unit,openBudget:(Budget)->Unit,
    setClosed:(Budget,Boolean)->Unit,typeFilter:String?=null,menu:@Composable ()->Unit={}
){
    val allVisible=budgets.filter{budgetVisibleInMonth(it,selectedMonth)}
    val sorted=visibleSortedBudgets(budgets,closedKeys,tx,budgetPeriods,selectedMonth,sort,showClosed,showArchived,typeFilter)
    val totalLimit=moneySum(allVisible.map{budgetLimitFor(it,budgetPeriods,selectedMonth)})
    val totalSpent=moneySum(allVisible.map{budgetSpent(it,tx,selectedMonth)})
    val totalRemaining=moneySum(listOf(totalLimit,-totalSpent))
    LazyColumn(modifier.fillMaxSize(),contentPadding=PaddingValues(start=16.dp,end=16.dp,top=8.dp,bottom=16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
        item { Row(verticalAlignment=Alignment.CenterVertically){ Box(Modifier.weight(1f)){MonthNavigator(selectedMonth,onMonthChange)}; menu() } }
        item { BudgetTotalsCard(totalLimit,totalSpent,totalRemaining) }
        if(sorted.isEmpty()) item {
            if(allVisible.isNotEmpty()) EmptyCard("Todos os orçamentos deste mês estão fechados","Mostra os fechados (botão de ordenação no topo) ou reabre um orçamento no respetivo detalhe.","Mostrar fechados",{onShowClosedChange(true)})
            else EmptyCard("Sem orçamentos neste mês","Cria um limite mensal para acompanhar as tuas despesas.","Criar orçamento",add)
        }
        else items(sorted,key={it.id}){budget->
            val closed=(budget.id to selectedMonth) in closedKeys
            val archived=!budgetVisibleInMonth(budget,selectedMonth)
            BudgetRow(
                budget,tx,budgetPeriods,selectedMonth,false,
                if(selectedMonth==currentMonthStart()&&!closed&&!archived){{quickAdd(budget)}}else null,
                closed,archived,
                if(archived)null else {{setClosed(budget,!closed)}}
            ){openBudget(budget)}
        }
        item { OutlinedButton(onClick=add,modifier=Modifier.fillMaxWidth()){Icon(Icons.Default.Add,null);Spacer(Modifier.width(6.dp));Text("Criar orçamento mensal")} }
    }
}

@Composable private fun BudgetTotalsCard(totalLimit:Double,totalSpent:Double,totalRemaining:Double){
    Column(Modifier.fillMaxWidth().background(Ink,RoundedCornerShape(19.dp)).padding(14.dp)){
        Text("TOTAL DOS ORÇAMENTOS",color=Color.White.copy(.72f),style=MaterialTheme.typography.labelSmall,fontWeight=FontWeight.SemiBold)
        Text(money(totalLimit),color=Color.White,style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold,modifier=Modifier.padding(top=2.dp,bottom=10.dp))
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
            Column(Modifier.weight(1f).background(Color.White.copy(.09f),RoundedCornerShape(13.dp)).padding(horizontal=10.dp,vertical=8.dp)){
                Text("Já gasto",color=Color.White.copy(.72f),style=MaterialTheme.typography.labelSmall)
                Text(money(totalSpent),color=Color(0xFFFFC9BE),fontWeight=FontWeight.SemiBold,style=MaterialTheme.typography.bodyMedium,maxLines=1)
            }
            Column(Modifier.weight(1f).background(Color.White.copy(.09f),RoundedCornerShape(13.dp)).padding(horizontal=10.dp,vertical=8.dp)){
                Text(if(totalRemaining<0)"Acima do limite" else "Ainda por gastar",color=Color.White.copy(.72f),style=MaterialTheme.typography.labelSmall,maxLines=1)
                Text(money(kotlin.math.abs(totalRemaining)),color=if(totalRemaining<0)Color(0xFFFFC9BE) else Color(0xFFB5E7C7),fontWeight=FontWeight.SemiBold,style=MaterialTheme.typography.bodyMedium,maxLines=1)
            }
        }
    }
}

@Composable private fun CompareMonthsDialog(initialMonth:Long,generate:(Long,Long,CompareMode)->Unit,close:()->Unit){
    var monthB by remember{mutableLongStateOf(initialMonth)}
    var monthA by remember{mutableLongStateOf(shiftMonth(initialMonth,-1))}
    var mode by remember{mutableStateOf(CompareMode.LIMITS)}
    AlertDialog(
        onDismissRequest=close,
        title={Text("Comparar meses",color=Ink,fontWeight=FontWeight.Bold)},
        text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
            Text("Mês anterior (à esquerda)",color=Muted,style=MaterialTheme.typography.labelSmall,fontWeight=FontWeight.SemiBold)
            MonthNavigator(monthA){monthA=it}
            Text("Mês a comparar (à direita)",color=Muted,style=MaterialTheme.typography.labelSmall,fontWeight=FontWeight.SemiBold)
            MonthNavigator(monthB){monthB=it}
            Text("Relatório",color=Muted,style=MaterialTheme.typography.labelSmall,fontWeight=FontWeight.SemiBold)
            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
                FilterChip(selected=mode==CompareMode.LIMITS,onClick={mode=CompareMode.LIMITS},label={Text("Início do mês")})
                FilterChip(selected=mode==CompareMode.FULL,onClick={mode=CompareMode.FULL},label={Text("Completo")})
            }
            Text(if(mode==CompareMode.LIMITS)"Mostra o limite do mês a comparar e se cobre o gasto do mês anterior. Ideal no início do mês." else "Mostra gasto, limite e percentagem dos dois meses, lado a lado.",color=Muted,style=MaterialTheme.typography.bodySmall)
            if(monthA==monthB) Text("Escolhe dois meses diferentes.",color=Coral,style=MaterialTheme.typography.bodySmall)
        }},
        confirmButton={TextButton(enabled=monthA!=monthB,onClick={generate(monthA,monthB,mode)}){Text("Gerar PDF",color=Green,fontWeight=FontWeight.Bold)}},
        dismissButton={TextButton(onClick=close){Text("Cancelar",color=Muted)}}
    )
}

@Composable private fun MonthNavigator(month:Long,onMonthChange:(Long)->Unit){
    Row(Modifier.fillMaxWidth().background(Color.White,RoundedCornerShape(24.dp)).padding(horizontal=8.dp,vertical=2.dp),verticalAlignment=Alignment.CenterVertically){
        IconButton(onClick={onMonthChange(shiftMonth(month,-1))}){Icon(Icons.Default.ChevronLeft,"Mês anterior",tint=Green)}
        TextButton(onClick={onMonthChange(currentMonthStart())},modifier=Modifier.weight(1f)){Text(if(month==currentMonthStart())"Este mês" else monthLabel(month),color=Ink,fontWeight=FontWeight.SemiBold)}
        IconButton(onClick={onMonthChange(shiftMonth(month,1))}){Icon(Icons.Default.ChevronRight,"Mês seguinte",tint=Green)}
    }
}

private fun budgetTypeColor(type:String)=when(type){BudgetType.PAGAR->Color(0xFF3B6FB6);BudgetType.DEBITO->Color(0xFF7A55B8);else->Color(0xFFC27C0E)}
private fun budgetTypeBackground(type:String)=when(type){BudgetType.PAGAR->Color(0xFFEAF1FB);BudgetType.DEBITO->Color(0xFFF1ECFA);else->Color(0xFFFDF4E3)}

@Composable private fun BudgetRow(b:Budget,tx:List<FinanceTransaction>,periods:List<BudgetPeriod>,monthStart:Long,showRemaining:Boolean=false,onQuickAdd:(()->Unit)?=null,closed:Boolean=false,archived:Boolean=false,onCloseToggle:(()->Unit)?=null,onClick:()->Unit){
    val tag=when{archived->"Arquivado";closed->"Fechado";else->null}
    val limit=budgetLimitFor(b,periods,monthStart).coerceAtLeast(0.01); val spent=budgetSpent(b,tx,monthStart); val ratio=spent/limit; val progress=ratio.toFloat().coerceIn(0f,1f)
    val dimmed=closed||archived
    // Cor do cartão conforme o tipo (Pagar azul, Débito roxo, Variável laranja).
    Column(Modifier.fillMaxWidth().clickable(onClick=onClick).background(budgetTypeBackground(b.type),RoundedCornerShape(17.dp))
        .border(1.dp,budgetTypeColor(b.type).copy(alpha=.2f),RoundedCornerShape(17.dp)).alpha(if(dimmed)0.55f else 1f).padding(horizontal=13.dp,vertical=10.dp)){
        Row(verticalAlignment=Alignment.CenterVertically){
            Text(b.name,color=Ink,fontWeight=FontWeight.SemiBold,maxLines=1,modifier=Modifier.weight(1f,fill=tag==null))
            if(tag!=null) Text(tag,color=Muted,style=MaterialTheme.typography.labelSmall,modifier=Modifier.weight(1f).padding(start=6.dp))
            Text(if(showRemaining)money(limit-spent) else "${(ratio*100).toInt()}% de ${money(limit)}",color=if(ratio>1)Coral else Ink,fontWeight=FontWeight.SemiBold,style=MaterialTheme.typography.bodySmall,maxLines=1,softWrap=false,textAlign=TextAlign.End)
            if(onQuickAdd!=null) IconButton(onClick=onQuickAdd,modifier=Modifier.size(36.dp)){Icon(Icons.Default.Add,"Adicionar movimento a ${b.name}",tint=Green,modifier=Modifier.size(22.dp))}
            if(onCloseToggle!=null) IconButton(onClick=onCloseToggle,modifier=Modifier.size(36.dp)){
                Icon(if(closed)Icons.Default.LockOpen else Icons.Default.Lock,if(closed)"Reabrir ${b.name} neste mês" else "Fechar ${b.name} neste mês",tint=if(closed)Green else Muted,modifier=Modifier.size(20.dp))
            }
        }
        Spacer(Modifier.height(6.dp));LinearProgressIndicator(progress={progress},modifier=Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(5.dp)),color=if(ratio>1)Coral else Green,trackColor=Mint,strokeCap= androidx.compose.ui.graphics.StrokeCap.Round)
        Row(Modifier.fillMaxWidth().padding(top=4.dp),verticalAlignment=Alignment.CenterVertically){
            Text(if(showRemaining)"Gasto ${money(spent)}" else "Gasto ${money(spent)} · "+(if(spent>limit)"Ultrapassado ${money(spent-limit)}" else "Disponível ${money(limit-spent)}"),color=if(ratio>1)Coral else Muted,style=MaterialTheme.typography.labelSmall,modifier=Modifier.weight(1f))
            Text(BudgetType.label(b.type),color=budgetTypeColor(b.type),style=MaterialTheme.typography.labelSmall,fontWeight=FontWeight.Bold)
        }
    }
}

@Composable private fun BudgetDetailPage(
    modifier:Modifier,budget:Budget?,closed:Boolean,setClosed:(Budget,Boolean)->Unit,tx:List<FinanceTransaction>,accounts:List<Account>,periods:List<BudgetPeriod>,
    selectedMonth:Long,onMonthChange:(Long)->Unit,add:()->Unit,requestDelete:(FinanceTransaction)->Unit,
    requestEdit:(FinanceTransaction)->Unit,editLimit:(Budget,Long,Double)->Unit,
    editName:(Budget)->Unit,archive:(Budget)->Unit,unarchive:(Budget)->Unit,
    keywords:List<BudgetKeyword>,addKeyword:(String)->Unit,removeKeyword:(BudgetKeyword)->Unit
){
    if(budget==null){EmptyCard("Orçamento indisponível","Este orçamento já não existe.","Voltar aos orçamentos",{}) ; return}
    val records=budgetTransactions(budget,tx,selectedMonth)
    val archivedInSelectedMonth=budget.archivedFromMonth?.let{selectedMonth>=it}?:false
    val canAdd=selectedMonth==currentMonthStart()&&!archivedInSelectedMonth&&!closed
    Column(modifier.fillMaxSize().padding(horizontal=16.dp)){
        MonthNavigator(selectedMonth,onMonthChange)
        Row(Modifier.fillMaxWidth().padding(top=4.dp,bottom=4.dp),verticalAlignment=Alignment.CenterVertically){
            Text("${records.size} registos",Modifier.weight(1f),color=Muted,style=MaterialTheme.typography.labelMedium)
            TextButton(onClick={editName(budget)}){Icon(Icons.Default.Edit,null);Spacer(Modifier.width(4.dp));Text("Editar")}
            if(budget.archivedFromMonth==null) TextButton(onClick={archive(budget)}){Icon(Icons.Default.Archive,null);Spacer(Modifier.width(4.dp));Text("Arquivar",color=Coral)}
            else TextButton(onClick={unarchive(budget)}){Icon(Icons.Default.Unarchive,null,tint=Green);Spacer(Modifier.width(4.dp));Text("Desarquivar",color=Green)}
        }
        BudgetRow(budget,tx,periods,selectedMonth,closed=closed){ }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End){
            if(!archivedInSelectedMonth) TextButton(onClick={setClosed(budget,!closed)}){Text(if(closed)"Reabrir este mês" else "Fechar este mês",color=if(closed)Green else Coral)}
            TextButton(onClick={editLimit(budget,selectedMonth,budgetLimitFor(budget,periods,selectedMonth))}){Text("Alterar limite deste mês",color=Green)}
        }
        if(closed) Text("Orçamento fechado neste mês: não aparece na lista por defeito nem pode ser associado a novas despesas. Os registos existentes mantêm-se.",color=Muted,style=MaterialTheme.typography.bodySmall,modifier=Modifier.padding(vertical=4.dp))
        if(archivedInSelectedMonth) Text("Orçamento arquivado a partir de ${budget.archivedFromMonth?.let{monthLabel(it)}?:"este mês"}. Os registos anteriores continuam disponíveis.",color=Muted,style=MaterialTheme.typography.bodySmall,modifier=Modifier.padding(vertical=4.dp))
        BudgetKeywordsSection(budget.id,keywords,addKeyword,removeKeyword)
        Text("Toca num movimento para editar; mantém premido para apagar.",color=Muted,style=MaterialTheme.typography.labelSmall)
        Row(Modifier.fillMaxWidth().padding(top=8.dp,bottom=8.dp),verticalAlignment=Alignment.CenterVertically){Text("Registos do mês",Modifier.weight(1f),style=MaterialTheme.typography.titleMedium,color=Ink,fontWeight=FontWeight.Bold);Text(records.size.toString(),color=Muted)}
        if(records.isEmpty()) {
            if(canAdd) EmptyCard("Ainda sem registos","As despesas associadas a este orçamento aparecem aqui.","Adicionar movimento",add)
            else Text("Sem registos neste mês.",color=Muted,modifier=Modifier.padding(vertical=16.dp))
        } else LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(8.dp)){items(records,key={it.id}){TransactionRow(it,accounts,requestDelete,requestEdit,listOf(budget))}}
    }
}

@Composable private fun BudgetKeywordsSection(budgetId:Long,keywords:List<BudgetKeyword>,add:(String)->Unit,remove:(BudgetKeyword)->Unit){
    var expanded by remember(budgetId){mutableStateOf(false)}
    var text by remember(budgetId){mutableStateOf("")}
    Column(Modifier.fillMaxWidth().padding(vertical=4.dp).background(Color.White,RoundedCornerShape(14.dp)).padding(horizontal=10.dp,vertical=4.dp)){
        Row(Modifier.fillMaxWidth().clickable{expanded=!expanded}.padding(vertical=6.dp),verticalAlignment=Alignment.CenterVertically){
            Icon(Icons.Default.Label,null,tint=Green,modifier=Modifier.size(18.dp));Spacer(Modifier.width(6.dp))
            Text("Palavras-chave (${keywords.size})",Modifier.weight(1f),color=Ink,fontWeight=FontWeight.SemiBold,style=MaterialTheme.typography.bodyMedium)
            Icon(if(expanded)Icons.Default.ExpandLess else Icons.Default.ExpandMore,null,tint=Muted)
        }
        if(expanded){
            Text("Despesas novas (manuais ou CSV) cujo descritivo contenha uma destas palavras ou expressões ficam associadas a este orçamento. A regra memorizada para o descritivo exato tem prioridade.",color=Muted,style=MaterialTheme.typography.labelSmall)
            Row(horizontalArrangement=Arrangement.spacedBy(6.dp),modifier=Modifier.horizontalScroll(rememberScrollState()).padding(vertical=4.dp)){
                keywords.forEach{k->InputChip(selected=false,onClick={remove(k)},label={Text(k.keyword)},trailingIcon={Icon(Icons.Default.Close,"Remover ${k.keyword}",modifier=Modifier.size(16.dp))})}
                if(keywords.isEmpty()) Text("Sem palavras-chave.",color=Muted,style=MaterialTheme.typography.bodySmall)
            }
            Row(verticalAlignment=Alignment.CenterVertically){
                OutlinedTextField(text,{text=it.take(60)},label={Text("Nova palavra ou expressão")},singleLine=true,modifier=Modifier.weight(1f))
                TextButton(onClick={if(text.trim().length>=2){add(text);text=""}},enabled=text.trim().length>=2){Text("Adicionar",color=Green)}
            }
        }
    }
}


private fun settlementIncomeCanBeRequested(income:FinanceTransaction,transactions:List<FinanceTransaction>):Boolean{
    if(income.kind!="Receita"||!income.amount.isFinite()||kotlin.math.abs(income.amount)<0.01)return false
    val previous=transactions.filter{it.settlementRevenueId==income.id}
    return if(previous.isEmpty())income.active else !income.active&&previous.all{
        it.kind=="Despesa"&&it.budgetId==null&&it.settlementRevenueId==income.id&&!it.active
    }
}

private fun visibleSortedBudgets(
    budgets:List<Budget>,closedKeys:Set<Pair<Long,Long>>,tx:List<FinanceTransaction>,budgetPeriods:List<BudgetPeriod>,
    selectedMonth:Long,sort:String,showClosed:Boolean,showArchived:Boolean,typeFilter:String?=null
):List<Budget>{
    val allVisible=budgets.filter{budgetVisibleInMonth(it,selectedMonth)&&(typeFilter==null||it.type==typeFilter)}
    val archivedInMonth=budgets.filter{!budgetVisibleInMonth(it,selectedMonth)&&(typeFilter==null||it.type==typeFilter)}
    val visible=(if(showClosed)allVisible else allVisible.filter{(it.id to selectedMonth) !in closedKeys})+
        (if(showArchived)archivedInMonth else emptyList())
    return when(sort){
        "Nome A–Z"->visible.sortedBy{it.name.lowercase(Locale("pt","PT"))}
        "Nome Z–A"->visible.sortedByDescending{it.name.lowercase(Locale("pt","PT"))}
        "Menor gasto"->visible.sortedBy{budgetSpent(it,tx,selectedMonth)}
        "Maior limite"->visible.sortedByDescending{budgetLimitFor(it,budgetPeriods,selectedMonth)}
        "Menor limite"->visible.sortedBy{budgetLimitFor(it,budgetPeriods,selectedMonth)}
        "Maior percentagem"->visible.sortedByDescending{budgetSpent(it,tx,selectedMonth)/budgetLimitFor(it,budgetPeriods,selectedMonth).coerceAtLeast(.01)}
        "Menor percentagem"->visible.sortedBy{budgetSpent(it,tx,selectedMonth)/budgetLimitFor(it,budgetPeriods,selectedMonth).coerceAtLeast(.01)}
        else->visible.sortedByDescending{budgetSpent(it,tx,selectedMonth)}
    }
}


@OptIn(ExperimentalFoundationApi::class)
@Composable private fun TransactionRow(
    t:FinanceTransaction,accounts:List<Account>,delete:(FinanceTransaction)->Unit,edit:(FinanceTransaction)->Unit,budgets:List<Budget> = emptyList(),
    selectionMode:Boolean=false,selected:Boolean=false,onSelect:(()->Unit)?=null,assignBudget:((FinanceTransaction)->Unit)?=null,
    settleIncome:((FinanceTransaction)->Unit)?=null,settledExpenseCount:Int=0,viewSettlement:((FinanceTransaction)->Unit)?=null,settlementIncomeTitle:String?=null,
    settlementIncome:FinanceTransaction?=null,
    toggleReviewed:((FinanceTransaction)->Unit)?=null
){
    val expense=t.kind=="Despesa"||t.kind=="Transferência"||(t.kind=="Ajuste"&&t.amount<0); val color=if(!t.active)Muted else if(expense)Coral else Green
    val settlementLocked=t.settlementRevenueId!=null||settledExpenseCount>0
    val budgetLabel=if(t.kind=="Despesa")if(t.budgetId==null)"Sem orçamento" else budgets.firstOrNull{it.id==t.budgetId}?.name?:"Orçamento" else null
    Row(Modifier.fillMaxWidth().background(if(selected)Mint else if(t.active)Color.White else Color(0xFFF0F2EF),RoundedCornerShape(17.dp)).combinedClickable(
        onClick={if(selectionMode)onSelect?.invoke() else if(settlementLocked){
            if(t.settlementRevenueId!=null)settlementIncome?.let{viewSettlement?.invoke(it)}
            else viewSettlement?.invoke(t)
        }else edit(t)},
        onLongClick={if(onSelect!=null)onSelect() else delete(t)}
    ).padding(14.dp),verticalAlignment=Alignment.CenterVertically){
        Box(Modifier.size(42.dp).background(if(selectionMode||!t.active)Color.White else if(expense)Color(0xFFFFEFEC) else Mint,CircleShape),contentAlignment=Alignment.Center){
            if(selectionMode) Icon(if(selected)Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,"Selecionar movimento",tint=if(selected)Green else Muted,modifier=Modifier.size(22.dp))
            else Icon(if(t.kind=="Transferência")Icons.Default.SwapHoriz else if(expense)Icons.Default.ArrowUpward else Icons.Default.ArrowDownward,null,tint=color,modifier=Modifier.size(20.dp))
        }
        Column(Modifier.weight(1f).padding(start=12.dp)){
            Text(t.title.ifBlank{t.kind},color=if(t.active)Ink else Muted,fontWeight=FontWeight.SemiBold)
            Row(Modifier.fillMaxWidth().padding(top=2.dp),verticalAlignment=Alignment.Top){
            Column(Modifier.weight(1f).padding(end=8.dp)){
            val details=listOfNotNull(budgetLabel,if(t.recurring)"Recorrente" else null,when{t.importKey?.startsWith("ebp:")==true->"Banco · pendente";t.importKey?.startsWith("eb:")==true->"Banco";t.importedFromCsv||t.importKey!=null->"CSV";else->null},if(!t.active)"Inativo" else null,if(t.reviewed)"Tratado" else null,settlementIncomeTitle?.let{"Liquidada com $it"})
            Text(details.joinToString(" · "),color=if(t.active&&t.kind=="Despesa"&&t.budgetId==null&&!t.reviewed)Coral else Muted,style=MaterialTheme.typography.labelSmall,maxLines=1)
            // "Tratado": o movimento fica ativo (conta no saldo) mas sai de "Por classificar".
            val canReview=toggleReviewed!=null&&!selectionMode&&t.active&&!settlementLocked&&(t.kind=="Receita"||(t.kind=="Despesa"&&t.budgetId==null))
            Row(horizontalArrangement=Arrangement.spacedBy(12.dp)){
                if(t.kind=="Despesa"&&t.budgetId==null&&!t.reviewed&&assignBudget!=null) TextButton(
                    onClick={assignBudget(t)},contentPadding=PaddingValues(horizontal=0.dp,vertical=0.dp),modifier=Modifier.height(30.dp)
                ){Text("Atribuir orçamento",color=Green,style=MaterialTheme.typography.labelSmall)}
                if(t.kind=="Receita"&&t.active&&!selectionMode&&settleIncome!=null) TextButton(
                    onClick={settleIncome(t)},contentPadding=PaddingValues(horizontal=0.dp,vertical=0.dp),modifier=Modifier.height(30.dp)
                ){Text("Liquidar",color=Green,style=MaterialTheme.typography.labelSmall)}
                if(canReview) TextButton(
                    onClick={toggleReviewed!!(t)},contentPadding=PaddingValues(horizontal=0.dp,vertical=0.dp),modifier=Modifier.height(30.dp)
                ){Text(if(t.reviewed)"Desfazer tratado" else "Marcar tratado",color=if(t.reviewed)Muted else Green,style=MaterialTheme.typography.labelSmall)}
            }
            if(t.kind=="Receita"&&!t.active&&settledExpenseCount>0&&viewSettlement!=null) TextButton(
                onClick={viewSettlement(t)},contentPadding=PaddingValues(horizontal=0.dp,vertical=0.dp),modifier=Modifier.height(30.dp)
            ){Text("Ver liquidação · $settledExpenseCount despesas",color=Green,style=MaterialTheme.typography.labelSmall)}
            if(t.kind=="Despesa"&&settlementIncome!=null&&viewSettlement!=null) TextButton(
                onClick={viewSettlement(settlementIncome)},contentPadding=PaddingValues(horizontal=0.dp,vertical=0.dp),modifier=Modifier.height(30.dp)
            ){Text("Ver receita associada",color=Green,style=MaterialTheme.typography.labelSmall)}
            }
            Column(horizontalAlignment=Alignment.End){Text("${if(expense)"−" else "+"}${money(kotlin.math.abs(t.amount))}",color=color,fontWeight=FontWeight.Bold);Text(SimpleDateFormat("dd MMM",Locale("pt","PT")).format(Date(t.date)),color=Muted,style=MaterialTheme.typography.labelSmall)}
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun DateFilterDialog(
    initialStart:Long?,initialEnd:Long?,apply:(Long?,Long?)->Unit,clear:()->Unit,close:()->Unit
){
    val state=rememberDateRangePickerState(
        initialSelectedStartDateMillis=initialStart?.let(::localDateToPickerMillis),
        initialSelectedEndDateMillis=initialEnd?.let(::localDateToPickerMillis)
    )
    DatePickerDialog(
        onDismissRequest=close,
        confirmButton={TextButton(
            onClick={apply(state.selectedStartDateMillis?.let(::pickerDateToLocalStart),state.selectedEndDateMillis?.let(::pickerDateToLocalStart))},
            enabled=state.selectedStartDateMillis!=null||state.selectedEndDateMillis!=null
        ){Text("Aplicar",color=Green,fontWeight=FontWeight.Bold)}},
        dismissButton={Row{
            TextButton(onClick=clear){Text("Limpar",color=Coral)}
            TextButton(onClick=close){Text("Cancelar",color=Muted)}
        }}
    ){
        DateRangePicker(
            state=state,
            title={Text("Filtrar por data",color=Ink,fontWeight=FontWeight.Bold)},
            showModeToggle=false,
            modifier=Modifier.fillMaxWidth().height(500.dp).padding(8.dp)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun BudgetAssignmentDialog(
    transaction:FinanceTransaction,budgets:List<Budget>,closedKeys:Set<Pair<Long,Long>>,assign:(FinanceTransaction,Long,Boolean)->Unit,close:()->Unit
){
    val movementMonth=currentMonthStart(transaction.date)
    val availableBudgets=budgets.filter{budgetVisibleInMonth(it,movementMonth)&&(it.id to movementMonth) !in closedKeys}
    var budgetId by remember(transaction.id){mutableLongStateOf(0L)}
    var expanded by remember{mutableStateOf(false)}
    var rememberForFuture by remember(transaction.id){mutableStateOf(false)}
    val selectedBudget=availableBudgets.firstOrNull{it.id==budgetId}
    AlertDialog(
        onDismissRequest=close,
        title={Text("Associar orçamento",color=Ink,fontWeight=FontWeight.Bold)},
        text={
            Column(verticalArrangement=Arrangement.spacedBy(10.dp)){
                Text("Escolhe o orçamento para ‘${transaction.title.ifBlank{transaction.kind}}’.",color=Muted)
                if(availableBudgets.isEmpty()) Text("Não há orçamentos disponíveis no mês deste movimento.",color=Muted)
                else ExposedDropdownMenuBox(expanded=expanded,onExpandedChange={expanded=it}){
                    OutlinedTextField(
                        value=selectedBudget?.name.orEmpty(),onValueChange={},readOnly=true,
                        label={Text("Orçamento")},placeholder={Text("Selecionar orçamento")},
                        modifier=Modifier.menuAnchor().fillMaxWidth(),
                        trailingIcon={ExposedDropdownMenuDefaults.TrailingIcon(expanded=expanded)}
                    )
                    ExposedDropdownMenu(expanded=expanded,onDismissRequest={expanded=false}){
                        availableBudgets.forEach{budget->DropdownMenuItem(text={Text(budget.name)},onClick={budgetId=budget.id;expanded=false})}
                    }
                }
                if(normalizeMovementKey(transaction.title).isNotBlank()) Row(verticalAlignment=Alignment.CenterVertically){
                    Checkbox(checked=rememberForFuture,onCheckedChange={rememberForFuture=it})
                    Text("Definir como orçamento por defeito para este descritivo",color=Ink,style=MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton={TextButton(onClick={selectedBudget?.let{assign(transaction,it.id,rememberForFuture);close()}},enabled=selectedBudget!=null){Text("Associar",color=Green)}},
        dismissButton={TextButton(onClick=close){Text("Cancelar",color=Muted)}}
    )
}

@Composable private fun SettleIncomeDialog(
    income:FinanceTransaction,expenses:List<FinanceTransaction>,initialSelectedIds:Set<Long>,settle:(Set<Long>,(Boolean)->Unit)->Unit,close:()->Unit
){
    val targetCents=BigDecimal.valueOf(kotlin.math.abs(income.amount)).setScale(2,RoundingMode.HALF_UP).movePointRight(2).toBigInteger()
    fun expenseCents(expense:FinanceTransaction)=BigDecimal.valueOf(kotlin.math.abs(expense.amount)).setScale(2,RoundingMode.HALF_UP).movePointRight(2).toBigInteger()
    // Primeiro as despesas com o valor exato da receita; depois as restantes por valor crescente.
    val sortedExpenses=expenses.sortedWith(
        compareBy<FinanceTransaction>{if(expenseCents(it)==targetCents)0 else 1}
            .thenBy{expenseCents(it)}
            .thenByDescending{it.date}
            .thenByDescending{it.id}
    )
    var selectedIds by remember(income.id,initialSelectedIds){mutableStateOf(initialSelectedIds)}
    var saving by remember(income.id){mutableStateOf(false)}
    var error by remember(income.id){mutableStateOf("")}
    val dateFormat=remember{SimpleDateFormat("dd MMM yyyy",Locale("pt","PT"))}
    val selectedTotal=sortedExpenses.filter{it.id in selectedIds}.fold(BigDecimal.ZERO){total,expense->
        total.add(BigDecimal.valueOf(kotlin.math.abs(expense.amount)).setScale(2,RoundingMode.HALF_UP))
    }.setScale(2,RoundingMode.HALF_UP)
    val targetTotal=BigDecimal.valueOf(kotlin.math.abs(income.amount)).setScale(2,RoundingMode.HALF_UP)
    val totalMatches=selectedIds.isNotEmpty()&&selectedTotal.compareTo(targetTotal)==0
    fun toggle(id:Long){selectedIds=if(id in selectedIds)selectedIds-id else selectedIds+id}
    AlertDialog(
        onDismissRequest={if(!saving)close()},
        title={Text(if(initialSelectedIds.isEmpty())"Liquidar receita" else "Editar liquidação",color=Ink,fontWeight=FontWeight.Bold)},
        text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
            Text("Receita: ${income.title.ifBlank{"Receita"}} · ${money(income.amount)}",color=Ink,fontWeight=FontWeight.SemiBold)
            Text(if(initialSelectedIds.isEmpty())"Seleciona despesas ativas sem orçamento. A receita e as despesas selecionadas ficam inativas." else "Altera as despesas associadas. As despesas retiradas da liquidação voltam a ficar ativas.",color=Muted,style=MaterialTheme.typography.bodySmall)
            if(sortedExpenses.isEmpty()) Text("Não existem despesas disponíveis para liquidar.",color=Muted)
            else Column(Modifier.heightIn(max=360.dp).verticalScroll(rememberScrollState())){
                sortedExpenses.forEach{expense->
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                        Checkbox(checked=expense.id in selectedIds,onCheckedChange={toggle(expense.id)},enabled=!saving)
                        Column(Modifier.weight(1f)){
                            Text(expense.title.ifBlank{"Despesa"},color=Ink,fontWeight=FontWeight.SemiBold)
                            Text("${money(kotlin.math.abs(expense.amount))} · ${dateFormat.format(Date(expense.date))}${if(expense.settlementRevenueId==income.id)" · Já associada" else ""}",color=Muted,style=MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
            Text("Total selecionado: ${money(selectedTotal.toDouble())} / ${money(targetTotal.toDouble())}",color=if(totalMatches)Green else Coral,fontWeight=FontWeight.SemiBold)
            if(!totalMatches)Text("A soma das despesas tem de ser igual ao valor da receita.",color=Coral,style=MaterialTheme.typography.bodySmall)
            if(error.isNotBlank()) Text(error,color=Coral,style=MaterialTheme.typography.bodySmall)
        }},
        confirmButton={TextButton(enabled=!saving&&totalMatches,onClick={
            saving=true;error=""
            settle(selectedIds){success->saving=false;if(success)close() else error="Não foi possível guardar. Confirma se os movimentos e os respetivos valores continuam disponíveis."}
        }){Text(if(saving)"A guardar…" else if(initialSelectedIds.isEmpty())"Confirmar liquidação" else "Guardar liquidação",color=Green,fontWeight=FontWeight.Bold)}},
        dismissButton={TextButton(onClick=close,enabled=!saving){Text("Cancelar",color=Muted)}}
    )
}

@Composable private fun SettledExpensesDialog(income:FinanceTransaction,expenses:List<FinanceTransaction>,edit:()->Unit,undo:()->Unit,close:()->Unit){
    val sortedExpenses=expenses.sortedWith(compareBy<FinanceTransaction>{it.date}.thenBy{it.id})
    val dateFormat=remember{SimpleDateFormat("dd MMM yyyy",Locale("pt","PT"))}
    AlertDialog(
        onDismissRequest=close,
        title={Text("Liquidação da receita",color=Ink,fontWeight=FontWeight.Bold)},
        text={Column(Modifier.heightIn(max=440.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)){
            Text("Receita: ${income.title.ifBlank{"Receita"}} · ${money(income.amount)}",color=Ink,fontWeight=FontWeight.SemiBold)
            Text("${sortedExpenses.size} despesas liquidadas",color=Muted,style=MaterialTheme.typography.bodySmall)
            sortedExpenses.forEach{expense->
                Column(Modifier.fillMaxWidth().background(Paper,RoundedCornerShape(12.dp)).padding(10.dp)){
                    Text(expense.title.ifBlank{"Despesa"},color=Ink,fontWeight=FontWeight.SemiBold)
                    Text("−${money(kotlin.math.abs(expense.amount))} · ${dateFormat.format(Date(expense.date))}",color=Coral,style=MaterialTheme.typography.bodySmall)
                }
            }
            OutlinedButton(onClick=undo,modifier=Modifier.fillMaxWidth(),colors=ButtonDefaults.outlinedButtonColors(contentColor=Coral)){
                Icon(Icons.Default.Undo,null);Spacer(Modifier.width(6.dp));Text("Desfazer liquidação")
            }
        }},
        confirmButton={Row{
            TextButton(onClick=edit){Text("Editar liquidação",color=Green,fontWeight=FontWeight.Bold)}
            TextButton(onClick=close){Text("Fechar",color=Muted)}
        }}
    )
}

@Composable internal fun EmptyCard(title:String,body:String,action:String,onClick:()->Unit){Column(Modifier.fillMaxWidth().background(Color.White,RoundedCornerShape(20.dp)).padding(20.dp)){Text(title,color=Ink,fontWeight=FontWeight.Bold);Text(body,color=Muted,modifier=Modifier.padding(top=5.dp,bottom=12.dp));OutlinedButton(onClick=onClick){Text(action,color=Green)}}}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun TransactionDialog(
    accounts:List<Account>, budgets:List<Budget>, closedKeys:Set<Pair<Long,Long>>, budgetRules:List<BudgetRule>, budgetKeywords:List<BudgetKeyword>, pinnedBudget:Budget?, initial:FinanceTransaction?,
    save:(FinanceTransaction,Boolean,Boolean,(Boolean)->Unit)->Unit, close:()->Unit, createBudget:()->Unit, split:(FinanceTransaction)->Unit,
    defaultAccountId:Long?=null
){
    val movementId=initial?.id?:0L
    var title by remember(movementId){mutableStateOf(initial?.title.orEmpty())}
    var amount by remember(movementId){mutableStateOf(initial?.amount?.let{kotlin.math.abs(it)}?.toString().orEmpty())}
    var movementDate by remember(movementId){mutableLongStateOf(initial?.date?:System.currentTimeMillis())}
    var showMovementDatePicker by remember(movementId){mutableStateOf(false)}
    var kind by remember(movementId){mutableStateOf(initial?.kind?:"Despesa")}
    var adjustmentDecreases by remember(movementId){mutableStateOf(initial?.let{it.kind=="Ajuste"&&it.amount<0}?:false)}
    var active by remember(movementId){mutableStateOf(initial?.active?:true)}
    var reviewed by remember(movementId){mutableStateOf(initial?.reviewed?:false)}
    var note by remember(movementId){mutableStateOf(initial?.note.orEmpty())}
    var recurring by remember(movementId){mutableStateOf(initial?.recurring?:false)}
    var accountId by remember(movementId){mutableLongStateOf(initial?.accountId?:defaultAccountId?.takeIf{id->accounts.any{it.id==id}}?:accounts.firstOrNull()?.id?:0L)}
    var destinationId by remember(movementId){mutableLongStateOf(initial?.toAccountId?:accounts.firstOrNull{it.id!=accountId}?.id?:accountId)}
    var budgetId by remember(movementId,pinnedBudget?.id){mutableLongStateOf(initial?.budgetId?:pinnedBudget?.id?:0L)}
    var manuallySelectedBudget by remember(movementId,pinnedBudget?.id){mutableStateOf(initial?.budgetId!=null||pinnedBudget!=null)}
    var rememberBudgetRule by remember(movementId){mutableStateOf(initial?.let{tx->
        val key=normalizeMovementKey(tx.title)
        (tx.budgetId!=null&&key.isNotBlank()&&budgetRules.any{it.merchantKey==key&&it.budgetId==tx.budgetId})||
            ((tx.importedFromCsv||tx.importKey!=null)&&tx.budgetId==null)
    }?:false)}
    var ruleTouched by remember(movementId){mutableStateOf(false)}
    var accountMenu by remember{mutableStateOf(false)}; var destinationMenu by remember{mutableStateOf(false)}
    var budgetMenu by remember{mutableStateOf(false)}
    var error by remember{mutableStateOf("")}; var saving by remember{mutableStateOf(false)}
    val dialogMonth=currentMonthStart(initial?.date?:System.currentTimeMillis())
    val availableBudgets=budgets.filter{(budgetVisibleInMonth(it,dialogMonth)&&(it.id to dialogMonth) !in closedKeys)||it.id==initial?.budgetId}
    val selectedBudget=pinnedBudget?:availableBudgets.firstOrNull{it.id==budgetId}
    val movementKinds=if(initial?.kind=="Ajuste") listOf("Despesa","Receita","Transferência","Ajuste") else listOf("Despesa","Receita","Transferência")

    LaunchedEffect(accounts){
        if(accounts.none{it.id==accountId}) accountId=accounts.firstOrNull()?.id?:0L
        if(accounts.none{it.id==destinationId&&it.id!=accountId}) destinationId=accounts.firstOrNull{it.id!=accountId}?.id?:accountId
    }
    LaunchedEffect(kind,budgets,pinnedBudget?.id,title,budgetRules,budgetKeywords){
        if(kind=="Despesa"){
            if(pinnedBudget!=null){budgetId=pinnedBudget.id;manuallySelectedBudget=true}
            else if(!manuallySelectedBudget){
                val key=normalizeMovementKey(title)
                val ruleBudget=budgetRules.firstOrNull{it.merchantKey==key}?.budgetId?.takeIf{id->availableBudgets.any{it.id==id}}
                val keywordBudget=if(ruleBudget==null)keywordBudgetFor(title,budgetKeywords){id->availableBudgets.any{it.id==id}} else null
                budgetId=ruleBudget?:keywordBudget?:0L
                if(!ruleTouched) rememberBudgetRule=ruleBudget!=null||rememberBudgetRule&&initial!=null
            } else if(availableBudgets.none{it.id==budgetId}) budgetId=0L
        } else budgetId=0L
    }
    AlertDialog(
        onDismissRequest={if(!saving)close()},
        title={Text(if(initial==null)"Novo movimento" else "Editar movimento",color=Ink,fontWeight=FontWeight.Bold)},
        text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(9.dp)){
            if(initial!=null) Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                Column(Modifier.weight(1f)){
                    Text(if(active)"Movimento ativo" else "Movimento inativo",color=Ink,fontWeight=FontWeight.SemiBold)
                    Text("Os movimentos inativos não entram nos saldos nem nos orçamentos.",color=Muted,style=MaterialTheme.typography.bodySmall)
                }
                Switch(checked=active,onCheckedChange={active=it})
            }
            if(initial!=null&&kind in listOf("Despesa","Receita")) Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                Column(Modifier.weight(1f)){
                    Text("Movimento tratado",color=Ink,fontWeight=FontWeight.SemiBold)
                    Text("Continua a contar no saldo, mas sai de «Por classificar» sem orçamento nem liquidação. Útil para o reforço mensal da conta e para a retirada da sobra.",color=Muted,style=MaterialTheme.typography.bodySmall)
                }
                Switch(checked=reviewed,onCheckedChange={reviewed=it})
            }
            if(initial!=null) Column(verticalArrangement=Arrangement.spacedBy(2.dp)){
                OutlinedButton(onClick={split(initial.copy(active=active))},modifier=Modifier.fillMaxWidth()){
                    Icon(Icons.Default.CallSplit,null,tint=Green);Spacer(Modifier.width(6.dp));Text("Dividir em dois",color=Green)
                }
                Text("A divisão usa o montante guardado neste movimento.",color=Muted,style=MaterialTheme.typography.labelSmall)
            }
            if(pinnedBudget==null) Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
                movementKinds.forEach{type->FilterChip(selected=kind==type,onClick={kind=type},label={Text(type,style=MaterialTheme.typography.labelSmall)})}
            } else Text("Associado ao orçamento: ${pinnedBudget.name}",color=Green,style=MaterialTheme.typography.labelLarge,fontWeight=FontWeight.SemiBold)
            if(kind=="Ajuste") Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
                FilterChip(selected=!adjustmentDecreases,onClick={adjustmentDecreases=false},label={Text("Aumentar saldo")})
                FilterChip(selected=adjustmentDecreases,onClick={adjustmentDecreases=true},label={Text("Diminuir saldo")})
            }

            OutlinedTextField(title,{title=it},label={Text("Descrição (opcional)")},singleLine=true)
            OutlinedTextField(amount,{amount=it},label={Text("Montante (€)")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal))
            OutlinedButton(onClick={showMovementDatePicker=true},modifier=Modifier.fillMaxWidth()){
                Icon(Icons.Default.CalendarMonth,null,tint=Green);Spacer(Modifier.width(8.dp))
                Text("Data do movimento: ${SimpleDateFormat("dd/MM/yyyy",Locale("pt","PT")).format(Date(movementDate))}",color=Green)
            }

            if(kind=="Despesa"){
                if(pinnedBudget!=null) OutlinedTextField(pinnedBudget.name,{},readOnly=true,label={Text("Orçamento")},supportingText={Text("Movimento associado a este orçamento.")},modifier=Modifier.fillMaxWidth())
                else {
                    Column {
                        Text("Associar um orçamento é opcional.",color=Muted,style=MaterialTheme.typography.bodySmall)
                        if(availableBudgets.isEmpty()) TextButton(onClick=createBudget){Text("Criar orçamento mensal",color=Green)}
                    }
                    ExposedDropdownMenuBox(expanded=budgetMenu,onExpandedChange={budgetMenu=!budgetMenu}){
                        OutlinedTextField(selectedBudget?.name?:"Sem orçamento",{},readOnly=true,label={Text("Orçamento (opcional)")},placeholder={Text("Selecionar orçamento")},modifier=Modifier.menuAnchor().fillMaxWidth(),trailingIcon={ExposedDropdownMenuDefaults.TrailingIcon(expanded=budgetMenu)})
                        ExposedDropdownMenu(expanded=budgetMenu,onDismissRequest={budgetMenu=false}){
                            DropdownMenuItem(text={Text("Sem orçamento")},onClick={budgetId=0L;manuallySelectedBudget=true;budgetMenu=false})
                            availableBudgets.forEach{item->DropdownMenuItem(text={Text(item.name)},onClick={budgetId=item.id;manuallySelectedBudget=true;budgetMenu=false})}
                        }
                    }
                }
                if(selectedBudget!=null&&normalizeMovementKey(title).isNotBlank()) Row(verticalAlignment=Alignment.CenterVertically){Checkbox(rememberBudgetRule,{rememberBudgetRule=it;ruleTouched=true});Text("Usar este orçamento em movimentos futuros com o mesmo descritivo",color=Muted,style=MaterialTheme.typography.bodySmall)}
            }

            ExposedDropdownMenuBox(expanded=accountMenu,onExpandedChange={accountMenu=!accountMenu}){
                OutlinedTextField(accounts.firstOrNull{it.id==accountId}?.name?:"Escolher conta",{},readOnly=true,label={Text("Conta")},modifier=Modifier.menuAnchor().fillMaxWidth(),trailingIcon={ExposedDropdownMenuDefaults.TrailingIcon(expanded=accountMenu)})
                ExposedDropdownMenu(expanded=accountMenu,onDismissRequest={accountMenu=false}){accounts.forEach{item->DropdownMenuItem(text={Text(item.name)},onClick={accountId=item.id;accountMenu=false})}}
            }
            if(kind=="Transferência") ExposedDropdownMenuBox(expanded=destinationMenu,onExpandedChange={destinationMenu=!destinationMenu}){
                OutlinedTextField(accounts.firstOrNull{it.id==destinationId}?.name?:"Criar outra conta primeiro",{},readOnly=true,label={Text("Conta de destino")},modifier=Modifier.menuAnchor().fillMaxWidth(),trailingIcon={ExposedDropdownMenuDefaults.TrailingIcon(expanded=destinationMenu)})
                ExposedDropdownMenu(expanded=destinationMenu,onDismissRequest={destinationMenu=false}){accounts.filter{it.id!=accountId}.forEach{item->DropdownMenuItem(text={Text(item.name)},onClick={destinationId=item.id;destinationMenu=false})}}
            }
            OutlinedTextField(note,{note=it},label={Text("Nota (opcional)")},singleLine=true)
            Row(verticalAlignment=Alignment.CenterVertically){Checkbox(recurring,{recurring=it});Text("Movimento recorrente",color=Ink)}
            if(error.isNotBlank()) Text(error,color=Coral,style=MaterialTheme.typography.bodySmall)
        }},
        confirmButton={TextButton(enabled=!saving,onClick={
            val parsedAmount=amount.replace(',','.').toDoubleOrNull()
            when {
                parsedAmount==null||!parsedAmount.isFinite()||parsedAmount<0.01 -> error="Indica um montante válido, mínimo de 0,01 €."
                kind=="Transferência"&&accounts.none{it.id==destinationId&&it.id!=accountId} -> error="Cria ou escolhe uma conta de destino diferente."
                else -> {
                    error=""; saving=true
                    val signedAmount=if(kind=="Ajuste"&&adjustmentDecreases)-parsedAmount else parsedAmount
                    val movementCategory=initial?.takeIf{it.kind==kind}?.category?.takeIf{it.isNotBlank()}?:defaultMovementCategory(kind)
                    val value=(initial?:FinanceTransaction(title="",amount=signedAmount,kind=kind,category=movementCategory,accountId=accountId)).copy(
                        title=title,amount=signedAmount,kind=kind,category=movementCategory,accountId=accountId,date=movementDate,active=active,reviewed=reviewed&&kind in listOf("Despesa","Receita"),
                        recurring=recurring,note=note,toAccountId=if(kind=="Transferência")destinationId else null,
                        budgetId=if(kind=="Despesa")selectedBudget?.id else null
                    )
                    save(value,rememberBudgetRule,ruleTouched&&!rememberBudgetRule){success->saving=false;if(success)close() else error="Não foi possível guardar. Confirma o montante, o orçamento selecionado e as contas."
                    }
                }
            }
        }){Text(if(saving)"A guardar…" else "Guardar",color=Green,fontWeight=FontWeight.Bold)}},
        dismissButton={TextButton(onClick=close,enabled=!saving){Text("Cancelar",color=Muted)}}
    )
    if(showMovementDatePicker) MovementDatePickerDialog(movementDate,{movementDate=it;showMovementDatePicker=false},{showMovementDatePicker=false})
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun MovementDatePickerDialog(initialDate:Long,select:(Long)->Unit,close:()->Unit){
    val state=rememberDatePickerState(initialSelectedDateMillis=localDateToPickerMillis(initialDate))
    DatePickerDialog(
        onDismissRequest=close,
        confirmButton={TextButton(onClick={state.selectedDateMillis?.let{select(pickerDateToLocalStart(it))}},enabled=state.selectedDateMillis!=null){Text("Selecionar",color=Green,fontWeight=FontWeight.Bold)}},
        dismissButton={TextButton(onClick=close){Text("Cancelar",color=Muted)}}
    ){
        DatePicker(state=state,title={Text("Data do movimento",color=Ink,fontWeight=FontWeight.Bold)},showModeToggle=false,modifier=Modifier.fillMaxWidth().height(500.dp).padding(8.dp))
    }
}

private fun defaultMovementCategory(kind:String):String=when(kind){
    "Despesa"->"Outros"
    "Receita"->"Outros rendimentos"
    "Transferência"->"Transferência"
    else->"Acerto de saldo"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun SplitBudgetSelector(
    label:String,budgets:List<Budget>,selectedId:Long?,onSelect:(Long?)->Unit
){
    var expanded by remember(label){mutableStateOf(false)}
    val selected=budgets.firstOrNull{it.id==selectedId}
    ExposedDropdownMenuBox(expanded=expanded,onExpandedChange={expanded=!expanded}){
        OutlinedTextField(
            value=selected?.name?:"Sem orçamento",
            onValueChange={},readOnly=true,label={Text(label)},placeholder={Text("Selecionar orçamento")},
            modifier=Modifier.menuAnchor().fillMaxWidth(),trailingIcon={ExposedDropdownMenuDefaults.TrailingIcon(expanded=expanded)}
        )
        ExposedDropdownMenu(expanded=expanded,onDismissRequest={expanded=false}){
            DropdownMenuItem(text={Text("Sem orçamento")},onClick={onSelect(null);expanded=false})
            budgets.forEach{budget->DropdownMenuItem(text={Text(budget.name)},onClick={onSelect(budget.id);expanded=false})}
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun SplitTransactionDialog(
    original:FinanceTransaction,budgets:List<Budget>,closedKeys:Set<Pair<Long,Long>>,
    save:(Double,Double,String,String,Long?,Long?,(Boolean)->Unit)->Unit,close:()->Unit
){
    val total=BigDecimal.valueOf(kotlin.math.abs(original.amount)).setScale(2,RoundingMode.HALF_UP)
    val totalCents=total.movePointRight(2).longValueExact()
    val firstCents=totalCents/2
    val secondCents=totalCents-firstCents
    fun amountInput(cents:Long)=BigDecimal.valueOf(cents,2).toPlainString().replace('.',',')
    fun calculatedRemainder(value:String):String=runCatching{
        val firstCents=BigDecimal(value.replace(',','.')).setScale(2,RoundingMode.HALF_UP).movePointRight(2).longValueExact()
        amountInput(Math.subtractExact(totalCents,firstCents))
    }.getOrDefault("")
    var firstAmount by remember(original.id){mutableStateOf(amountInput(firstCents))}
    var secondAmount by remember(original.id){mutableStateOf(amountInput(secondCents))}
    var firstTitle by remember(original.id){mutableStateOf(original.title)}
    var secondTitle by remember(original.id){mutableStateOf("${original.title.ifBlank{"Movimento"}} (parte 2)")}
    var firstBudgetId by remember(original.id){mutableStateOf(original.budgetId)}
    var secondBudgetId by remember(original.id){mutableStateOf(original.budgetId)}
    var saving by remember(original.id){mutableStateOf(false)}
    var error by remember(original.id){mutableStateOf("")}
    val splitMonth=currentMonthStart(original.date)
    val availableBudgets=budgets.filter{(budgetVisibleInMonth(it,splitMonth)&&(it.id to splitMonth) !in closedKeys)||it.id==original.budgetId}
    AlertDialog(
        onDismissRequest={if(!saving)close()},
        title={Text("Dividir movimento",color=Ink,fontWeight=FontWeight.Bold)},
        text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(9.dp)){
            Text("O total das duas partes tem de ser igual a ${money(total.toDouble())}.",color=Muted)
            OutlinedTextField(firstTitle,{firstTitle=it},label={Text("Descrição da parte 1")},singleLine=true,modifier=Modifier.fillMaxWidth())
            OutlinedTextField(firstAmount,{value->firstAmount=value;secondAmount=calculatedRemainder(value)},label={Text("Montante da parte 1 (€)")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),modifier=Modifier.fillMaxWidth())
            if(original.kind=="Despesa") SplitBudgetSelector("Orçamento da parte 1 (opcional)",availableBudgets,firstBudgetId){firstBudgetId=it}
            OutlinedTextField(secondTitle,{secondTitle=it},label={Text("Descrição da parte 2")},singleLine=true,modifier=Modifier.fillMaxWidth())
            OutlinedTextField(secondAmount,{secondAmount=it},label={Text("Montante da parte 2 (€)")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),modifier=Modifier.fillMaxWidth())
            if(original.kind=="Despesa") SplitBudgetSelector("Orçamento da parte 2 (opcional)",availableBudgets,secondBudgetId){secondBudgetId=it}
            if(error.isNotBlank()) Text(error,color=Coral,style=MaterialTheme.typography.bodySmall)
        }},
        confirmButton={TextButton(enabled=!saving&&totalCents>=2,onClick={
            fun parse(value:String)=value.replace(',','.').toBigDecimalOrNull()?.setScale(2,RoundingMode.HALF_UP)
            val first=parse(firstAmount);val second=parse(secondAmount)
            when{
                first==null||second==null||first< BigDecimal("0.01")||second<BigDecimal("0.01")->error="Indica dois montantes válidos, cada um de pelo menos 0,01 €."
                first.add(second).compareTo(total)!=0->error="A soma das partes tem de ser igual a ${money(total.toDouble())}."
                else->{error="";saving=true;save(first.toDouble(),second.toDouble(),firstTitle,secondTitle,firstBudgetId,secondBudgetId){success->saving=false;if(success)close() else error="Não foi possível dividir o movimento. Confirma os valores e os orçamentos selecionados."}}
            }
        }){Text(if(saving)"A dividir…" else "Dividir",color=Green,fontWeight=FontWeight.Bold)}},
        dismissButton={TextButton(onClick=close,enabled=!saving){Text("Cancelar",color=Muted)} }
    )
}

private data class BudgetLimitTarget(val budgetId:Long,val monthStart:Long,val currentAmount:Double)

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun AccountDialog(initial:Account?,currentBalance:Double,save:(Account)->Unit,close:()->Unit,adjust:(Account)->Unit){
    val accountId=initial?.id?:0L
    var name by remember(accountId){mutableStateOf(initial?.name.orEmpty())}
    var type by remember(accountId){mutableStateOf(initial?.type?:"Carteira")}
    var openingBalance by remember(accountId){mutableStateOf(initial?.openingBalance?.toString()?:"0")}
    var typeMenu by remember{mutableStateOf(false)}; var error by remember{mutableStateOf("")}
    val types=listOf("Carteira","Conta bancária","Cartão de crédito","Poupança")
    AlertDialog(onDismissRequest=close,title={Text(if(initial==null)"Nova conta" else "Editar conta",color=Ink,fontWeight=FontWeight.Bold)},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)){
            if(initial!=null) Text("Saldo atual: ${money(currentBalance)}",color=Green,fontWeight=FontWeight.SemiBold)
            OutlinedTextField(name,{name=it},label={Text("Nome")},singleLine=true)
            ExposedDropdownMenuBox(expanded=typeMenu,onExpandedChange={typeMenu=!typeMenu}){
                OutlinedTextField(type,{},readOnly=true,label={Text("Tipo")},modifier=Modifier.menuAnchor().fillMaxWidth(),trailingIcon={ExposedDropdownMenuDefaults.TrailingIcon(expanded=typeMenu)})
                ExposedDropdownMenu(expanded=typeMenu,onDismissRequest={typeMenu=false}){types.forEach{option->DropdownMenuItem(text={Text(option)},onClick={type=option;typeMenu=false})}}
            }
            OutlinedTextField(openingBalance,{openingBalance=it},label={Text("Saldo inicial (€)")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),supportingText={Text("Acerta o saldo de partida sem criar um movimento.")})
            initial?.let{account->OutlinedButton(onClick={adjust(account)},modifier=Modifier.fillMaxWidth()) { Text("Acertar saldo através de movimento",color=Green) }}
            if(error.isNotBlank()) Text(error,color=Coral,style=MaterialTheme.typography.bodySmall)
        }
    },confirmButton={TextButton(onClick={
        val parsed=openingBalance.replace(',','.').toDoubleOrNull()
        when{ name.isBlank()->error="Indica um nome para a conta.";parsed==null||!parsed.isFinite()->error="Indica um saldo inicial válido.";else->{save(Account(id=accountId,name=name.trim(),type=type,openingBalance=parsed,currency=initial?.currency?:"EUR"));error=""} }
    }){Text("Guardar",color=Green,fontWeight=FontWeight.Bold)}},dismissButton={TextButton(onClick=close){Text("Cancelar",color=Muted)}})
}

@Composable private fun AdjustmentDialog(account:Account,currentBalance:Double,save:(Double,Boolean,String,(Boolean)->Unit)->Unit,close:()->Unit){
    var amount by remember(account.id){mutableStateOf("")}; var decreases by remember(account.id){mutableStateOf(false)}
    var note by remember(account.id){mutableStateOf("")}; var error by remember{mutableStateOf("")}; var saving by remember{mutableStateOf(false)}
    AlertDialog(onDismissRequest={if(!saving)close()},title={Text("Acerto de saldo",color=Ink,fontWeight=FontWeight.Bold)},text={
        Column(verticalArrangement=Arrangement.spacedBy(10.dp)){
            Text(account.name,color=Muted)
            Text("Saldo atual: ${money(currentBalance)}",color=Green,fontWeight=FontWeight.SemiBold)
            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
                FilterChip(selected=!decreases,onClick={decreases=false},label={Text("Aumentar")})
                FilterChip(selected=decreases,onClick={decreases=true},label={Text("Diminuir")})
            }
            OutlinedTextField(amount,{amount=it},label={Text("Valor do acerto (€)")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal))
            OutlinedTextField(note,{note=it},label={Text("Nota (opcional)")},singleLine=true)
            if(error.isNotBlank()) Text(error,color=Coral,style=MaterialTheme.typography.bodySmall)
        }
    },confirmButton={TextButton(enabled=!saving,onClick={
        val parsed=amount.replace(',','.').toDoubleOrNull()
        if(parsed==null||!parsed.isFinite()||parsed<0.01) error="Indica um valor válido, mínimo de 0,01 €."
        else {error="";saving=true;save(parsed,decreases,note){success->saving=false;if(success)close() else error="Não foi possível guardar o movimento de acerto."}}
    }){Text(if(saving)"A guardar…" else "Guardar movimento",color=Green,fontWeight=FontWeight.Bold)}},dismissButton={TextButton(onClick=close,enabled=!saving){Text("Cancelar",color=Muted)}})
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun CsvImportDialog(
    csv:ParsedBankCsv,accounts:List<Account>,selectedAccountId:Long,importing:Boolean,
    onAccountChange:(Long)->Unit,import:()->Unit,close:()->Unit
){
    var accountMenu by remember{mutableStateOf(false)}
    val dates=csv.movements.map{it.date}
    val dateFormatter=remember{SimpleDateFormat("dd/MM/yyyy",Locale("pt","PT"))}
    val dateRange=if(dates.isEmpty())"" else "${dateFormatter.format(Date(dates.minOrNull()!!))}–${dateFormatter.format(Date(dates.maxOrNull()!!))}"
    AlertDialog(
        onDismissRequest={if(!importing)close()},
        title={Text("Importar movimentos",color=Ink,fontWeight=FontWeight.Bold)},
        text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(9.dp)){
            Text("${csv.movements.size} movimentos encontrados",color=Ink,fontWeight=FontWeight.SemiBold)
            Text("${csv.expenses} débitos · ${csv.income} créditos · $dateRange",color=Muted,style=MaterialTheme.typography.bodySmall)
            ExposedDropdownMenuBox(expanded=accountMenu,onExpandedChange={accountMenu=!accountMenu}){
                OutlinedTextField(accounts.firstOrNull{it.id==selectedAccountId}?.name?:"Selecionar conta",{},readOnly=true,label={Text("Conta de destino")},modifier=Modifier.menuAnchor().fillMaxWidth(),trailingIcon={ExposedDropdownMenuDefaults.TrailingIcon(expanded=accountMenu)})
                ExposedDropdownMenu(expanded=accountMenu,onDismissRequest={accountMenu=false}){accounts.forEach{account->DropdownMenuItem(text={Text(account.name)},onClick={onAccountChange(account.id);accountMenu=false})}}
            }
            Text("Os débitos entram como despesas e os créditos como receitas. Sem regra conhecida, as despesas ficam sem orçamento para as poderes atribuir depois.",color=Muted,style=MaterialTheme.typography.bodySmall)
            if(csv.skippedRows>0) Text("${csv.skippedRows} linhas inválidas serão ignoradas.",color=Coral,style=MaterialTheme.typography.bodySmall)
            Text("Se importares este ficheiro outra vez, os movimentos duplicados são ignorados.",color=Muted,style=MaterialTheme.typography.bodySmall)
        }},
        confirmButton={TextButton(onClick=import,enabled=!importing&&accounts.any{it.id==selectedAccountId}){Text(if(importing)"A importar…" else "Importar ${csv.movements.size}",color=Green,fontWeight=FontWeight.Bold)}},
        dismissButton={TextButton(onClick=close,enabled=!importing){Text("Cancelar",color=Muted)}}
    )
}

@Composable private fun BudgetDialog(initial:Budget?,initialLimit:Double,save:(String,Double,String)->Unit,close:()->Unit){
    val budgetId=initial?.id?:0L
    var name by remember(budgetId){mutableStateOf(initial?.name.orEmpty())}
    var type by remember(budgetId){mutableStateOf(initial?.type?:BudgetType.VARIAVEL)}
    var limit by remember(budgetId){mutableStateOf(initialLimit.toString())}
    var error by remember(budgetId){mutableStateOf("")}
    AlertDialog(
        onDismissRequest=close,
        title={Text(if(initial==null)"Novo orçamento mensal" else "Editar orçamento",color=Ink,fontWeight=FontWeight.Bold)},
        text={Column(verticalArrangement=Arrangement.spacedBy(10.dp)){
            OutlinedTextField(name,{name=it},label={Text("Nome do orçamento")},singleLine=true,modifier=Modifier.fillMaxWidth())
            if(initial==null) OutlinedTextField(limit,{limit=it},label={Text("Limite mensal (€)")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),modifier=Modifier.fillMaxWidth())
            Text("Tipo",color=Muted,style=MaterialTheme.typography.labelSmall,fontWeight=FontWeight.SemiBold)
            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){BudgetType.all.forEach{option->FilterChip(selected=type==option,onClick={type=option},label={Text(BudgetType.label(option))})}}
            Text(BudgetType.description(type),color=Muted,style=MaterialTheme.typography.bodySmall)
            if(error.isNotBlank()) Text(error,color=Coral,style=MaterialTheme.typography.bodySmall)
        }},
        confirmButton={TextButton(onClick={
            val parsed=if(initial==null)limit.replace(',','.').toDoubleOrNull() else initialLimit
            when{
                name.isBlank()->error="Indica o nome do orçamento."
                parsed==null||!parsed.isFinite()||parsed<0.01->error="Indica um limite mensal válido, mínimo de 0,01 €."
                else->{error="";save(name.trim(),parsed,type)}
            }
        }){Text("Guardar",color=Green,fontWeight=FontWeight.Bold)}},
        dismissButton={TextButton(onClick=close){Text("Cancelar",color=Muted)}}
    )
}

@Composable private fun BudgetLimitDialog(target:BudgetLimitTarget,save:(Double)->Unit,close:()->Unit){
    var amount by remember(target.budgetId,target.monthStart){mutableStateOf(target.currentAmount.toString())}
    var error by remember{mutableStateOf("")}
    AlertDialog(onDismissRequest=close,title={Text("Limite de ${monthLabel(target.monthStart)}",color=Ink,fontWeight=FontWeight.Bold)},text={
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
            Text("O valor fica guardado para este mês e mantém o histórico dos meses anteriores.",color=Muted)
            OutlinedTextField(amount,{amount=it},label={Text("Limite (€)")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal))
            if(error.isNotBlank()) Text(error,color=Coral,style=MaterialTheme.typography.bodySmall)
        }
    },confirmButton={TextButton(onClick={
        val parsed=amount.replace(',','.').toDoubleOrNull()
        if(parsed==null||!parsed.isFinite()||parsed<0.01) error="Indica um limite válido, mínimo de 0,01 €."
        else {save(parsed);error=""}
    }){Text("Guardar limite",color=Green,fontWeight=FontWeight.Bold)}},dismissButton={TextButton(onClick=close){Text("Cancelar",color=Muted)}})
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun SimpleDialog(title:String,labels:List<String>,defaults:List<String>,options:List<String>,save:(List<String>)->Unit,close:()->Unit,selectionFieldIndex:Int?=if(options.isNotEmpty())1 else null){
    val values=remember(title){mutableStateListOf<String>().also{list->labels.indices.forEach{i->list.add(defaults.getOrElse(i){""})}}}
    var expanded by remember{mutableStateOf(false)}; var error by remember{mutableStateOf("")}
    LaunchedEffect(options,selectionFieldIndex){
        val index=selectionFieldIndex
        if(index!=null&&index in values.indices&&options.isNotEmpty()&&values[index] !in options) values[index]=options.first()
    }
    AlertDialog(onDismissRequest=close,title={Text(title,color=Ink,fontWeight=FontWeight.Bold)},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(9.dp)){
            labels.forEachIndexed{i,label->
                if(i==selectionFieldIndex){
                    ExposedDropdownMenuBox(expanded=expanded,onExpandedChange={expanded=options.isNotEmpty()&&!expanded}){
                        OutlinedTextField(values[i],{},readOnly=true,label={Text(label)},modifier=Modifier.menuAnchor().fillMaxWidth(),trailingIcon={ExposedDropdownMenuDefaults.TrailingIcon(expanded=expanded)},supportingText={if(options.isEmpty())Text("A carregar opções…")})
                        ExposedDropdownMenu(expanded=expanded,onDismissRequest={expanded=false}){options.forEach{option->DropdownMenuItem(text={Text(option)},onClick={values[i]=option;expanded=false})}}
                    }
                } else OutlinedTextField(values[i],{values[i]=it},label={Text(label)},singleLine=true,keyboardOptions=if(label.contains("€"))KeyboardOptions(keyboardType=KeyboardType.Decimal)else KeyboardOptions.Default)
            }
            if(error.isNotBlank()) Text(error,color=Coral,style=MaterialTheme.typography.bodySmall)
        }
    },confirmButton={TextButton(onClick={
        val amountIndex=labels.indexOfFirst{it.contains("€")}; val parsed=if(amountIndex>=0)values[amountIndex].replace(',','.').toDoubleOrNull() else null
        when{values.any{it.isBlank()}->error="Preenche todos os campos.";selectionFieldIndex!=null&&options.isEmpty()->error="Não existem opções disponíveis.";amountIndex>=0&&(parsed==null||!parsed.isFinite()||parsed<0.01)->error="Indica um montante válido, mínimo de 0,01 €.";else->{error="";save(values.toList())}}
    }){Text("Guardar",color=Green,fontWeight=FontWeight.Bold)}},dismissButton={TextButton(onClick=close){Text("Cancelar",color=Muted)}})
}

private fun monthEndDay(monthStart:Long):Long = Calendar.getInstance().apply {
    timeInMillis=monthStart
    add(Calendar.MONTH,1)
    add(Calendar.DAY_OF_MONTH,-1)
    set(Calendar.HOUR_OF_DAY,0);set(Calendar.MINUTE,0);set(Calendar.SECOND,0);set(Calendar.MILLISECOND,0)
}.timeInMillis
private fun endOfDay(timestamp:Long):Long = Calendar.getInstance().apply{
    timeInMillis=timestamp
    set(Calendar.HOUR_OF_DAY,23);set(Calendar.MINUTE,59);set(Calendar.SECOND,59);set(Calendar.MILLISECOND,999)
}.timeInMillis
private fun localDateToPickerMillis(timestamp:Long):Long {
    val local=Calendar.getInstance().apply{timeInMillis=timestamp}
    return Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply{
        clear()
        set(local.get(Calendar.YEAR),local.get(Calendar.MONTH),local.get(Calendar.DAY_OF_MONTH),0,0,0)
        set(Calendar.MILLISECOND,0)
    }.timeInMillis
}
private fun pickerDateToLocalStart(timestamp:Long):Long {
    val utc=Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply{timeInMillis=timestamp}
    return Calendar.getInstance().apply{
        clear()
        set(utc.get(Calendar.YEAR),utc.get(Calendar.MONTH),utc.get(Calendar.DAY_OF_MONTH),0,0,0)
        set(Calendar.MILLISECOND,0)
    }.timeInMillis
}
private fun shiftMonth(monthStart:Long,offset:Int):Long = Calendar.getInstance().apply {
    timeInMillis=monthStart
    add(Calendar.MONTH,offset)
    set(Calendar.DAY_OF_MONTH,1)
    set(Calendar.HOUR_OF_DAY,0);set(Calendar.MINUTE,0);set(Calendar.SECOND,0);set(Calendar.MILLISECOND,0)
}.timeInMillis
private fun monthLabel(monthStart:Long):String = SimpleDateFormat("MMMM yyyy",Locale("pt","PT")).format(Date(monthStart)).replaceFirstChar { it.titlecase(Locale("pt","PT")) }

private fun money(value:Double):String = NumberFormat.getCurrencyInstance(Locale("pt","PT")).format(value)
