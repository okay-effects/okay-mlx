package okay.mlx

/** A CLIENT HELD OR GIVEN A PRIORITY (`/admin/session`): the waiters' order, and what the state says of it */
class ControlSuite extends munit.FunSuite:
  private val none: String => Switching.Control = _ => Switching.Control()

  test("the next waiter: the oldest; a higher priority first; a held one never, though it is the oldest") {
    val ws = Seq("a", "b", "c")
    assertEquals(Switching.pick(ws, identity, none), Some("a"))
    assertEquals(Switching.pick(ws, identity, { case "c" => Switching.Control(priority = 2); case _ => Switching.Control() }),
      Some("c"))
    assertEquals(Switching.pick(ws, identity, { case "a" => Switching.Control(paused = true); case _ => Switching.Control() }),
      Some("b"))
    assertEquals(Switching.pick(ws, identity, { case "b" => Switching.Control(priority = 1); case "c" => Switching.Control(priority = 1)
      case _ => Switching.Control() }), Some("b"), "equal priority: the older")
    assertEquals(Switching.pick(Seq("a"), identity, _ => Switching.Control(paused = true)), None)
    assertEquals(Switching.pick(Seq.empty[String], identity, none), None)
  }

  test("a client held and given a priority is in the state; back to the defaults, it is gone; the priority is clamped") {
    val sw = Switching("none/none")
    assertEquals(sw.control("opencode@a", Some(true), Some(3)), Switching.Control(true, 3))
    assertEquals(sw.state.controls, Vector(("opencode@a", true, 3)))
    assertEquals(sw.control("opencode@a", None, Some(100)).priority, 9)
    assertEquals(sw.control("opencode@a", Some(false), Some(0)), Switching.Control())
    assertEquals(sw.state.controls, Vector.empty)
    assertEquals(sw.cancelClient("nobody"), 0)
  }
