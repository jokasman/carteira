package pt.carteira.app

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Relatório PDF para comparar os orçamentos de dois meses, no formato espelhado:
// mês anterior à esquerda, nome ao centro, mês comparado à direita.
//  - LIMITS ("Início do mês"): à direita o limite do novo mês e se cobre o gasto do mês anterior.
//  - FULL ("Completo"): à direita o gasto / limite do segundo mês, com barra.
// Em ambos, os orçamentos são agrupados pela comparação dos limites.

internal enum class CompareMode { LIMITS, FULL }

internal data class CompareRow(val name: String, val limitA: Double, val spentA: Double, val limitB: Double, val spentB: Double)

private val PT_CMP = Locale("pt", "PT")

private enum class CompareGroup(val title: String) { BELOW("Limite abaixo do gasto de %s"), CHANGED("Limite alterado"), SAME("Igual ao mês anterior") }

private fun cents(v: Double) = BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).movePointRight(2).toLong()

private fun compareGroup(r: CompareRow) = when {
    cents(r.limitB) < cents(r.spentA) -> CompareGroup.BELOW
    cents(r.limitB) != cents(r.limitA) -> CompareGroup.CHANGED
    else -> CompareGroup.SAME
}

private fun money(v: Double): String = NumberFormat.getCurrencyInstance(PT_CMP).format(v)

/** Valor curto: "150 €" quando não tem cêntimos, "455,20 €" quando tem. */
private fun shortMoney(v: Double): String {
    val c = cents(v)
    return if (c % 100 == 0L) "${c / 100} €" else money(v)
}

private fun signed(v: Double): String = (if (v > 0) "+" else if (v < 0) "−" else "") + shortMoney(kotlin.math.abs(v))

internal fun buildBudgetsComparePdf(
    context: Context,
    accountName: String?,
    labelA: String,
    labelB: String,
    shortA: String,
    shortB: String,
    mode: CompareMode,
    rows: List<CompareRow>,
): File {
    val pageW = 420; val pageH = 747
    val margin = 14f; val right = pageW - margin; val contentW = right - margin
    val bottomLimit = pageH - 28f; val footerY = pageH - 12f
    val rowH = 34f; val groupHeaderH = 20f; val cardPad = 3f; val groupGap = 8f
    val firstTop = 150f; val otherTop = margin + 26f

    val ink = Color.rgb(0x18, 0x35, 0x2D); val green = Color.rgb(0x3D, 0x8A, 0x68); val mint = Color.rgb(0xE9, 0xF3, 0xEC)
    val paper = Color.rgb(0xF7, 0xF8, 0xF5); val muted = Color.rgb(0x78, 0x82, 0x7D); val coral = Color.rgb(0xC4, 0x5E, 0x50)
    val amber = Color.rgb(0xC9, 0x8A, 0x1E); val blue = Color.rgb(0x3B, 0x6F, 0xB6); val line = Color.rgb(0xEE, 0xF0, 0xED)
    val lightGreen = Color.rgb(0xB5, 0xE7, 0xC7); val lightCoral = Color.rgb(0xFF, 0xC9, 0xBE)
    fun groupColor(g: CompareGroup) = when (g) { CompareGroup.BELOW -> coral; CompareGroup.CHANGED -> blue; CompareGroup.SAME -> green }
    fun usageColor(spent: Double, limit: Double) = when {
        cents(spent) > cents(limit) -> coral
        limit > 0 && spent / limit >= 0.8 -> amber
        else -> green
    }
    fun pctText(spent: Double, limit: Double) = if (limit > 0) "${(spent / limit * 100).toInt()}%" else if (spent > 0) "—" else "0%"

    fun paint(size: Float, color: Int, bold: Boolean = false, align: Paint.Align = Paint.Align.LEFT) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size; this.color = color; textAlign = align
        typeface = Typeface.create(Typeface.SANS_SERIF, if (bold) Typeface.BOLD else Typeface.NORMAL)
    }
    val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    fun ellipsize(text: String, p: Paint, maxWidth: Float): String {
        if (maxWidth <= 0f) return ""
        if (p.measureText(text) <= maxWidth) return text
        var end = p.breakText(text, true, maxWidth - p.measureText("…"), null)
        if (end < 1) end = 1
        return text.substring(0, end).trimEnd() + "…"
    }

    // Disposição por páginas (um grupo pode continuar na página seguinte).
    data class Block(val group: CompareGroup, val total: Int, val items: List<CompareRow>, val continued: Boolean, val top: Float)
    val groups = CompareGroup.values().map { g -> g to rows.filter { compareGroup(it) == g }.sortedByDescending { it.spentA } }.filter { it.second.isNotEmpty() }
    val pages = mutableListOf(mutableListOf<Block>())
    var y = firstTop
    for ((g, items) in groups) {
        var remaining = items; var continued = false
        while (remaining.isNotEmpty()) {
            val fit = ((bottomLimit - y - groupHeaderH - 2 * cardPad) / rowH).toInt()
            if (fit < 1) { pages += mutableListOf<Block>(); y = otherTop; continue }
            val chunk = remaining.take(fit)
            pages.last() += Block(g, items.size, chunk, continued, y)
            y += groupHeaderH + 2 * cardPad + chunk.size * rowH + groupGap
            remaining = remaining.drop(chunk.size); continued = true
            if (remaining.isNotEmpty()) { pages += mutableListOf<Block>(); y = otherTop }
        }
    }

    val limA = rows.sumOf { it.limitA }; val spA = rows.sumOf { it.spentA }
    val limB = rows.sumOf { it.limitB }; val spB = rows.sumOf { it.spentB }
    val title = if (mode == CompareMode.LIMITS) "Novo mês · limites" else "Comparar orçamentos"
    val period = "$labelA → $labelB"
    val generated = SimpleDateFormat("dd/MM/yyyy 'às' HH:mm", PT_CMP).format(Date())

    // Colunas das linhas
    val l = margin + 14f; val r = right - 10f
    val sideW = 124f
    val leftEnd = l + sideW
    val rightStart = r - sideW
    val centerX = (leftEnd + rightStart) / 2f
    val centerW = rightStart - leftEnd - 12f

    /** Desenha pedaços de texto seguidos; alinhado à direita quando endX != null. */
    fun drawPieces(c: android.graphics.Canvas, pieces: List<Pair<String, Paint>>, x: Float, base: Float, alignRight: Boolean) {
        val total = pieces.sumOf { it.second.measureText(it.first).toDouble() }.toFloat()
        var cx = if (alignRight) x - total else x
        pieces.forEach { (t, p) -> val pp = Paint(p).apply { textAlign = Paint.Align.LEFT }; c.drawText(t, cx, base, pp); cx += p.measureText(t) }
    }

    val doc = PdfDocument()
    try {
        pages.forEachIndexed { pageIndex, blocks ->
            val pageNumber = pageIndex + 1
            val page = doc.startPage(PdfDocument.PageInfo.Builder(pageW, pageH, pageNumber).create())
            val c = page.canvas
            fill.color = paper; c.drawRect(0f, 0f, pageW.toFloat(), pageH.toFloat(), fill)
            if (pageNumber == 1) {
                val tag = paint(8f, green, true)
                c.drawText(ellipsize("CARTEIRA" + (accountName?.let { " · ${it.uppercase(PT_CMP)}" } ?: ""), tag, contentW), margin, margin + 10f, tag)
                val periodP = paint(10.5f, muted, false, Paint.Align.RIGHT)
                c.drawText(period, right, margin + 32f, periodP)
                val titleP = paint(18f, ink, true)
                c.drawText(ellipsize(title, titleP, contentW - periodP.measureText(period) - 10f), margin, margin + 32f, titleP)

                // Cartão de totais (3 colunas)
                val cardTop = margin + 44f
                fill.color = ink; c.drawRoundRect(RectF(margin, cardTop, right, cardTop + 52f), 12f, 12f, fill)
                val label = paint(7.5f, Color.argb(190, 255, 255, 255), true)
                val small = paint(7.5f, Color.argb(170, 255, 255, 255))
                val third = contentW / 3f
                val cols: List<Triple<String, Pair<String, Int>, Pair<String, Int>>> = if (mode == CompareMode.LIMITS) listOf(
                    Triple("LIMITES ${shortB.uppercase(PT_CMP)}", money(limB) to Color.WHITE, "recebido este mês" to Color.argb(170, 255, 255, 255)),
                    Triple("LIMITES ${shortA.uppercase(PT_CMP)}", money(limA) to Color.WHITE, "$shortB ${signed(limB - limA)}" to lightGreen),
                    Triple("GASTO ${shortA.uppercase(PT_CMP)}", money(spA) to lightCoral,
                        (if (cents(limB) >= cents(spA)) "$shortB cobre (${signed(limB - spA)})" else "$shortB não cobre (${signed(limB - spA)})") to (if (cents(limB) >= cents(spA)) lightGreen else lightCoral)),
                ) else listOf(
                    Triple(labelA.uppercase(PT_CMP), money(spA) to lightCoral, "de ${money(limA)}" to Color.argb(170, 255, 255, 255)),
                    Triple(labelB.uppercase(PT_CMP), money(spB) to lightCoral, "de ${money(limB)}" to Color.argb(170, 255, 255, 255)),
                    Triple("LIMITES ${shortB.uppercase(PT_CMP)} vs ${shortA.uppercase(PT_CMP)}", signed(limB - limA) to lightGreen,
                        "vs gasto $shortA ${signed(limB - spA)}" to (if (cents(limB) >= cents(spA)) lightGreen else lightCoral)),
                )
                cols.forEachIndexed { i, (head, value, sub) ->
                    val x = margin + 12f + i * third
                    c.drawText(ellipsize(head, label, third - 16f), x, cardTop + 17f, label)
                    c.drawText(value.first, x, cardTop + 33f, paint(12.5f, value.second, true))
                    c.drawText(ellipsize(sub.first, small, third - 16f), x, cardTop + 45f, paint(7.5f, sub.second))
                    if (i > 0) { fill.color = Color.argb(50, 255, 255, 255); c.drawRect(x - 8f, cardTop + 9f, x - 7.5f, cardTop + 45f, fill) }
                }
                val info = paint(8.5f, muted)
                val infoText = if (mode == CompareMode.LIMITS) "${rows.size} orçamentos · compara o limite de $shortB com o limite e o gasto de $shortA"
                    else "${rows.size} orçamentos · grupos pela comparação dos limites · a azul, limite alterado"
                c.drawText(ellipsize(infoText, info, contentW), margin, cardTop + 70f, info)
                val colHead = paint(7.5f, muted, true)
                c.drawText("$shortA gasto / limite".uppercase(PT_CMP), leftEnd, cardTop + 84f, Paint(colHead).apply { textAlign = Paint.Align.RIGHT })
                c.drawText(if (mode == CompareMode.LIMITS) "LIMITE ${shortB.uppercase(PT_CMP)}" else "$shortB gasto / limite".uppercase(PT_CMP), rightStart, cardTop + 84f, colHead)
                if (rows.isEmpty()) c.drawText("Não há orçamentos para comparar.", margin, firstTop + 16f, paint(11f, muted))
            } else {
                val p = paint(10f, ink, true)
                c.drawText(ellipsize("$title · $period", p, contentW), margin, margin + 10f, p)
            }

            blocks.forEach { b ->
                val color = groupColor(b.group)
                val head = (if (b.group == CompareGroup.BELOW) b.group.title.format(shortA) else b.group.title).uppercase(PT_CMP) + if (b.continued) " (CONT.)" else ""
                c.drawText(head, margin, b.top + 12f, paint(9f, color, true))
                c.drawText(b.total.toString(), right, b.top + 12f, paint(9f, color, true, Paint.Align.RIGHT))
                val cardTop = b.top + groupHeaderH
                val cardBottom = cardTop + 2 * cardPad + b.items.size * rowH
                fill.color = color; c.drawRoundRect(RectF(margin, cardTop, right, cardBottom), 10f, 10f, fill)
                fill.color = Color.WHITE
                c.drawRoundRect(RectF(margin + 4f, cardTop, right, cardBottom), 9f, 9f, fill)
                c.drawRect(margin + 4f, cardTop, margin + 12f, cardBottom, fill)

                b.items.forEachIndexed { i, row ->
                    val top = cardTop + cardPad + i * rowH
                    val limitChanged = cents(row.limitA) != cents(row.limitB)
                    // Esquerda: mês A (percentagem, gasto / limite, barra a crescer para a esquerda)
                    val colA = usageColor(row.spentA, row.limitA)
                    drawPieces(c, listOf(pctText(row.spentA, row.limitA) + " " to paint(9.5f, colA, true), "${shortMoney(row.spentA)} / ${shortMoney(row.limitA)}" to paint(9.5f, muted)), leftEnd, top + 14f, true)
                    fill.color = mint; c.drawRoundRect(RectF(l, top + 19f, leftEnd, top + 24f), 3f, 3f, fill)
                    val pA = if (row.limitA > 0) (row.spentA / row.limitA).toFloat().coerceIn(0f, 1f) else if (row.spentA > 0) 1f else 0f
                    if (pA > 0f) { fill.color = colA; c.drawRoundRect(RectF(leftEnd - sideW * pA, top + 19f, leftEnd, top + 24f), 3f, 3f, fill) }

                    // Centro: nome e variação do limite
                    val nameP = paint(10.5f, ink, true, Paint.Align.CENTER)
                    c.drawText(ellipsize(row.name, nameP, centerW), centerX, top + 14f, nameP)
                    val diff = row.limitB - row.limitA
                    val belowGap = row.limitB - row.spentA
                    val centerSub: List<Pair<String, Paint>> = when {
                        mode == CompareMode.FULL && b.group == CompareGroup.BELOW -> listOf("falta ${money(-belowGap)}" to paint(8f, coral, true))
                        mode == CompareMode.FULL -> listOf("limite " to paint(8f, muted), (if (limitChanged) signed(diff) else "=") to paint(8f, if (limitChanged) blue else muted, limitChanged))
                        else -> listOf((if (limitChanged) signed(diff) else "=") to paint(8f, if (limitChanged) blue else muted, limitChanged))
                    }
                    val subW = centerSub.sumOf { it.second.measureText(it.first).toDouble() }.toFloat()
                    drawPieces(c, centerSub, centerX - subW / 2f, top + 26f, false)

                    // Direita: mês B
                    if (mode == CompareMode.LIMITS) {
                        c.drawText(money(row.limitB), rightStart, top + 15f, paint(12f, ink, true))
                        val gapP = if (belowGap < 0) paint(8.5f, coral, true) else paint(8.5f, green)
                        drawPieces(c, listOf((if (belowGap < 0) "falta ${money(-belowGap)}" else "sobra ${money(belowGap)}") to gapP, " vs gasto $shortA" to paint(8.5f, muted)), rightStart, top + 27f, false)
                    } else {
                        val colB = usageColor(row.spentB, row.limitB)
                        drawPieces(c, listOf("${shortMoney(row.spentB)} / " to paint(9.5f, muted), shortMoney(row.limitB) to paint(9.5f, if (limitChanged) blue else muted, limitChanged), " " + pctText(row.spentB, row.limitB) to paint(9.5f, colB, true)), rightStart, top + 14f, false)
                        fill.color = mint; c.drawRoundRect(RectF(rightStart, top + 19f, r, top + 24f), 3f, 3f, fill)
                        val pB = if (row.limitB > 0) (row.spentB / row.limitB).toFloat().coerceIn(0f, 1f) else if (row.spentB > 0) 1f else 0f
                        if (pB > 0f) { fill.color = colB; c.drawRoundRect(RectF(rightStart, top + 19f, rightStart + sideW * pB, top + 24f), 3f, 3f, fill) }
                    }
                    if (i < b.items.size - 1) { fill.color = line; c.drawRect(l, top + rowH - 0.5f, r, top + rowH + 0.5f, fill) }
                }
            }
            c.drawText("Gerado pela Carteira em $generated", margin, footerY, paint(8f, muted))
            c.drawText("$pageNumber/${pages.size}", right, footerY, paint(8f, muted, false, Paint.Align.RIGHT))
            doc.finishPage(page)
        }
        val dir = File(context.cacheDir, "reports").apply { mkdirs() }
        val safe = java.text.Normalizer.normalize("$shortA-$shortB", java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}"), "").replace(Regex("[^A-Za-z0-9]+"), "-").trim('-')
        val file = File(dir, "Comparar-orcamentos-$safe.pdf")
        file.outputStream().use { doc.writeTo(it) }
        return file
    } finally {
        doc.close()
    }
}
