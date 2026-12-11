package okay.mlx

import mlx.llm.Tokenizer
import weft.graph.PlanConstraint

/** THE PLAN GRAMMAR AT THE GATEWAY (SPEC §17.6): the same constraint Weft's own engine applies, as mlx-scala's decode
 * `Port` - before each token the ids whose text keeps the plan a valid prefix are allowed (the whole vocabulary is
 * swept: a plan's steps are small), and the token taken moves the grammar on. So a model that plans cannot write
 * broken JSON, an unknown dependency or a second answer; it chooses among the forms the grammar allows. */
final class PlanPort(text: Int => String, vocab: Int, stops: Set[Int]) extends Phase:
  private val plan = PlanConstraint(text, stops)

  /** the plan is complete: only a stop token may follow */
  def done: Boolean = plan.complete

  def allowed: Option[Array[Int]] =
    if plan.complete then Some(stops.toArray)
    else
      val ok = (0 until vocab).filter(plan.allows).toArray
      // the grammar is built so a plan can always go on; none allowed is a bug, not a model's mistake
      if ok.isEmpty then throw new IllegalStateException("the plan grammar allows no token") else Some(ok)

  def took(token: Int): Unit = plan.commit(token)

object PlanPort:
  def apply(tokenizer: Tokenizer, stops: Set[Int]): PlanPort =
    new PlanPort(t => tokenizer.decode(Vector(t)), tokenizer.size, stops)
