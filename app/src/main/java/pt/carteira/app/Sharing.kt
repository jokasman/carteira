package pt.carteira.app

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import androidx.core.content.FileProvider
import java.io.File
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val PT = Locale("pt", "PT")
private const val WHATSAPP_PACKAGE = "com.whatsapp"

private fun shareMoney(value: Double): String = NumberFormat.getCurrencyInstance(PT).format(value)

/** Movimento já preparado para partilha (com o nome do orçamento resolvido). */
internal data class ShareMovement(
    val date: Long,
    val title: String,
    val kind: String,
    val amount: Double,
    val budgetName: String?,
    val active: Boolean,
)

/** Linha do relatório de orçamentos, já calculada para o mês escolhido. */
internal data class BudgetReportRow(
    val name: String,
    val limit: Double,
    val spent: Double,
    val closed: Boolean,
    val archived: Boolean,
)

private fun ShareMovement.isOutflow() = kind == "Despesa" || kind == "Transferência" || (kind == "Ajuste" && amount < 0)

/**
 * Texto formatado para WhatsApp (*negrito*, _itálico_) com os movimentos filtrados.
 * Os movimentos devem vir já pela ordem apresentada no ecrã.
 */
internal fun buildMovementsShareText(
    accountName: String?,
    filterSummary: List<String>,
    sortLabel: String,
    movements: List<ShareMovement>,
    groupByDay: Boolean,
    maxItems: Int = 300,
): String {
    val dayFormat = SimpleDateFormat("EEEE, d 'de' MMMM yyyy", PT)
    val shortDate = SimpleDateFormat("dd/MM/yyyy", PT)
    val sb = StringBuilder()
    sb.append("💳 *Movimentos").append(accountName?.let { " · $it" } ?: "").append("*\n")
    val filters = filterSummary.filter { it.isNotBlank() }
    if (filters.isNotEmpty()) sb.append("_").append(filters.joinToString(" · ")).append("_\n")
    sb.append("_Ordenação: ").append(sortLabel).append("_\n")

    if (movements.isEmpty()) {
        sb.append("\nSem movimentos com estes filtros.\n")
    } else {
        val shown = movements.take(maxItems)
        var lastDay: String? = null
        shown.forEach { m ->
            val sign = if (m.isOutflow()) "−" else "+"
            val icon = when {
                !m.active -> "⚪"
                m.kind == "Transferência" -> "🔁"
                m.isOutflow() -> "🔴"
                else -> "🟢"
            }
            if (groupByDay) {
                val day = dayFormat.format(Date(m.date)).replaceFirstChar { it.titlecase(PT) }
                if (day != lastDay) {
                    sb.append("\n📅 *").append(day).append("*\n")
                    lastDay = day
                }
            } else if (lastDay == null) {
                sb.append("\n")
                lastDay = ""
            }
            sb.append(icon).append(" ")
            if (!groupByDay) sb.append(shortDate.format(Date(m.date))).append(" · ")
            sb.append(m.title.ifBlank { m.kind }.trim())
            sb.append(" — *").append(sign).append(shareMoney(kotlin.math.abs(m.amount))).append("*\n")
            val details = listOfNotNull(
                if (m.kind != "Despesa") m.kind else null,
                if (m.kind == "Despesa") m.budgetName ?: "Sem orçamento" else null,
                if (!m.active) "inativo" else null,
            )
            if (details.isNotEmpty()) sb.append("      _").append(details.joinToString(" · ")).append("_\n")
        }
        if (movements.size > shown.size) {
            sb.append("\n_… e mais ").append(movements.size - shown.size).append(" movimentos (incluídos nos totais)._\n")
        }
    }

    val active = movements.filter { it.active }
    val income = active.filter { it.kind == "Receita" }.sumOf { kotlin.math.abs(it.amount) }
    val expenses = active.filter { it.kind == "Despesa" }.sumOf { kotlin.math.abs(it.amount) }
    sb.append("\n━━━━━━━━━━━━━━\n")
    sb.append("📊 *Resumo*\n")
    if (income > 0 || expenses == 0.0) sb.append("🟢 Receitas: *").append(shareMoney(income)).append("*\n")
    if (expenses > 0 || income == 0.0) sb.append("🔴 Despesas: *").append(shareMoney(expenses)).append("*\n")
    if (income > 0 && expenses > 0) {
        val balance = income - expenses
        sb.append("⚖️ Saldo: *").append(if (balance < 0) "−" else "+").append(shareMoney(kotlin.math.abs(balance))).append("*\n")
    }
    sb.append("_").append(movements.size).append(if (movements.size == 1) " movimento" else " movimentos")
    sb.append(" · Carteira, ").append(shortDate.format(Date())).append("_")
    return sb.toString()
}

private fun launchShare(context: Context, intent: Intent, chooserTitle: String) {
    val direct = Intent(intent).setPackage(WHATSAPP_PACKAGE)
    try {
        context.startActivity(direct)
    } catch (e: ActivityNotFoundException) {
        context.startActivity(Intent.createChooser(intent, chooserTitle))
    } catch (e: SecurityException) {
        context.startActivity(Intent.createChooser(intent, chooserTitle))
    }
}

internal fun shareTextToWhatsApp(context: Context, text: String) {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
    }
    launchShare(context, intent, "Partilhar movimentos")
}

internal fun sharePdfToWhatsApp(context: Context, file: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "application/pdf"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, file.nameWithoutExtension)
        clipData = ClipData.newRawUri(file.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    launchShare(context, intent, "Partilhar relatório")
}

private fun budgetStatus(row: BudgetReportRow): String = when {
    row.archived -> "Arquivado"
    row.spent > row.limit && row.limit >= 0 -> "Ultrapassado"
    row.closed -> "Fechado"
    row.limit > 0 && row.spent / row.limit >= 0.8 -> "Atenção"
    else -> "No limite"
}

/**
 * Gera um PDF A4 com o estado atual dos orçamentos indicados (já filtrados e ordenados).
 * Corre fora da thread principal.
 */
internal fun buildBudgetsReportPdf(
    context: Context,
    accountName: String?,
    monthLabel: String,
    filterSummary: String,
    sortLabel: String,
    rows: List<BudgetReportRow>,
): File {
    val pageW = 595
    val pageH = 842
    val margin = 40f
    val right = pageW - margin
    val rowH = 36f
    val footerY = pageH - 28f
    val bottomLimit = footerY - 18f

    val ink = Color.rgb(0x18, 0x35, 0x2D)
    val green = Color.rgb(0x3D, 0x8A, 0x68)
    val mint = Color.rgb(0xE9, 0xF3, 0xEC)
    val muted = Color.rgb(0x78, 0x82, 0x7D)
    val coral = Color.rgb(0xC4, 0x5E, 0x50)
    val amber = Color.rgb(0xC9, 0x8A, 0x1E)

    fun paint(size: Float, color: Int, bold: Boolean = false, align: Paint.Align = Paint.Align.LEFT) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size
        this.color = color
        typeface = Typeface.create(Typeface.SANS_SERIF, if (bold) Typeface.BOLD else Typeface.NORMAL)
        textAlign = align
    }
    val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    fun ellipsize(text: String, p: Paint, maxWidth: Float): String {
        if (p.measureText(text) <= maxWidth) return text
        var end = p.breakText(text, true, maxWidth - p.measureText("…"), null)
        if (end < 1) end = 1
        return text.substring(0, end).trimEnd() + "…"
    }

    // Colunas
    val colName = margin
    val colNameEnd = 205f
    val colLimit = 280f
    val colSpent = 350f
    val colRemaining = 425f
    val colPct = 462f
    val colStatus = 474f

    val totalLimit = rows.filter { !it.archived }.sumOf { it.limit }
    val totalSpent = rows.filter { !it.archived }.sumOf { it.spent }
    val totalRemaining = totalLimit - totalSpent

    val firstTableTop = 268f
    val otherTableTop = margin + 46f
    val firstCapacity = ((bottomLimit - (firstTableTop + 24f)) / rowH).toInt().coerceAtLeast(1)
    val otherCapacity = ((bottomLimit - (otherTableTop + 24f)) / rowH).toInt().coerceAtLeast(1)
    val pages = if (rows.size <= firstCapacity) 1 else 1 + (rows.size - firstCapacity + otherCapacity - 1) / otherCapacity
    val generated = SimpleDateFormat("dd/MM/yyyy 'às' HH:mm", PT).format(Date())

    val doc = PdfDocument()
    var index = 0
    try {
        for (pageNumber in 1..pages) {
            val page = doc.startPage(PdfDocument.PageInfo.Builder(pageW, pageH, pageNumber).create())
            val c = page.canvas
            var y: Float
            if (pageNumber == 1) {
                c.drawText("CARTEIRA" + (accountName?.let { " · ${it.uppercase(PT)}" } ?: ""), margin, margin + 10f, paint(9f, green, true))
                c.drawText("Relatório de orçamentos", margin, margin + 36f, paint(22f, ink, true))
                c.drawText(monthLabel, margin, margin + 56f, paint(12f, muted))

                // Cartão de totais
                val cardTop = margin + 72f
                val card = RectF(margin, cardTop, right, cardTop + 86f)
                fill.color = ink
                c.drawRoundRect(card, 14f, 14f, fill)
                val third = (right - margin) / 3f
                listOf(
                    Triple("TOTAL ORÇAMENTADO", totalLimit, Color.WHITE),
                    Triple("JÁ GASTO", totalSpent, Color.rgb(0xFF, 0xC9, 0xBE)),
                    Triple(if (totalRemaining < 0) "ACIMA DO LIMITE" else "AINDA DISPONÍVEL", kotlin.math.abs(totalRemaining), if (totalRemaining < 0) Color.rgb(0xFF, 0xC9, 0xBE) else Color.rgb(0xB5, 0xE7, 0xC7)),
                ).forEachIndexed { i, (label, value, color) ->
                    val x = margin + 18f + i * third
                    c.drawText(label, x, cardTop + 30f, paint(8.5f, Color.argb(190, 255, 255, 255), true))
                    c.drawText(shareMoney(value), x, cardTop + 56f, paint(16f, color, true))
                }
                val pct = if (totalLimit > 0) (totalSpent / totalLimit * 100).toInt() else 0
                c.drawText("$pct% do total utilizado", margin + 18f, cardTop + 75f, paint(8.5f, Color.argb(190, 255, 255, 255)))

                val infoY = cardTop + 108f
                c.drawText(ellipsize("Filtros: $filterSummary · Ordenação: $sortLabel", paint(9f, muted), right - margin), margin, infoY, paint(9f, muted))
                c.drawText("${rows.size} ${if (rows.size == 1) "orçamento" else "orçamentos"} · totais excluem arquivados", margin, infoY + 14f, paint(9f, muted))
                y = firstTableTop
            } else {
                c.drawText("Relatório de orçamentos · $monthLabel (continuação)", margin, margin + 20f, paint(11f, ink, true))
                y = otherTableTop
            }

            // Cabeçalho da tabela
            fill.color = mint
            c.drawRoundRect(RectF(margin, y, right, y + 22f), 6f, 6f, fill)
            val head = paint(8.5f, green, true)
            val headR = paint(8.5f, green, true, Paint.Align.RIGHT)
            c.drawText("ORÇAMENTO", colName + 6f, y + 14.5f, head)
            c.drawText("LIMITE", colLimit, y + 14.5f, headR)
            c.drawText("GASTO", colSpent, y + 14.5f, headR)
            c.drawText("RESTANTE", colRemaining, y + 14.5f, headR)
            c.drawText("%", colPct, y + 14.5f, headR)
            c.drawText("ESTADO", colStatus, y + 14.5f, head)
            y += 24f

            if (rows.isEmpty() && pageNumber == 1) {
                c.drawText("Não há orçamentos com os filtros atuais.", margin + 6f, y + 22f, paint(10f, muted))
            }

            val capacity = if (pageNumber == 1) firstCapacity else otherCapacity
            var drawn = 0
            while (index < rows.size && drawn < capacity) {
                val r = rows[index]
                val dim = r.closed || r.archived
                val ratio = if (r.limit > 0) r.spent / r.limit else if (r.spent > 0) Double.POSITIVE_INFINITY else 0.0
                val over = r.spent > r.limit
                val status = budgetStatus(r)
                val statusColor = when (status) {
                    "Ultrapassado" -> coral
                    "Atenção" -> amber
                    "No limite" -> green
                    else -> muted
                }
                val textColor = if (dim) muted else ink
                val base = y + 15f
                val nameP = paint(10f, textColor, true)
                c.drawText(ellipsize(r.name, nameP, colNameEnd - colName - 6f), colName + 6f, base, nameP)
                val numP = paint(9.5f, textColor, false, Paint.Align.RIGHT)
                c.drawText(shareMoney(r.limit), colLimit, base, numP)
                c.drawText(shareMoney(r.spent), colSpent, base, paint(9.5f, if (over && !dim) coral else textColor, false, Paint.Align.RIGHT))
                c.drawText(shareMoney(r.limit - r.spent), colRemaining, base, paint(9.5f, if (over && !dim) coral else textColor, true, Paint.Align.RIGHT))
                c.drawText(if (ratio.isInfinite()) "—" else "${(ratio * 100).toInt()}%", colPct, base, paint(9.5f, textColor, false, Paint.Align.RIGHT))
                c.drawText(status, colStatus, base, paint(9f, statusColor, true))

                // Barra de progresso
                val barTop = y + 22f
                val barRect = RectF(colName + 6f, barTop, colPct, barTop + 4f)
                fill.color = mint
                c.drawRoundRect(barRect, 2f, 2f, fill)
                val progress = if (ratio.isInfinite()) 1f else ratio.toFloat().coerceIn(0f, 1f)
                if (progress > 0f) {
                    fill.color = if (dim) muted else if (over) coral else if (status == "Atenção") amber else green
                    c.drawRoundRect(RectF(barRect.left, barTop, barRect.left + (barRect.width() * progress), barTop + 4f), 2f, 2f, fill)
                }
                // Separador
                fill.color = Color.rgb(0xEC, 0xEE, 0xEB)
                c.drawRect(margin, y + rowH - 1f, right, y + rowH - 0.5f, fill)
                y += rowH
                index++
                drawn++
            }

            c.drawText("Gerado pela Carteira em $generated", margin, footerY, paint(8f, muted))
            c.drawText("Página $pageNumber de $pages", right, footerY, paint(8f, muted, false, Paint.Align.RIGHT))
            doc.finishPage(page)
        }

        val dir = File(context.cacheDir, "reports").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val safeMonth = java.text.Normalizer.normalize(monthLabel, java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}"), "").replace(Regex("[^A-Za-z0-9]+"), "-").trim('-')
        val file = File(dir, "Orcamentos-$safeMonth.pdf")
        file.outputStream().use { doc.writeTo(it) }
        return file
    } finally {
        doc.close()
    }
}
