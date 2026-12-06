package pt.carteira.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Base64

internal const val BANK_API_BASE = "https://carteira-classificacao.faint-foxtail.workers.dev"

internal data class BankSyncPreview(val accountId: Long, val uid: String, val fromDay: String, val raw: Int, val duplicates: Int, val rows: List<FinanceTransaction>, val confirmations: List<FinanceTransaction>)
internal data class BankSyncResult(val imported: Int, val duplicates: Int, val unassignedExpenses: Int, val dateFrom: String, val pending: Int = 0, val confirmed: Int = 0, val received: Int = 0, val raw: Int = 0)

private const val PREFS = "carteira_prefs"

private const val TOKEN_KEY_ALIAS = "carteira_bank_token_key"

// Chave AES guardada no Android Keystore: não sai do telemóvel nem entra em cópias de segurança.
private fun tokenKey(): javax.crypto.SecretKey {
    val keyStore = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (keyStore.getKey(TOKEN_KEY_ALIAS, null) as? javax.crypto.SecretKey)?.let { return it }
    val generator = javax.crypto.KeyGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
    generator.init(
        android.security.keystore.KeyGenParameterSpec.Builder(TOKEN_KEY_ALIAS, android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
    )
    return generator.generateKey()
}

internal fun encryptToken(token: String): String {
    val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").apply { init(javax.crypto.Cipher.ENCRYPT_MODE, tokenKey()) }
    val data = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
    val enc = Base64.getEncoder()
    return enc.encodeToString(cipher.iv) + ":" + enc.encodeToString(data)
}

internal fun decryptToken(value: String): String? = runCatching {
    val (iv, data) = value.split(":").let { it[0] to it[1] }
    val dec = Base64.getDecoder()
    val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(javax.crypto.Cipher.DECRYPT_MODE, tokenKey(), javax.crypto.spec.GCMParameterSpec(128, dec.decode(iv)))
    }
    String(cipher.doFinal(dec.decode(data)), Charsets.UTF_8)
}.getOrNull()

@Synchronized
internal fun bankDeviceToken(context: Context): String {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    prefs.getString("bank_device_token_enc", null)?.let { stored -> decryptToken(stored)?.let { return it } }
    // Versões anteriores guardavam o identificador sem cifra: converte e apaga o texto simples.
    val token = prefs.getString("bank_device_token", null) ?: Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
    prefs.edit().putString("bank_device_token_enc", encryptToken(token)).remove("bank_device_token").commit()
    return token
}

private fun disconnectBank(deviceToken: String, uid: String): List<String> {
    val removed = request("/api/bank/disconnect", "POST", JSONObject().put("deviceToken", deviceToken).put("accountUid", uid)).optJSONArray("removedUids") ?: JSONArray()
    return (0 until removed.length()).map { removed.optString(it) }.filter { it.isNotBlank() }
}

// Ligação de cada conta da app a uma conta do banco. Os identificadores das contas do banco são diferentes no
// servidor e na ligação direta, por isso cada modo guarda as suas ligações (mudar de modo não apaga as do outro).
private fun bankLinkPrefix(context: Context) = if (bankUsesDirect(context)) "bank_direct_link_" else "bank_link_"

internal fun clearBankLinksForUids(context: Context, uids: Collection<String>) {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val prefix = bankLinkPrefix(context)
    val edit = prefs.edit()
    prefs.all.forEach { (key, value) ->
        if (key.startsWith(prefix) && value is String && value in uids) {
            val accountId = key.removePrefix(prefix)
            edit.remove(key).remove("bank_last_sync_$accountId")
        }
    }
    edit.apply()
}

internal fun bankLinkedUid(context: Context, accountId: Long): String? =
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(bankLinkPrefix(context) + accountId, null)

internal fun setBankLinkedUid(context: Context, accountId: Long, uid: String?) {
    val key = bankLinkPrefix(context) + accountId
    val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
    if (uid == null) edit.remove(key).remove("bank_last_sync_$accountId") else edit.putString(key, uid)
    edit.apply()
}

internal fun bankLastSync(context: Context, accountId: Long): String? =
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("bank_last_sync_$accountId", null)

internal fun setBankLastSync(context: Context, accountId: Long, day: String) {
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("bank_last_sync_$accountId", day).apply()
}

private fun request(path: String, method: String, body: JSONObject? = null): JSONObject {
    val connection = (URL(BANK_API_BASE + path).openConnection() as HttpURLConnection).apply {
        requestMethod = method
        connectTimeout = 20000
        readTimeout = 60000
        setRequestProperty("Accept", "application/json")
        if (body != null) {
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
    }
    try {
        if (body != null) connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = connection.responseCode
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        val json = runCatching { JSONObject(text) }.getOrElse { JSONObject() }
        if (code !in 200..299) error(json.optString("error").ifBlank { "O serviço do banco respondeu com erro ($code)." })
        return json
    } finally {
        connection.disconnect()
    }
}

private fun fetchBanks(country: String): List<String> {
    val banks = request("/api/bank/banks?country=" + URLEncoder.encode(country, "UTF-8"), "GET").optJSONArray("banks") ?: JSONArray()
    return (0 until banks.length()).mapNotNull { banks.optJSONObject(it)?.optString("name")?.takeIf { name -> name.isNotBlank() } }
}

private fun startBankLink(deviceToken: String, aspsp: String, country: String): String {
    val url = request("/api/bank/start", "POST", JSONObject().put("deviceToken", deviceToken).put("aspsp", aspsp).put("country", country)).optString("url")
    require(url.startsWith("https://")) { "O serviço do banco não devolveu uma ligação válida." }
    return url
}

/** Conclui a ligação com o código devolvido pelo banco; o Worker só aceita se este telemóvel tiver começado o pedido. */
private fun finishBankLink(deviceToken: String, bankReturn: BankReturn): BankLinkResult {
    val response = request("/api/bank/finish", "POST", JSONObject().put("deviceToken", deviceToken).put("state", bankReturn.state).put("code", bankReturn.code))
    return BankLinkResult(response.optString("aspsp").ifBlank { "Banco" }, response.optInt("accounts", 0))
}

private fun fetchBankAccounts(deviceToken: String): List<BankAccountInfo> {
    val list = request("/api/bank/accounts", "POST", JSONObject().put("deviceToken", deviceToken)).optJSONArray("accounts") ?: JSONArray()
    return (0 until list.length()).mapNotNull { index ->
        val a = list.optJSONObject(index) ?: return@mapNotNull null
        val uid = a.optString("uid").takeIf { it.isNotBlank() } ?: return@mapNotNull null
        BankAccountInfo(uid, a.optString("iban").takeIf { it.isNotBlank() && it != "null" }, a.optString("name").ifBlank { "Conta" }, a.optString("aspsp"), a.optString("validUntil").takeIf { it.isNotBlank() && it != "null" })
    }
}

private fun fetchBankTransactions(deviceToken: String, uid: String, dateFrom: String): BankTransactionsResponse {
    val response = request("/api/bank/transactions", "POST", JSONObject().put("deviceToken", deviceToken).put("accountUid", uid).put("dateFrom", dateFrom))
    val list = response.optJSONArray("transactions") ?: JSONArray()
    return BankTransactionsResponse((0 until list.length()).mapNotNull { index ->
        val t = list.optJSONObject(index) ?: return@mapNotNull null
        val amount = t.optDouble("amount", Double.NaN)
        val date = t.optString("date")
        if (!amount.isFinite() || amount == 0.0 || bankDayToMillis(date) == null) return@mapNotNull null
        val booking = t.optString("bookingDate").takeIf { bankDayToMillis(it) != null } ?: date
        BankTransaction(t.optString("id").takeIf { it.isNotBlank() && it != "null" }, date, amount, t.optString("description").ifBlank { "Movimento" }, t.optBoolean("pending", false), booking)
    }, response.optInt("raw", list.length()))
}

/**
 * Operações do banco. Há dois modos:
 * - servidor (versão principal, por omissão): o Worker da Carteira fala com a Enable Banking com a aplicação do dono;
 * - direto (versão independente, ou a principal depois de configurada): a app fala com a Enable Banking com a
 *   aplicação Enable Banking da própria pessoa e a chave no Android Keystore. Nada passa pelo servidor.
 * As chamadas fazem rede: correr fora da thread principal.
 */
internal interface BankService {
    fun banks(country: String): List<String>
    fun start(aspsp: String, country: String): String
    fun accounts(): List<BankAccountInfo>
    fun transactions(uid: String, dateFrom: String): BankTransactionsResponse
    /** Revoga a autorização que inclui esta conta; devolve as contas do banco que deixaram de estar ligadas. */
    fun disconnect(uid: String): List<String>
}

/** Modo direto: sempre na versão independente; na principal, depois de guardar o ID de uma aplicação Enable Banking. */
internal fun bankUsesDirect(context: Context): Boolean = BuildConfig.INDEPENDENTE || DirectBank.appId(context) != null

/** Na versão independente, a ligação ao banco só funciona depois de configurar a aplicação Enable Banking. */
internal fun bankNeedsSetup(context: Context): Boolean = BuildConfig.INDEPENDENTE && DirectBank.appId(context) == null

internal fun bankService(context: Context): BankService {
    val app = context.applicationContext
    return if (bankUsesDirect(app)) DirectBankService(app) else ServerBankService(app)
}

private class ServerBankService(private val context: Context) : BankService {
    private val token get() = bankDeviceToken(context)
    override fun banks(country: String) = fetchBanks(country)
    override fun start(aspsp: String, country: String) = startBankLink(token, aspsp, country)
    override fun accounts() = fetchBankAccounts(token)
    override fun transactions(uid: String, dateFrom: String) = fetchBankTransactions(token, uid, dateFrom)
    override fun disconnect(uid: String) = disconnectBank(token, uid)
}

private class DirectBankService(private val context: Context) : BankService {
    override fun banks(country: String) = DirectBank.banks(context, country)
    override fun start(aspsp: String, country: String) = DirectBank.start(context, aspsp, country)
    override fun accounts() = DirectBank.accounts(context)
    override fun transactions(uid: String, dateFrom: String) = DirectBank.transactions(context, uid, dateFrom)
    override fun disconnect(uid: String) = DirectBank.disconnect(context, uid)
}

/**
 * Regresso do banco (pt.jokasman.carteira://banco?state=…&code=…). Se o "state" é de uma ligação direta começada
 * neste telemóvel, conclui-a aqui; senão, na versão principal, conclui-a no servidor (que confirma o telemóvel).
 */
internal fun completeBankReturn(context: Context, bankReturn: BankReturn): BankLinkResult {
    val app = context.applicationContext
    if (DirectBank.isPendingState(app, bankReturn.state)) return DirectBank.finish(app, bankReturn)
    if (BuildConfig.INDEPENDENTE) error("Este pedido de ligação expirou ou não é reconhecido. Começa de novo na app.")
    return finishBankLink(bankDeviceToken(app), bankReturn)
}
