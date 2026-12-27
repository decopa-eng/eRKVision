import dev.jdtech.jellyfin.domain.catalog.model.ItemTrickplayInfo
import dev.jdtech.jellyfin.domain.downloads.rule.trickplaySheetCount
import dev.jdtech.jellyfin.player.local.domain.TrickplayTiles
import kotlin.random.Random
fun main() {
    val rng = Random(369)
    val edges = intArrayOf(Int.MIN_VALUE,-1,0,1,2,10,320,65536,Int.MAX_VALUE)
    fun value() = if (rng.nextBoolean()) edges.random(rng) else rng.nextInt()
    var valid=0; var invalid=0
    repeat(50000) { i ->
        val a = if(i%2==0) ItemTrickplayInfo(rng.nextInt(1,1281),rng.nextInt(1,721),rng.nextInt(1,101),rng.nextInt(1,101),rng.nextInt(1,Int.MAX_VALUE),rng.nextInt(1,10001),0) else ItemTrickplayInfo(value(),value(),value(),value(),value(),value(),0)
        val count=trickplaySheetCount(a)
        val player=TrickplayTiles(a.width,a.height,a.tileWidth,a.tileHeight,a.thumbnailCount,a.interval).sheetCount
        check(count==player)
        val w=a.width.toLong();val h=a.height.toLong();val c=a.tileWidth.toLong();val r=a.tileHeight.toLong();val n=a.thumbnailCount.toLong()
        val ok=listOf(w,h,c,r,n,a.interval.toLong()).all{it>0} && c*r<=Int.MAX_VALUE && w*c<=Int.MAX_VALUE && h*r<=Int.MAX_VALUE
        val expected=if(ok) (n+c*r-1)/(c*r) else 0L
        check(count.toLong()==expected)
        if(ok) valid++ else invalid++
    }
    check(trickplaySheetCount(ItemTrickplayInfo(1,1,Int.MAX_VALUE,1,Int.MAX_VALUE,1,0))==1)
    check(trickplaySheetCount(ItemTrickplayInfo(1,1,1,1,Int.MAX_VALUE,1,0))==Int.MAX_VALUE)
    check(trickplaySheetCount(ItemTrickplayInfo(1,1,2,1,Int.MAX_VALUE,1,0))==1_073_741_824)
    println("PASS seed=369 cases=50000 valid=$valid invalid=$invalid explicit_edges=3")
}
