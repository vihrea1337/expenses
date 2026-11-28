package io.github.vihrea1337.expenses

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Properties
import java.util.UUID
import kotlin.concurrent.thread

/*
 * Модели ответа Telegram. Telegram присылает JSON с ДЕСЯТКАМИ полей, а нам нужны единицы.
 * Мы описываем только нужные; всё остальное игнорируется (см. ignoreUnknownKeys ниже).
 */

@Serializable
data class TgResponse(val ok: Boolean, val result: List<TgUpdate> = emptyList())

@Serializable
data class TgUpdate(
    // В JSON поле называется "update_id" (с подчёркиванием), а в Kotlin принято "updateId".
    // @SerialName связывает имя из JSON с нашим именем поля.
    @SerialName("update_id") val updateId: Long,
    val message: TgMessage? = null,
    // Нажатие на inline-кнопку прилетает отдельным типом апдейта.
    @SerialName("callback_query") val callbackQuery: TgCallbackQuery? = null,
)

@Serializable
data class TgMessage(val chat: TgChat, val text: String? = null)

@Serializable
data class TgChat(val id: Long, @SerialName("first_name") val firstName: String? = null)

/** Нажатие на inline-кнопку: id (для ответа), message (в каком чате), data (что за кнопка). */
@Serializable
data class TgCallbackQuery(
    val id: String,
    val message: TgMessage? = null,
    val data: String? = null,
)

/*
 * Модели inline-клавиатуры — их мы ОТПРАВЛЯЕМ Telegram (в поле reply_markup).
 * text — надпись на кнопке, callback_data — что прилетит нам при нажатии.
 */
@Serializable
data class InlineKeyboardButton(val text: String, @SerialName("callback_data") val callbackData: String)

@Serializable
data class InlineKeyboardMarkup(@SerialName("inline_keyboard") val inlineKeyboard: List<List<InlineKeyboardButton>>)

/**
 * Описание команды бота для setMyCommands. Отправив этот список Telegram один раз при старте,
 * мы получаем встроенное меню команд: пользователь жмёт «/» — и видит подсказки со списком.
 * command — имя без ведущего "/" (только строчные буквы/цифры/подчёркивание), description — пояснение.
 */
@Serializable
data class BotCommand(val command: String, val description: String)

/** Прочитать токен из secrets.properties (ключ bot.token). Нет файла/ключа — вернёт null. */
private fun readTokenFromFile(): String? {
    val file = File("secrets.properties")
    if (!file.exists()) return null
    return Properties()
        .apply { file.inputStream().use { load(it) } }
        .getProperty("bot.token")
        ?.trim()
        ?.ifEmpty { null }
}

/**
 * Запуск бота. Токен — из переменной окружения BOT_TOKEN или из secrets.properties
 * (файл в .gitignore — в git не попадёт). Если токена нигде нет — бот не запускается,
 * но сам сервер продолжает работать.
 */
fun startBot() {
    // Токен ищем в двух местах по порядку:
    //   1) переменная окружения BOT_TOKEN — так задаём токен на боевом сервере (в systemd);
    //   2) файл secrets.properties (ключ bot.token) — удобно локально при разработке.
    // Если нигде нет — бот просто не запускается, а сам сервер работает как обычно.
    val token = System.getenv("BOT_TOKEN")?.trim()?.ifEmpty { null }
        ?: readTokenFromFile()
    if (token.isNullOrEmpty()) {
        println("Бот НЕ запущен: нет токена (ни BOT_TOKEN, ни bot.token в secrets.properties)")
        return
    }

    // Отдельный фоновый поток ("дорожка"), чтобы вечный опрос бота не блокировал HTTP-сервер.
    // isDaemon = true — поток сам по себе не держит программу живой: остановим сервер — погаснет и бот.
    thread(isDaemon = true, name = "telegram-bot") {
        runBlocking { botLoop(token) }
    }
    println("Бот запущен (long-polling).")
}

/**
 * Главный цикл бота (long-polling): бесконечно спрашиваем Telegram про новые сообщения
 * и на каждое отвечаем. Пока это "эхо" — повторяем присланный текст обратно.
 */
private suspend fun botLoop(token: String) {
    // HTTP-клиент — то, чем наш сервер САМ делает запросы к Telegram.
    val client = HttpClient(CIO) {
        // Разрешаем клиенту разбирать JSON-ответы Telegram в наши классы (TgResponse и т.д.).
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true })
        }
        // Долгий опрос ждёт до 30с; даём запас по времени, чтобы клиент не оборвал ожидание раньше.
        install(HttpTimeout) { requestTimeoutMillis = 60_000 }
    }

    val base = "https://api.telegram.org/bot$token"
    // Разово регистрируем меню команд (кнопка «/» в Telegram покажет подсказки).
    setBotCommands(client, base)
    // offset — "с какого сообщения продолжать". Указываем последний_update_id + 1, и Telegram
    // больше не присылает уже обработанные сообщения.
    var offset = 0L

    println("Бот: начинаю опрос Telegram…")
    while (true) {
        try {
            // getUpdates = "дай новые сообщения". timeout=30 включает long-polling:
            // Telegram держит ответ до 30 секунд, пока не появится сообщение
            // (это экономнее, чем долбить его короткими запросами каждую секунду).
            val response: TgResponse = client.get("$base/getUpdates") {
                parameter("offset", offset)
                parameter("timeout", 30)
            }.body()

            for (update in response.result) {
                // Сдвигаем offset, чтобы это сообщение больше не пришло повторно.
                offset = update.updateId + 1

                // 1) Нажатие на inline-кнопку.
                val callback = update.callbackQuery
                if (callback != null) {
                    answerCallback(client, base, callback.id) // убрать "часики" на кнопке
                    val chat = callback.message?.chat ?: continue
                    val user = UserRepository.findOrCreateByTelegram(chat.id, chat.firstName ?: "Пользователь")
                    sendMessage(client, base, chat.id, handleCallback(user.id, callback.data))
                    continue
                }

                // 2) Обычное текстовое сообщение.
                val message = update.message ?: continue // не сообщение — пропускаем
                val text = message.text ?: continue       // без текста (стикер/фото) — пропускаем
                // Бот сам заводит аккаунт этому Telegram-пользователю (или находит существующий).
                val user = UserRepository.findOrCreateByTelegram(message.chat.id, message.chat.firstName ?: "Пользователь")
                val lower = text.trim().lowercase()
                if (lower == "/start" || lower == "/menu" || lower == "меню") {
                    // Показываем меню с кнопками (с приветствием по имени аккаунта).
                    sendMenu(client, base, message.chat.id, "${user.displayName}, что показать?", mainMenu())
                } else {
                    sendMessage(client, base, message.chat.id, handleText(user, text))
                }
            }
        } catch (e: Exception) {
            // Сеть моргнула или Telegram недоступен — не падаем, ждём и пробуем снова.
            println("Бот: ошибка опроса — ${e.message}; повтор через 3с")
            delay(3000)
        }
    }
}

/** Отправка текстового сообщения в чат: chat_id — кому, text — что. */
private suspend fun sendMessage(client: HttpClient, base: String, chatId: Long, text: String) {
    // parameter(...) сам корректно кодирует текст (пробелы, кириллицу) для URL.
    client.get("$base/sendMessage") {
        parameter("chat_id", chatId)
        parameter("text", text)
    }
}

// Для кодирования клавиатуры (reply_markup) в JSON-строку.
private val botJson = Json { ignoreUnknownKeys = true }

/** Главное меню бота — кнопки под сообщением. callbackData прилетит нам при нажатии на кнопку. */
private fun mainMenu() = InlineKeyboardMarkup(
    listOf(
        listOf(
            InlineKeyboardButton("📋 Список", "list"),
            InlineKeyboardButton("💰 Итого", "total"),
        ),
        listOf(
            InlineKeyboardButton("📊 Категории", "stats"),
            InlineKeyboardButton("🎯 Бюджет", "budget"),
        ),
        listOf(
            InlineKeyboardButton("🔍 Поиск", "find"),
            InlineKeyboardButton("❓ Справка", "help"),
        ),
    ),
)

/** Что показать при нажатии кнопки (по её callback_data) — те же функции, что и у команд. */
private fun handleCallback(userId: UUID, data: String?): String = when (data) {
    "list" -> listText(userId)
    "total" -> totalText(userId)
    "stats" -> statsText(userId)
    "budget" -> budgetStatusText(userId)
    // Поиску нужен текст запроса — кнопка только подсказывает, как его написать.
    "find" -> findHintText()
    "help" -> helpText()
    else -> "Неизвестная кнопка."
}

/** Отправить сообщение с inline-клавиатурой (reply_markup передаётся JSON-строкой). */
private suspend fun sendMenu(
    client: HttpClient,
    base: String,
    chatId: Long,
    text: String,
    markup: InlineKeyboardMarkup,
) {
    client.get("$base/sendMessage") {
        parameter("chat_id", chatId)
        parameter("text", text)
        parameter("reply_markup", botJson.encodeToString(markup))
    }
}

/** Ответить на нажатие кнопки, чтобы Telegram убрал "часики" загрузки на ней. */
private suspend fun answerCallback(client: HttpClient, base: String, callbackId: String) {
    client.get("$base/answerCallbackQuery") {
        parameter("callback_query_id", callbackId)
    }
}

/**
 * Зарегистрировать список команд бота (setMyCommands). После этого в Telegram появляется
 * меню: пользователь нажимает «/» — и видит подсказки со всеми командами и их описанием.
 * Достаточно вызвать один раз при старте; Telegram запоминает список на своей стороне.
 * Ошибку молча гасим (runCatching) — если не удалось, бот всё равно работает как раньше.
 */
private suspend fun setBotCommands(client: HttpClient, base: String) {
    val commands = listOf(
        BotCommand("menu", "Кнопки: список, итого, категории, бюджет, поиск"),
        BotCommand("list", "Последние траты"),
        BotCommand("total", "Сколько потрачено: сегодня, неделя, месяц"),
        BotCommand("stats", "Траты по категориям за месяц"),
        BotCommand("find", "Поиск: /find кофе, /find еда, /find #тег"),
        BotCommand("undo", "Удалить последнюю трату"),
        BotCommand("budget", "Бюджет на месяц"),
        BotCommand("token", "Токен для входа в приложение и на сайт"),
        BotCommand("link", "Привязать бот к аккаунту приложения"),
        BotCommand("help", "Справка по командам"),
    )
    runCatching {
        client.get("$base/setMyCommands") {
            parameter("commands", botJson.encodeToString(commands))
        }
        println("Бот: меню команд зарегистрировано (setMyCommands).")
    }.onFailure { println("Бот: не удалось задать меню команд — ${it.message}") }
}

// Формат даты в ответах бота: "18.07 04:27".
private val dateFmt = DateTimeFormatter.ofPattern("dd.MM HH:mm")

/**
 * Формирует ответ бота на сообщение пользователя:
 *  - известная команда (/help, /list, /total или русское слово) — справка / список / сумма;
 *  - иначе пытаемся разобрать текст как трату ("кофе 200") и записать её в базу.
 */
private fun handleText(user: User, text: String): String {
    val userId = user.id
    val trimmed = text.trim()
    val lower = trimmed.lowercase()

    // Токен доступа — чтобы пользоваться этим же аккаунтом в приложении и на сайте.
    if (lower == "/token") {
        return "Твой токен доступа:\n${user.token}\n\n" +
            "Вставь его в приложении или на сайте — и увидишь там эти же траты.\n" +
            "Или наоборот: /link <токен из приложения> — привязать бот к тому аккаунту."
    }

    // Привязать бот к аккаунту из приложения/веба (объединить данные в один аккаунт).
    if (lower == "/link") {
        return "Пришли свой токен так: /link <токен>\n(токен виден в приложении и на сайте)"
    }
    if (lower.startsWith("/link ")) {
        val targetToken = trimmed.substringAfter(' ').trim()
        val tgId = user.telegramId ?: return "Не получилось определить твой Telegram."
        val target = UserRepository.findByToken(targetToken)
        return when {
            targetToken.isEmpty() -> "Пришли так: /link <токен>"
            target == null -> "Токен не найден. Проверь и пришли ещё раз: /link <токен>"
            target.id == user.id -> "Этот аккаунт уже привязан к тебе."
            target.telegramId != null -> "Этот аккаунт уже привязан к другому Telegram."
            else -> {
                UserRepository.linkTelegram(fromUserId = user.id, toUserId = target.id, telegramId = tgId)
                "✅ Готово! Теперь бот работает с аккаунтом «${target.displayName}». Данные объединены."
            }
        }
    }

    // Бюджет: "/budget" или "бюджет" — показать статус; "бюджет 30000" — задать лимит.
    if (lower == "/budget" || lower == "бюджет") return budgetStatusText(userId)
    if (lower.startsWith("бюджет ") || lower.startsWith("/budget ")) {
        val value = trimmed.substringAfter(' ').trim().replace(',', '.').toDoubleOrNull()
        return if (value != null && value > 0) {
            UserRepository.setBudget(userId, value)
            "✅ Бюджет на месяц: ${formatMoney(value)} ₽"
        } else {
            "Не понял сумму бюджета. Пример: бюджет 30000"
        }
    }

    // Поиск: "/find кофе", "найти еда", "поиск #свидание" — те же правила, что на сайте (matchesQuery).
    val findPrefixes = listOf("/find", "найти", "поиск")
    if (lower in findPrefixes) return findHintText()
    findPrefixes.firstOrNull { lower.startsWith("$it ") }?.let { prefix ->
        return searchText(userId, trimmed.substring(prefix.length).trim())
    }

    // Удалить последнюю трату — если ошибся при вводе в боте.
    if (lower == "/undo" || lower == "отмена" || lower == "отменить") return undoText(userId)

    return when (lower) {
        "/start", "/help", "помощь", "старт" -> helpText()
        "/list", "список", "траты" -> listText(userId)
        "/total", "итого", "сумма", "сколько" -> totalText(userId)
        "/stats", "статистика", "категории" -> statsText(userId)
        else -> {
            // Тег пишется через решётку в любом месте: «кино 500 #свидание».
            val (rest, tag) = splitTag(trimmed)
            val new = parseExpense(rest)?.copy(tag = tag)
            if (new == null) {
                "Не понял 🤔 Напиши категорию и сумму, например: кофе 200\n(справка — /help)"
            } else {
                val saved = ExpenseRepository.add(userId, new)
                // Обобщённую категорию проставит ИИ в фоне.
                Classifier.scheduleClassification(saved.id, saved.category)
                val tagText = saved.tag?.let { " #$it" } ?: ""
                "✅ Записал: ${saved.category} — ${formatMoney(saved.amount)} ₽$tagText\n" +
                    "Категорию определит ИИ (видно в /list). Ошибся — /undo"
            }
        }
    }
}

/** Подсказка, как искать (кнопка «🔍 Поиск» и команда без запроса). */
private fun findHintText(): String = """
    🔍 Напиши, что найти:
    найти кофе — по названию
    найти еда — по категории
    найти #свидание — по тегу
    (то же самое: /find кофе)
""".trimIndent()

/** Результат поиска: сколько найдено, на какую сумму, и последние совпадения. */
private fun searchText(userId: UUID, query: String): String {
    if (query.isBlank()) return findHintText()
    val found = ExpenseRepository.all(userId)
        .filter { matchesQuery(it, query) }
        .sortedByDescending { it.createdAt }
    if (found.isEmpty()) return "По запросу «$query» ничего не нашлось."
    val shown = found.take(15)
    val lines = shown.joinToString("\n") { expenseLine(it) }
    val tail = if (found.size > shown.size) "\n… показаны ${shown.size} из ${found.size}" else ""
    return "🔍 «$query»: ${found.size} трат на ${formatMoney(found.sumOf { it.amount })} ₽\n\n$lines$tail"
}

/** Удалить самую свежую трату пользователя (мягкое удаление — как кнопка ✕ на сайте). */
private fun undoText(userId: UUID): String {
    val last = ExpenseRepository.all(userId).maxByOrNull { it.createdAt }
        ?: return "Удалять нечего — трат пока нет."
    val ok = ExpenseRepository.delete(userId, UUID.fromString(last.id))
    return if (ok) {
        "🗑 Удалил: ${last.category} — ${formatMoney(last.amount)} ₽ (${formatDate(last.createdAt)})"
    } else {
        "Не получилось удалить, попробуй ещё раз."
    }
}

/** Строка траты в списках: «• кофе — 200 ₽ · еда #тег (28.11 08:13)». */
private fun expenseLine(e: Expense): String {
    val group = e.categoryGroup?.let { " · $it" } ?: ""
    val tag = e.tag?.let { " #$it" } ?: ""
    return "• ${e.category} — ${formatMoney(e.amount)} ₽$group$tag (${formatDate(e.createdAt)})"
}

/** Текст справки (/help, /start). */
private fun helpText(): String = """
    Привет! Я записываю твои траты 💸

    Просто напиши категорию и сумму, например:
    кофе 200
    такси до дома 350
    кино 500 #свидание — с тегом

    Команды:
    /menu — кнопки (список, итого, категории, бюджет, поиск)
    /list — последние траты
    /total — сколько потрачено: сегодня, неделя, месяц
    /stats — траты по категориям за месяц
    /find — поиск: найти кофе, найти еда, найти #тег
    /undo — удалить последнюю трату
    /budget — бюджет на месяц (задать: бюджет 30000)
    /token — токен для входа в приложение/на сайт
    /link — привязать бот к аккаунту (/link токен)
    /help — эта справка

    📱 Приложение для Android и веб-версия: $PUBLIC_URL/install.html
    Конфиденциальность: $PUBLIC_URL/privacy.html
""".trimIndent()

/**
 * Публичный адрес сервиса — для ссылок в справке бота. Задаётся переменной окружения
 * PUBLIC_URL (без "/" в конце); если её нет — текущий боевой адрес.
 */
private val PUBLIC_URL: String =
    System.getenv("PUBLIC_URL")?.trim()?.trimEnd('/')?.ifEmpty { null }
        ?: "https://vihreaexpenses.duckdns.org:34443"

/** Список последних (до 10) трат. */
private fun listText(userId: UUID): String {
    val all = ExpenseRepository.all(userId).sortedByDescending { it.createdAt }
    if (all.isEmpty()) return "Пока трат нет. Напиши, например: кофе 200"
    val shown = all.take(10)
    val lines = shown.joinToString("\n") { expenseLine(it) }
    val tail = if (all.size > shown.size) "\n… показаны ${shown.size} из ${all.size}" else ""
    return "Последние траты:\n$lines$tail"
}

/** Дата траты (без времени) или null, если строка не разобралась. */
private fun expenseDate(e: Expense): LocalDate? = runCatching { LocalDate.parse(e.createdAt.take(10)) }.getOrNull()

/**
 * Итоги по периодам — те же, что на сайте: сегодня, неделя (последние 7 дней),
 * текущий календарный месяц (как в бюджете) и за всё время.
 */
private fun totalText(userId: UUID): String {
    val all = ExpenseRepository.all(userId)
    if (all.isEmpty()) return "Пока трат нет. Напиши, например: кофе 200"
    val today = LocalDate.now()
    val weekStart = today.minusDays(6)
    fun sum(pred: (LocalDate) -> Boolean) = all.filter { e -> expenseDate(e)?.let(pred) ?: false }
    val day = sum { it == today }
    val week = sum { !it.isBefore(weekStart) }
    val month = sum { it.year == today.year && it.monthValue == today.monthValue }
    fun line(title: String, list: List<Expense>) = "$title: ${formatMoney(list.sumOf { it.amount })} ₽ (${list.size} трат)"
    return listOf(
        "💰 Потрачено",
        line("Сегодня", day),
        line("За 7 дней", week),
        line("В ${monthName(today)}", month),
        line("Всего", all),
    ).joinToString("\n")
}

/** «ноябре», «марте» — месяц в предложном падеже для «В ноябре». */
private fun monthName(d: LocalDate): String = listOf(
    "январе", "феврале", "марте", "апреле", "мае", "июне",
    "июле", "августе", "сентябре", "октябре", "ноябре", "декабре",
)[d.monthValue - 1]

/**
 * Разбивка трат по обобщённым категориям (от ИИ) с суммой и долей в процентах — за текущий
 * месяц, как на сайте по умолчанию. Если в этом месяце трат ещё нет — за всё время.
 */
private fun statsText(userId: UUID): String {
    val everything = ExpenseRepository.all(userId)
    if (everything.isEmpty()) return "Пока трат нет. Напиши, например: кофе 200"
    val today = LocalDate.now()
    val thisMonth = everything.filter { e ->
        expenseDate(e)?.let { it.year == today.year && it.monthValue == today.monthValue } ?: false
    }
    val (all, period) = if (thisMonth.isNotEmpty()) thisMonth to "в ${monthName(today)}" else everything to "за всё время"
    val total = all.sumOf { it.amount }
    val byGroup = all
        .groupBy { it.categoryGroup ?: "без категории" }
        .map { (group, list) -> group to list.sumOf { it.amount } }
        .sortedByDescending { it.second }
        .take(10)
    val lines = byGroup.joinToString("\n") { (group, sum) ->
        val percent = if (total > 0) Math.round(sum / total * 100) else 0
        "• $group — ${formatMoney(sum)} ₽ ($percent%)"
    }
    return "📊 Траты по категориям $period (всего ${formatMoney(total)} ₽):\n$lines"
}

/** Статус месячного бюджета: лимит, потрачено в этом месяце, остаток/перерасход. */
private fun budgetStatusText(userId: UUID): String {
    val budget = UserRepository.getBudget(userId)
        ?: return "Бюджет на месяц не задан. Задай так: бюджет 30000"
    val spent = currentMonthSpent(userId)
    val left = budget - spent
    val tail = if (left >= 0) {
        "Осталось: ${formatMoney(left)} ₽"
    } else {
        "Перерасход: ${formatMoney(-left)} ₽ ⚠️"
    }
    return "Бюджет на месяц: ${formatMoney(budget)} ₽\n" +
        "Потрачено в этом месяце: ${formatMoney(spent)} ₽\n$tail"
}

/** Сумма трат за текущий календарный месяц (с 1-го числа). */
private fun currentMonthSpent(userId: UUID): Double {
    val now = LocalDate.now()
    return ExpenseRepository.all(userId)
        .filter {
            runCatching {
                val d = LocalDate.parse(it.createdAt.take(10))
                d.year == now.year && d.monthValue == now.monthValue
            }.getOrDefault(false)
        }
        .sumOf { it.amount }
}

/**
 * 200.0 -> "200", 149.5 -> "149,5", 70027.0 -> "70 027" — как на сайте: разряды через
 * неразрывный пробел (число не разорвётся переносом строки), копейки — только если есть.
 */
internal fun formatMoney(v: Double): String {
    val rounded = Math.round(v * 100) / 100.0
    val whole = kotlin.math.floor(rounded).toLong()
    val grouped = whole.toString().reversed().chunked(3).joinToString(" ").reversed()
    val cents = Math.round((rounded - whole) * 100)
    return if (cents == 0L) grouped else grouped + "," + cents.toString().padStart(2, '0').trimEnd('0')
}

/** ISO-строка времени -> "18.07 04:27". */
private fun formatDate(iso: String): String =
    runCatching { LocalDateTime.parse(iso).format(dateFmt) }.getOrDefault(iso.take(16))
