package pw.binom.db.orm

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import org.junit.jupiter.api.Test
import pw.binom.db.ColumnType
import pw.binom.db.ResultSet
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Замер полного пути [ResultSetDecoder] на фейковом `ResultSet`.
 *
 * Меряем именно декодер: фейк сам ничего не аллоцирует, поэтому в цифру
 * попадают только лямбды/строки/`runCatching` самого декодера. Настоящий
 * ResultSet тянет нативный вызов, и шум перекрыл бы измеряемое.
 *
 * Результат печатается, а не проверяется: цель — число до и после правки,
 * а не assert.
 */
class DecoderRealPathBenchmark {

    @Serializable
    data class Row(val id: Int, val name: String?)

    private class FakeResultSet(private val values: Map<String, Any?>) : ResultSet {
        override val columns: List<String> get() = values.keys.toList()
        override fun columnType(index: Int): ColumnType = ColumnType.INTEGER
        override suspend fun next(): Boolean = true
        override fun isNull(index: Int): Boolean = values[columns[index]] == null
        override fun getString(index: Int): String? = values[columns[index]] as? String
        override fun getBoolean(index: Int): Boolean? = null
        override fun getByte(index: Int): Byte? = null
        override fun getShort(index: Int): Short? = null
        override fun getInt(index: Int): Int? = values[columns[index]] as? Int
        override fun getLong(index: Int): Long? = null
        override fun getDouble(index: Int): Double? = null
        override fun getBytes(index: Int): ByteArray? = null
        override fun getInstant(index: Int): Instant? = null
        override fun getUuid(index: Int): Uuid? = null
        override fun close() = Unit
    }

    @Test
    fun `замер декодера - 2 колонки на строку`() {
        val bean = java.lang.management.ManagementFactory.getThreadMXBean()
        if (bean !is com.sun.management.ThreadMXBean) {
            println("BENCH декодер пропущен: getThreadAllocatedBytes недоступен")
            return
        }
        val rs = FakeResultSet(mapOf("id" to 42, "name" to "abc"))
        val engine = pw.binom.db.DatabaseEngine.SQLITE
        val entity = EntityDescription.of(Row.serializer(), engine)
        val ser = Row.serializer()
        val iterations = 50_000

        fun once(): Int {
            @Suppress("UNCHECKED_CAST")
            val v = ResultSetDecoder(rs, entity, ser.descriptor)
                .decodeSerializableValue(ser as kotlinx.serialization.KSerializer<Any>) as Row
            return v.id
        }

        // Прогрев.
        var warm = 0
        repeat(10_000) { warm += once() }

        val before = bean.getThreadAllocatedBytes(Thread.currentThread().id)
        var sink = 0
        repeat(iterations) { sink += once() }
        val after = bean.getThreadAllocatedBytes(Thread.currentThread().id)
        val perRow = (after - before).toDouble() / iterations
        println("BENCH декодер: $iterations строк, %.2f байт/строка (sink=$sink, warm=$warm)".format(perRow))
    }
}
