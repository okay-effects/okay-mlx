package okay.mlx

/** ONE MEMORY CEILING for everything this gateway holds: the model it serves itself (and its guest) and the models of
 * Weft it runs. Before something is loaded, the holders that are idle give back what the ceiling needs (the one idle
 * longest first); when what is BUSY is already over, the load is refused with who holds what — not a stack trace.
 * Two holders of the same files count once (a gateway model and the same model on Weft share their pages).
 * OKAY_MLX_MEMORY_GB: the ceiling (default: 80 % of the machine's memory). */
object Ceiling:
  /** `key`: the model's directory (two holders with one key are one set of pages); `idleNanos`: since it was last used */
  final case class Holder(kind: String, name: String, key: String, bytes: Long, idleNanos: Long, busy: Boolean)

  def physical: Long =
    try
      val p = ProcessBuilder("/usr/sbin/sysctl", "-n", "hw.memsize").redirectErrorStream(true).start()
      val out = String(p.getInputStream.readAllBytes()).trim
      p.waitFor()
      out.toLongOption.getOrElse(0L)
    catch case _: Exception => 0L

  private lazy val ram = physical
  /** the machine's memory, bytes (0: unknown) */
  def physicalBytes: Long = ram

  def limit: Long =
    sys.env.get("OKAY_MLX_MEMORY_GB").flatMap(_.toDoubleOption).map(g => (g * 1e9).toLong)
      .getOrElse(if ram > 0 then (ram * 0.8).toLong else Long.MaxValue)

  /** a load the ceiling refuses: the gateway answers 503, not a server error */
  final class Refused(message: String) extends IllegalStateException(message)

  private def held(hs: Vector[Holder]): Long = hs.distinctBy(_.key).map(_.bytes).sum

  /** the holders to give back so that a model `key` of `needed` bytes fits under `ceiling`, or why it cannot. Idle
   * ones only, the longest idle first; a model already held (the same key) needs nothing more */
  def plan(holders: Vector[Holder], key: String, name: String, needed: Long, ceiling: Long): Either[String, Vector[Holder]] =
    val more = if holders.exists(_.key == key) then 0L else needed
    def fits(hs: Vector[Holder]) = held(hs) + more <= ceiling
    if fits(holders) then Right(Vector.empty)
    else
      val order = holders.filterNot(_.busy).sortBy(-_.idleNanos)
      var left = holders
      val freed = Vector.newBuilder[Holder]
      val it = order.iterator
      while !fits(left) && it.hasNext do
        val h = it.next()
        left = left.filterNot(_.key == h.key)
        freed += h
      if fits(left) then Right(freed.result())
      else
        def gb(b: Long) = f"${b / 1e9}%.1f GB"
        if left.isEmpty then Left(s"memory ceiling ${gb(ceiling)}: $name needs ${gb(needed)}, more than the ceiling")
        else
          Left(s"memory ceiling ${gb(ceiling)}: $name needs ${gb(needed)} and ${left.map(h => s"${h.name} (${gb(h.bytes)})")
            .mkString(", ")} hold${if left.size == 1 then "s" else ""} ${gb(held(left))} and ${
            if left.forall(_.busy) then "are busy" else "cannot give it back"}")

  /** who the gateway's pieces say they hold (the gateway's model and guest, each Weft model) */
  private var sources = Vector.empty[() => Vector[Holder]]
  private var givers = Vector.empty[Holder => Boolean]
  def register(holders: () => Vector[Holder], give: Holder => Boolean): Unit = synchronized {
    sources :+= holders; givers :+= give }

  def holders(): Vector[Holder] = synchronized(sources).flatMap(_())

  /** room for `key` under the ceiling: idle holders given back as the plan says; an exception that names who holds what
   * when there is no way (the request fails, the model is not loaded) */
  def make(key: String, name: String, needed: Long, ceiling: Long = limit): Unit =
    plan(holders(), key, name, needed, ceiling) match
      case Left(why) => throw Refused(why)
      case Right(freed) =>
        freed.foreach { h =>
          System.err.println(s"[Info] ceiling: ${h.name} given back for $name")
          synchronized(givers).exists(_(h)) }

  /** how much of its budget a Weft model's held conversations may keep: all while the ceiling has room, shrinking to
   * none as what is held nears it (over 90 %: the last tenth is the line to nothing) — Weft's `Pressure.hint` */
  def share(held: Long, ceiling: Long): Option[Double] =
    if ceiling <= 0 then None
    else
      val used = held.toDouble / ceiling
      if used <= 0.9 then None else Some(math.max(0.0, (1.0 - used) / 0.1))

  def pressureHint(): Option[Double] = share(held(holders()), limit)

  /** for /admin/status */
  def status(): okay.effects.json.Json =
    import okay.effects.json.Json
    val hs = holders()
    Json.obj("limit_bytes" -> Json.num(limit.toDouble), "held_bytes" -> Json.num(held(hs).toDouble),
      "holders" -> Json.Arr(hs.map(h => Json.obj("kind" -> Json.str(h.kind), "model" -> Json.str(h.name),
        "bytes" -> Json.num(h.bytes.toDouble), "idle_seconds" -> Json.num((h.idleNanos / 1_000_000_000L).toDouble),
        "busy" -> Json.Bool(h.busy)))))
