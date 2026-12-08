//> using scala 3.3
//> using jvm 21

// A SOAK of the gateway: a mix of requests for a while — short and long prompts on Qwen4, a small model's requests
// (guest, light), clients that hang up mid-stream, a cancel-all — and after every round the invariants: nothing stuck
// (running 0, waiting 0 once quiet), the gateway answering, memory pressure seen. Prints a summary; exit 1 on a failure.
//
//   scala-cli bench/soak.scala -- [minutes=10]      (SOAK_PORT: the gateway's port, 8090)
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.Duration
import scala.util.Random

import scala.util.chaining.*

val port = sys.env.getOrElse("SOAK_PORT", "8090")
val base = s"http://127.0.0.1:$port"
val big = "mlx-community/Qwen4-35B-A3B-oQ4e-mtp"
val small = "mlx-community/Qwen3.5-4B-MLX-4bit"
val http = HttpClient.newHttpClient()
val rnd = Random(7)

def esc(s: String) = s.flatMap { case '"' => "\\\""; case '\\' => "\\\\"; case '\n' => "\\n"; case c => c.toString }
def body(model: String, system: String, user: String, tokens: Int, stream: Boolean) =
  s"""{"model":"$model","max_tokens":$tokens,"temperature":0,"stream":$stream,"messages":[""" +
    (if system.isEmpty then "" else s"""{"role":"system","content":"${esc(system)}"},""") +
    s"""{"role":"user","content":"${esc(user)}"}],"chat_template_kwargs":{"enable_thinking":false}}"""
def post(path: String, b: String, secs: Int = 600) = HttpRequest.newBuilder(URI(base + path)).timeout(Duration.ofSeconds(secs))
  .header("content-type", "application/json").POST(HttpRequest.BodyPublishers.ofString(b)).build()
def get(path: String) = http.send(HttpRequest.newBuilder(URI(base + path)).timeout(Duration.ofSeconds(20)).build(),
  HttpResponse.BodyHandlers.ofString()).body()

val failures = scala.collection.mutable.ArrayBuffer.empty[String]
val tally = scala.collection.mutable.Map.empty[String, Int].withDefaultValue(0)
def note(kind: String) = synchronized(tally(kind) += 1)
def fail(why: String) = synchronized { failures += why; println(s"FAIL: $why") }

def system(words: Int) = "Explain this line in detail: x = 1 + y * 2. " * words

/** a plain request: completes with 200 and a body */
def plain(model: String, words: Int, tokens: Int, label: String): Unit =
  try
    val r = http.send(post("/v1/chat/completions", body(model, system(words), s"Say $label ${rnd.nextInt(1000)}.", tokens, false)),
      HttpResponse.BodyHandlers.ofString())
    if r.statusCode == 200 && r.body.contains("\"choices\"") then note(label) else fail(s"$label: ${r.statusCode} ${r.body.take(120)}")
  catch case e: Exception => fail(s"$label: ${e.getClass.getSimpleName} ${e.getMessage}")

/** a streaming request the client abandons after `after` bytes: the gateway must stop it (running back to 0) */
def hangUp(words: Int): Unit =
  try
    val r = http.send(post("/v1/chat/completions", body(big, system(words), "Write a long story.", 400, true)),
      HttpResponse.BodyHandlers.ofInputStream())
    val in = r.body()
    val buf = new Array[Byte](256)
    var got = 0
    while got < 1024 && in.read(buf) > 0 do got += 256
    in.close()
    note("hang-up")
  catch case e: Exception => note("hang-up (error ok)")

def status(): String = get("/admin/status")
def field(json: String, name: String): Option[String] =
  s""""$name":(\\d+)""".r.findFirstMatchIn(json).map(_.group(1))

def quiet(label: String): Unit =
  // after a round: nothing running or waiting within 60 s (a hung-up stream stops at its next write)
  val until = System.nanoTime() + 60_000_000_000L
  var s = status()
  while (field(s, "running").exists(_ != "0") || field(s, "waiting").exists(_ != "0")) && System.nanoTime() < until do
    Thread.sleep(1000); s = status()
  if field(s, "running").exists(_ != "0") || field(s, "waiting").exists(_ != "0") then
    fail(s"$label: not quiet after 60 s: running ${field(s, "running")} waiting ${field(s, "waiting")}")
  field(s, "memory_pressure").foreach(p => if p != "1" then println(s"  (memory pressure $p after $label)"))

@main def soak(minutes: Int = 10): Unit =
  val end = System.nanoTime() + minutes * 60L * 1_000_000_000L
  var round = 0
  while System.nanoTime() < end && failures.isEmpty do
    round += 1
    val kind = rnd.nextInt(5)
    val t = System.nanoTime()
    kind match
      case 0 => plain(big, 40, 60, "short")                      // a small prompt
      case 1 => plain(big, 900, 30, "long")                      // a ~16k-token prompt (cached after the first)
      case 2 =>                                                    // two long ones at once: one waits for room
        val ts = Seq.fill(2)(Thread.ofVirtual().start(() => plain(big, 600 + rnd.nextInt(300), 30, "pair")))
        ts.foreach(_.join())
      case 3 => hangUp(300)                                        // the client leaves mid-stream
      case _ => plain(small, 20, 40, "guest")                      // a guest on the small model beside the big one
    quiet(s"round $round (kind $kind)")
    println(f"round $round kind $kind: ${(System.nanoTime() - t) / 1e9}%.1f s")
    if rnd.nextInt(8) == 0 then
      try
        val code = http.send(post("/admin/cancel", "{}", 20), HttpResponse.BodyHandlers.ofString()).statusCode
        note(s"cancel-all $code")
      catch case e: Exception => fail(s"cancel: ${e.getMessage}")
  println(s"\nrounds $round; ${tally.toSeq.sortBy(_._1).map((k, v) => s"$k $v").mkString(", ")}")
  println(s"final status: ${status().take(300)}")
  if failures.nonEmpty then { println(s"${failures.size} failure(s)"); sys.exit(1) } else println("soak ok")
