package io.github.vihrea1337.expenses

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Тесты поиска по тратам (matchesQuery) и разбора тега из сообщения боту (splitTag). */
class ExpenseSearchTest {

    private fun expense(
        category: String,
        group: String? = null,
        tag: String? = null,
        note: String? = null,
    ) = Expense(id = "id", amount = 100.0, category = category, note = note, createdAt = "2026-11-28T10:00:00", categoryGroup = group, tag = tag)

    private val coffee = expense("Кофе", group = "еда")
    private val bus = expense("автобус", group = "транспорт")
    private val date = expense("кино", group = "развлечения", tag = "свидание", note = "с друзьями")

    @Test
    fun `ищет по категории ИИ без учёта регистра`() {
        assertTrue(matchesQuery(coffee, "ЕДА"))
        assertTrue(matchesQuery(bus, "транспорт"))
        assertFalse(matchesQuery(coffee, "транспорт"))
    }

    @Test
    fun `ищет по части названия, тегу и заметке`() {
        assertTrue(matchesQuery(coffee, "коф"))
        assertTrue(matchesQuery(date, "свид"))
        assertTrue(matchesQuery(date, "друзьями"))
        assertFalse(matchesQuery(bus, "xyz"))
    }

    @Test
    fun `запрос с решёткой ищет только по тегам`() {
        assertTrue(matchesQuery(date, "#свид"))
        assertFalse(matchesQuery(date, "#кино"), "название не тег")
        assertTrue(matchesQuery(date, "#"), "просто # — любая трата с тегом")
        assertFalse(matchesQuery(coffee, "#"))
    }

    @Test
    fun `пустой запрос подходит под всё`() {
        assertTrue(matchesQuery(coffee, "  "))
    }

    @Test
    fun `тег вынимается из сообщения, сумма остаётся последним словом`() {
        assertEquals("кино 500" to "свидание", splitTag("кино 500 #свидание"))
        assertEquals("кино с друзьями 500" to "др", splitTag("#др кино с друзьями 500"))
        val parsed = parseExpense(splitTag("такси 350 #поездка").first)
        assertEquals(350.0, parsed?.amount)
        assertEquals("такси", parsed?.category)
    }

    @Test
    fun `без тега текст не меняется, одиночная решётка — не тег`() {
        val (text, tag) = splitTag("кофе 200")
        assertEquals("кофе 200", text)
        assertNull(tag)
        assertNull(splitTag("кофе # 200").second)
    }
}

/** Формат сумм в ответах бота — как на сайте. */
class FormatMoneyTest {
    @Test
    fun `разряды через неразрывный пробел, копейки только если есть`() {
        assertEquals("200", formatMoney(200.0))
        assertEquals("70 027", formatMoney(70027.0))
        assertEquals("1 250,5", formatMoney(1250.5))
        assertEquals("99,05", formatMoney(99.05))
        assertEquals("0", formatMoney(0.0))
    }
}
