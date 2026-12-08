//> using scala 3.3
//> using jvm 21

// HOT-SET POLICIES on a recorded pick trace (mlx-scala's MLX_SCALA_EXPERT_TRACE: a line a layer a decode step, "<cache
// id> <picks>"): hit rates at `slots` slots a layer for LRU (as live), LFU, LRU with the popular pinned, and Belady
// (the ceiling), and the slots moved between layers by their miss rates at the same total.
//   scala-cli bench/expert-policy.scala -- <trace> [slots=32]
import scala.collection.mutable

@main def policy(file: String, slots: Int = 32): Unit =
  val lines = scala.io.Source.fromFile(file).getLines().toVector
  val byLayer = lines.groupBy(_.takeWhile(_ != ' ')).values.map(_.map(_.dropWhile(_ != ' ').trim.split(',').map(_.toInt)).toVector).toVector
  println(s"${lines.size} accesses, ${byLayer.size} layers, ${byLayer.head.size} steps a layer, $slots slots")

  /** hits over a layer's steps; `victim`: which resident expert goes, given the step's picks (never one of them) */
  def run(steps: Vector[Array[Int]], size: Int)(choose: (Seq[Int], Set[Int], Int) => Int): Double =
    val in = mutable.LinkedHashSet.empty[Int] // least recently used first
    var hits = 0; var total = 0
    for (picks, t) <- steps.zipWithIndex do
      val wanted = picks.distinct
      for e <- wanted do
        total += 1
        if in.contains(e) then hits += 1
        else
          if in.size >= size then in -= choose(in.toSeq, wanted.toSet, t)
          in += e
      for e <- wanted do { in -= e; in += e } // touched: most recent
    hits.toDouble / total

  def rate(size: Int, mk: Vector[Array[Int]] => (Seq[Int], Set[Int], Int) => Int): Double =
    val r = byLayer.map(steps => run(steps, size)(mk(steps)))
    r.sum / r.size

  val lru = (_: Vector[Array[Int]]) => (res: Seq[Int], keep: Set[Int], _: Int) => res.find(!keep(_)).get
  def lfu(steps: Vector[Array[Int]]): (Seq[Int], Set[Int], Int) => Int =
    val count = mutable.Map.empty[Int, Int].withDefaultValue(0)
    var seen = 0
    (res, keep, t) =>
      while seen <= t do { steps(seen).distinct.foreach(count(_) += 1); seen += 1 }
      res.filter(!keep(_)).minBy(count(_))
  def pinned(top: Int)(steps: Vector[Array[Int]]): (Seq[Int], Set[Int], Int) => Int =
    val count = mutable.Map.empty[Int, Int].withDefaultValue(0)
    var seen = 0
    (res, keep, t) =>
      while seen <= t do { steps(seen).distinct.foreach(count(_) += 1); seen += 1 }
      val popular = count.toSeq.sortBy(-_._2).take(top).map(_._1).toSet
      res.find(e => !keep(e) && !popular(e)).getOrElse(res.find(!keep(_)).get)
  def belady(steps: Vector[Array[Int]]): (Seq[Int], Set[Int], Int) => Int =
    // the next step each expert is used at, from step t on
    (res, keep, t) =>
      def next(e: Int) = (t + 1 until steps.size).find(i => steps(i).contains(e)).getOrElse(Int.MaxValue)
      res.filter(!keep(_)).maxBy(next)

  def pct(x: Double) = f"${100 * x}%.1f%%"
  println(s"LRU (live)          ${pct(rate(slots, lru))}")
  println(s"LFU                 ${pct(rate(slots, lfu))}")
  for p <- Seq(4, 8, 16) do println(f"LRU + top-$p%-2d pinned  ${pct(rate(slots, pinned(p)))}")
  println(s"Belady (ceiling)    ${pct(rate(slots, belady))}")
  println(s"LRU at 2x slots     ${pct(rate(slots * 2, lru))}   (the price of the memory)")

  // slots moved between layers at the same total: the hit curve of each layer by LRU, the slots given where they add most
  val sizes = Vector(8, 16, 24, 32, 48, 64, 96, 128)
  val curves = byLayer.map(steps => sizes.map(s => run(steps, s)(lru(steps))))
  val total = slots * byLayer.size
  val at = Array.fill(byLayer.size)(0) // index into sizes
  var used = byLayer.size * sizes(0)
  while used < total do
    val gains = byLayer.indices.filter(l => at(l) + 1 < sizes.size).map { l =>
      (l, (curves(l)(at(l) + 1) - curves(l)(at(l))) / (sizes(at(l) + 1) - sizes(at(l)))) }
    if gains.isEmpty then used = total
    else
      val (l, _) = gains.maxBy(_._2)
      used += sizes(at(l) + 1) - sizes(at(l)); at(l) += 1
  val allocated = byLayer.indices.map(l => curves(l)(at(l))).sum / byLayer.size
  println(s"LRU, slots by layer (same total ${total}): ${pct(allocated)}; sizes ${at.map(sizes).groupBy(identity).view.mapValues(_.length).toSeq.sorted.mkString(" ")}")
