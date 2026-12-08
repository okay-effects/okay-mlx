package okay.mlx

import java.io.{IOException, OutputStream}

/** A STREAM THAT STAYS ALIVE: the response's output while a request waits for the room or computes a long prompt (a
 * 100k-token prefill is minutes with no token). A streaming request that has had no byte for `idle` seconds gets its
 * response head and an SSE comment line (`: keep-alive`, which every SSE reader skips) at once and every `idle` seconds
 * after — the client sees a live stream, not a timeout — and the gateway's own head, written when it begins, is dropped
 * (one head only). A heartbeat that fails to write means the client is gone: the request's `Switching.Token` is
 * cancelled, so a request still waiting for the room or still prefilling stops (no ghosts).
 *
 * Gateway writes go through whole and in order (the heartbeat never lands inside one: `synchronized`). Requests that
 * do not stream, and ones that finish in under `idle` seconds, are untouched. */
final class Early(out: OutputStream, token: Switching.Token, streaming: Boolean, idle: Long = Early.idleMillis)
    extends OutputStream:
  @volatile private var last = System.currentTimeMillis()
  @volatile private var done = false
  @volatile private var headSent = false
  private var dropped = false

  /** whether the early head went out: an error after it is an SSE event, not a status */
  def started: Boolean = headSent

  private val beat = Thread(() =>
    try
      while !done do
        Thread.sleep(math.max(250L, math.min(idle, 1000L)))
        if !done && System.currentTimeMillis() - last >= idle then
          synchronized {
            if !done && System.currentTimeMillis() - last >= idle then
              if !headSent then
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\n" +
                  "Connection: close\r\n\r\n").getBytes("UTF-8"))
                headSent = true
              out.write(": keep-alive\n\n".getBytes("UTF-8"))
              Metrics.keepAlives.incrementAndGet()
              out.flush()
              last = System.currentTimeMillis()
          }
    catch
      case _: IOException => token.cancel()
      case _: InterruptedException => ()
  , "okay-mlx-keepalive")
  beat.setDaemon(true)
  if streaming then beat.start()

  /** the request is over: no more heartbeats */
  override def close(): Unit =
    done = true
    beat.interrupt()

  override def write(b: Int): Unit = write(Array(b.toByte), 0, 1)
  override def write(bytes: Array[Byte], off: Int, len: Int): Unit = synchronized {
    // the gateway's head, once ours is out: dropped
    if headSent && !dropped && len >= 9 && String(bytes, off, 9, "UTF-8") == "HTTP/1.1 " then dropped = true
    else
      out.write(bytes, off, len)
      last = System.currentTimeMillis()
  }
  override def flush(): Unit = synchronized { out.flush() }

object Early:
  /** a streaming request quiet this long (OKAY_MLX_KEEPALIVE_SECONDS, 10; 0 off) gets a heartbeat */
  def idleMillis: Long = sys.env.get("OKAY_MLX_KEEPALIVE_SECONDS").flatMap(_.toLongOption).getOrElse(10L) * 1000
