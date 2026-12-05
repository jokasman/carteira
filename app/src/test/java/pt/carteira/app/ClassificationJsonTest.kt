package pt.carteira.app

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/**
 * Ficheiros de pedido e resposta da classificação partilhada (esquema versão 2).
 * As mesmas regras existem no Worker (cloudflare/classification-api/src/index.js), testadas com os mesmos exemplos.
 */
class ClassificationJsonTest {
    private val id = "8f0c7f4e-2c9b-4d6a-9e57-3b1d2a4c5e6f"

    private val request = ClassificationRequest(
        requestId = id,
        createdAt = 1_793_527_200_000,
        expenses = listOf(
            ClassificationRequestItem(1, 1_000, "COMPRA CONTINENTE", "Continente", 42.5,
                listOf(ClassificationBudgetOption(10, "Supermercado"), ClassificationBudgetOption(11, "Casa")), true, null),
            ClassificationRequestItem(2, 2_000, "CAFE", "Café", 7.5, emptyList(), false, 100),
            ClassificationRequestItem(3, 3_000, "FARMACIA", "Farmácia", 30.0, listOf(ClassificationBudgetOption(10, "Supermercado")), true, null)
        ),
        incomes = listOf(ClassificationRequestIncome(100, 4_000, "TRF DE ANA", "Ana", 22.5, false, listOf(2)))
    )

    private val response = ClassificationResponse(
        requestId = id,
        assignments = listOf(ClassificationResponseAssignment(1, 10), ClassificationResponseAssignment(3, 10)),
        settlements = listOf(ClassificationResponseSettlement(100, listOf(2), listOf(ClassificationResponseExpensePartRef(3, 1)))),
        expenseSplits = listOf(
            ClassificationResponseExpenseSplit(3, listOf(
                ClassificationResponseExpensePart("Medicamentos", 15.0, 10),
                ClassificationResponseExpensePart("Parte da Ana", 15.0, null)
            ))
        )
    )

    private fun rejects(message: String, parse: () -> Unit) {
        try {
            parse()
            fail("devia recusar com \"$message\"")
        } catch (e: RuntimeException) {
            assertEquals(message, e.message)
        }
    }

    private fun rejectsRequest(message: String, request: ClassificationRequest) =
        rejects(message) { parseClassificationRequest(request.toJson().toString()) }

    private fun rejectsResponse(message: String, response: ClassificationResponse) =
        rejects(message) { parseClassificationResponse(response.toJson().toString()) }

    @Test
    fun `pedido e resposta sobrevivem à ida e volta em JSON`() {
        assertEquals(request, parseClassificationRequest(request.toJson().toString()))
        assertEquals(response, parseClassificationResponse(response.toJson().toString()))
    }

    @Test
    fun `identificador em maiúsculas é aceite e normalizado`() {
        val upper = request.copy(requestId = id.uppercase())
        assertEquals(id, parseClassificationRequest(upper.toJson().toString()).requestId)
        rejectsRequest("O identificador do pedido é inválido.", request.copy(requestId = "pedido-1"))
        rejectsResponse("O identificador do pedido é inválido.", response.copy(requestId = ""))
    }

    @Test
    fun `pedidos inválidos são recusados`() {
        rejects("Este ficheiro não é um pedido Carteira válido.") {
            parseClassificationRequest(request.toJson().put("schema", "outro").toString())
        }
        rejects("A versão deste pedido não é compatível com a Carteira.") {
            parseClassificationRequest(request.toJson().put("version", 1).toString())
        }
        val first = request.expenses[0]
        rejectsRequest("O pedido deve conter entre 1 e 500 movimentos.", request.copy(expenses = emptyList(), incomes = emptyList()))
        rejectsRequest("O pedido deve conter entre 1 e 500 movimentos.", request.copy(
            expenses = (1L..501L).map { first.copy(transactionId = it) }, incomes = emptyList()
        ))
        rejectsRequest("O pedido contém um movimento inválido ou repetido.", request.copy(expenses = request.expenses + first))
        rejectsRequest("O pedido contém um movimento inválido ou repetido.", request.copy(
            incomes = request.incomes + request.incomes[0].copy(transactionId = 1, previousExpenseIds = emptyList(), active = true)
        ))
        rejectsRequest("O pedido contém um valor inválido.", request.copy(expenses = listOf(first.copy(amount = 0.001))))
        rejectsRequest("O pedido contém uma opção de orçamento inválida.", request.copy(
            expenses = listOf(first.copy(budgets = first.budgets + first.budgets[0]))
        ))
        rejectsRequest("O pedido contém uma despesa num estado inválido.", request.copy(expenses = listOf(first.copy(active = false))))
        rejectsRequest("Falta no pedido a receita associada a uma despesa.", request.copy(incomes = emptyList()))
        rejectsRequest("A ligação de uma despesa liquidada é inconsistente.", request.copy(
            incomes = listOf(request.incomes[0].copy(previousExpenseIds = listOf(3)))
        ))
        rejectsRequest("As despesas já liquidadas não correspondem à receita do pedido.", request.copy(
            incomes = listOf(request.incomes[0].copy(previousExpenseIds = listOf(2, 3)))
        ))
        rejectsRequest("A receita está num estado inválido para liquidação.", request.copy(
            incomes = listOf(request.incomes[0].copy(active = true))
        ))
    }

    @Test
    fun `respostas inválidas são recusadas`() {
        rejects("Este ficheiro não é uma resposta de classificação válida.") {
            parseClassificationResponse(response.toJson().put("schema", CLASSIFICATION_REQUEST_SCHEMA).toString())
        }
        rejectsResponse("A resposta não contém alterações válidas.", response.copy(
            assignments = emptyList(), settlements = emptyList(), expenseSplits = emptyList()
        ))
        rejectsResponse("A resposta contém uma classificação inválida ou repetida.", response.copy(
            assignments = response.assignments + ClassificationResponseAssignment(1, 11)
        ))
        rejectsResponse("Uma despesa foi repetida ou usada em mais de uma decisão.", response.copy(
            settlements = listOf(ClassificationResponseSettlement(100, listOf(1)))
        ))
        rejectsResponse("Uma liquidação precisa de pelo menos uma despesa ou parcela.", response.copy(
            settlements = listOf(ClassificationResponseSettlement(100, emptyList()))
        ))
        rejectsResponse("Uma parcela foi repetida ou usada em mais de uma liquidação.", response.copy(
            settlements = listOf(ClassificationResponseSettlement(100, listOf(2), listOf(ClassificationResponseExpensePartRef(3, 2))))
        ))
        val split = response.expenseSplits[0]
        rejectsResponse("Uma despesa dividida tem de conter duas partes.", response.copy(
            expenseSplits = listOf(split.copy(parts = split.parts + split.parts[1]))
        ))
        rejectsResponse("A classificação da despesa dividida é inconsistente.", response.copy(
            assignments = listOf(ClassificationResponseAssignment(1, 10), ClassificationResponseAssignment(3, 11))
        ))
        rejectsResponse("A resposta contém uma parte de despesa inválida.", response.copy(
            expenseSplits = listOf(split.copy(parts = listOf(split.parts[0], split.parts[1].copy(amount = 0.0))))
        ))
        rejectsResponse("A liquidação refere uma parcela que não foi dividida na resposta.", response.copy(expenseSplits = emptyList()))
        rejectsResponse("Só é possível liquidar parcelas sem orçamento, individualmente.", response.copy(
            settlements = listOf(ClassificationResponseSettlement(100, listOf(2), listOf(ClassificationResponseExpensePartRef(3, 0))))
        ))
    }
}
