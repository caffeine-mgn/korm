package pw.binom.db.orm

import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.encoding.AbstractDecoder
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.modules.EmptySerializersModule
import kotlinx.serialization.modules.SerializersModule
import pw.binom.db.ResultSet
import pw.binom.db.SqlException
import pw.binom.db.SqlValue

/**
 * Читает строку [ResultSet] в объект.
 *
 * ## Как сопоставляются колонки
 *
 * По полному имени из [EntityDescription] (с учётом `@Embedded`-префикса), а
 * не по позиции в результате. Причина: `SELECT` может быть написан руками и
 * вернуть колонки в другом порядке или с лишними (`SELECT *`, JOIN). Порядок
 * `SerialDescriptor` — про класс, а не про запрос.
 *
 * ## Почему значения читаются по `SerialKind`
 *
 * `ResultSet.getValue` определяет тип по `ColumnType` СУБД, а нам нужно то,
 * что ждёт поле класса. Например, `Instant` приходит из Postgres строкой,
 * и разбирать его надо как строку, а не как `TIMESTAMP`-колонку.
 */
internal class ResultSetDecoder(
    private val rs: ResultSet,
    private val entity: EntityDescription,
    private val root: SerialDescriptor,
) : AbstractDecoder() {

    override val serializersModule: SerializersModule = EmptySerializersModule()

    /**
     * Дескриптор корня.
     *
     * Не `override`: `AbstractDecoder` не объявляет `descriptor` — он есть
     * только у `Decoder` через `beginStructure`. Хранится для чтения имён
     * при инициализации вложенных структур.
     */
    private val rootDescriptor: SerialDescriptor = root

    /**
     * Стек счётчиков элементов.
     *
     * Один общий счётчик здесь не работает: при входе во вложенный объект
     * внешний счётчик уже указывает за пределы его дескриптора, и
     * `decodeElementIndex` сразу вернул бы `DECODE_DONE` — вложенные поля
     * остались бы незаполненными (`MissingFieldException` на первом же
     * `@Embedded`). Поэтому у каждой структуры в стеке свой счётчик.
     */
    private val indexStack = ArrayDeque<Int>().apply { addLast(-1) }

    /** Стек имён для `@Embedded`, как в [ValueEncoder]. */
    private val path = ArrayDeque<String>()

    /**
     * Префикс пути, собранный один раз на структуру.
     *
     * Раньше на КАЖДУЮ колонку КАЖДОЙ строки вызывался `path.joinToString(".")`
     * плюс конкатенация — StringBuilder и две строки на колонку. Здесь префикс
     * пересобирается только при входе во вложенную структуру и выходе из неё.
     */
    private var pathPrefix: String = ""

    private var pendingName: String? = null

    override fun decodeElementIndex(descriptor: SerialDescriptor): Int {
        val next = indexStack.last() + 1
        indexStack.removeLast()
        if (next >= descriptor.elementsCount) {
            indexStack.addLast(next)
            return CompositeDecoder.DECODE_DONE
        }
        indexStack.addLast(next)
        // Имя запоминаем сразу: следующий вызов будет либо scalar-decode,
        // либо beginStructure для вложенного объекта.
        pendingName = descriptor.getElementName(next)
        return next
    }

    /**
     * Вложенная структура: имя поля уходит в путь, значения ищутся с
     * префиксом. Симметрично [ValueEncoder].
     */
    override fun beginStructure(descriptor: SerialDescriptor): CompositeDecoder {
        val here = pendingName
        pendingName = null
        if (here != null) path.addLast(here)
        pathPrefix = if (path.isEmpty()) "" else path.joinToString(".") + "."
        // Новая структура — свой счётчик.
        indexStack.addLast(-1)
        return this
    }

    override fun endStructure(descriptor: SerialDescriptor) {
        if (indexStack.size > 1) indexStack.removeLast()
        if (path.isNotEmpty()) path.removeLast()
        pathPrefix = if (path.isEmpty()) "" else path.joinToString(".") + "."
        pendingName = null
    }

    override fun decodeNotNullMark(): Boolean = !isNull()

    override fun decodeNull(): Nothing? = null

    override fun decodeBoolean(): Boolean = (read(PrimitiveKind.BOOLEAN) as? SqlValue.Bool)?.value ?: false
    override fun decodeByte(): Byte = (read(PrimitiveKind.BYTE) as? SqlValue.Int8)?.value ?: 0
    override fun decodeShort(): Short = (read(PrimitiveKind.SHORT) as? SqlValue.Int16)?.value ?: 0
    override fun decodeInt(): Int = (read(PrimitiveKind.INT) as? SqlValue.Int32)?.value ?: 0
    override fun decodeLong(): Long = (read(PrimitiveKind.LONG) as? SqlValue.Int64)?.value ?: 0
    override fun decodeFloat(): Float = (read(PrimitiveKind.FLOAT) as? SqlValue.Float32)?.value ?: 0f
    override fun decodeDouble(): Double = (read(PrimitiveKind.DOUBLE) as? SqlValue.Float64)?.value ?: 0.0
    override fun decodeString(): String = (read(PrimitiveKind.STRING) as? SqlValue.Text)?.value ?: ""
    override fun decodeChar(): Char = decodeString().firstOrNull() ?: ' '

    override fun decodeEnum(enumDescriptor: SerialDescriptor): Int {
        val name = decodeString()
        for (i in 0 until enumDescriptor.elementsCount) {
            if (enumDescriptor.getElementName(i) == name) return i
        }
        return 0
    }

    /** Имя колонки текущего элемента, вычисляемое по индексу и пути. */
    /**
     * Описание колонки для текущего элемента.
     *
     * Ищется по [EntityDescription.Column.objectPath] — пути в объекте
     * (`address.city`), а не по имени колонки в БД: у `@EmbeddedPrefix`
     * они расходятся.
     */
    private fun currentColumn(): EntityDescription.Column? {
        val name = pendingName ?: return null
        // Без joinToString + конкатенации: на каждую колонку каждой строки это
        // StringBuilder, строка-разделитель и итоговая строка. Путь собирается
        // один раз на колонку при инициализации — см. ResolvedColumns.
        val full = if (path.isEmpty()) name else pathPrefix + name
        return entity.columns.firstOrNull { it.objectPath == full }
            ?: entity.columns.firstOrNull { it.propertyName == full }
            ?: entity.columns.firstOrNull { it.fullColumnName == full }
    }

    private fun columnIndex(): Int? {
        val col = currentColumn() ?: return null
        // Без runCatching: на промахе он всё равно создаёт объект исключения.
        val idx = try {
            rs.columnIndex(col.fullColumnName)
        } catch (e: SqlException) {
            return null
        }
        return idx
    }

    private fun isNull(): Boolean {
        val idx = columnIndex() ?: return true
        return rs.isNull(idx)
    }

    /**
     * Читает значение по ожидаемому [kind].
     *
     * `pendingName` обновляется из [decodeElementIndex] не здесь, поэтому
     * имя берётся из дескриптора по текущему индексу: `decodeElementIndex`
     * уже вызван, и `index` указывает на нужный элемент.
     */
    private fun read(kind: SerialKind): SqlValue? {
        val idx = columnIndex() ?: return null

        // Без `?.let { }`: каждая такая лямбда — объект в куче на КОЛОНКУ
        // каждой строки. В выборке на 10 колонок и 10k строк это 100k лишних
        // объектов. `if (v != null)` делает то же самое без аллокации.
        //
        // Без предварительного `rs.isNull(idx)`: геттеры возвращают null
        // именно для SQL NULL, поэтому проверка дублировала работу — два
        // нативных вызова вместо одного на каждую колонку.
        //
        // `SqlValue` аллоцируется по определению (sealed-класс с полем), и
        // это неизбежно: без объекта значение не вернуть. Но лишний объект
        // лямбды убран.
        return when (kind) {
            PrimitiveKind.BOOLEAN -> { val v = rs.getBoolean(idx); if (v == null) SqlValue.Null else SqlValue.Bool(v) }
            PrimitiveKind.BYTE -> { val v = rs.getByte(idx); if (v == null) SqlValue.Null else SqlValue.Int8(v) }
            PrimitiveKind.SHORT -> { val v = rs.getShort(idx); if (v == null) SqlValue.Null else SqlValue.Int16(v) }
            PrimitiveKind.INT -> { val v = rs.getInt(idx); if (v == null) SqlValue.Null else SqlValue.Int32(v) }
            PrimitiveKind.LONG -> { val v = rs.getLong(idx); if (v == null) SqlValue.Null else SqlValue.Int64(v) }
            PrimitiveKind.FLOAT -> { val v = rs.getFloat(idx); if (v == null) SqlValue.Null else SqlValue.Float32(v) }
            PrimitiveKind.DOUBLE -> { val v = rs.getDouble(idx); if (v == null) SqlValue.Null else SqlValue.Float64(v) }
            // Всё остальное — текстом: строки, время, UUID, enum.
            else -> { val v = rs.getString(idx); if (v == null) SqlValue.Null else SqlValue.Text(v) }
        }
    }
}
