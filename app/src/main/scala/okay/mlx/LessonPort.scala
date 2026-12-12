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
 * Takes a list of constraints (forbidden tokens), and `allowed` returns the tokens the next pick may take: the
 * intersection of all constraints' allowed tokens. `took` updates the state for sequential constraints (future).
 *
 * For now: only `ForbiddenTokens` (a set of token ids that cannot be generated). The port masks the logits by
 * setting forbidden tokens to −∞ (mlx-scala's `masked` does this).
 *
 * A constraint is built from a lesson's text (e.g. "forbid class" → tokenize "class" → forbid the first token).
 * The vocab is per model (`Vocab(chat.tokenizer)`), so the port is built with the right one.
 */
final class LessonPort(constraints: Vector[LessonConstraint], vocab: Vocab) extends Port:
  /** the tokens forbidden by all constraints (intersection of allowed = complement of union of forbidden) */
  private val forbidden: Set[Int] = constraints.flatMap {
    case ForbiddenTokens(_, tokenIds) => tokenIds
  }.toSet

  /** the vocabulary size (from the vocab) */
  private val vocabSize: Int = vocab.size

  def allowed: Option[Array[Int]] =
    if forbidden.isEmpty then None  // no constraints: any token
    else
      // all tokens except the forbidden ones
      val allowed = (0 until vocabSize).filterNot(forbidden).toArray
      Some(allowed)

  /** a token's yes/no without listing the vocabulary (a list of 150k ids a token) */
  override def check: Option[Int => Boolean] = Some(t => !forbidden.contains(t))

  def took(token: Int): Unit =
    // for now: no state tracking (single-token constraints). Future: sequential constraints.
    ()

/** A constraint on generation: a set of token ids that cannot be generated.
 *
 * Built from a lesson's text: tokenize the forbidden text, take the first token (or the whole sequence, future).
 * The vocab is per model, so the constraint is built with the right one.
 */
sealed trait LessonConstraint:
  def lessonId: String

final case class ForbiddenTokens(lessonId: String, tokenIds: Set[Int]) extends LessonConstraint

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
      case "forbidden_text" =>
        // tokenize the text, forbid the first token
        val text = j.field("text").map(_.string).getOrElse("")
        val tokens = vocab.encode(text)
        val firstToken = if tokens.nonEmpty then Set(tokens.head) else Set.empty[Int]
        ForbiddenTokens(id, firstToken)
      case _ =>
        // unknown kind: no constraint
        ForbiddenTokens(id, Set.empty[Int])

  /** build constraints from a lesson's JSON (the `constraints` field) */
  def fromLesson(lessonJson: okay.effects.json.Json, vocab: Vocab): Vector[LessonConstraint] =
    val id = lessonJson.field("id").map(_.string).getOrElse("")
    lessonJson.field("constraints").map(_.list.flatMap(of(_, vocab, id))).getOrElse(Vector.empty)