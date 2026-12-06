package pt.carteira.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.util.Base64
import java.util.Date
import javax.security.auth.x500.X500Principal

/**
 * Ligação direta à Enable Banking (sem o servidor da Carteira).
 *
 * - A chave privada RSA é criada no Android Keystore e nunca sai de lá: nem a app a consegue ler, só pedir assinaturas.
 *   O certificado público (autoassinado) é carregado pela pessoa na aplicação Enable Banking dela.
 * - O ID da aplicação, as sessões (consentimentos) e o pedido por concluir ficam nas preferências da app, que estão
 *   fora das cópias de segurança. O ID de uma sessão não serve de nada sem a chave.
 * - O banco volta para a página estática DIRECT_REDIRECT_URL, que devolve o código à app; a app só o aceita se o
 *   "state" for o do pedido que ela própria começou há menos de uma hora.
 */
internal object DirectBank {
    private const val PREFS = "carteira_prefs"
    private const val KEY_ALIAS = "carteira_enable_banking_key"
    private const val APP_ID = "eb_direct_app_id"
    private const val SESSIONS = "eb_direct_sessions"
    private const val PENDING_STATE = "eb_direct_pending_state"
    private const val PENDING_ASPSP = "eb_direct_pending_aspsp"
    private const val PENDING_AT = "eb_direct_pending_at"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun appId(context: Context): String? = prefs(context).getString(APP_ID, null)

    /** Guarda o ID da aplicação Enable Banking. Devolve false se não tiver o formato de um ID. */
    fun saveAppId(context: Context, value: String): Boolean {
        val id = cleanEnableBankingAppId(value) ?: return false
        prefs(context).edit().putString(APP_ID, id).apply()
        return true
    }

    // ---- chave no Android Keystore ----
    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    @Synchronized
    private fun ensureKey(): KeyStore {
        val store = keyStore()
        if (store.containsAlias(KEY_ALIAS)) return store
        val now = System.currentTimeMillis()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").apply {
            initialize(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setKeySize(2048)
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                    // Como o certificado do workflow enable-banking-keys.yml: CN=Carteira, válido 10 anos.
                    .setCertificateSubject(X500Principal("CN=Carteira"))
                    .setCertificateSerialNumber(BigInteger.valueOf(now))
                    .setCertificateNotBefore(Date(now - 86400000L))
                    .setCertificateNotAfter(Date(now + 3650L * 86400000L))
                    .build()
            )
        }.generateKeyPair()
        return keyStore()
    }

    /** Certificado PEM da chave deste telemóvel (cria a chave na primeira vez). */
    fun certificate(): String = certificatePem(ensureKey().getCertificate(KEY_ALIAS).encoded)

    private fun sign(data: ByteArray): ByteArray {
        val key = ensureKey().getKey(KEY_ALIAS, null) as PrivateKey
        return Signature.getInstance("SHA256withRSA").run { initSign(key); update(data); sign() }
    }

    // ---- pedidos à Enable Banking ----
    private fun http(context: Context): EbHttp {
        val appId = appId(context) ?: error("Configura primeiro a tua aplicação Enable Banking.")
        return EbHttp { method, path, body ->
            val jwt = enableBankingJwt(appId, System.currentTimeMillis() / 1000) { sign(it) }
            val connection = (URL(EB_API + path).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 20000
                readTimeout = 60000
                setRequestProperty("Authorization", "Bearer $jwt")
                setRequestProperty("Accept", "application/json")
                // A pessoa está a usar a app neste momento (o pedido não é automático).
                setRequestProperty("Psu-User-Agent", "Carteira Android")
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
                val json = runCatching { JSONObject(text.ifBlank { "{}" }) }.getOrNull()
                if (code !in 200..299) throw EnableBankingError(code, enableBankingErrorMessage(code, json))
                json ?: JSONObject()
            } finally {
                connection.disconnect()
            }
        }
    }

    fun banks(context: Context, country: String): List<String> = ebBanks(http(context), country)

    fun start(context: Context, aspsp: String, country: String): String {
        val random = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
        val state = directStatePrefix(BuildConfig.INDEPENDENTE) + random
        val url = ebStartAuth(http(context), aspsp, country, state, DIRECT_REDIRECT_URL, System.currentTimeMillis())
        prefs(context).edit().putString(PENDING_STATE, state).putString(PENDING_ASPSP, aspsp).putLong(PENDING_AT, System.currentTimeMillis()).commit()
        return url
    }

    fun isPendingState(context: Context, state: String): Boolean {
        val p = prefs(context)
        val pending = p.getString(PENDING_STATE, null) ?: return false
        return pending == state && System.currentTimeMillis() - p.getLong(PENDING_AT, 0L) <= DIRECT_PENDING_LIFETIME_MS
    }

    @Synchronized
    fun finish(context: Context, bankReturn: BankReturn): BankLinkResult {
        if (!isPendingState(context, bankReturn.state)) error("Este pedido de ligação expirou ou não é reconhecido. Começa de novo na app.")
        val p = prefs(context)
        val aspsp = p.getString(PENDING_ASPSP, null) ?: "Banco"
        // Cada pedido só pode ser usado uma vez, aconteça o que acontecer.
        p.edit().remove(PENDING_STATE).remove(PENDING_ASPSP).remove(PENDING_AT).commit()
        val now = System.currentTimeMillis()
        val session = ebCreateSession(http(context), bankReturn.code, aspsp, now)
        saveSessions(context, activeSessions(sessions(context), now).filter { it.sessionId != session.sessionId } + session)
        return BankLinkResult(aspsp, session.accounts.size)
    }

    private fun sessions(context: Context) = sessionsFromJson(prefs(context).getString(SESSIONS, null))

    private fun saveSessions(context: Context, sessions: List<DirectSession>) {
        prefs(context).edit().putString(SESSIONS, sessionsToJson(sessions)).commit()
    }

    fun accounts(context: Context): List<BankAccountInfo> {
        val now = System.currentTimeMillis()
        val all = sessions(context)
        val active = activeSessions(all, now)
        if (active.size != all.size) saveSessions(context, active)
        return directAccounts(active)
    }

    fun transactions(context: Context, uid: String, dateFrom: String): BankTransactionsResponse {
        if (accounts(context).none { it.uid == uid }) error("Esta conta do banco já não está autorizada. Autoriza o banco outra vez.")
        val now = System.currentTimeMillis()
        return ebTransactions(http(context), uid, dateFrom, bankDayKey(now), bankDayKey(now + 10L * 86400000L))
    }

    /** Revoga na Enable Banking a sessão que inclui esta conta (se já expirou, segue em frente) e esquece-a. */
    fun disconnect(context: Context, uid: String): List<String> {
        val all = sessions(context)
        val (removed, kept) = all.partition { s -> s.accounts.any { it.uid == uid } }
        removed.forEach { s -> runCatching { http(context).call("DELETE", "/sessions/" + java.net.URLEncoder.encode(s.sessionId, "UTF-8"), null) } }
        saveSessions(context, kept)
        return removed.flatMap { s -> s.accounts.map { it.uid } }
    }

    /**
     * Esquece a configuração: revoga as sessões (se houver rede), apaga o ID da aplicação, as sessões e as ligações das
     * contas. A chave fica no Keystore: o mesmo certificado pode ser usado noutra aplicação Enable Banking.
     */
    fun forget(context: Context) {
        sessions(context).forEach { s -> runCatching { http(context).call("DELETE", "/sessions/" + java.net.URLEncoder.encode(s.sessionId, "UTF-8"), null) } }
        val p = prefs(context)
        val edit = p.edit().remove(APP_ID).remove(SESSIONS).remove(PENDING_STATE).remove(PENDING_ASPSP).remove(PENDING_AT)
        p.all.keys.filter { it.startsWith("bank_direct_link_") }.forEach { edit.remove(it) }
        edit.commit()
    }
}
