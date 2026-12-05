package pt.carteira.app

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Calendar
import java.util.Locale

// Cálculos de saldos e orçamentos (sem interface), usados pelos ecrãs em MainActivity.kt e testados em
// app/src/test. Os valores somam-se em BigDecimal e arredondam-se ao cêntimo.

internal fun currentMonthStart(timestamp:Long=System.currentTimeMillis()):Long = Calendar.getInstance().apply {
    timeInMillis=timestamp
    set(Calendar.DAY_OF_MONTH,1)
    set(Calendar.HOUR_OF_DAY,0);set(Calendar.MINUTE,0);set(Calendar.SECOND,0);set(Calendar.MILLISECOND,0)
}.timeInMillis

internal fun movementSearchKey(value:String)=
    java.text.Normalizer.normalize(value,java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"),"").lowercase(Locale("pt","PT")).trim()

internal fun keywordBudgetFor(title:String,keywords:List<BudgetKeyword>,allowed:(Long)->Boolean):Long? {
    val key=normalizeMovementKey(title)
    if(key.isBlank())return null
    return keywords.mapNotNull{k->
        val nk=normalizeMovementKey(k.keyword)
        if(nk.isNotBlank()&&key.contains(nk)&&allowed(k.budgetId)) k to nk.length else null
    }.maxByOrNull{it.second}?.first?.budgetId
}

internal fun budgetVisibleInMonth(budget:Budget,monthStart:Long):Boolean = budget.archivedFromMonth?.let{monthStart<it}?:true

internal fun budgetTransactions(budget:Budget,tx:List<FinanceTransaction>,monthStart:Long):List<FinanceTransaction> = tx.filter { t ->
    t.kind=="Despesa" && currentMonthStart(t.date)==monthStart && t.budgetId==budget.id
}
internal fun budgetSpent(budget:Budget,tx:List<FinanceTransaction>,monthStart:Long):Double = moneySum(budgetTransactions(budget,tx,monthStart).filter{it.active}.map{it.amount})
internal fun budgetLimitFor(budget:Budget,periods:List<BudgetPeriod>,monthStart:Long):Double = periods
    .filter{it.budgetId==budget.id&&it.monthStart<=monthStart}
    .maxByOrNull{it.monthStart}?.limitAmount?:budget.limitAmount

internal fun accountBalance(a:Account,tx:List<FinanceTransaction>):Double {
    val amounts = mutableListOf(a.openingBalance)
    tx.filter{it.active}.forEach { t -> when { t.kind=="Ajuste" && t.accountId==a.id -> amounts.add(t.amount); t.kind=="Receita" && t.accountId==a.id -> amounts.add(t.amount); t.kind=="Despesa" && t.accountId==a.id -> amounts.add(-t.amount); t.kind=="Transferência" && t.accountId==a.id -> amounts.add(-t.amount); t.kind=="Transferência" && t.toAccountId==a.id -> amounts.add(t.amount); else -> Unit } }
    return moneySum(amounts)
}
internal fun moneySum(values:Iterable<Double>):Double = values.filter{it.isFinite()}.fold(BigDecimal.ZERO){sum,value->sum.add(BigDecimal.valueOf(value))}.setScale(2,RoundingMode.HALF_UP).toDouble()
