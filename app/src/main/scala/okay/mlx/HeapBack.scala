package okay.mlx

/** THE HEAP GIVEN BACK: Scala Native's collector keeps every page its heap ever touched — 3.4 GB after an agent's
 * hour, with the model unloaded and nothing in it, and a mapped model wants those pages. So while requests come, and
 * once after the last one, the garbage is collected and the free blocks' pages go back to the system.
 * OKAY_MLX_HEAP_BACK_SECONDS (30; 0: never) */
object HeapBack:
  def every: Long = sys.env.get("OKAY_MLX_HEAP_BACK_SECONDS").flatMap(_.toLongOption).getOrElse(30L)

  /** whether to do it now: `every` seconds since the last time (a tenth less: the asker's clock is every 30 s too), and a request seen after it (or running now) */
  def due(now: Long, last: Long, used: Long, running: Boolean, every: Long): Boolean =
    every > 0 && now - last >= every * 1_000_000_000L * 9 / 10 && (running || used > last)

  @volatile private var last = System.nanoTime()

  /** asked every so often: `used` — when a request last came or went, a model was loaded or freed */
  def tick(used: Long, running: Boolean): Unit =
    if due(System.nanoTime(), last, used, running, every) then
      last = System.nanoTime() // before the work: a request ending meanwhile is given back the next time
      val (bytes, collected, released) = now()
      if bytes > 1_000_000_000L || collected + released > 500 then
        System.err.println(f"[Info] the heap: ${bytes / 1e9}%.1f GB of free blocks given back " +
          s"(collected in $collected ms, given back in $released ms)")

  /** collected and given back: the bytes of the free blocks, the milliseconds of the one and of the other */
  def now(): (Long, Long, Long) =
    val t = System.nanoTime()
    System.gc()
    val c = System.nanoTime()
    val bytes = HeapPages.release()
    (bytes, (c - t) / 1_000_000, (System.nanoTime() - c) / 1_000_000)
