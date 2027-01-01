package okay.mlx

/** THE BEGINNING A CLIENT'S SHORT PROMPTS SHARE: a job asks thousands of short questions with the same instructions
 * before each (45 thousand requests in three days, most of 137-226 tokens, 13 of them from the cache). The text shared
 * lies INSIDE the message, where the chat has no mark, and is far shorter than `Heads` looks at. Here the last `keep`
 * prompts of a client are remembered, and a new one is given the place up to which it goes with them: its state is
 * kept there once (`Session.heads`), and every next prompt with that beginning is read from it.
 *
 * The place: of the past prompts sharing `min` tokens or more with this one (two at least), what half of them share. A
 * word met twice by chance moves it a token or two, and each place is a state of its own: one given lately within
 * `near` tokens before it, with the same tokens to there, is given again. In memory only: a restart learns it anew
 * from the first three prompts */
final class ShortHeads(keep: Int = 16, min: Int = ShortHeads.minTokens, near: Int = 16):
  private final class Client:
    var past: Vector[Array[Int]] = Vector.empty
    var places: Vector[Array[Int]] = Vector.empty   // the beginnings given, the newest first
  private val byClient = scala.collection.mutable.LinkedHashMap.empty[String, Client]

  def mark(client: String, tokens: Array[Int]): Option[Int] = synchronized {
    val c = byClient.remove(client).getOrElse(Client())
    byClient(client) = c
    while byClient.size > 64 do byClient.remove(byClient.head._1)
    val shared = c.past.map(Heads.common(_, tokens)).filter(_ >= min).sorted
    c.past = (tokens +: c.past).take(keep)
    if shared.size < 2 then None
    else
      // the last token is always fed: a prompt asked again whole is a twin, not a beginning
      val at = math.min(shared(shared.size / 2), tokens.length - 1)
      val known = c.places.filter(g => g.length <= at && at - g.length <= near && Heads.common(g, tokens) == g.length)
        .maxByOption(_.length)
      val head = known.getOrElse(tokens.take(at))
      c.places = (head +: c.places.filterNot(java.util.Arrays.equals(_, head))).take(8)
      Some(head.length).filter(_ >= min)
  }

object ShortHeads:
  /** OKAY_MLX_SHORT_HEAD_MIN (48): a beginning shorter than this costs about what it saves; 0: none learned */
  val minTokens: Int = sys.env.get("OKAY_MLX_SHORT_HEAD_MIN").flatMap(_.toIntOption).getOrElse(48)
