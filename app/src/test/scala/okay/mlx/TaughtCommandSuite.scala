package okay.mlx

import weft.abilities.{Made, Place, Taught}

/** what was taught is confirmed by its name typed again, and by nothing else */
class TaughtCommandSuite extends munit.FunSuite:
  test("listed, confirmed only when the name is typed, suspended"):
    val taught = Taught(java.nio.file.Files.createTempDirectory("taught"))
    taught.catalogue.put(Made("travel-distance", "motion", "how far a body goes", Vector(Place("v", "speed", "m/s"),
      Place("t", "time", "s")), Place("d", "distance", "m"), "v * t"))
    var said = Vector.empty[String]
    def run(typed: String, args: String*) =
      said = Vector.empty
      assert(TaughtCommand.run(args.toList, taught, said :+= _, () => Option(typed))); said.mkString("\n")
    def state = taught.catalogue.all.head.state
    assert(run("", "taught").contains("v * t"))
    assert(run(null, "confirm", "travel-distance").contains("no terminal"))
    run("yes", "confirm", "travel-distance"); assertEquals(state, Made.State.Provisional)
    run("travel-distance", "confirm", "travel-distance"); assertEquals(state, Made.State.Confirmed)
    run("", "suspend", "travel-distance", "too", "far"); assertEquals(state, Made.State.Suspended)
    assert(!TaughtCommand.run(List("serve"), taught))
