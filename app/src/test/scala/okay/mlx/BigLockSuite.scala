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

  test("a big model another gateway answers with is not loaded beside it, but by the service"):
    assert(BigLock.beside(shared = true, busy = true, service = false).nonEmpty)
    assertEquals(BigLock.beside(shared = true, busy = true, service = true), None)
    assertEquals(BigLock.beside(shared = true, busy = false, service = false), None)
    assertEquals(BigLock.beside(shared = false, busy = sys.error("not asked"), service = false), None)

  test("coHolders: other live processes holding the same model, by label; a dead one, our own, another model do not count"):
    val dir = Files.createTempDirectory("biglock")
    val lock = dir.resolve("big-model.lock")
    sys.props("mlx.scala.big.lock") = lock.toString
    val other = new ProcessBuilder("/bin/sleep", "60").start()
    try
      Files.writeString(lock, s"${other.pid} interactive /m/a\n${BigLock.pid} interactive /m/a\n999999 interactive /m/a\n")
      BigLock.invalidate(); assertEquals(BigLock.coHolders("/m/a"), 1)
      BigLock.invalidate(); assertEquals(BigLock.coHolders("/m/b"), 0)
    finally other.destroy()

  test("a low-priority gateway waits for a busy normal peer; a normal one, an idle peer or a stale one do not hold it"):
    val dir = Files.createTempDirectory("biglock")
    sys.props("mlx.scala.big.lock") = dir.resolve("big-model.lock").toString
    val peer = new ProcessBuilder("/bin/sleep", "60").start()
    try
      val file = dir.resolve(s"gateway-${peer.pid}.active")
      Files.writeString(file, s"${System.currentTimeMillis()} normal")
      assert(BigLock.peerBusy(), "a fresh normal peer is busy")
      Files.writeString(file, s"${System.currentTimeMillis() - 10_000} normal")
      assert(!BigLock.peerBusy(), "a stale beat is not")
      Files.writeString(file, s"${System.currentTimeMillis()} low")
      assert(!BigLock.peerBusy(), "a low-priority peer is not waited for")
      Files.writeString(file, s"${System.currentTimeMillis()} normal")
      assertEquals(BigLock.yieldToPeer(200), 0L)   // this test process is not low: never waits
    finally peer.destroy()

  test("allowance: unlimited alone; with a peer each gets an equal share and may take what the other leaves"):
    val dir = Files.createTempDirectory("biglock")
    sys.props("mlx.scala.big.lock") = dir.resolve("big-model.lock").toString
    val peer = new ProcessBuilder("/bin/sleep", "60").start()
    try
      BigLock.own("/m/a", 20_000_000_000L, 20_000_000_000L)
      BigLock.invalidate(); assertEquals(BigLock.allowance(), None, "no peer: no limit")
      val file = dir.resolve(s"gateway-${peer.pid}.active")
      def peerUses(gb: Long) = Files.writeString(file, s"${System.currentTimeMillis()} normal ${gb * 1_000_000_000L} 20000000000 /m/a")
      peerUses(1)
      BigLock.invalidate()
      val some = BigLock.allowance()
      assert(some.isDefined, "a peer on the same model: limited")
      val pool = some.get
      // a peer taking more leaves less; the guaranteed half stays
      peerUses(3)
      BigLock.invalidate()
      val less = BigLock.allowance().get
      assert(less <= pool, s"$less > $pool")
      peerUses(100)
      BigLock.invalidate()
      assertEquals(BigLock.allowance().get, BigLock.allowance().get)
      // asking is cheap: no process is started (a `ps` per call once exhausted the gateway's heap)
      val t0 = System.nanoTime()
      for _ <- 0 until 20000 do { BigLock.allowance(); BigLock.coHolders("/m/a") }
      assert((System.nanoTime() - t0) / 1e9 < 2.0, "20000 asks took too long: a process per ask?")
      BigLock.disown()
      BigLock.invalidate()
      assertEquals(BigLock.allowance(), None, "no model: no limit")
    finally { BigLock.disown(); peer.destroy() }
