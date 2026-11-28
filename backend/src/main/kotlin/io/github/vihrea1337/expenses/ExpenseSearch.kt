package io.github.vihrea1337.expenses

/*
 * Поиск по тратам и разбор тегов — общие правила для Telegram-бота.
 * Логика поиска та же, что в веб-версии (matchesTagFilter в static/index.html),
 * чтобы «найти еда» в боте и «еда» в поиске на сайте давали один и тот же результат.
 * Чистые функции без базы — поэтому их легко проверить тестами (ExpenseSearchTest).
 */

/**
 * Подходит ли трата под поисковый запрос.
 *  - Без учёта регистра и по части слова: «коф» найдёт «кофе», «ЕДА» — категорию ИИ «еда».
 *  - Ищем в названии траты, категории от ИИ, теге и заметке.
 *  - Запрос, начинающийся с «#», ищет только по тегам: «#свид» → тег «свидание»;
 *    просто «#» — все траты с любым тегом.
 *  - Пустой запрос подходит под всё.
 */
fun matchesQuery(e: Expense, query: String): Boolean {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return true
    if (q.startsWith("#")) {
        val t = q.removePrefix("#")
        val tag = e.tag?.lowercase() ?: return false
        return t.isEmpty() || tag.contains(t)
    }
    return listOfNotNull(e.category, e.categoryGroup, e.tag, e.note)
        .any { it.lowercase().contains(q) }
}

/**
 * Вынуть тег из сообщения боту: «кино 500 #свидание» → («кино 500», «свидание»).
 * Слова с «#» убираются из текста (иначе общий парсер «категория сумма» не найдёт сумму
 * последним словом); тегом становится первое из них. Одиночный «#» тегом не считается.
 * Тега нет — возвращаем текст как есть и null.
 */
fun splitTag(text: String): Pair<String, String?> {
    val words = text.trim().split(Regex("\\s+"))
    val tags = words.filter { it.startsWith("#") && it.length > 1 }
    if (tags.isEmpty()) return text.trim() to null
    val rest = words.filterNot { it.startsWith("#") }.joinToString(" ")
    return rest to tags.first().removePrefix("#").take(50) // tag в базе — до 50 символов
}
