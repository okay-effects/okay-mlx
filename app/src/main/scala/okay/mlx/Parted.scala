package okay.mlx

/**
 * WHERE A LONG PROMPT PARTS from the ones before it: what the prefix cache could not have saved, and what it might. A
 * prompt read nearly whole is either new, or an earlier one changed near its start (a note put before the same
 * document, a turn cut out of the middle): the journal's "in (cached)" shows both alike. Numbers alone are written,
 * never text; the tokens and the marks of the passages of the last `keep` prompts stay in memory.
 *
 * The passages: windows of `window` tokens chosen by their own hash (one in `window`), so the same passage is the same
 * mark wherever it stands.
 */
final class Parted(keep: Int = 32, least: Int = 2000, window: Int = 32):
  private final class Seen(val tokens: Array[Int], val marks: Set[Long])
  private val seen = scala.collection.mutable.Queue.empty[Seen]

  /** a prompt against those before it: the longest beginning it shares with one, and the share (0..1) of its passages
   * after that which stood in any of them; None: too short to matter. It is remembered */
  def apply(tokens: Array[Int]): Option[Parted.Found] =
    if tokens.length < least then None
    else
      val before = synchronized(seen.toVector)
      val same = before.map(s => Parted.common(s.tokens, tokens)).maxOption.getOrElse(0)
      val rest = marks(tokens, same)
      val known = rest.count(m => before.exists(_.marks(m)))
      val mine = Seen(tokens, marks(tokens, 0).toSet)
      synchronized { seen.enqueue(mine); while seen.length > keep do seen.dequeue() }
      Some(Parted.Found(tokens.length, same, if rest.isEmpty then 0.0 else known.toDouble / rest.length))

  /** the marks of the passages from `from` on: a rolling hash of each window, those divisible by `window` */
  private def marks(t: Array[Int], from: Int): Vector[Long] =
    val out = Vector.newBuilder[Long]
    val p = 1099511628211L
    var top = 1L   // p^(window - 1): the weight of the token leaving
    for _ <- 1 until window do top *= p
    var h = 0L
    var i = from
    while i < t.length do
      if i - from >= window then h -= (t(i - window) + 1L) * top
      h = h * p + (t(i) + 1L)
      // the high bits choose: the low ones of a sum of products follow the last tokens alone
      val chosen = ((h * 0x9E3779B97F4A7C15L) >>> 32) % window == 0
      if i - from >= window - 1 && chosen then out += h
      i += 1
    out.result()

object Parted:
  /** `same`: tokens of its beginning an earlier prompt shares; `known`: the share of the rest that was read before */
  final case class Found(length: Int, same: Int, known: Double):
    override def toString: String =
      f"a prompt of $length: its first $same as an earlier one's, ${known * 100}%.0f%% of the rest was in earlier ones"
  /** the process's own */
  val all: Parted = Parted()
  def common(a: Array[Int], b: Array[Int]): Int =
    val n = math.min(a.length, b.length)
    var i = 0
    while i < n && a(i) == b(i) do i += 1
    i
