package okay.mlx

import java.nio.file.{Files, Path}
import java.nio.file.attribute.FileTime

/** THE GATEWAYS ALIVE share one memory budget: the heartbeat files, the count and the share each gets (no model) */
class PeersSuite extends munit.FunSuite:
  val dir: Path = Files.createTempDirectory("gateways-test")

  override def beforeAll(): Unit = sys.props("OKAY_MLX_GATEWAYS") = dir.toString

  override def afterAll(): Unit =
    sys.props.remove("OKAY_MLX_GATEWAYS")
    val stream = Files.list(dir)
    try stream.toArray.map(_.asInstanceOf[Path]).foreach(Files.deleteIfExists)
    finally stream.close()
    Files.deleteIfExists(dir)

  test("share: alone all of it, half with a second, a third with two"):
    assertEquals(Peers.share(12L, 1), 12L)
    assertEquals(Peers.share(12L, 2), 6L)
    assertEquals(Peers.share(12L, 3), 4L)
    // the default count is the live gateways, never under one
    assertEquals(Peers.share(12L), 12L)

  test("live: a fresh heartbeat counts, a stale one not"):
    val f = dir.resolve("gateway-1234")
    Files.writeString(f, "1234 0")
    assertEquals(Peers.live, 1)
    Files.setLastModifiedTime(f, FileTime.fromMillis(0))
    assertEquals(Peers.live, 0)

  test("join: this gateway's file is there, beaten, and gone at leave"):
    sys.props("OKAY_MLX_HEARTBEAT_SECONDS") = "1"
    try
      Peers.join(4321)
      val f = dir.resolve("gateway-4321")
      assert(Files.exists(f))
      assertEquals(Peers.live, 1)
      val t0 = Files.getLastModifiedTime(f).toMillis
      Thread.sleep(2500)
      assert(Files.getLastModifiedTime(f).toMillis > t0, "the heartbeat was not beaten")
    finally
      Peers.leave()
      sys.props.remove("OKAY_MLX_HEARTBEAT_SECONDS")
    assert(!Files.exists(dir.resolve("gateway-4321")))
    assertEquals(Peers.live, 0)
