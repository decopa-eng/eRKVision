package dev.jdtech.jellyfin.metadata.tmdb

import com.sun.management.ThreadMXBean
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import kotlin.random.Random

/** Matched JVM disk-cache reads; not an Android PSS or decoder benchmark. */
fun main(args: Array<String>) {
    require(args.size == 1)
    val result = File(args[0])
    require(!result.exists())
    val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean
    check(bean.isThreadAllocatedMemorySupported && bean.isCurrentThreadCpuTimeSupported)
    bean.isThreadAllocatedMemoryEnabled = true
    bean.isThreadCpuTimeEnabled = true
    val thread = Thread.currentThread().id
    val root = Files.createTempDirectory("erkvision-artwork-probe-").toFile()
    val url = "https://image.tmdb.org/t/p/w500/synthetic.jpg"
    val records = mutableListOf<String>()
    try {
        for (size in listOf(65536, 524288, 4194304)) {
            val bytes = Random(7301).nextBytes(size)
            bytes[0] = -1; bytes[1] = -40; bytes[2] = -1
            val dir = File(root, size.toString())
            val old = BaselineTmdbArtworkCache(dir, { 10000L })
            val new = TmdbArtworkCache(dir, { 10000L })
            new.put(url, bytes)
            val readers = listOf<Pair<String, () -> ByteArray?>>("baseline" to { old.read(url) }, "candidate" to { new.read(url) })
            repeat(20) { round ->
                for ((_, read) in if (round % 2 == 0) readers else readers.asReversed()) {
                    check(read()?.contentEquals(bytes) == true)
                }
            }
            repeat(15) { round ->
                val ordered = if (round % 2 == 0) readers else readers.asReversed()
                for ((order, reader) in ordered.withIndex()) {
                    val (name, read) = reader
                    val a = bean.getThreadAllocatedBytes(thread)
                    val cpu = bean.currentThreadCpuTime
                    val wall = System.nanoTime()
                    val got = read()
                    val elapsed = System.nanoTime() - wall
                    val cpuNs = bean.currentThreadCpuTime - cpu
                    val allocated = bean.getThreadAllocatedBytes(thread) - a
                    check(allocated >= size && cpuNs >= 0 && elapsed > 0)
                    check(got?.contentEquals(bytes) == true)
                    records += "$size,$round,$order,$name,$allocated,$cpuNs,$elapsed"
                }
            }
            check(dir.listFiles()?.size == 1)
        }
        check(records.size == 90)
        result.writeText("payload_bytes,round,order,implementation,allocated_bytes,cpu_ns,wall_ns\n" + records.joinToString("\n") + "\n")
    } finally {
        check(root.deleteRecursively())
    }
}
