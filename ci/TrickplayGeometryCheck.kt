import dev.jdtech.jellyfin.player.local.domain.*
import kotlin.random.Random
fun main() {
    val rng = Random(366)
    val boundaries = intArrayOf(Int.MIN_VALUE, -1, 0, 1, 2, 10, 320, 65536, Int.MAX_VALUE)
    fun value() = if (rng.nextBoolean()) boundaries.random(rng) else rng.nextInt()
    var valid = 0
    var invalid = 0
    repeat(50000) { i ->
        val a = if (i % 2 == 0) TrickplayTiles(rng.nextInt(1,1281), rng.nextInt(1,721), rng.nextInt(1,101),rng.nextInt(1,101),rng.nextInt(1,Int.MAX_VALUE),rng.nextInt(1,10001)) else TrickplayTiles(value(),value(),value(),value(),value(),value())
        val w = a.width.toLong(); val h = a.height.toLong(); val cols = a.tileWidth.toLong(); val rows = a.tileHeight.toLong()
        val cells = cols*rows
        val ok = listOf(w,h,cols,rows,a.thumbnailCount.toLong(),a.interval.toLong()).all { it > 0 } && cells <= Int.MAX_VALUE && w*cols <= Int.MAX_VALUE && h*rows <= Int.MAX_VALUE
        val pos = if (i % 3 == 0) Long.MAX_VALUE else rng.nextLong()
        val loc = a.locate(pos)
        if (!ok) {
            invalid++
            check(a.sheetCount == 0 && loc == null && a.neighbourSheets(0).isEmpty())
        } else {
            valid++
            val n = a.thumbnailCount.toLong()
            val idx = (pos.coerceAtLeast(0)/a.interval).coerceAtMost(n-1)
            val sheet = idx/cells
            val x = (idx%cells%cols)*w
            val y = (idx%cells/cols)*h
            check(a.sheetCount.toLong() == (n+cells-1)/cells)
            check(loc == TrickplayTileLocation(idx.toInt(),sheet.toInt(),x.toInt(),y.toInt()))
            check(x+w <= w*cols && y+h <= h*rows)
            check(a.neighbourSheets(sheet.toInt()).map { it.toLong() } == listOf(sheet-1,sheet+1).filter { it>=0 && it<a.sheetCount })
        }
        val sw = value(); val tw = value()
        var expected = 1L
        if (sw>0 && tw>0) while (sw.toLong()/(expected*2)>=tw) expected*=2
        check(TrickplayTiles.sampleSize(sw,tw).toLong()==expected)
    }
    val edge = TrickplayTiles(1,1,Int.MAX_VALUE,1,Int.MAX_VALUE,1)
    check(edge.locate(Long.MAX_VALUE)==TrickplayTileLocation(Int.MAX_VALUE-1,0,Int.MAX_VALUE-1,0))
    val sheets=edge.copy(tileWidth=1)
    check(sheets.sheetCount==Int.MAX_VALUE && sheets.neighbourSheets(Int.MAX_VALUE-1)==listOf(Int.MAX_VALUE-2))
    check(sheets.neighbourSheets(Int.MAX_VALUE).isEmpty() && sheets.neighbourSheets(-1).isEmpty())
    check(TrickplayTiles.sampleSize(Int.MAX_VALUE,1)==1 shl 30)
    println("PASS seed=366 iterations=50000 valid=$valid invalid=$invalid sample_checks=50000 extreme_checks=4")
}
