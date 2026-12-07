package io.github.vihrea1337.expenses

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.transactions.transaction
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Проверяем единый формат ошибок API (ApiErrors.kt): на любую ошибку /api/… сервер
 * отвечает правильным HTTP-кодом и JSON [ErrorResponse] с машинным кодом.
 * База — H2 в памяти (та же, что в DbRepositoryTest), чтобы был настоящий токен.
 */
class ApiErrorsTest {

    companion object {
        private val db by lazy {
            Database.connect("jdbc:h2:mem:expenses_test;DB_CLOSE_DELAY=-1", driver = "org.h2.Driver")
        }
    }

    private lateinit var token: String

    @BeforeTest
    fun setup() {
        db
        transaction {
            SchemaUtils.create(Expenses, Settings, Users)
            Expenses.deleteAll()
            Settings.deleteAll()
            Users.deleteAll()
        }
        token = UserRepository.create("Тест ошибок").token
    }

    /** Разобрать тело ответа как ErrorResponse — заодно проверяет, что это валидный JSON. */
    private suspend fun HttpResponse.error(): ErrorResponse =
        Json.decodeFromString(ErrorResponse.serializer(), bodyAsText())

    @Test
    fun `без токена — 401 с кодом unauthorized`() = testApplication {
        application { module() }

        val response = client.get("/api/expenses")

        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertEquals(ApiErrorCode.UNAUTHORIZED, response.error().error)
    }

    @Test
    fun `некорректный id — 400 с кодом invalid_id`() = testApplication {
        application { module() }

        val response = client.delete("/api/expenses/не-uuid") { bearerAuth(token) }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        val body = response.error()
        assertEquals(ApiErrorCode.INVALID_ID, body.error)
        assertTrue(body.message.isNotBlank())
    }

    @Test
    fun `несуществующая трата — 404 с кодом not_found`() = testApplication {
        application { module() }

        val response = client.delete("/api/expenses/${UUID.randomUUID()}") { bearerAuth(token) }

        assertEquals(HttpStatusCode.NotFound, response.status)
        assertEquals(ApiErrorCode.NOT_FOUND, response.error().error)
    }

    @Test
    fun `некорректный since — 400 с кодом invalid_since`() = testApplication {
        application { module() }

        val response = client.get("/api/expenses/changes?since=вчера") { bearerAuth(token) }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals(ApiErrorCode.INVALID_SINCE, response.error().error)
    }

    @Test
    fun `битый JSON в теле — 400, а не 500`() = testApplication {
        application { module() }

        val response = client.post("/api/expenses") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody("{это не json")
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals(ApiErrorCode.BAD_REQUEST, response.error().error)
    }

    @Test
    fun `неизвестный путь API — 404 в JSON, а страница сайта — без JSON`() = testApplication {
        application { module() }

        val api = client.get("/api/nothing-here") { bearerAuth(token) }
        assertEquals(HttpStatusCode.NotFound, api.status)
        assertEquals(ApiErrorCode.NOT_FOUND, api.error().error)

        val page = client.get("/no-such-page.html")
        assertEquals(HttpStatusCode.NotFound, page.status)
        assertFalse(page.bodyAsText().contains(ApiErrorCode.NOT_FOUND))
    }
}
