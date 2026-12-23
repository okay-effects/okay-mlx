package okay.mlx

import java.nio.file.{Files, Path}
import okay.effects.json.Json
import okay.llm.Ask

/** THE MACHINE'S MEMORY, as it bears on a model: macOS's pressure (1 normal, 2 warning, 4 critical) and the share
 * free. A mixture of experts mapped whole, under pressure, pages its experts in and out — Metal brings a layer's
 * experts in whole when a kernel uses them, and the OS takes them back: a decode at 0.1–0.3 tok/s, seen. Its hot
 * experts alone hold (mlx-scala's ExpertCache): under a warning 64 a layer (Qwen3.6-35B ~6 GB), critical 32 */
object Memory:
  def pressure: Int = _root_.mlx.Mlx.memoryPressure
  def freePercent: Int = _root_.mlx.Mlx.memoryFreePercent
  /** the room a mapped model's pages have (the OS's file cache and what is free), bytes */
  def room: Long = _root_.mlx.Mlx.memoryRoom

  /** what is FREE beside everyone's pages (free and speculative pages; not the file cache), bytes; -1: unknown. The
   * room counts the file cache, and a mapped model's own resident weights are in it: Qwen4 on 32 hot read 12.5 GB of
   * room with MLX holding 33 GB of 36 — the ladder grew to 64 on it and the machine swapped 5.3 of 6 GB (2026-12-15).
   * A step UP is judged by this */
  def free: Long = machine.fold(-1L)(_.free)

  /** THE MACHINE'S MEMORY by kind, bytes: free (free + speculative pages), the file cache (a mapped model's resident
   * weights among it), anonymous pages, wired (Metal's resident buffers among them), what the compressor holds, the
   * swap used */
  final case class Machine(free: Long, fileCache: Long, anonymous: Long, wired: Long, compressed: Long, swap: Long)

  /** the machine's memory now — read by `sysctl` at most every 5 s; None: unknown */
  def machine: Option[Machine] =
    val now = System.nanoTime()
    val (at, v) = machineSeen
    if now - at < 5_000_000_000L then v
    else
      val got = try
        val p = ProcessBuilder("/usr/sbin/sysctl", "-n", "hw.pagesize", "vm.page_free_count",
          "vm.page_speculative_count",
          "vm.page_pageable_external_count", "vm.page_pageable_internal_count", "vm.page_wired_count",
          "vm.compressor_bytes_used", "vm.swapusage").redirectErrorStream(true).start()
        val out = String(p.getInputStream.readAllBytes())
        p.waitFor()
        machineFrom(out)
      catch case _: Exception => None
      machineSeen = (now, got)
      got
  @volatile private var machineSeen: (Long, Option[Machine]) = (Long.MinValue / 2, None)

  /** `sysctl -n` of the page size, the free, speculative, external, internal and wired pages, the compressor's bytes
   * and the swap's usage line ("total = 6144.00M  used = 4554.75M  free = ...") */
  def machineFrom(out: String): Option[Machine] =
    val lines = out.trim.linesIterator.map(_.trim).toVector
    val nums = lines.take(7).flatMap(_.toLongOption)
    val swap = lines.drop(7).headOption.flatMap(l => """used = ([0-9.]+)M""".r.findFirstMatchIn(l))
      .map(m => (m.group(1).toDouble * 1024 * 1024).toLong)
    if nums.length < 7 then None
    else
      val page = nums(0)
      Some(Machine(page * (nums(1) + nums(2)), page * nums(3), page * nums(4), page * nums(5), nums(6),
        swap.getOrElse(0L)))

  /** a Qwen4 context's KV and state a token, bytes (OKAY_MLX_KV_BYTES_PER_TOKEN, 24 KB) — an estimate */
  def kvBytesPerToken: Long = sys.env.get("OKAY_MLX_KV_BYTES_PER_TOKEN").flatMap(_.toLongOption).getOrElse(24000L)

  /** the room a model loaded already has: what is free and its own memory (MLX's active, at most the model's size) —
   * its pages are its, not free; counted alone they read as a lack (Qwen3.6-35B whole: room 6–14 GB for 20.4 after
   * its first request, so it was reloaded with hot experts each time — its cache lost, its drafts off) */
  def roomWith(room: Long, held: Long, bytes: Long): Long = room + math.max(0L, math.min(held, bytes))

  /** THE LADDER of hot experts a layer, from the most in memory to the fewest: whole (0), 64, 32, 16 — a model moves
   * along it as the machine's room and its own speed say (16 is the floor: fewer hot experts and a decode reads them
   * from the disk at every step) */
  val ladder: Vector[Int] = Vector(0, 64, 32, 16)

  /** one step toward more pages for the model's own experts (Qwen4's 64 hot left nothing of 27 GB: 11.1 GB a step) */
  def down(now: Int): Int =
    val i = ladder.indexOf(now)
    ladder(math.min(if i < 0 then ladder.size - 1 else i + 1, ladder.size - 1))

  /** one step toward more experts in memory */
  def up(now: Int): Int =
    val i = ladder.indexOf(now)
    ladder(math.max(if i < 0 then 0 else i - 1, 0))

  /** the experts a layer a mixture of experts of `bytes` should keep, given the room and the pressure: whole (0) when
   * it fits — with a tenth to spare, no pressure; 64 a layer when it does not; 32 when not half of it does; 16 when
   * not a quarter, or the pressure is critical. (The pressure alone said normal while others' compressed memory left
   * 16.7 GB of 38 for a model of 19.5: it paged, 0.2 tok/s) */
  def slotsFor(bytes: Long, room: Long, pressure: Int, spare: Long = 0L, ram: Long = 0L): Int =
    if pressure >= 4 || room < bytes / 4 then 16
    else if pressure >= 2 || room < bytes / 2 then 32
    // a machine where the weights leave less than the headroom of memory for the system, the apps and a long context
    // keeps 32 a layer whatever the moment's room (right after a restart everything is free): a 36 GB Mac with a
    // 22.4 GB model paged whole at 5-10 s a 64-token chunk, and the orchestra's 4-5 requests at once decoded 7.3 tok/s
    // each on 32 and 4.3 on 64, MLX at 34.4 of 36 GB and swap 6.7 of 7.2 (2026-12-15). That Mac's hw.memsize is
    // 36 GiB = 38.65e9 bytes: 16.25 GB left beside Qwen4, under the 17 of headroom
    else if ram > 0 && ram - bytes < wholeHeadroom then 32
    else if room < bytes + bytes / 10 + spare then 64
    else 0

  /** what a long context needs beside the weights, asked of a model being LOADED: its KV (24 KB a token: 3.6 GB at
   * 150k), the prefixes in memory, a prompt's buffers. Whole went by the weights alone, and a 150k-token agent on a
   * model loaded into a quiet machine paged (swap 4 GB, 15 ms a token of prefill, decode 0.1-0.5 tok/s) */
  def wholeHeadroom: Long = gigabytes("OKAY_MLX_WHOLE_HEADROOM_GB", 17.0)

  def contextReserve: Long = gigabytes("OKAY_MLX_CONTEXT_RESERVE_GB", 5.0)

  /** ten easy minutes before a hot model grows again (a change each quiet second kept Qwen4 paging) */
  def quiet: Long = sys.env.get("OKAY_MLX_QUIET_SECONDS").flatMap(_.toLongOption).getOrElse(600L) * 1000 * 1000 * 1000

  /** a decode slower than this (tok/s, on a real generation) is a hot set paging its own experts: Qwen4's 64 hot gave
   * 0.4, its 32 gave 28–35 */
  def slow: Double = 3.0
  def fast: Double = 20.0

  /** THE HOT EXPERTS OF A MIXTURE OF EXPERTS, moved one step along the ladder by what the machine and the last
   * generation said: the room gone — under one generation's reservation (the room here is what is FREE beside the model
   * already in memory, so a quarter of the model, the load rule's test, would call every ordinary moment of a 36 GB
   * machine a collapse) — (or pressure up, or a decode that crawled) → down at once; easy and fast for ten
   * minutes → up; whole and no longer fitting → as the load rule says. `speed` 0: nothing measured yet. `free`: the
   * memory free beside everyone's pages (`Memory.free`) — a step UP must fit in it, not in a room that counts the
   * model's own pages; -1: unknown, the room as before */
  def slotsWanted(now: Int, bytes: Long, room: Long, pressure: Int, sinceNanos: Long,
      speed: Double = 0.0, free: Long = -1L): Int =
    if pressure >= 4 || room < reserve then down(now)
    // a slow decode steps down only where memory can be the reason: with the room there to grow into (a context of
    // 130k tokens decodes at 1–10 tok/s on a model whole in memory with 46 GB free: dropping its experts to 64 then
    // made it slower still) the slowness is the context's, not the pages'
    else if speed > 0 && speed < slow && !grown(now, bytes, room) then down(now)
    else if pressure == 1 && (speed == 0 || speed >= fast) && sinceNanos > quiet &&
        grown(now, bytes, if free >= 0 then free else room) then
      up(now)
    else if now == 0 then slotsFor(bytes, room, pressure)
    else now

  /** whether the room is there to grow a step: to all of them the room FREE beside the hot set must hold the rest of
   * the model (three quarters of it: the hot set's own share is in already) and a generation's reservation, else two
   * reservations */
  private def grown(now: Int, bytes: Long, room: Long): Boolean =
    if now == 0 then room > bytes + bytes / 10 + reserve
    else if now == 64 then room > bytes * 3 / 4 + reserve else room > reserve * 2

  /** A GENERATION'S RESERVATION: the room it needs besides the weights — its context's KV (the hybrid models keep it
   * in one layer of four: ~20 KB a token on a 35B, ~24 KB Qwen4's snapshots), a prefill's buffers —
   * OKAY_MLX_RESERVE_GB (3). Two of them on a model that does not fit page each other: 0.3 tok/s for both against 31
   * for one */
  def reserve: Long = gigabytes("OKAY_MLX_RESERVE_GB", 3.0)

  /** whether a request may start now: the room for its own reservation and those of the generations running */
  def roomFor(room: Long, running: Int, reserve: Long): Boolean = room >= reserve * (running + 1)

  /** a request's prompt as tokens, roughly: its messages' and tools' text, four characters a token — over-estimated
   * on purpose (a request that waits a little loses less than two that page each other) */
  def estimated(ask: Ask): Int = (ask.messages.map(_.toString.length).sum + ask.tools.map(_.toString.length).sum) / 4

  /** a request heavy enough to wait for the room: OKAY_MLX_GATE_TOKENS (8000) — under it never (a title, a summary
   * while an agent works: it runs between the steps of the one there, its prefill a second) */
  def heavy(ask: Ask): Boolean = estimated(ask) >= gateTokens

  /** what the request's own context will hold beside the weights: its KV (OKAY_MLX_KV_BYTES_PER_TOKEN, 24 KB: Qwen4
   * 3.6 GB at 150k) and the prefix snapshot of it (the same again, shared in part) */
  def contextBytes(ask: Ask): Long =
    estimated(ask).toLong * kvBytesPerToken
  def gateTokens: Int = sys.env.get("OKAY_MLX_GATE_TOKENS").flatMap(_.toIntOption).getOrElse(8000)

  /** whether a hot set is too big to keep: its copies more than half the room the model found — the rest is what its
   * own experts' pages are read through (Qwen4: 64 hot take 21.1 GB of a 27 GB find; a 27k-token prompt then read from
   * the disk 240 s, decode 0.4 tok/s; 32 hot, 10.6 GB: 32 tok/s) */
  def tooHot(held: Long, found: Long): Boolean = held > found / 2

  /** what a hot set's copies hold: MLX's active memory less the mapped weights, which it counts too (Qwen4 mapped:
   * 26.2 GB active on 64 hot, 23.9 on 32, for 22.4 of weights — the whole active read as "too hot" at every load) */
  def copies(held: Long, mappedBytes: Long): Long = math.max(0L, held - mappedBytes)

  /** a size set in gigabytes by a variable, else `default`; bytes */
  def gigabytes(variable: String, default: Double): Long =
    (sys.env.get(variable).flatMap(_.toDoubleOption).getOrElse(default) * 1e9).toLong

  /** a model's weights in its files, bytes: its .safetensors */
  def files(dir: Path): Long =
    val entries = Files.list(dir)
    try entries.toArray.map(_.asInstanceOf[Path]).filter(_.toString.endsWith(".safetensors"))
      .map(p => Files.size(p.toRealPath())).sum
    finally entries.close()

  /** what the model needs IN MEMORY, bytes: its files less what stays on disk — Qwen4's n-gram tables (12.8 GB of 35.2),
   * whose rows are read by range. The load rule and the ladder size a model by this (by the files, Qwen4 never fitted
   * and sat on hot experts whatever the room) */
  def bytes(dir: Path): Long = resident(files(dir), if modelType(dir).contains("qwen4_moe") then tables(dir) else 0L)

  /** the files less the tables on disk (at least a tenth of the files: a wrong table size must not make a model free) */
  def resident(files: Long, tables: Long): Long = math.max(files - tables, files / 10)

  private def tables(dir: Path): Long = try _root_.mlx.llm.Qwen4Load.tableBytes(dir) catch case _: Exception => 0L

  /** whether its hot experts are kept by layers (`Layered`) */
  def layered(dir: Path): Boolean = modelType(dir).contains("qwen4_moe")

  private def modelType(dir: Path): Option[String] =
    val f = dir.resolve("config.json")
    if !Files.exists(f) then None else Json.fromText(Files.readString(f)).field("model_type").collect { case Json.Str(s) => s }

  /** whether a model is a mixture of experts (config.json: experts) */
  def mixture(dir: Path): Boolean =
    val f = dir.resolve("config.json")
    Files.exists(f) && {
      val j = Json.fromText(Files.readString(f))
      val t = j.field("text_config").getOrElse(j)
      t.field("num_experts").exists(_.int > 0)
    }

  /** WHERE THE GATEWAY'S MEMORY GOES: MLX's active memory split into the mapped weights (counted by MLX, held by the
   * file cache), the hot copies (measured after the load and each reslot), the prefixes kept in memory (each
   * snapshot's blocks: two sharing a block count it twice), the running generations' own states (mlx-scala's
   * `Session.stateBytes`, less the KV blocks a snapshot holds too) and the rest — buffers, activations, what nothing
   * above names. Bytes */
  final case class Parts(weights: Long, hot: Long, prefixes: Long, contexts: Long, other: Long)

  def parts(active: Long, weights: Long, hot: Long, prefixes: Long, contexts: Long): Parts =
    Parts(weights, hot, prefixes, contexts, active - weights - hot - prefixes - contexts)
