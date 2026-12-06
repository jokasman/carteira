package pt.carteira.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

/** Ligação direta à Enable Banking (sem o servidor): JWT, pedidos e leitura das respostas, como no Worker. */
class EnableBankingTest {
    private class FakeEb(private val handler: (String, String, JSONObject?) -> JSONObject) : EbHttp {
        val calls = mutableListOf<Pair<String, String>>()
        override fun call(method: String, path: String, body: JSONObject?): JSONObject {
            calls += method to path
            return handler(method, path, body)
        }
    }

    private fun tx(vararg pairs: Pair<String, Any?>) = JSONObject().apply { pairs.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) } }
    private fun amount(value: String) = JSONObject().put("amount", value).put("currency", "EUR")

    @Test
    fun `JWT RS256 com o ID da aplicação e assinatura verificável`() {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val jwt = enableBankingJwt("aedb6c40-f89e-445c-bc96-25d72bffa4e6", 1_765_000_000L) { data ->
            Signature.getInstance("SHA256withRSA").run { initSign(keys.private); update(data); sign() }
        }
        val parts = jwt.split(".")
        assertEquals(3, parts.size)
        val dec = Base64.getUrlDecoder()
        val header = JSONObject(String(dec.decode(parts[0])))
        val payload = JSONObject(String(dec.decode(parts[1])))
        assertEquals("RS256", header.getString("alg"))
        assertEquals("JWT", header.getString("typ"))
        assertEquals("aedb6c40-f89e-445c-bc96-25d72bffa4e6", header.getString("kid"))
        assertEquals("enablebanking.com", payload.getString("iss"))
        assertEquals("api.enablebanking.com", payload.getString("aud"))
        assertEquals(1_765_000_000L, payload.getLong("iat"))
        assertEquals(1_765_003_600L, payload.getLong("exp"))
        assertFalse(jwt.contains("=") || jwt.contains("+") || jwt.contains("/"))
        val ok = Signature.getInstance("SHA256withRSA").run {
            initVerify(keys.public); update((parts[0] + "." + parts[1]).toByteArray()); verify(dec.decode(parts[2]))
        }
        assertTrue(ok)
    }

    @Test
    fun `ID da aplicação e certificado`() {
        assertEquals("aedb6c40-f89e-445c-bc96-25d72bffa4e6", cleanEnableBankingAppId("  AEDB6C40-F89E-445C-BC96-25D72BFFA4E6 \n"))
        assertNull(cleanEnableBankingAppId("aedb6c40f89e445cbc9625d72bffa4e6"))
        assertNull(cleanEnableBankingAppId("aedb6c40-f89e-445c-bc96-25d72bffa4e"))
        assertNull(cleanEnableBankingAppId("https://enablebanking.com/aedb6c40-f89e-445c-bc96-25d72bffa4e6"))
        val pem = certificatePem(ByteArray(100) { it.toByte() })
        assertTrue(pem.startsWith("-----BEGIN CERTIFICATE-----\n"))
        assertTrue(pem.endsWith("\n-----END CERTIFICATE-----\n"))
        assertTrue(pem.lines().all { it.length <= 64 })
    }

    @Test
    fun `lista de bancos, ordenada e sem repetidos`() {
        val eb = FakeEb { _, _, _ -> JSONObject().put("aspsps", JSONArray().put(JSONObject().put("name", "Millennium BCP")).put(JSONObject().put("name", "ActivoBank")).put(JSONObject().put("name", "ActivoBank")).put(JSONObject().put("country", "PT"))) }
        assertEquals(listOf("ActivoBank", "Millennium BCP"), ebBanks(eb, "PT"))
        assertEquals("GET" to "/aspsps?country=PT&psu_type=personal", eb.calls.single())
    }

    @Test
    fun `autorização pede 180 dias, o state e a página de regresso`() {
        var sent: JSONObject? = null
        val eb = FakeEb { _, _, body -> sent = body; JSONObject().put("url", "https://banco.example/autorizar") }
        val url = ebStartAuth(eb, "Millennium BCP", "PT", "i-estado", DIRECT_REDIRECT_URL, 1_765_000_000_000L)
        assertEquals("https://banco.example/autorizar", url)
        assertEquals("POST" to "/auth", eb.calls.single())
        val body = sent!!
        assertEquals("2026-06-04T05:46:40.000Z", body.getJSONObject("access").getString("valid_until"))
        assertEquals("Millennium BCP", body.getJSONObject("aspsp").getString("name"))
        assertEquals("PT", body.getJSONObject("aspsp").getString("country"))
        assertEquals("i-estado", body.getString("state"))
        assertEquals("https://jokasman.github.io/carteira/ligacao-banco/", body.getString("redirect_url"))
        assertEquals("personal", body.getString("psu_type"))
        try {
            ebStartAuth(FakeEb { _, _, _ -> JSONObject().put("url", "http://inseguro") }, "B", "PT", "s", DIRECT_REDIRECT_URL, 0L)
            fail("devia recusar um endereço sem https")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals("i-", directStatePrefix(true))
        assertEquals("p-", directStatePrefix(false))
    }

    @Test
    fun `sessão criada com o código e guardada no telemóvel`() {
        var sent: JSONObject? = null
        val eb = FakeEb { _, _, body ->
            sent = body
            JSONObject().put("session_id", "sessao-1").put("access", JSONObject().put("valid_until", "2027-06-01T10:00:00.000000+00:00"))
                .put("accounts", JSONArray()
                    .put(JSONObject().put("uid", "conta-1").put("account_id", JSONObject().put("iban", "PT50000201231234567890154")).put("name", "Conta à ordem"))
                    .put(JSONObject().put("uid", "conta-2").put("product", "Poupança").put("account_id", JSONObject.NULL))
                    .put(JSONObject().put("name", "sem uid")))
        }
        val session = ebCreateSession(eb, "codigo-do-banco", "Millennium BCP", 1000L)
        assertEquals("codigo-do-banco", sent!!.getString("code"))
        assertEquals("sessao-1", session.sessionId)
        assertEquals(listOf("conta-1", "conta-2"), session.accounts.map { it.uid })
        assertEquals("PT50000201231234567890154", session.accounts[0].iban)
        assertEquals("Poupança", session.accounts[1].name)
        assertNull(session.accounts[1].iban)
        assertEquals("Millennium BCP", session.accounts[0].aspsp)
        assertEquals("2027-06-01T10:00:00.000000+00:00", session.accounts[0].validUntil)
        // Ida e volta pelas preferências.
        assertEquals(listOf(session), sessionsFromJson(sessionsToJson(listOf(session))))
        assertEquals(emptyList<DirectSession>(), sessionsFromJson(null))
        assertEquals(emptyList<DirectSession>(), sessionsFromJson("não é json"))
    }

    @Test
    fun `sessões expiradas saem e as contas não se repetem`() {
        val now = 1_765_000_000_000L // 2025-12-06T05:46:40Z
        val antiga = DirectSession("a", "Banco A", "2025-12-01T00:00:00Z", listOf(BankAccountInfo("c1", null, "A", "Banco A", null)), 1L)
        val ontem = DirectSession("b", "Banco B", "2025-12-05T12:00:00Z", listOf(BankAccountInfo("c2", null, "B antiga", "Banco B", null)), 2L)
        val nova = DirectSession("c", "Banco B", "2026-06-01T00:00:00Z", listOf(BankAccountInfo("c2", null, "B nova", "Banco B", null), BankAccountInfo("c3", null, "C", "Banco B", null)), 3L)
        val semValidade = DirectSession("d", "Banco D", null, emptyList(), now - 182L * 86400000L)
        val active = activeSessions(listOf(antiga, ontem, nova, semValidade), now)
        assertEquals(listOf("b", "c"), active.map { it.sessionId })
        assertEquals(listOf("B nova", "C"), directAccounts(active).map { it.name })
    }

    @Test
    fun `movimentos convertidos como no Worker`() {
        val despesa = ebTransaction(tx("status" to "BOOK", "transaction_amount" to amount("12.34"), "credit_debit_indicator" to "DBIT",
            "booking_date" to "2026-12-05", "transaction_date" to "2026-12-04", "remittance_information" to JSONArray().put("COMPRA").put("  PINGO   DOCE "),
            "entry_reference" to "ref-1"))!!
        assertEquals(BankTransaction("ref-1", "2026-12-04", -12.34, "COMPRA PINGO DOCE", false, "2026-12-05"), despesa)
        val receita = ebTransaction(tx("status" to "PDNG", "transaction_amount" to amount("1500"), "credit_debit_indicator" to "CRDT",
            "value_date" to "2026-12-01", "debtor" to JSONObject().put("name", "Empresa SA"), "transaction_id" to "t-9"))!!
        assertEquals(BankTransaction("t-9", "2026-12-01", 1500.0, "Empresa SA", true, "2026-12-01"), receita)
        // Sem texto: nome de quem recebe, depois o tipo de movimento, depois "Movimento".
        assertEquals("Loja", ebTransaction(tx("transaction_amount" to amount("1"), "credit_debit_indicator" to "DBIT", "booking_date" to "2026-12-01", "creditor" to JSONObject().put("name", "Loja")))!!.description)
        assertEquals("Levantamento", ebTransaction(tx("transaction_amount" to amount("1"), "booking_date" to "2026-12-01", "bank_transaction_code" to JSONObject().put("description", "Levantamento")))!!.description)
        assertEquals("Movimento", ebTransaction(tx("transaction_amount" to amount("1"), "booking_date" to "2026-12-01", "remittance_information" to "   "))!!.description)
        // Rejeitados, sem valor, valor zero ou sem data: não entram.
        assertNull(ebTransaction(tx("status" to "RJCT", "transaction_amount" to amount("1"), "booking_date" to "2026-12-01")))
        assertNull(ebTransaction(tx("transaction_amount" to amount("0"), "booking_date" to "2026-12-01")))
        assertNull(ebTransaction(tx("transaction_amount" to amount("abc"), "booking_date" to "2026-12-01")))
        assertNull(ebTransaction(tx("transaction_amount" to amount("5"))))
        assertNull(ebTransaction(tx("transaction_amount" to amount("5"), "booking_date" to "31/12/2026")))
    }

    @Test
    fun `movimentos em várias páginas e sem data de fim se o banco a recusar`() {
        val eb = FakeEb { _, path, _ ->
            when {
                path.contains("date_to=") -> throw EnableBankingError(400, "data de fim recusada")
                !path.contains("continuation_key") -> JSONObject().put("continuation_key", "página 2").put("transactions", JSONArray()
                    .put(tx("transaction_amount" to amount("3"), "credit_debit_indicator" to "DBIT", "booking_date" to "2026-12-02", "entry_reference" to "a"))
                    .put(tx("status" to "RJCT", "transaction_amount" to amount("3"), "booking_date" to "2026-12-02")))
                else -> JSONObject().put("continuation_key", JSONObject.NULL).put("transactions", JSONArray()
                    .put(tx("transaction_amount" to amount("7"), "credit_debit_indicator" to "CRDT", "booking_date" to "2026-12-03", "entry_reference" to "b")))
            }
        }
        val result = ebTransactions(eb, "conta/1", "2026-12-10", "2026-12-06", "2026-12-16")
        assertEquals(listOf("a", "b"), result.transactions.map { it.id })
        assertEquals(3, result.raw)
        assertEquals(listOf(
            "GET" to "/accounts/conta%2F1/transactions?date_from=2026-12-06&date_to=2026-12-16",
            "GET" to "/accounts/conta%2F1/transactions?date_from=2026-12-06",
            "GET" to "/accounts/conta%2F1/transactions?date_from=2026-12-06&continuation_key=p%C3%A1gina+2"
        ), eb.calls)
        // Outros erros não são escondidos.
        try {
            ebTransactions(FakeEb { _, _, _ -> throw EnableBankingError(401, "chave recusada") }, "c", "2026-12-01", "2026-12-06", "2026-12-16")
            fail("devia lançar o erro")
        } catch (e: EnableBankingError) {
            assertEquals(401, e.status)
        }
    }

    @Test
    fun `mensagens de erro da Enable Banking`() {
        assertTrue(enableBankingErrorMessage(401, JSONObject().put("message", "Invalid JWT")).let { it.contains("certificado") && it.contains("Invalid JWT") })
        assertTrue(enableBankingErrorMessage(429, null).contains("amanhã"))
        assertEquals("Enable Banking: Wrong ASPSP name", enableBankingErrorMessage(422, JSONObject().put("detail", "Wrong ASPSP name")))
        assertEquals("A Enable Banking respondeu com erro (500).", enableBankingErrorMessage(500, JSONObject()))
    }
}
