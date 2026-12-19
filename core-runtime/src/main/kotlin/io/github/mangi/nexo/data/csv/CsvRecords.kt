package io.github.mangi.nexo.data.csv

/** Headered CSV with quoted newlines. Chunks may end inside a record, quote pair, or CRLF. */
object CsvRecords {
    private enum class State { START, UNQUOTED, QUOTED, AFTER_QUOTE }

    fun forEach(chunks: Sequence<String>, maxColumns: Int, maxFieldLength: Int, consume: (List<String>) -> Unit) {
        var state = State.START
        var width = 0
        var firstChar = true
        var afterCr = false
        var highSurrogate = false
        var rowOpen = false
        val row = ArrayList<String>()
        val field = StringBuilder()
        fun appendField(ch: Char) {
            require(field.length < maxFieldLength) { "WORKSHOP_CSV_FIELD_LIMIT" }
            field.append(ch)
        }
        fun endField() {
            require(row.size < maxColumns) { "WORKSHOP_CSV_COLUMN_LIMIT" }
            row += field.toString()
            field.setLength(0)
            state = State.START
        }
        fun endRow() {
            endField()
            if (width == 0) width = row.size
            require(row.size == width) { "WORKSHOP_CSV_RAGGED_ROW" }
            consume(row.toList())
            row.clear()
            rowOpen = false
        }
        for (chunk in chunks) for (ch in chunk) {
            if (firstChar) {
                firstChar = false
                if (ch == '\uFEFF') continue
            }
            require(highSurrogate == ch.isLowSurrogate() && (!ch.isISOControl() || ch in "\t\n\r") &&
                ch != '\uFFFE' && ch != '\uFFFF') { "WORKSHOP_CSV_CONTROL_CHARACTER" }
            highSurrogate = ch.isHighSurrogate()
            if (afterCr) {
                afterCr = false
                if (ch == '\n') continue
            }
            if (ch == '\r' || ch == '\n') {
                afterCr = ch == '\r'
                if (state == State.QUOTED) appendField('\n') else if (rowOpen) endRow()
                continue
            }
            rowOpen = true
            when {
                state == State.QUOTED -> if (ch == '"') state = State.AFTER_QUOTE else appendField(ch)
                ch == ',' -> endField()
                ch == '"' && state == State.AFTER_QUOTE -> {
                    appendField(ch)
                    state = State.QUOTED
                }
                ch == '"' && state == State.START -> state = State.QUOTED
                else -> {
                    require(ch != '"' && state != State.AFTER_QUOTE) { "WORKSHOP_CSV_INVALID_QUOTE" }
                    appendField(ch)
                    state = State.UNQUOTED
                }
            }
        }
        require(!highSurrogate) { "WORKSHOP_CSV_CONTROL_CHARACTER" }
        require(state != State.QUOTED) { "WORKSHOP_CSV_UNCLOSED_QUOTE" }
        if (rowOpen) endRow()
        require(width > 0) { "WORKSHOP_CSV_EMPTY" }
    }
}
