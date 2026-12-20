package io.github.kev1nweng.nothingkit.xposed.util

/** Places tiles of one or more columns and rows on pages of a grid. */
object TilePacking {
    class Size(val width: Int, val height: Int)
    class Cell(val page: Int, val row: Int, val column: Int)

    /**
     * Each tile takes the first free cells after the previous tile's: reading the cells in order
     * gives the list's order back. A tile too tall for the rows left starts the next page.
     */
    fun pack(sizes: List<Size>, columns: Int, rows: Int): List<Cell> {
        var page = 0
        var row = 0
        var column = 0
        var taken = Array(rows) { BooleanArray(columns) }
        return sizes.map { size ->
            val w = size.width.coerceIn(1, columns)
            val h = size.height.coerceIn(1, rows)
            while (true) {
                if (column + w > columns) {
                    row++
                    column = 0
                }
                if (row + h > rows) {
                    page++
                    row = 0
                    column = 0
                    taken = Array(rows) { BooleanArray(columns) }
                }
                if ((row until row + h).all { r -> (column until column + w).none { taken[r][it] } }) break
                column++
            }
            for (r in row until row + h) taken[r].fill(true, column, column + w)
            Cell(page, row, column).also { column += w }
        }
    }
}
