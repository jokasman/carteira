package pt.carteira.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Ligações que chegam de fora da app: regresso do banco e código do espelho no DebtMate. */
class ExternalLinksTest {
    @Test
    fun `regresso do banco traz o state e o código`() {
        assertEquals(
            BankReturn("abc_123-x", "c0d/e+=?&"),
            parseBankReturn("pt.jokasman.carteira://banco?state=abc_123-x&code=c0d%2Fe%2B%3D%3F%26")
        )
        // A ordem dos parâmetros e outros parâmetros não importam.
        assertEquals(BankReturn("s", "c"), parseBankReturn("pt.jokasman.carteira://banco?x=1&code=c&state=s"))
    }

    @Test
    fun `cada versão só aceita o regresso com o seu esquema`() {
        val independente = "pt.jokasman.carteira.independente"
        assertEquals(BankReturn("i-abc", "c"), parseBankReturn("$independente://banco?state=i-abc&code=c", independente))
        assertNull(parseBankReturn("pt.jokasman.carteira://banco?state=i-abc&code=c", independente))
        assertNull(parseBankReturn("$independente://banco?state=i-abc&code=c"))
    }

    @Test
    fun `outros endereços não são regresso do banco`() {
        assertNull(parseBankReturn(null))
        assertNull(parseBankReturn(""))
        assertNull(parseBankReturn("https://banco?state=s&code=c"))
        assertNull(parseBankReturn("pt.jokasman.carteira://outra?state=s&code=c"))
        assertNull(parseBankReturn("pt.jokasman.carteira://banco?state=s"))
        assertNull(parseBankReturn("pt.jokasman.carteira://banco?code=c"))
        assertNull(parseBankReturn("pt.jokasman.carteira://banco?state=&code=c"))
        assertNull(parseBankReturn("pt.jokasman.carteira://banco?state=" + "s".repeat(101) + "&code=c"))
        assertNull(parseBankReturn("pt.jokasman.carteira://banco?state=s&code=%ZZ"))
        assertNull(parseBankReturn("não é um endereço"))
    }

    @Test
    fun `código do espelho mostra o servidor para onde vão os dados`() {
        val link = parseMirrorCode("  https://debtmate.example.com/#abcdefghijklmnopqrstuvwxyz \n")!!
        assertEquals("https://debtmate.example.com", link.baseUrl)
        assertEquals("abcdefghijklmnopqrstuvwxyz", link.token)
        assertEquals("debtmate.example.com", link.host)
        assertEquals("api.example.com", parseMirrorCode("https://api.example.com/debtmate#abcdefghijklmnopqrstuvwxyz")!!.host)
    }

    @Test
    fun `códigos do espelho inválidos ou enganadores são recusados`() {
        val token = "#abcdefghijklmnopqrstuvwxyz"
        assertNull(parseMirrorCode("http://debtmate.example.com$token"))
        assertNull(parseMirrorCode("https://debtmate.example.com#curto"))
        assertNull(parseMirrorCode("https://debtmate.example.com#com espaços no meio"))
        assertNull(parseMirrorCode("https://debtmate.example.com"))
        assertNull(parseMirrorCode("#abcdefghijklmnopqrstuvwxyz"))
        // Parece o DebtMate, mas os dados iriam para outro.site.
        assertNull(parseMirrorCode("https://debtmate.example.com@outro.site$token"))
        assertNull(parseMirrorCode("https://outro.site?debtmate.example.com$token"))
        assertNull(parseMirrorCode("https://$token"))
    }
}
