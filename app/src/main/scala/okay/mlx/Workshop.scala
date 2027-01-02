package okay.mlx

import okay.effects.json.Json

import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.AtomicInteger

/** THE WORKSHOP: new models made from the gateway's own (admin route `/admin/workshop`, MCP tools `workshop_create` and
 * `workshop_jobs`, so an agent makes a model, then asks for it by name and works with it). A job is a process with a
 * log; what it makes is a model id the gateway serves at once.
 *
 *  - `derive` — `weft create derive`: the source's layers applied as `layers` says (`pairs`, `repeat:A-B:N`, a list):
 *    a model `local/<name>` the gateway runs itself and as `weft/local/<name>`.
 *  - `program` — `weft create program`: the model's own program (Scala source in `source`, a class extending Weft's
 *    `LmFamily`), compiled into the model: `weft/local/<name>`.
 *  - `train` — `scripts/train.sh`: a LoRA adapter on `from` from `examples` ([{prompt, answer}]) or a JSONL `data`
 *    file: the model `<from>+<name>`.
 *
 * The tools: OKAY_WEFT_BIN or the places of `Weft.binary`; OKAY_MLX_TRAIN or `scripts/train.sh` of an okay-mlx checkout
 * beside the working directory or in ~/work/my/okay-mlx. Logs and sources: ~/.okay-mlx/workshop/ */
object Workshop:
  final class Job(val id: Int, val name: String, val kind: String, val models: Vector[String]):
    val started = System.currentTimeMillis()
    @volatile var status = "running"
    @volatile var finished = 0L
    @volatile var message = ""
    def log: Path = dir.resolve(s"$id-$name.log")

    /** the job as it is written: the fields as before, and `seconds` — from `started` to `finished`, or till now
     * while it runs (`finished` 0), as `Bits.Job.json` does */
    def json: Json = Json.obj("id" -> Json.num(id), "name" -> Json.Str(name), "kind" -> Json.Str(kind),
      "status" -> Json.Str(status), "models" -> Json.Arr(models.map(Json.Str(_))), "message" -> Json.Str(message),
      "log" -> Json.Str(log.toString), "started" -> Json.num(started), "tail" -> Json.Str(tail(log)),
      "seconds" -> Json.num(((if finished > 0 then finished else System.currentTimeMillis()) - started) / 1000.0))

  private val nameOk = "[A-Za-z0-9][A-Za-z0-9._-]*".r
  private val ids = AtomicInteger(0)
  private val jobs = scala.collection.mutable.ArrayBuffer.empty[Job]
  private def dir: Path = Path.of(sys.props("user.home"), ".okay-mlx", "workshop")

  private def str(j: Json, k: String): Option[String] = j.field(k).collect { case Json.Str(x) if x.nonEmpty => x }

  /** a model or adapter the workshop made (its `recipe.json`): asked for by name, it is that one the person wants */
  def made(model: String, adapter: Option[String]): Boolean =
    adapter.exists(a => Files.exists(Adapters.dir.resolve(a).resolve("recipe.json"))) ||
      (adapter.isEmpty && _root_.mlx.llm.Models.snapshot(model).exists(d => Files.exists(d.resolve("recipe.json"))))

  private def train: Option[Path] =
    val here = Path.of(sys.props.getOrElse("user.dir", ".")).toAbsolutePath
    (sys.env.get("OKAY_MLX_TRAIN").map(Path.of(_)).toVector ++ Vector(here.resolve("scripts/train.sh"),
      here.resolve("../okay-mlx/scripts/train.sh").normalize,
      Path.of(sys.props("user.home"), "work/my/okay-mlx/scripts/train.sh"))).find(Files.isExecutable)

  /** starts a job for a recipe; the job, or why not */
  def create(recipe: Json): Either[String, Job] = synchronized {
    val kind = str(recipe, "kind").getOrElse("")
    val name = str(recipe, "name").getOrElse("")
    val from = str(recipe, "from").getOrElse("")
    if !nameOk.matches(name) then Left("name: letters, digits, . _ - (the model's name)")
    else if from.isEmpty then Left("from: the model to start from, e.g. mlx-community/Qwen3-0.6B-4bit")
    else if jobs.exists(j => j.name == name && j.status == "running") then Left(s"$name is being made already")
    else
      Files.createDirectories(dir)
      val id = ids.incrementAndGet()
      def weft = Weft.binary.map(_.toString).toRight("okay-weft is not found (OKAY_WEFT_BIN)")
      val made: Either[String, (Vector[String], Vector[String], Vector[String])] = kind match
        case "derive" =>
          for w <- weft; layers <- str(recipe, "layers").toRight("layers: pairs, repeat:A-B:N, or numbers 0,1,1,2…")
          yield (Vector(w, "create", "derive", name, "--from", from, "--layers", layers), Vector(s"local/$name",
            s"weft/local/$name"), Vector(s"local/$name"))
        case "program" =>
          for w <- weft; text <- str(recipe, "source").toRight("source: the program's Scala text")
          yield
            val f = dir.resolve(s"$id-$name.scala")
            Files.writeString(f, text)
            (Vector(w, "create", "program", name, "--from", from, "--source", f.toString),
              Vector(s"weft/local/$name"), Vector(s"local/$name"))
        case "train" =>
          for
            t <- train.toRight("scripts/train.sh is not found (OKAY_MLX_TRAIN)")
            data <- str(recipe, "data").map(Right(_)).getOrElse {
              recipe.field("examples").collect { case Json.Arr(xs) if xs.nonEmpty => xs }
                .toRight("examples: [{\"prompt\": …, \"answer\": …}, …] or data: a JSONL file").map { xs =>
                  val f = dir.resolve(s"$id-$name.jsonl")
                  Files.writeString(f, xs.map(_.render).mkString("\n") + "\n")
                  f.toString } }
          yield (Vector(t.toString, from, name, data, "--epochs", recipe.field("epochs").collect {
            case Json.Num(n) => n.toInt }.getOrElse(3).toString, "--rank", recipe.field("rank").collect {
            case Json.Num(n) => n.toInt }.getOrElse(8).toString), Vector(s"$from+$name"), Vector.empty)
        case other => Left(s"kind: derive, program or train (not '$other')")
      made.map { (command, models, unhide) =>
        val job = Job(id, name, kind, models)
        jobs += job
        run(job, command, unhide)
        job
      }
  }

  private def run(job: Job, command: Vector[String], unhide: Vector[String]): Unit =
    Thread(() =>
      try
        System.err.println(s"[Info] workshop: ${job.kind} ${job.name} (job ${job.id}; log ${job.log})")
        val b = ProcessBuilder(command*).redirectErrorStream(true)
          .redirectOutput(ProcessBuilder.Redirect.appendTo(job.log.toFile))
        b.environment.put("PATH", Weft.toolPath)
        val code = b.start().waitFor()
        if code == 0 then
          unhide.foreach(Settings.unhide)
          Weft.refresh()
          job.status = "done"
          job.message = s"ready: ${job.models.mkString(", ")}"
        else
          job.status = "failed"
          job.message = s"exit $code: " + tail(job.log)
      catch case e: Exception => { job.status = "failed"; job.message = e.getMessage }
      finally { job.finished = System.currentTimeMillis(); System.err.println(s"[Info] workshop: ${job.name} ${job.status}") },
      s"workshop-${job.id}").start()

  private def tail(f: Path): String =
    try Files.readAllLines(f).toArray.toVector.map(_.toString).filterNot(_.startsWith("WARNING")).takeRight(8).mkString("\n")
    catch case _: Exception => ""

  def json: Json = synchronized {
    Json.obj("jobs" -> Json.Arr(jobs.toVector.reverse.map(_.json)))
  }

  def started(job: Job): Json = Json.obj("job" -> Json.num(job.id), "name" -> Json.Str(job.name),
    "will_be" -> Json.Arr(job.models.map(Json.Str(_))), "note" -> Json.Str(
      "running: ask workshop_jobs until status is done, then use the model id (a model id in a request's `model`)"))
