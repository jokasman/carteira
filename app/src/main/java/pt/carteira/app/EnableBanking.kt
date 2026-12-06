package pt.carteira.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone

// Ligação direta à Enable Banking, sem passar pelo servidor da Carteira: cada pessoa usa a sua própria aplicação
// Enable Banking e a chave privada fica no Android Keystore do telemóvel (DirectBank.kt).
// Este ficheiro não usa Android (pedidos, JWT, leitura das respostas), para poder ser testado.
// As regras seguem as do Worker (cloudflare/classification-api/src/bank.js), que já funcionam com bancos reais.

internal data class BankAccountInfo(val uid: String, val iban: String?, val name: String, val aspsp: String, val validUntil: String?)
internal data class BankTransaction(val id: String?, val date: String, val amount: Double, val description: String, val pending: Boolean = false, val bookingDate: String = date)
internal data class BankTransactionsResponse(val transactions: List<BankTransaction>, val raw: Int)
internal data class BankLinkResult(val aspsp: String, val accounts: Int)

internal fun bankDayKey(millis: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date(millis))

internal fun bankDayToMillis(day: String): Long? = runCatching {
    SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply { isLenient = false }.parse(day)?.time
}.getOrNull()

internal const val EB_API = "https://api.enablebanking.com"

/**
 * Página estática (GitHub Pages, docs/ligacao-banco/) para onde o banco volta no fim da autorização.
 * Não tem servidor: mostra o botão que devolve o código à app (o código não serve de nada sem a chave do telemóvel).
 * Tem de estar, exatamente assim, nos "Allowed redirect URLs" da aplicação Enable Banking.
 */
internal const val DIRECT_REDIRECT_URL = "https://jokasman.github.io/carteira/ligacao-banco/"

internal const val EB_CONSENT_DAYS = 180
internal const val DIRECT_PENDING_LIFETIME_MS = 60L * 60 * 1000

/** Prefixo do "state": diz à página de regresso para que app (esquema) deve voltar. */
internal fun directStatePrefix(independente: Boolean) = if (independente) "i-" else "p-"

private val base64Url = Base64.getUrlEncoder().withoutPadding()

internal class EnableBankingError(val status: Int, message: String) : Exception(message)

/** Pedido à API da Enable Banking (já autenticado); devolve o JSON da resposta ou lança EnableBankingError. */
internal fun interface EbHttp {
    fun call(method: String, path: String, body: JSONObject?): JSONObject
}

private val APP_ID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

/** O ID de uma aplicação Enable Banking é um UUID (ex.: aedb6c40-f89e-445c-bc96-25d72bffa4e6). */
internal fun cleanEnableBankingAppId(value: String): String? = value.trim().takeIf { APP_ID.matches(it) }?.lowercase(Locale.ROOT)

/** JWT RS256 que autentica a aplicação na Enable Banking. `sign` assina com a chave privada (SHA256withRSA). */
internal fun enableBankingJwt(appId: String, nowSeconds: Long, sign: (ByteArray) -> ByteArray): String {
    val header = JSONObject().put("typ", "JWT").put("alg", "RS256").put("kid", appId)
    val payload = JSONObject().put("iss", "enablebanking.com").put("aud", "api.enablebanking.com").put("iat", nowSeconds).put("exp", nowSeconds + 3600)
    val signingInput = base64Url.encodeToString(header.toString().toByteArray(Charsets.UTF_8)) + "." +
        base64Url.encodeToString(payload.toString().toByteArray(Charsets.UTF_8))
    return signingInput + "." + base64Url.encodeToString(sign(signingInput.toByteArray(Charsets.US_ASCII)))
}

/** Certificado em PEM, para carregar na Enable Banking ao registar a aplicação. */
internal fun certificatePem(der: ByteArray): String =
    "-----BEGIN CERTIFICATE-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der) + "\n-----END CERTIFICATE-----\n"

/** Mensagem de erro da Enable Banking, em português quando o caso é conhecido. */
internal fun enableBankingErrorMessage(status: Int, body: JSONObject?): String {
    val detail = body?.let { b -> listOf("message", "detail", "error").firstNotNullOfOrNull { text(b, it) } }?.take(300)
    val known = when (status) {
        401, 403 -> "A Enable Banking recusou a chave desta app. Confirma o ID da aplicação e se carregaste o certificado desta app."
        429 -> "O banco ou a Enable Banking limitaram os acessos por hoje. Tenta novamente amanhã."
        else -> null
    }
    return listOfNotNull(known, detail?.let { "Enable Banking: $it" }).joinToString(" ").ifBlank { "A Enable Banking respondeu com erro ($status)." }
}

private fun text(o: JSONObject?, key: String): String? {
    if (o == null || !o.has(key) || o.isNull(key)) return null
    return o.opt(key)?.toString()?.takeIf { it.isNotBlank() && it != "null" }
}

private fun isoUtc(millis: Long): String =
    SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(millis))

private fun enc(value: String) = URLEncoder.encode(value, "UTF-8")

internal fun ebBanks(http: EbHttp, country: String): List<String> {
    val list = http.call("GET", "/aspsps?country=" + enc(country) + "&psu_type=personal", null).optJSONArray("aspsps") ?: JSONArray()
    return (0 until list.length()).mapNotNull { text(list.optJSONObject(it), "name") }.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)
}

/** Começa a autorização no banco; devolve o endereço do banco a abrir no navegador. */
internal fun ebStartAuth(http: EbHttp, aspsp: String, country: String, state: String, redirectUrl: String, nowMillis: Long): String {
    val body = JSONObject()
        .put("access", JSONObject().put("valid_until", isoUtc(nowMillis + EB_CONSENT_DAYS * 86400000L)))
        .put("aspsp", JSONObject().put("name", aspsp).put("country", country))
        .put("state", state)
        .put("redirect_url", redirectUrl)
        .put("psu_type", "personal")
    val url = text(http.call("POST", "/auth", body), "url").orEmpty()
    require(url.startsWith("https://")) { "A Enable Banking não devolveu uma ligação válida." }
    return url
}

/** Sessão (consentimento) criada com o código que o banco devolveu. Guardada só no telemóvel. */
internal data class DirectSession(val sessionId: String, val aspsp: String, val validUntil: String?, val accounts: List<BankAccountInfo>, val createdAt: Long)

internal fun ebCreateSession(http: EbHttp, code: String, aspsp: String, nowMillis: Long): DirectSession {
    val s = http.call("POST", "/sessions", JSONObject().put("code", code))
    val sessionId = text(s, "session_id") ?: error("A Enable Banking não devolveu a sessão.")
    val validUntil = text(s.optJSONObject("access"), "valid_until")
    val list = s.optJSONArray("accounts") ?: JSONArray()
    val accounts = (0 until list.length()).mapNotNull { index ->
        val a = list.optJSONObject(index) ?: return@mapNotNull null
        val uid = text(a, "uid") ?: return@mapNotNull null
        val iban = text(a.optJSONObject("account_id"), "iban")
        BankAccountInfo(uid, iban, text(a, "name") ?: text(a, "product") ?: iban ?: "Conta", aspsp, validUntil)
    }
    return DirectSession(sessionId, aspsp, validUntil, accounts, nowMillis)
}

internal fun sessionsToJson(sessions: List<DirectSession>): String = JSONArray().apply {
    sessions.forEach { s ->
        put(JSONObject().put("sessionId", s.sessionId).put("aspsp", s.aspsp).put("validUntil", s.validUntil ?: JSONObject.NULL).put("createdAt", s.createdAt)
            .put("accounts", JSONArray().apply { s.accounts.forEach { a -> put(JSONObject().put("uid", a.uid).put("iban", a.iban ?: JSONObject.NULL).put("name", a.name)) } }))
    }
}.toString()

internal fun sessionsFromJson(value: String?): List<DirectSession> = runCatching {
    val list = JSONArray(value ?: return emptyList())
    (0 until list.length()).mapNotNull { index ->
        val o = list.optJSONObject(index) ?: return@mapNotNull null
        val id = text(o, "sessionId") ?: return@mapNotNull null
        val aspsp = text(o, "aspsp") ?: "Banco"
        val validUntil = text(o, "validUntil")
        val accounts = o.optJSONArray("accounts") ?: JSONArray()
        DirectSession(id, aspsp, validUntil, (0 until accounts.length()).mapNotNull { i ->
            val a = accounts.optJSONObject(i) ?: return@mapNotNull null
            BankAccountInfo(text(a, "uid") ?: return@mapNotNull null, text(a, "iban"), text(a, "name") ?: "Conta", aspsp, validUntil)
        }, o.optLong("createdAt"))
    }
}.getOrDefault(emptyList())

/** Sessões ainda válidas (como no Worker: apagadas um dia depois de o consentimento expirar). */
internal fun activeSessions(sessions: List<DirectSession>, nowMillis: Long): List<DirectSession> {
    val expiredBefore = isoUtc(nowMillis - 86400000L).take(19)
    return sessions.filter { s -> s.validUntil?.let { it.take(19) >= expiredBefore } ?: (nowMillis - s.createdAt <= (EB_CONSENT_DAYS + 1) * 86400000L) }
}

/** Contas autorizadas, da sessão mais recente para a mais antiga, sem repetir. */
internal fun directAccounts(sessions: List<DirectSession>): List<BankAccountInfo> {
    val seen = HashSet<String>()
    return sessions.sortedByDescending { it.createdAt }.flatMap { it.accounts }.filter { seen.add(it.uid) }
}

/** Descrição como no Worker: texto da transferência, senão o nome da outra parte, senão o tipo de movimento. */
internal fun ebDescription(t: JSONObject): String {
    val remittance = t.optJSONArray("remittance_information")?.let { list -> (0 until list.length()).joinToString(" ") { list.optString(it) } }
        ?: text(t, "remittance_information").orEmpty()
    val counterpart = (if (text(t, "credit_debit_indicator") == "CRDT") text(t.optJSONObject("debtor"), "name") else text(t.optJSONObject("creditor"), "name")).orEmpty()
    val chosen = remittance.ifEmpty { counterpart.ifEmpty { text(t.optJSONObject("bank_transaction_code"), "description") ?: "Movimento" } }
    return chosen.replace(Regex("\\s+"), " ").trim().take(200).ifBlank { "Movimento" }
}

/** Um movimento da Enable Banking; null se não for para importar (rejeitado, sem valor ou sem data). */
internal fun ebTransaction(t: JSONObject): BankTransaction? {
    val status = text(t, "status") ?: "BOOK"
    if (status !in setOf("BOOK", "PDNG", "HOLD")) return null
    val amount = text(t.optJSONObject("transaction_amount"), "amount")?.toDoubleOrNull() ?: return null
    if (!amount.isFinite() || amount == 0.0) return null
    // Data do movimento (quando foi feito); a data de lançamento pode ser posterior.
    val date = listOf("transaction_date", "value_date", "booking_date").firstNotNullOfOrNull { text(t, it)?.takeIf { d -> bankDayToMillis(d) != null } } ?: return null
    val booking = listOf("booking_date", "value_date").firstNotNullOfOrNull { text(t, it)?.takeIf { d -> bankDayToMillis(d) != null } } ?: date
    val signed = (if (text(t, "credit_debit_indicator") == "DBIT") -1 else 1) * kotlin.math.abs(amount)
    return BankTransaction(text(t, "entry_reference") ?: text(t, "transaction_id"), date, signed, ebDescription(t), status != "BOOK", booking)
}

/**
 * Movimentos de uma conta desde `dateFrom`, com as mesmas regras do Worker: até 30 páginas, data de fim 10 dias à
 * frente (movimentos do fim de semana com lançamento na segunda) e, se o banco recusar a data de fim, sem ela.
 */
internal fun ebTransactions(http: EbHttp, uid: String, dateFrom: String, today: String, dateTo: String): BankTransactionsResponse {
    val from = if (dateFrom > today) today else dateFrom
    val out = ArrayList<BankTransaction>()
    var raw = 0
    var useDateTo = true
    var continuation: String? = null
    var page = 0
    while (page < 30) {
        val query = "?date_from=" + from + (if (useDateTo) "&date_to=$dateTo" else "") + (continuation?.let { "&continuation_key=" + enc(it) } ?: "")
        val data = try {
            http.call("GET", "/accounts/" + enc(uid) + "/transactions" + query, null)
        } catch (e: EnableBankingError) {
            if (useDateTo && page == 0 && (e.status == 400 || e.status == 422)) { useDateTo = false; continue }
            throw e
        }
        val list = data.optJSONArray("transactions") ?: JSONArray()
        for (i in 0 until list.length()) {
            val t = list.optJSONObject(i) ?: continue
            raw++
            ebTransaction(t)?.let(out::add)
        }
        continuation = text(data, "continuation_key")
        if (continuation == null) break
        page++
    }
    return BankTransactionsResponse(out, raw)
}
