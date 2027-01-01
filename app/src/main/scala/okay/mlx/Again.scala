package okay.mlx

import okay.effects.json.Json

/** AN AGENT GOING ROUND IN A CIRCLE IS TOLD SO (specs/again.md): once `atLeast` answers of its tools in a row brought
 * nothing new — each the same call with the same answer as before, one call over and over or several by turns — the
 * answer says it, a long one in place of itself. Of the messages alone, and each message's words depend only on those
 * before it: the prompt's beginning stays the same from turn to turn, and so its cached state */
object Again:
  /** OKAY_MLX_AGAIN=0: never */
  val on: Boolean = !sys.env.get("OKAY_MLX_AGAIN").contains("0")
  val atLeast = 3
  /** an answer longer than this is not given once more: it stands above */
  val short = 400

  private def note(n: Int): String =
    s"[Nothing new: the last $n tool calls were all made before, and their answers are the same as then, word for " +
      "word. If you wait for something to change, wait longer before you ask again. Otherwise do not repeat them: " +
      "say in one sentence what is known and what is missing, then make a different call, make the change, or finish.]"

  def said(messages: Vector[Json]): Vector[Json] = told(messages)._1

  /** the messages, and how many of the last answers in a row brought nothing new */
  def told(messages: Vector[Json]): (Vector[Json], Int) =
    val seen = scala.collection.mutable.HashSet.empty[(Option[Json], Json)]
    var calls = List.empty[Json]   // of the last assistant's turn, those not answered yet: answers come in their order
    var stale = 0
    val out = messages.map { m =>
      m.field("role") match
        case Some(Json.Str("assistant")) =>
          calls = m.field("tool_calls").toList.flatMap(_.list).flatMap(_.field("function"))
          m
        case Some(Json.Str("tool")) =>
          val call = calls.headOption
          calls = calls.drop(1)
          val content = m.field("content").getOrElse(Json.Null)
          stale = if call.isDefined && !seen.add((call, content)) then stale + 1 else 0
          (m, content) match
            case (Json.Obj(fields), Json.Str(s)) if stale >= atLeast =>
              val what = if s.length <= short then s else "(the same answer)"
              Json.Obj(fields.map {
                case ("content", _) => "content" -> Json.Str(s"$what\n${note(stale)}")
                case other => other })
            case _ => m
        // a person may ask for the same once more; what a client puts in by itself is no person's word
        case Some(Json.Str("user")) if !byClient(m) => { seen.clear(); stale = 0; m }
        case _ => m
    }
    (out, stale)

  private def byClient(m: Json): Boolean =
    m.field("content").exists { case Json.Str(s) => s.trim.startsWith("<system-reminder>"); case _ => false }
