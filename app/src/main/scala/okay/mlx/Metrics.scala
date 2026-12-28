package okay.mlx

import java.util.concurrent.atomic.AtomicLong
import scala.collection.mutable

/** WHAT THE GATEWAY DID, counted: requests, prefix cache hits, the ladder's moves, waits, drops, cancels, keep-alives,
 * persists — and a ring of the last generations' speeds. `/admin/metrics` prints them in Prometheus' text format,
 * `/admin/status` the ring; counters since the process started (an idle restart zeroes them). */
object Metrics:
  private val counters = mutable.LinkedHashMap.empty[String, AtomicLong]
  private val help = mutable.LinkedHashMap.empty[String, String]
  private def counter(name: String, doc: String): AtomicLong =
    help(name) = doc
    counters.getOrElseUpdate(name, AtomicLong())

  val requests = counter("okay_mlx_requests_total", "generations finished")
  val promptTokens = counter("okay_mlx_prompt_tokens_total", "prompt tokens of finished generations")
  val cachedTokens = counter("okay_mlx_cached_tokens_total", "of those, tokens a prefix cache gave (memory or disk)")
  val outTokens = counter("okay_mlx_output_tokens_total", "tokens generated")
  val slotMoves = counter("okay_mlx_slot_moves_total", "hot-expert ladder moves (in place)")
  val reloads = counter("okay_mlx_reloads_total", "model reloads for the memory")
  val persists = counter("okay_mlx_persists_total", "times prefixes were written to disk")
  val persistedPrefixes = counter("okay_mlx_persisted_prefixes_total", "prefix snapshots written to disk")
  val waits = counter("okay_mlx_waits_total", "heavy requests that waited for room")
  val gateTimeouts = counter("okay_mlx_gate_timeouts_total", "heavy requests that started after the gate's seconds")
  val gaveWay = counter("okay_mlx_gave_way_total", "light requests that waited for a heavy one to start")
  val dropped = counter("okay_mlx_dropped_total", "waiting requests dropped (asked again, or the client gone)")
  val cancelled = counter("okay_mlx_cancelled_total", "generations stopped (asked again, client gone, /admin/cancel)")
  val keepAlives = counter("okay_mlx_keepalives_total", "keep-alive comments sent to quiet streams")
  val warms = counter("okay_mlx_warms_total", "times the idle model was kept warm")
  val warmsSlow = counter("okay_mlx_warms_slow_total", "of those, over a second: its buffers had been paged out")
  val warmMillis = counter("okay_mlx_warm_millis_total", "milliseconds spent keeping the idle model warm")
  val lightStays = counter("okay_mlx_light_stays_total", "light requests for another model served by the loaded one")

  /** a finished generation: its prompt, what the cache gave, the tokens and decode speed and time — kept */
  final case class Done(at: Long, model: String, client: String, prompt: Int, cached: Int, tokens: Int,
      prefillMs: Long, perSecond: Double, decodeMs: Long = 0L)

  /** an answer this short says nothing by its tokens a second: 5 tokens over 17 s in a batch of four read as
   * "0.3 tok/s" while the long ones beside it decoded at 15–21 (2026-12-15) — its time is what is shown */
  val shortReply: Int = 8
  private val ring = mutable.ArrayDeque.empty[Done]

  def finished(d: Done): Unit =
    requests.incrementAndGet(); promptTokens.addAndGet(d.prompt); cachedTokens.addAndGet(d.cached)
    outTokens.addAndGet(d.tokens)
    synchronized { ring.append(d); while ring.size > 50 do ring.removeHead() }

  def recent: Vector[Done] = synchronized(ring.toVector)

  /** Prometheus' text format: the counters, and gauges from the machine and the model now */
  def text(gauges: Seq[(String, String, Double)]): String =
    val b = StringBuilder()
    counters.foreach { (name, c) =>
      b ++= s"# HELP $name ${help(name)}\n# TYPE $name counter\n$name ${c.get}\n"
    }
    gauges.foreach { (name, doc, v) => b ++= s"# HELP $name $doc\n# TYPE $name gauge\n$name $v\n" }
    b.toString
