package pw.binom.db.orm

import pw.binom.db.ColumnType
import pw.binom.db.Connection
import pw.binom.db.DatabaseEngine
import pw.binom.db.DatabaseInfo
import pw.binom.db.PreparedStatement
import pw.binom.db.ResultSet
import pw.binom.db.SqlValue
import pw.binom.db.TransactionMode
import pw.binom.db.ksqlite.SQLiteConnection
import pw.binom.db.ksqlite.SQLitePreparedStatement
import pw.binom.db.ksqlite.SQLiteResultSet
import pw.binom.db.ksqlite.SqlType

/**
 * Соединение ksqlite под интерфейс `Connection` — для живых тестов на SQLite.
 *
 * Скопирован из `NullableLiveSqliteTest` и вынесен в общий файл: дублировать
 * сто строк адаптера в каждом тесте — прямой путь к тому, что копии разойдутся
 * и один тест начнёт проходить по другой причине, чем другой.
 */
internal class SqliteTestAdapter(private val db: SQLiteConnection) : Connection {

    private var inTx = false

    override val isClosed: Boolean get() = !db.isOpen
    override val isReadyForQuery: Boolean get() = db.isOpen
    override val isInTransaction: Boolean get() = inTx
    override val transactionMode: TransactionMode get() = TransactionMode.READ_COMMITTED

    override val dbInfo: DatabaseInfo = object : DatabaseInfo {
        override val engine: DatabaseEngine get() = DatabaseEngine.SQLITE
        override val tableNameQuotesStart: String get() = "\""
        override val tableNameQuotesEnd: String get() = "\""
    }

    override suspend fun setTransactionMode(mode: TransactionMode) = Unit

    override suspend fun beginTransaction() {
        if (inTx) return
        db.beginTransaction()
        inTx = true
    }

    override suspend fun commit() {
        db.commit()
        inTx = false
    }

    override suspend fun rollback() {
        db.rollback()
        inTx = false
    }

    override suspend fun prepare(sql: String): PreparedStatement = SqliteTestStmt(db.prepare(sql))

    override suspend fun executeUpdate(sql: String): Long {
        db.exec(sql)
        return db.changes.toLong()
    }

    override fun close() {
        db.close()
        inTx = false
    }

    override fun toString(): String = "SqliteTestAdapter(memory)"
}

/** Один prepared statement адаптера. */
internal class SqliteTestStmt(private val st: SQLitePreparedStatement) : PreparedStatement {

    override val connection: Connection get() = error("тесту не нужен обратный доступ к соединению")

    override suspend fun reset() = st.reset()

    override suspend fun bind(index: Int, value: SqlValue) {
        // Контракт kdatabase нумерует параметры с 0, SQLite — с 1.
        bindOne(index + 1, value)
    }

    private fun bindOne(i: Int, value: SqlValue) {
        when (value) {
            is SqlValue.Null -> st.bindNull(i)
            is SqlValue.Text -> st.bindText(i, value.value)
            is SqlValue.Bool -> st.bindInt(i, if (value.value) 1 else 0)
            is SqlValue.Int8 -> st.bindInt(i, value.value.toInt())
            is SqlValue.Int16 -> st.bindInt(i, value.value.toInt())
            is SqlValue.Int32 -> st.bindInt(i, value.value)
            is SqlValue.Int64 -> st.bindLong(i, value.value)
            is SqlValue.Float32 -> st.bindDouble(i, value.value.toDouble())
            is SqlValue.Float64 -> st.bindDouble(i, value.value)
            is SqlValue.Bytes -> st.bindBlob(i, value.value)
            else -> error("тип не поддержан адаптером теста: $value")
        }
    }

    override suspend fun executeQuery(): ResultSet = SqliteTestRs(st.executeQuery())

    override suspend fun executeUpdate(): Long = st.executeUpdate().toLong()

    override fun close() = st.close()
}

/**
 * Курсор адаптера: все строки материализуются сразу.
 *
 * `Connection.query` закрывает statement до того, как вызывающий начнёт
 * читать курсор. У `ksqlite` после этого `next()` бросает `Statement is
 * closed`, поэтому строки снимаются в конструкторе.
 */
internal class SqliteTestRs(rs: SQLiteResultSet) : ResultSet {

    override val columns: List<String> = (0 until rs.columnCount).map { i -> rs.columnName(i) }

    private val rows: List<List<Any?>> = buildList {
        while (rs.next()) {
            add(
                columns.indices.map { i ->
                    if (rs.isNull(i)) null
                    else when (rs.columnType(i)) {
                        SqlType.INTEGER -> rs.getLong(i)
                        SqlType.REAL -> rs.getDouble(i)
                        SqlType.TEXT -> rs.getText(i)
                        SqlType.BLOB -> rs.getBlob(i)
                        SqlType.NULL -> null
                    }
                },
            )
        }
        rs.close()
    }

    private var row = -1

    override fun columnType(index: Int): ColumnType = ColumnType.OTHER

    override fun columnIndex(column: String): Int {
        val i = columns.indexOfFirst { it.equals(column, ignoreCase = true) }
        if (i < 0) error("колонка «$column» отсутствует, есть: ${columns.joinToString()}")
        return i
    }

    override suspend fun next(): Boolean {
        row++
        return row < rows.size
    }

    private fun cell(index: Int): Any? {
        if (row !in rows.indices) error("next() не был вызван или строки кончились")
        return rows[row][index]
    }

    override fun isNull(index: Int): Boolean = cell(index) == null

    override fun getString(index: Int): String? = cell(index) as String?
    override fun getBoolean(index: Int): Boolean? = (cell(index) as Long?)?.let { it != 0L }
    override fun getByte(index: Int): Byte? = (cell(index) as Long?)?.toByte()
    override fun getShort(index: Int): Short? = (cell(index) as Long?)?.toShort()
    override fun getInt(index: Int): Int? = (cell(index) as Long?)?.toInt()
    override fun getLong(index: Int): Long? = cell(index) as Long?
    override fun getDouble(index: Int): Double? = cell(index) as Double?
    override fun getBytes(index: Int): ByteArray? = cell(index) as ByteArray?
    override fun getInstant(index: Int): kotlin.time.Instant? = null
    override fun getUuid(index: Int): kotlin.uuid.Uuid? = null

    override fun close() = Unit
}
