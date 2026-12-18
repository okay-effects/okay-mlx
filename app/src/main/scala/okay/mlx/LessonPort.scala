package okay.mlx

import mlx.llm.{Port, Tokenizer}

/** What a constraint needs from a tokenizer, no more: the vocabulary size and text to token ids. A test or another
 * model supplies its own; `Vocab(tokenizer)` is the real one (the Tokenizer is final, so it cannot be faked). */
trait Vocab:
  def size: Int
  def encode(text: String): Array[Int]

object Vocab:
  def apply(t: Tokenizer): Vocab = new Vocab:
    def size: Int = t.size
    def encode(text: String): Array[Int] = t.encode(text)

/** A decode port that turns lessons into constraints on generation (specs/decode-port-lessons.md).
 *
 * Takes a list of constraints - forbidden tokens, and forbidden token SEQUENCES - and `allowed` returns the tokens the
 * next pick may take: every token no single-token constraint forbids and none that would complete a forbidden
 * sequence. `took` keeps the last tokens, so a word the model writes in pieces ("Ban" + "ana") is stopped at the piece
 * that would complete it (the first-token-only mask did not stop it).
 *
 * The port masks the logits by setting forbidden tokens to −∞ (mlx-scala's `masked` does this). The vocab is per model
 * (`Vocab(chat.tokenizer)`), so the port is built with the right one. */
final class LessonPort(constraints: Vector[LessonConstraint], vocab: Vocab) extends Admits:
  /** the tokens forbidden by single-token constraints */
  private val forbidden: Set[Int] = constraints.collect { case ForbiddenTokens(_, tokenIds) => tokenIds }.flatten.toSet

  /** the forbidden sequences, each at least one token */
  private val sequences: Vector[Vector[Int]] =
    constraints.collect { case ForbiddenSequence(_, tokenIds) if tokenIds.nonEmpty => tokenIds }

  /** how many tokens back a sequence can look */
  private val keep: Int = if sequences.isEmpty then 0 else sequences.map(_.length - 1).max

  /** the tokens taken lately: of them a sequence's prefix may be completed */
  private var history: Vector[Int] = Vector.empty

  /** the tokens that would complete a forbidden sequence after the history */
  private var blocked: Set[Int] = Set.empty
  private def update(): Unit =
    blocked = sequences.collect { case s if history.takeRight(s.length - 1) == s.dropRight(1) => s.last }.toSet
  update()

  /** the vocabulary size (from the vocab) */
  private val vocabSize: Int = vocab.size

  def allowed: Option[Array[Int]] =
    if forbidden.isEmpty && blocked.isEmpty then None  // nothing forbidden now: any token
    else
      // all tokens except the forbidden ones
      val allowed = (0 until vocabSize).filterNot(t => forbidden.contains(t) || blocked.contains(t)).toArray
      Some(allowed)

  /** a token's yes/no without listing the vocabulary (a list of 150k ids a token) */
  override def check: Option[Int => Boolean] = Some(t => !forbidden.contains(t) && !blocked.contains(t))

  def took(token: Int): Unit =
    if keep > 0 then
      history = (history :+ token).takeRight(keep)
      update()

  /** how many of `tokens`, in order from here, no constraint stops (the history walked on a copy) */
  def admits(tokens: Array[Int]): Int =
    var h = history
    var i = 0
    var ok = true
    while ok && i < tokens.length do
      val t = tokens(i)
      ok = !forbidden.contains(t) &&
        !sequences.exists(s => s.last == t && h.takeRight(s.length - 1) == s.dropRight(1))
      if ok then
        if keep > 0 then h = (h :+ t).takeRight(keep)
        i += 1
    i

/** A constraint on generation: token ids that cannot be generated, or a sequence of them that cannot appear.
 *
 * Built from a lesson's text: tokenize the forbidden text - the whole sequence for `forbidden_text`, the ids as given
 * for the others. The vocab is per model, so the constraint is built with the right one.
 */
sealed trait LessonConstraint:
  def lessonId: String

final case class ForbiddenTokens(lessonId: String, tokenIds: Set[Int]) extends LessonConstraint

/** a token sequence that may not be generated, in order (the model may write its first tokens, not the whole) */
final case class ForbiddenSequence(lessonId: String, tokenIds: Vector[Int]) extends LessonConstraint

object LessonConstraint:
  /** parse a constraint from JSON (the `constraints` field of a lesson). `lessonId`: the lesson's id, injected by
   * the caller (the stored JSON does not repeat it); when absent from the JSON, this one is used. */
  def of(j: okay.effects.json.Json, vocab: Vocab, lessonId: String = ""): Option[LessonConstraint] =
    val id = j.field("lessonId").map(_.string).filter(_.nonEmpty).getOrElse(lessonId)
    for kind <- j.field("kind").map(_.string)
    yield kind match
      case "forbidden_tokens" =>
        val tokenIds = j.field("tokens").map(_.list.map(_.int).toSet).getOrElse(Set.empty[Int])
        ForbiddenTokens(id, tokenIds)
      case "forbidden_sequence" =>
        ForbiddenSequence(id, j.field("tokens").map(_.list.map(_.int).toVector).getOrElse(Vector.empty))
      case "forbidden_text" =>
        // the whole text, so the model cannot spell the word in pieces
        ForbiddenSequence(id, vocab.encode(j.field("text").map(_.string).getOrElse("")).toVector)
      case _ =>
        // unknown kind: no constraint
        ForbiddenTokens(id, Set.empty[Int])

  /** build constraints from a lesson's JSON (the `constraints` field) */
  def fromLesson(lessonJson: okay.effects.json.Json, vocab: Vocab): Vector[LessonConstraint] =
    val id = lessonJson.field("id").map(_.string).getOrElse("")
    lessonJson.field("constraints").map(_.list.flatMap(of(_, vocab, id))).getOrElse(Vector.empty)
