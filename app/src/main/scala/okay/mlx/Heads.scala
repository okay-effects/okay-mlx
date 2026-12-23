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
final class Heads(keep: Int = 8, min: Int = Heads.minTokens, file: java.nio.file.Path | Null = null):
  private val byClient = scala.collection.mutable.LinkedHashMap.empty[String, Vector[Array[Int]]]
  // kept across restarts (a promotion restarts the gateway): read once, written when a head is new
  if file != null then Heads.read(file.nn).foreach((c, hs) => byClient(c) = hs)

  def mark(client: String, tokens: Array[Int], firstMark: Int, lineStart: Int => Boolean): Option[Int] =
    val head = tokens.take(math.max(0, firstMark))
    // too short to share `min` tokens: not remembered either (the gateway's own short questions, asked in the
    // client's name, would push the client's real heads out of the few kept)
    if firstMark < min then None else synchronized {
      val past = byClient.getOrElse(client, Vector.empty)
      val shared = past.iterator.map(Heads.common(_, tokens)).maxOption.getOrElse(0)
      val known = past.exists(java.util.Arrays.equals(_, head))
      byClient.remove(client)
      byClient(client) = (head +: past.filterNot(java.util.Arrays.equals(_, head))).take(keep)
      // the clients kept are bounded too (each a few hundred KB at most)
      while byClient.size > 64 do byClient.remove(byClient.head._1)
      if !known && file != null then
        try Heads.write(file.nn, byClient.toVector)
        catch case e: Exception => System.err.println(s"[Warn] heads not written: ${e.getMessage}")
      if shared < min || shared >= firstMark then None
      else Iterator.iterate(shared)(_ - 1).takeWhile(_ >= min).find(lineStart)
    }

object Heads:
  /** OKAY_MLX_HEAD_MIN (2048): a shared head shorter than this is not worth a state */
  val minTokens: Int = sys.env.get("OKAY_MLX_HEAD_MIN").flatMap(_.toIntOption).getOrElse(2048)
  /** OKAY_MLX_HEADS=0: no learned marks */
  val on: Boolean = !sys.env.get("OKAY_MLX_HEADS").contains("0")

  /** where a model's heads are kept: ~/.okay-mlx/heads/<model>.bin — token ids, so a tokenizer's own */
  def at(model: String): java.nio.file.Path =
    java.nio.file.Path.of(sys.props("user.home"), ".okay-mlx", "heads", model.replaceAll("[^A-Za-z0-9._-]", "_") + ".bin")

  def write(f: java.nio.file.Path, all: Vector[(String, Vector[Array[Int]])]): Unit =
    java.nio.file.Files.createDirectories(f.getParent)
    val tmp = f.resolveSibling(f.getFileName.toString + ".tmp")
    val out = java.io.DataOutputStream(java.io.BufferedOutputStream(java.nio.file.Files.newOutputStream(tmp)))
    try
      out.writeInt(all.size)
      all.foreach { (c, hs) =>
        out.writeUTF(c); out.writeInt(hs.size)
        hs.foreach { h => out.writeInt(h.length); h.foreach(out.writeInt) }
      }
    finally out.close()
    java.nio.file.Files.move(tmp, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING)

  def read(f: java.nio.file.Path): Vector[(String, Vector[Array[Int]])] =
    if !java.nio.file.Files.exists(f) then Vector.empty
    else
      val in = java.io.DataInputStream(java.io.BufferedInputStream(java.nio.file.Files.newInputStream(f)))
      try Vector.fill(in.readInt())((in.readUTF(), Vector.fill(in.readInt())(Array.fill(in.readInt())(in.readInt()))))
      catch case e: Exception =>
        System.err.println(s"[Warn] heads not read ($f): ${e.getMessage}"); Vector.empty
      finally in.close()

  def common(a: Array[Int], b: Array[Int]): Int =
    val n = math.min(a.length, b.length)
    var i = 0
    while i < n && a(i) == b(i) do i += 1
    i
