package dev.jdtech.jellyfin.player.local.domain
import kotlin.random.Random
fun main() {
    val rng = Random(375)
    var accepted=0; var rejected=0
    repeat(500) { index ->
        val window=if(index%10==0) 600000 else rng.nextInt(100,1001)*100
        val range=if(index%7==0) 30000 else rng.nextInt(1,101)*100
        val delay=rng.nextInt(-30,31)*100L
        val cues=List(rng.nextInt(1,60)) {
            val start=rng.nextLong(0,window.toLong()+5000)
            ActivityInterval(start,start+rng.nextLong(1,2500))
        }
        val speech=if(index%3==0) List(rng.nextInt(1,60)) {
            val start=rng.nextLong(0,window.toLong()+5000)
            ActivityInterval(start,start+rng.nextLong(1,2500))
        } else cues.mapNotNull { c ->
            val end=c.endMs+delay
            if(end<=0)null else ActivityInterval((c.startMs+delay).coerceAtLeast(0),end)
        }
        val old=ReferenceAlignment.estimate(cues,speech,window,range)
        val new=SubtitleActivityAlignment.estimate(cues,speech,window,range)
        check(old==new) {"mismatch $index old=$old new=$new"}
        if(new==null)rejected++ else accepted++
    }
    val cues=listOf(ActivityInterval(4000,4900),ActivityInterval(8200,9600),ActivityInterval(14000,14600),ActivityInterval(18100,19700),ActivityInterval(27000,28100),ActivityInterval(33500,34200))
    val shifted=cues.map { ActivityInterval(it.startMs+2300,it.endMs+2300) }
    check(SubtitleActivityAlignment.estimate(cues+ActivityInterval(4300,4800)+ActivityInterval(39900,42500),shifted+ActivityInterval(6600,7100),40000,5000)?.delayMs==2300)
    check(SubtitleActivityAlignment.estimate(cues+ActivityInterval(4300,4800),shifted,40000,5000)?.overlapScore==1.0)
    val short=listOf(ActivityInterval(500,1500),ActivityInterval(2700,3900),ActivityInterval(5200,6800),ActivityInterval(8100,9100))
    val result=SubtitleActivityAlignment.estimate(short,short.map { ActivityInterval(it.startMs+200,it.endMs+200) },10000,30000)
    check(result?.delayMs==200 && result.overlapScore==1.0) { "short=$result" }
    println("PASS seed=375 equivalent=500 accepted=$accepted rejected=$rejected explicit_checks=3")
}
