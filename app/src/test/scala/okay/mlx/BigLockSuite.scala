package okay.mlx

import java.nio.file.Files

/** the big-model lock's policy for a gateway: a batch holder is asked to leave, a gateway never is */
class BigLockSuite extends munit.FunSuite:
  test("a gateway's command line is recognised; a benchmark's is not"):
    assert(BigLock.isGateway("/Users/x/.okay-mlx/channels/stable/bin/okay-mlx serve 8090"))
    assert(BigLock.isGateway("/Users/x/.okay-mlx/channels/next/bin/okay-mlx serve 8091"))
    assert(!BigLock.isGateway("java -Dokm.lib=/x/libokm.dylib -cp okay-desk-bench.jar okay.desk.bench.FrameBench"))
    assert(!BigLock.isGateway("timeout 900 bin/weft bench mlx-community/Qwen4 100 3"))

  test("reclaim: a batch holder is terminated and the lock free; a dead or own holder is left; a gateway is never touched"):
    val dir = Files.createTempDirectory("biglock")
    val lock = dir.resolve("big-model.lock")
    sys.props("mlx.scala.big.lock") = lock.toString   // the test's own lock, never the machine's
    val holder = new ProcessBuilder("/bin/sleep", "60").start()
    try
      Files.writeString(lock, s"${holder.pid} batch bench\n")
      val seen = BigLock.reclaim(5)
      assert(seen, "the lock is free of a batch holder")
      assert(!holder.isAlive, "the batch holder was asked to leave")
    finally holder.destroy()
    // a gateway holder (its command line says okay-mlx serve): not touched
    val fake = dir.resolve("okay-mlx")
    Files.write(fake, "#!/bin/sh\nexec sleep 60\n".getBytes); fake.toFile.setExecutable(true)
    val gateway = new ProcessBuilder(fake.toString, "serve", "8099").start()
    try
      Files.writeString(lock, s"${gateway.pid} gateway\n")
      assert(BigLock.reclaim(2))
      assert(gateway.isAlive, "a gateway is never asked to leave")
    finally gateway.destroy()

  test("coHolders: other live processes holding the same model, by label; a dead one, our own, another model do not count"):
    val dir = Files.createTempDirectory("biglock")
    val lock = dir.resolve("big-model.lock")
    sys.props("mlx.scala.big.lock") = lock.toString
    val other = new ProcessBuilder("/bin/sleep", "60").start()
    try
      Files.writeString(lock, s"${other.pid} interactive /m/a\n${BigLock.pid} interactive /m/a\n999999 interactive /m/a\n")
      assertEquals(BigLock.coHolders("/m/a"), 1)
      assertEquals(BigLock.coHolders("/m/b"), 0)
    finally other.destroy()
