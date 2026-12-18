package okay.mlx

import mlx.llm.Port

/** A PORT THAT ENDS: its text is complete (a grammar at its end), so `Ports.andThen` may move to the next one. A mask
 * that never ends (forbidden tokens) is no Phase: it stays for the whole answer. */
trait Phase extends Port:
  def done: Boolean

/** A PORT THAT CAN TELL AHEAD how many of these tokens it would take in order from where it is, its state unchanged:
 * what another port forces (jump-forward) is taken only as far as this one allows it */
trait Admits extends Port:
  def admits(tokens: Array[Int]): Int

/** PORTS COMPOSED: one step of a model may be held to several constraints at once - the plan's grammar AND the
 * lessons' forbidden tokens AND an exact quote. Each is a state machine; the model only chooses among the transitions
 * they allow, and every port is told the token taken so each keeps its own state.
 */
object Ports:
  /** both at once: a token only if each allows it (`None`: that one allows any), both told what was taken */
  def both(a: Port, b: Port): Port = new Port:
    def allowed: Option[Array[Int]] = (a.allowed, b.allowed) match
      case (None, x) => x
      case (x, None) => x
      case (Some(x), Some(y)) =>
        val keep = y.toSet
        Some(x.filter(keep.contains))

    override def check: Option[Int => Boolean] = for ca <- a.check; cb <- b.check yield (t: Int) => ca(t) && cb(t)

    // what one forces, as far as the other admits it in order (a port that cannot tell admits none of it)
    override def forced: Array[Int] =
      def under(f: Array[Int], other: Port): Array[Int] = other match
        case o: Admits => f.take(o.admits(f))
        case _ => Array.emptyIntArray
      val fa = a.forced
      if fa.nonEmpty then under(fa, b) else under(b.forced, a)

    def took(token: Int): Unit =
      a.took(token); b.took(token)

  /** `first` until its text is complete, `next` after it (the token that completed it is the first's last): a session
   * that moves through phases - a plan's grammar, then the answer's */
  def andThen(first: Phase, next: Port): Port = new Port:
    private var moved = false
    private def after: Boolean = moved || first.done
    def allowed: Option[Array[Int]] = if after then next.allowed else first.allowed
    override def check: Option[Int => Boolean] = if after then next.check else first.check
    override def forced: Array[Int] = if after then next.forced else first.forced
    def took(token: Int): Unit =
      if after then next.took(token)
      else
        first.took(token)
        if first.done then moved = true

