package pt.carteira.app

import java.net.URI
import java.net.URLDecoder

// Leitura de ligações que chegam de fora da app (sem Android, para poder ser testada):
// - o regresso do banco (pt.jokasman.carteira://banco?state=…&code=…), aberto pela página do Worker ou, na ligação
//   direta, pela página estática docs/ligacao-banco/ (a versão independente usa pt.jokasman.carteira.independente://);
// - o código de ligação do espelho no DebtMate ("https://servidor#chave"), colado pelo utilizador.

internal const val BANK_RETURN_SCHEME = "pt.jokasman.carteira"
internal const val BANK_RETURN_HOST = "banco"

/** Autorização do banco devolvida à app. Só o telemóvel que começou a ligação a consegue concluir (finishBankLink). */
internal data class BankReturn(val state: String, val code: String)

/** `scheme` é o identificador da app (BuildConfig.APPLICATION_ID): cada versão só aceita o seu. */
internal fun parseBankReturn(link: String?, scheme: String = BANK_RETURN_SCHEME): BankReturn? {
    if (link.isNullOrBlank() || link.length > 4096) return null
    val uri = runCatching { URI(link) }.getOrNull() ?: return null
    if (!scheme.equals(uri.scheme, ignoreCase = true) || uri.host != BANK_RETURN_HOST) return null
    val params = (uri.rawQuery ?: "").split('&').mapNotNull { part ->
        val pieces = part.split('=', limit = 2)
        if (pieces.size != 2) return@mapNotNull null
        runCatching { URLDecoder.decode(pieces[0], "UTF-8") to URLDecoder.decode(pieces[1], "UTF-8") }.getOrNull()
    }.toMap()
    val state = params["state"].orEmpty()
    val code = params["code"].orEmpty()
    if (state.isBlank() || code.isBlank() || state.length > 100 || code.length > 2048) return null
    return BankReturn(state, code)
}

internal data class MirrorLink(val baseUrl: String, val token: String) {
    /** Servidor para onde a app envia os dados; é mostrado ao utilizador antes de ligar. */
    val host: String get() = URI(baseUrl).host
}

internal fun parseMirrorCode(code: String): MirrorLink? {
    val clean = code.trim()
    val index = clean.lastIndexOf('#')
    if (index <= 0) return null
    val url = clean.substring(0, index).trimEnd('/')
    val token = clean.substring(index + 1).trim()
    if (!url.startsWith("https://") || token.length < 20 || token.any { it.isWhitespace() }) return null
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    // Sem utilizador nem parâmetros no endereço: "https://debtmate.app@outro.site" levaria os dados para outro.site.
    if (uri.host.isNullOrBlank() || uri.rawUserInfo != null || uri.rawQuery != null) return null
    return MirrorLink(url, token)
}
