package io.github.vihrea1337.expenses

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.application.log
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.respond

/**
 * Обработка ошибок API — реализация раздела 2.2 CONTRIBUTING.md.
 *
 * Раньше сервер отвечал на ошибки вразнобой: где-то пустым телом, где-то голым текстом
 * («Некорректный id»), а непойманное исключение превращалось в 500 без объяснений.
 * Теперь любой неуспешный ответ /api/… — это JSON [ErrorResponse] с машинным кодом и
 * текстом на русском.
 */

/** Машинные коды ошибок. Клиенты могут на них опираться — поэтому меняем только добавлением. */
object ApiErrorCode {
    const val BAD_REQUEST = "bad_request"
    const val INVALID_ID = "invalid_id"
    const val INVALID_SINCE = "invalid_since"
    const val UNAUTHORIZED = "unauthorized"
    const val NOT_FOUND = "not_found"
    const val INTERNAL_ERROR = "internal_error"
}

/** Ответить ошибкой в едином формате. Используется в маршрутах для ожидаемых ошибок. */
suspend fun ApplicationCall.respondError(status: HttpStatusCode, error: String, message: String) {
    respond(status, ErrorResponse(error = error, message = message))
}

/**
 * Подключить общий обработчик ошибок (плагин StatusPages).
 *
 * Он срабатывает в двух случаях:
 * 1) в обработчике запроса вылетело исключение — ловим его здесь, а не в каждом маршруте;
 * 2) маршрут или проверка токена ответили «голым» статусом (401, 404) без тела — дописываем
 *    к ним тело [ErrorResponse].
 */
fun Application.configureErrorHandling() {
    install(StatusPages) {
        // Битый JSON в теле, не те типы полей и т.п. — виноват клиент, это 400, а не 500.
        exception<BadRequestException> { call, _ ->
            call.respondError(
                HttpStatusCode.BadRequest,
                ApiErrorCode.BAD_REQUEST,
                "Некорректный запрос: проверьте параметры и тело запроса",
            )
        }

        // Всё остальное — непредвиденная ошибка на нашей стороне. Подробности (стек) пишем
        // в лог сервера, а клиенту — нейтральный текст: внутреннее устройство наружу не отдаём.
        exception<Throwable> { call, cause ->
            call.application.log.error(
                "Необработанная ошибка: ${call.request.httpMethod.value} ${call.request.path()}",
                cause,
            )
            call.respondError(
                HttpStatusCode.InternalServerError,
                ApiErrorCode.INTERNAL_ERROR,
                "Внутренняя ошибка сервера, попробуйте позже",
            )
        }

        // 401 отдаёт плагин авторизации сам, без тела, — добавляем понятное объяснение.
        status(HttpStatusCode.Unauthorized) { call, _ ->
            call.respondError(
                HttpStatusCode.Unauthorized,
                ApiErrorCode.UNAUTHORIZED,
                "Нужен действующий токен: заголовок Authorization: Bearer <токен>",
            )
        }

        // 404 переделываем только для API. Для страниц сайта (/, /install.html…) оставляем
        // обычный ответ — браузеру JSON вместо страницы не нужен.
        status(HttpStatusCode.NotFound) { call, _ ->
            if (call.request.path().startsWith("/api/")) {
                call.respondError(HttpStatusCode.NotFound, ApiErrorCode.NOT_FOUND, "Не найдено")
            }
        }
    }
}
