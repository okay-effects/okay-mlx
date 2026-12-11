package okay.mlx

import mlx.llm.Port

/** PORTS COMPOSED: one step of a model may be held to several constraints at once - the plan's grammar AND the
 * lessons' forbidden tokens AND an exact quote. Each is a state machine; the model only chooses among the transitions
 * they allow, and every port is told the token taken so each keeps its own state. The seam to grow: `then` (one
 * grammar until it completes, the next after it) for a session that moves through phases.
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

    def took(token: Int): Unit =
      a.took(token); b.took(token)
