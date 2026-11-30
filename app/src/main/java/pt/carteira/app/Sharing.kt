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

private enum class BudgetGroup(val title: String) {
    OVER("Ultrapassados"),
    WARNING("Em atenção (≥ 80%)"),
    OK("No limite"),
    CLOSED("Fechados"),
    ARCHIVED("Arquivados"),
}

private fun budgetGroup(row: BudgetReportRow): BudgetGroup = when {
    row.archived -> BudgetGroup.ARCHIVED
    row.spent > row.limit && row.limit >= 0 -> BudgetGroup.OVER
    row.closed -> BudgetGroup.CLOSED
    row.limit > 0 && row.spent / row.limit >= 0.8 -> BudgetGroup.WARNING
    else -> BudgetGroup.OK
}

/**
 * Gera um PDF com o estado atual dos orçamentos indicados (já filtrados e ordenados),
 * agrupados por estado (ultrapassados, em atenção, no limite, fechados, arquivados).
 * Dentro de cada grupo mantém-se a ordenação escolhida no menu.
 * Páginas estreitas (420×747 pt) para ler no telemóvel. Corre fora da thread principal.
 */
internal fun buildBudgetsReportPdf(
    context: Context,
    accountName: String?,
    monthLabel: String,
    filterSummary: String,
    sortLabel: String,
    rows: List<BudgetReportRow>,
): File {
    val pageW = 420
    val pageH = 747
    val margin = 14f
    val right = pageW - margin
    val contentW = right - margin
    val bottomLimit = pageH - 28f
    val footerY = pageH - 12f
    val rowH = 26f
    val groupHeaderH = 20f
    val cardPad = 3f
    val groupGap = 10f
    val firstTop = 134f
    val otherTop = margin + 26f

    val ink = Color.rgb(0x18, 0x35, 0x2D)
    val green = Color.rgb(0x3D, 0x8A, 0x68)
    val mint = Color.rgb(0xE9, 0xF3, 0xEC)
    val paper = Color.rgb(0xF7, 0xF8, 0xF5)
    val muted = Color.rgb(0x78, 0x82, 0x7D)
    val coral = Color.rgb(0xC4, 0x5E, 0x50)
    val amber = Color.rgb(0xC9, 0x8A, 0x1E)
    val line = Color.rgb(0xEE, 0xF0, 0xED)
    fun groupColor(g: BudgetGroup) = when (g) {
        BudgetGroup.OVER -> coral
        BudgetGroup.WARNING -> amber
        BudgetGroup.OK -> green
        else -> muted
    }

    fun paint(size: Float, color: Int, bold: Boolean = false, align: Paint.Align = Paint.Align.LEFT) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size
        this.color = color
        typeface = Typeface.create(Typeface.SANS_SERIF, if (bold) Typeface.BOLD else Typeface.NORMAL)
        textAlign = align
    }
    val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    fun ellipsize(text: String, p: Paint, maxWidth: Float): String {
        if (maxWidth <= 0f) return ""
        if (p.measureText(text) <= maxWidth) return text
        var end = p.breakText(text, true, maxWidth - p.measureText("…"), null)
        if (end < 1) end = 1
        return text.substring(0, end).trimEnd() + "…"
    }

    // Disposição: blocos de grupo por página (um grupo pode continuar na página seguinte).
    data class Block(val group: BudgetGroup, val total: Int, val items: List<BudgetReportRow>, val continued: Boolean, val top: Float)
    val groups = BudgetGroup.values().map { g -> g to rows.filter { budgetGroup(it) == g } }.filter { it.second.isNotEmpty() }
    val pages = mutableListOf(mutableListOf<Block>())
    var y = firstTop
    for ((g, items) in groups) {
        var remaining = items
        var continued = false
        while (remaining.isNotEmpty()) {
            val fit = ((bottomLimit - y - groupHeaderH - 2 * cardPad) / rowH).toInt()
            if (fit < 1) {
                pages += mutableListOf<Block>()
                y = otherTop
                continue
            }
            val chunk = remaining.take(fit)
            pages.last() += Block(g, items.size, chunk, continued, y)
            y += groupHeaderH + 2 * cardPad + chunk.size * rowH + groupGap
            remaining = remaining.drop(chunk.size)
            continued = true
            if (remaining.isNotEmpty()) {
                pages += mutableListOf<Block>()
                y = otherTop
            }
        }
    }

    val totalLimit = rows.filter { !it.archived }.sumOf { it.limit }
    val totalSpent = rows.filter { !it.archived }.sumOf { it.spent }
    val totalRemaining = totalLimit - totalSpent
    val generated = SimpleDateFormat("dd/MM/yyyy 'às' HH:mm", PT).format(Date())

    val doc = PdfDocument()
    try {
        pages.forEachIndexed { pageIndex, blocks ->
            val pageNumber = pageIndex + 1
            val page = doc.startPage(PdfDocument.PageInfo.Builder(pageW, pageH, pageNumber).create())
            val c = page.canvas
            fill.color = paper
            c.drawRect(0f, 0f, pageW.toFloat(), pageH.toFloat(), fill)

            if (pageNumber == 1) {
                val tag = paint(8f, green, true)
                c.drawText(ellipsize("CARTEIRA" + (accountName?.let { " · ${it.uppercase(PT)}" } ?: ""), tag, contentW), margin, margin + 10f, tag)
                val monthP = paint(10.5f, muted, false, Paint.Align.RIGHT)
                c.drawText(monthLabel, right, margin + 32f, monthP)
                val titleP = paint(18f, ink, true)
                c.drawText(ellipsize("Relatório de orçamentos", titleP, contentW - monthP.measureText(monthLabel) - 10f), margin, margin + 32f, titleP)

                // Cartão de totais
                val cardTop = margin + 44f
                fill.color = ink
                c.drawRoundRect(RectF(margin, cardTop, right, cardTop + 48f), 12f, 12f, fill)
                val label = paint(7.5f, Color.argb(190, 255, 255, 255), true)
                val third = contentW / 3f
                listOf(
                    Triple("ORÇAMENTADO", totalLimit, Color.WHITE),
                    Triple("GASTO", totalSpent, Color.rgb(0xFF, 0xC9, 0xBE)),
                    Triple(if (totalRemaining < 0) "ACIMA DO LIMITE" else "DISPONÍVEL", kotlin.math.abs(totalRemaining), if (totalRemaining < 0) Color.rgb(0xFF, 0xC9, 0xBE) else Color.rgb(0xB5, 0xE7, 0xC7)),
                ).forEachIndexed { i, (text, value, color) ->
                    val x = margin + 12f + i * third
                    c.drawText(text, x, cardTop + 19f, label)
                    c.drawText(shareMoney(value), x, cardTop + 36f, paint(13f, color, true))
                }
                val pct = if (totalLimit > 0) (totalSpent / totalLimit * 100).toInt() else 0
                val info = paint(8.5f, muted)
                c.drawText(ellipsize("${rows.size} ${if (rows.size == 1) "orçamento" else "orçamentos"} · $pct% utilizado · Ordenação: $sortLabel · Filtros: $filterSummary", info, contentW), margin, cardTop + 66f, info)
                if (rows.isEmpty()) c.drawText("Não há orçamentos com os filtros atuais.", margin, firstTop + 16f, paint(11f, muted))
            } else {
                val p = paint(10f, ink, true)
                c.drawText(ellipsize("Relatório de orçamentos · $monthLabel", p, contentW), margin, margin + 10f, p)
            }

            blocks.forEach { b ->
                val color = groupColor(b.group)
                val headP = paint(9f, color, true)
                c.drawText(b.group.title.uppercase(PT) + if (b.continued) " (CONT.)" else "", margin, b.top + 12f, headP)
                c.drawText(b.total.toString(), right, b.top + 12f, paint(9f, color, true, Paint.Align.RIGHT))

                val cardTop = b.top + groupHeaderH
                val cardBottom = cardTop + 2 * cardPad + b.items.size * rowH
                fill.color = color
                c.drawRoundRect(RectF(margin, cardTop, right, cardBottom), 10f, 10f, fill)
                fill.color = Color.WHITE
                c.drawRoundRect(RectF(margin + 4f, cardTop, right, cardBottom), 9f, 9f, fill)
                c.drawRect(margin + 4f, cardTop, margin + 12f, cardBottom, fill)

                val l = margin + 14f
                val pctRight = right - 10f
                val barR = pctRight - 40f
                val barL = barR - 46f
                val amountsRight = barL - 8f
                b.items.forEachIndexed { i, r ->
                    val rowTop = cardTop + cardPad + i * rowH
                    val base = rowTop + 17f
                    val ratio = if (r.limit > 0) r.spent / r.limit else if (r.spent > 0) Double.POSITIVE_INFINITY else 0.0
                    val amountsP = paint(9.5f, muted, false, Paint.Align.RIGHT)
                    val amounts = "${shareMoney(r.spent)} / ${shareMoney(r.limit)}"
                    c.drawText(amounts, amountsRight, base, amountsP)
                    val nameP = paint(11.5f, ink, true)
                    c.drawText(ellipsize(r.name, nameP, amountsRight - amountsP.measureText(amounts) - 10f - l), l, base, nameP)

                    val barTop = rowTop + 11f
                    fill.color = mint
                    c.drawRoundRect(RectF(barL, barTop, barR, barTop + 5f), 3f, 3f, fill)
                    val progress = if (ratio.isInfinite()) 1f else ratio.toFloat().coerceIn(0f, 1f)
                    if (progress > 0f) {
                        fill.color = color
                        c.drawRoundRect(RectF(barL, barTop, barL + (barR - barL) * progress, barTop + 5f), 3f, 3f, fill)
                    }
                    c.drawText(if (ratio.isInfinite()) "—" else "${(ratio * 100).toInt()}%", pctRight, base, paint(10.5f, color, true, Paint.Align.RIGHT))

                    if (i < b.items.size - 1) {
                        fill.color = line
                        c.drawRect(l, rowTop + rowH - 0.5f, pctRight, rowTop + rowH + 0.5f, fill)
                    }
                }
            }

            c.drawText("Gerado pela Carteira em $generated", margin, footerY, paint(8f, muted))
            c.drawText("$pageNumber/${pages.size}", right, footerY, paint(8f, muted, false, Paint.Align.RIGHT))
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
