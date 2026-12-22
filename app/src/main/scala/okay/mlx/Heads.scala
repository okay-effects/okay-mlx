package okay.mlx

/** WHERE A CLIENT'S PROMPTS PART: an agent's system prompt is the same text from session to session but for a few
 * lines near its end — opencode writes the date and the working directory there, after ~9k tokens of rules, and the
 * tools come after them. The cache keeps a state only at marks (`Chat.marks`: the end of the system part, the last
 * message), and a linear layer's state cannot be cut back, so a session in another directory or on another day read
 * all of it again (13133 tokens, 331 s on a crowded Qwen4, 2026-12-22). Here the heads of a client's recent prompts
 * (up to their first mark) are kept, and a new prompt's longest common prefix with them, backed off to the start of
 * its line, is one more mark: the state there is kept, and the next session that parts at the same line restores it.
 *
 * `keep` heads a client, a mark only `min` tokens or more in and before the prompt's first mark (past it, that mark
 * serves). `lineStart(tokens, i)`: whether a line begins at token `i` (the token before it ends with a newline). */
final class Heads(keep: Int = 8, min: Int = Heads.minTokens):
  private val byClient = scala.collection.mutable.LinkedHashMap.empty[String, Vector[Array[Int]]]

  def mark(client: String, tokens: Array[Int], firstMark: Int, lineStart: Int => Boolean): Option[Int] =
    val head = tokens.take(math.max(0, firstMark))
    synchronized {
      val past = byClient.getOrElse(client, Vector.empty)
      val shared = past.iterator.map(Heads.common(_, tokens)).maxOption.getOrElse(0)
      byClient.remove(client)
      byClient(client) = (head +: past.filterNot(java.util.Arrays.equals(_, head))).take(keep)
      // the clients kept are bounded too (each a few hundred KB at most)
      while byClient.size > 64 do byClient.remove(byClient.head._1)
      if shared < min || shared >= firstMark then None
      else Iterator.iterate(shared)(_ - 1).takeWhile(_ >= min).find(lineStart)
    }

object Heads:
  /** OKAY_MLX_HEAD_MIN (2048): a shared head shorter than this is not worth a state */
  val minTokens: Int = sys.env.get("OKAY_MLX_HEAD_MIN").flatMap(_.toIntOption).getOrElse(2048)
  /** OKAY_MLX_HEADS=0: no learned marks */
  val on: Boolean = !sys.env.get("OKAY_MLX_HEADS").contains("0")

  def common(a: Array[Int], b: Array[Int]): Int =
    val n = math.min(a.length, b.length)
    var i = 0
    while i < n && a(i) == b(i) do i += 1
    i
