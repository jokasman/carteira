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
 * Gera um PDF com o estado atual dos orçamentos indicados (já filtrados e ordenados).
 * As páginas têm proporção de ecrã de telemóvel (360×640 pt) e cada orçamento é um cartão
 * com letra grande, para ler sem zoom no WhatsApp. Corre fora da thread principal.
 */
internal fun buildBudgetsReportPdf(
    context: Context,
    accountName: String?,
    monthLabel: String,
    filterSummary: String,
    sortLabel: String,
    rows: List<BudgetReportRow>,
): File {
    val pageW = 360
    val pageH = 640
    val margin = 18f
    val right = pageW - margin
    val contentW = right - margin
    val cardH = 84f
    val cardGap = 8f
    val footerY = pageH - 14f
    val bottomLimit = pageH - 30f

    val ink = Color.rgb(0x18, 0x35, 0x2D)
    val green = Color.rgb(0x3D, 0x8A, 0x68)
    val mint = Color.rgb(0xE9, 0xF3, 0xEC)
    val paper = Color.rgb(0xF7, 0xF8, 0xF5)
    val muted = Color.rgb(0x78, 0x82, 0x7D)
    val coral = Color.rgb(0xC4, 0x5E, 0x50)
    val amber = Color.rgb(0xC9, 0x8A, 0x1E)
    val dimCard = Color.rgb(0xEE, 0xF0, 0xED)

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

    val totalLimit = rows.filter { !it.archived }.sumOf { it.limit }
    val totalSpent = rows.filter { !it.archived }.sumOf { it.spent }
    val totalRemaining = totalLimit - totalSpent

    val firstListTop = 300f
    val otherListTop = margin + 34f
    fun capacity(top: Float) = (((bottomLimit - top) + cardGap) / (cardH + cardGap)).toInt().coerceAtLeast(1)
    val firstCapacity = capacity(firstListTop)
    val otherCapacity = capacity(otherListTop)
    val pages = if (rows.size <= firstCapacity) 1 else 1 + (rows.size - firstCapacity + otherCapacity - 1) / otherCapacity
    val generated = SimpleDateFormat("dd/MM/yyyy 'às' HH:mm", PT).format(Date())

    val doc = PdfDocument()
    var index = 0
    try {
        for (pageNumber in 1..pages) {
            val page = doc.startPage(PdfDocument.PageInfo.Builder(pageW, pageH, pageNumber).create())
            val c = page.canvas
            fill.color = paper
            c.drawRect(0f, 0f, pageW.toFloat(), pageH.toFloat(), fill)
            var y: Float
            if (pageNumber == 1) {
                c.drawText(ellipsize("CARTEIRA" + (accountName?.let { " · ${it.uppercase(PT)}" } ?: ""), paint(10f, green, true), contentW), margin, margin + 12f, paint(10f, green, true))
                c.drawText("Orçamentos", margin, margin + 40f, paint(24f, ink, true))
                c.drawText(ellipsize(monthLabel, paint(13f, muted), contentW), margin, margin + 60f, paint(13f, muted))

                // Cartão de totais
                val cardTop = margin + 74f
                fill.color = ink
                c.drawRoundRect(RectF(margin, cardTop, right, cardTop + 150f), 16f, 16f, fill)
                val label = paint(10f, Color.argb(190, 255, 255, 255), true)
                val inner = margin + 16f
                c.drawText("TOTAL ORÇAMENTADO", inner, cardTop + 24f, label)
                c.drawText(shareMoney(totalLimit), inner, cardTop + 52f, paint(24f, Color.WHITE, true))
                val half = margin + contentW / 2f + 4f
                c.drawText("JÁ GASTO", inner, cardTop + 80f, label)
                c.drawText(shareMoney(totalSpent), inner, cardTop + 102f, paint(17f, Color.rgb(0xFF, 0xC9, 0xBE), true))
                c.drawText(if (totalRemaining < 0) "ACIMA DO LIMITE" else "DISPONÍVEL", half, cardTop + 80f, label)
                c.drawText(shareMoney(kotlin.math.abs(totalRemaining)), half, cardTop + 102f, paint(17f, if (totalRemaining < 0) Color.rgb(0xFF, 0xC9, 0xBE) else Color.rgb(0xB5, 0xE7, 0xC7), true))
                val ratio = if (totalLimit > 0) (totalSpent / totalLimit).toFloat() else 0f
                val barL = inner
                val barR = right - 16f
                fill.color = Color.argb(40, 255, 255, 255)
                c.drawRoundRect(RectF(barL, cardTop + 116f, barR, cardTop + 123f), 4f, 4f, fill)
                fill.color = if (ratio > 1f) Color.rgb(0xFF, 0xC9, 0xBE) else Color.rgb(0xB5, 0xE7, 0xC7)
                if (ratio > 0f) c.drawRoundRect(RectF(barL, cardTop + 116f, barL + (barR - barL) * ratio.coerceIn(0f, 1f), cardTop + 123f), 4f, 4f, fill)
                c.drawText("${(ratio * 100).toInt()}% do total utilizado", inner, cardTop + 140f, paint(10f, Color.argb(190, 255, 255, 255)))

                val info = paint(10.5f, muted)
                c.drawText(ellipsize("${rows.size} ${if (rows.size == 1) "orçamento" else "orçamentos"} · ordenação: $sortLabel", info, contentW), margin, cardTop + 172f, info)
                c.drawText(ellipsize("Filtros: $filterSummary", info, contentW), margin, cardTop + 188f, info)
                y = firstListTop
            } else {
                c.drawText(ellipsize("Orçamentos · $monthLabel", paint(12f, ink, true), contentW), margin, margin + 14f, paint(12f, ink, true))
                y = otherListTop
            }

            if (rows.isEmpty() && pageNumber == 1) {
                c.drawText("Não há orçamentos com os filtros atuais.", margin, y + 20f, paint(13f, muted))
            }

            val cap = if (pageNumber == 1) firstCapacity else otherCapacity
            var drawn = 0
            while (index < rows.size && drawn < cap) {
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
                val pad = 14f
                val l = margin + pad
                val rr = right - pad

                fill.color = if (dim) dimCard else Color.WHITE
                c.drawRoundRect(RectF(margin, y, right, y + cardH), 14f, 14f, fill)
                if (over && !dim) {
                    fill.color = coral
                    c.drawRoundRect(RectF(margin, y, margin + 4f, y + cardH), 2f, 2f, fill)
                }

                // Linha 1: nome + estado
                val chipP = paint(10f, statusColor, true)
                val chipW = chipP.measureText(status) + 14f
                val chip = RectF(rr - chipW, y + 9f, rr, y + 27f)
                fill.color = Color.argb(30, Color.red(statusColor), Color.green(statusColor), Color.blue(statusColor))
                c.drawRoundRect(chip, 9f, 9f, fill)
                c.drawText(status, chip.left + 7f, y + 22f, chipP)
                val nameP = paint(15f, textColor, true)
                c.drawText(ellipsize(r.name, nameP, chip.left - l - 8f), l, y + 23f, nameP)

                // Linha 2: gasto de limite + percentagem
                val pctText = if (ratio.isInfinite()) "—" else "${(ratio * 100).toInt()}%"
                c.drawText("${shareMoney(r.spent)} de ${shareMoney(r.limit)}", l, y + 46f, paint(13f, if (over && !dim) coral else textColor))
                c.drawText(pctText, rr, y + 46f, paint(15f, if (over && !dim) coral else textColor, true, Paint.Align.RIGHT))

                // Barra
                val barTop = y + 54f
                fill.color = mint
                c.drawRoundRect(RectF(l, barTop, rr, barTop + 7f), 4f, 4f, fill)
                val progress = if (ratio.isInfinite()) 1f else ratio.toFloat().coerceIn(0f, 1f)
                if (progress > 0f) {
                    fill.color = if (dim) muted else if (over) coral else if (status == "Atenção") amber else green
                    c.drawRoundRect(RectF(l, barTop, l + (rr - l) * progress, barTop + 7f), 4f, 4f, fill)
                }

                // Linha 3: restante
                val remainingText = if (over) "Ultrapassado em ${shareMoney(r.spent - r.limit)}" else "Restam ${shareMoney(r.limit - r.spent)}"
                c.drawText(remainingText, l, y + 76f, paint(12f, if (over && !dim) coral else if (dim) muted else green, true))

                y += cardH + cardGap
                index++
                drawn++
            }

            c.drawText("Carteira · $generated", margin, footerY, paint(9f, muted))
            c.drawText("$pageNumber/$pages", right, footerY, paint(9f, muted, false, Paint.Align.RIGHT))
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
