package okay.mlx

import okay.effects.json.Json

import java.io.ByteArrayOutputStream
import java.net.{InetSocketAddress, Socket}

/** MCP TOOLS FOR MODELS (the gateway's `/mcp`: `models`, `model_run`): an agent that has MCP but no shell lists the models the
 * gateway serves and asks one of them a question, so it can hand a cheap sub-task (a summary, an extraction, a second opinion)
 * to a local model and keep its own context small. They call the gateway's own HTTP door on loopback (`/v1/models`,
 * `/v1/chat/completions`), so everything the door does - switching, the memory ceiling (503), `weft/` models, guests -
 * applies unchanged; nothing here loads or schedules a model by itself. A model that is not loaded is loaded (and another
 * may be unloaded) as for any client: `status` tells which is loaded; prefer that one. */
object ModelTools:
  /** the port this gateway listens on (set by `serve`) */
  @volatile var port: Int = 8090

  private def s(x: String): Json = Json.Str(x)

  val modelsTool: Json = Json.obj("name" -> s("models"),
    "description" -> s("The models this gateway serves (ids), the one loaded now first when known. Ids with the prefix weft/ run on okay-weft."),
    "inputSchema" -> Json.obj("type" -> s("object"), "properties" -> Json.obj()))

  val modelRunTool: Json = Json.obj("name" -> s("model_run"),
    "description" -> s("Ask a local model one question and read its answer: a stateless chat completion (system + prompt), " +
      "bounded by max_tokens (default 256, at most 2048). The model may have to be loaded first (seconds to minutes; a busy " +
      "or full machine answers an error, try later); prefer the model `status` says is loaded. The reply's reasoning block is cut."),
    "inputSchema" -> Json.obj("type" -> s("object"), "required" -> Json.arr(s("model"), s("prompt")),
      "properties" -> Json.obj("model" -> Json.obj("type" -> s("string"), "description" -> s("an id from `models`")),
        "prompt" -> Json.obj("type" -> s("string")), "system" -> Json.obj("type" -> s("string")),
        "max_tokens" -> Json.obj("type" -> s("integer")), "temperature" -> Json.obj("type" -> s("number")))))

  /** (status, body) of one request to the gateway itself */
  private def call(method: String, path: String, body: String, timeoutMs: Int): (Int, String) =
    val sock = Socket()
    try
      sock.connect(InetSocketAddress("127.0.0.1", port), 3000); sock.setSoTimeout(timeoutMs)
      val payload = body.getBytes("UTF-8")
      val out = sock.getOutputStream
      val head = (s"$method $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n" +
        (if method == "POST" then s"Content-Type: application/json\r\nContent-Length: ${payload.length}\r\n" else "") + "\r\n").getBytes("UTF-8")
      out.write(head ++ payload); out.flush()   // one write: the request arrives whole
      val all = ByteArrayOutputStream(); val buf = new Array[Byte](8192)
      var n = sock.getInputStream.read(buf)
      while n >= 0 do { all.write(buf, 0, n); n = sock.getInputStream.read(buf) }
      val text = String(all.toByteArray, "UTF-8")
      val cut = text.indexOf("\r\n\r\n")
      if cut < 0 then (502, "no HTTP answer")
      else
        val head = text.take(cut)
        val status = head.takeWhile(_ != '\r').split(' ').lift(1).flatMap(_.toIntOption).getOrElse(502)
        val raw = text.drop(cut + 4)
        (status, if head.toLowerCase.contains("transfer-encoding: chunked") then dechunk(raw) else raw)
    finally sock.close()

  private def dechunk(raw: String): String =
    val out = StringBuilder(); var i = 0; var done = false
    while !done && i < raw.length do
      val nl = raw.indexOf("\r\n", i)
      if nl < 0 then done = true
      else
        val size = scala.util.Try(Integer.parseInt(raw.substring(i, nl).trim.takeWhile(_ != ';'), 16)).getOrElse(0)
        if size == 0 then done = true else { out.append(raw.substring(nl + 2, nl + 2 + size)); i = nl + 2 + size + 2 }
    out.toString

  /** one completion through the gateway's own door: the answer's text, its reasoning cut; or why there is none */
  def complete(body: String): Either[String, String] =
    try
      val (status, resp) = call("POST", "/v1/chat/completions", body, 600000)
      if status / 100 != 2 then Left(s"the gateway answered $status: ${resp.take(300)}")
      else
        Json.fromText(resp).field("choices").flatMap(_.list.headOption).flatMap(_.field("message"))
          .flatMap(_.field("content")).collect { case Json.Str(x) => x.split("</think>").last.trim }
          .toRight("the model answered nothing")
    catch case e: Exception => Left(s"the model did not answer: ${e.getMessage}")

  /** (text, is an error) */
  def models(): (String, Boolean) =
    try
      val (status, body) = call("GET", "/v1/models", "", 10000)
      if status / 100 != 2 then (s"the gateway answered $status: ${body.take(200)}", true)
      else
        val ids = Json.fromText(body).field("data").map(_.list.flatMap(_.field("id").collect { case Json.Str(x) => x })).getOrElse(Nil)
        (ids.mkString("\n"), false)
    catch case e: Exception => (s"could not list models: ${e.getMessage}", true)

  def run(args: Json): (String, Boolean) =
    val model = args.field("model").collect { case Json.Str(x) if x.nonEmpty => x }
    val prompt = args.field("prompt").collect { case Json.Str(x) if x.nonEmpty => x }
    (model, prompt) match
      case (Some(m), Some(p)) =>
        val max = args.field("max_tokens").collect { case Json.Num(n) => n.toInt }.getOrElse(256).max(1).min(2048)
        val temp = args.field("temperature").collect { case Json.Num(n) => n.toDouble }.getOrElse(0.0)
        val msgs = args.field("system").collect { case Json.Str(x) if x.nonEmpty => x }.toVector.map(x =>
          Json.obj("role" -> s("system"), "content" -> s(x))) :+ Json.obj("role" -> s("user"), "content" -> s(p))
        val body = Json.obj("model" -> s(m), "messages" -> Json.Arr(msgs), "max_tokens" -> Json.num(max.toLong),
          "temperature" -> Json.Num(temp), "stream" -> Json.Bool(false)).render
        try
          val (status, resp) = call("POST", "/v1/chat/completions", body, 600000)
          if status / 100 != 2 then (s"the gateway answered $status: ${resp.take(300)}", true)
          else
            val j = Json.fromText(resp)
            val text = j.field("choices").flatMap(_.list.headOption).flatMap(_.field("message")).flatMap(_.field("content"))
              .collect { case Json.Str(x) => x }.getOrElse("")
            val used = j.field("usage").flatMap(_.field("completion_tokens")).collect { case Json.Num(n) => n.toLong }.getOrElse(0L)
            (Json.obj("model" -> s(m), "text" -> s(text.split("</think>").last.trim), "completion_tokens" -> Json.num(used)).render, false)
        catch case e: Exception => (s"the model did not answer: ${e.getMessage}", true)
      case _ => ("model and prompt are required", true)
