//> using scala 3.3.8
//> using repository https://sergey-scherbina.github.io/mlx-scala/maven
//> using repository https://okay-effects.github.io/okay-scala/maven
//> using repository https://okay-effects.github.io/okay-simple/maven
//> using dep io.github.sergey-scherbina::mlx-scala-llm:0.1.0
//> using dep io.github.okay-effects::okay-effects-json-value:0.1.1
//> using javaOpt --enable-native-access=ALL-UNNAMED -Xss16m

import mlx.llm.{Adaptable, Chat, Lora, Model, Models, Qwen35}
import okay.effects.json.Json
import java.nio.file.{Files, Path}

/** A MODEL TRAINED FOR A JOB: LoRA on MLX (mlx-scala) over a base model, examples from a JSONL file; the adapter is
 * saved where okay-mlx finds it, so the trained model is `<repo>+<adapter>` on the gateway (no restart, the base
 * is not loaded again).
 *
 *   scala-cli scripts/train.scala -- <repo> <adapter> <data.jsonl> [--epochs N] [--rank R] [--lr X]
 *
 * A line of the data: {"prompt": "...", "answer": "..."}, optionally "system"; or {"messages": [...]} whose last
 * message is the assistant's answer. Only the answer is learned (the loss starts after the prompt). Needs
 * MLX_SCALA_LIB for the native libraries (okm.lib) — okay-mlx's scripts/train.sh sets it. */
@main def train(args: String*): Unit =
  def flag(n: String) = args.indexOf(n) match { case -1 => None; case i => args.lift(i + 1) }
  val Seq(repo, adapter, data) = args.take(3): @unchecked
  val epochs = flag("--epochs").map(_.toInt).getOrElse(3)
  val rank = flag("--rank").map(_.toInt).getOrElse(8)
  val lr = flag("--lr").map(_.toFloat).getOrElse(2e-4f)
  require("[A-Za-z0-9][A-Za-z0-9._-]*".r.matches(adapter), s"an adapter name of letters, digits, . _ - (not $adapter)")
  val dir = Models.snapshot(repo).getOrElse(sys.error(s"$repo is not in the HuggingFace cache"))
  val chat = Chat.load(dir)
  val tok = chat.tokenizer
  val end = tok.id("<|im_end|>")
  def msg(role: String, content: String) = Json.obj("role" -> Json.Str(role), "content" -> Json.Str(content))
  val examples: Vector[(Array[Int], Int)] = Files.readAllLines(Path.of(data)).toArray.toVector.map(_.toString)
    .filter(_.trim.nonEmpty).map { line =>
      val j = Json.fromText(line)
      val (context, answer) = j.field("messages") match
        case Some(ms) => (ms.list.dropRight(1), ms.list.last("content").string)
        case None => (j.field("system").map(s => msg("system", s.string)).toVector :+ msg("user", j("prompt").string),
          j("answer").string)
      val prompt = chat.prompt(context, Nil, Map("enable_thinking" -> false))
      (prompt ++ tok.encode(answer) :+ end, prompt.length) }
  require(examples.nonEmpty, s"no examples in $data")
  println(s"$repo: ${examples.size} examples, $epochs epochs, rank $rank")
  val loaded = Model.load(dir, mapped = true)
  val projs = loaded match
    case _: Qwen35 => Seq("o", "out", "down")
    case _ => Seq("q", "v", "o")
  val lora = Lora(loaded.asInstanceOf[Adaptable], rank = rank, projs = projs, lr = lr)
  val rnd = new scala.util.Random(3)
  val t0 = System.nanoTime()
  for e <- 1 to epochs do
    val losses = rnd.shuffle(examples).map((ids, from) => lora.step(ids, from))
    println(f"epoch $e: mean loss ${losses.sum / losses.size}%.4f (${(System.nanoTime() - t0) / 1e9}%.0f s)")
  val out = Path.of(sys.env.getOrElse("OKAY_MLX_ADAPTERS", s"${sys.props("user.home")}/.okay-mlx/adapters"))
    .resolve(adapter).resolve(repo.replace("/", "--") + ".safetensors")
  Files.createDirectories(out.getParent)
  lora.save(out.toString)
  Files.writeString(out.getParent.resolve("recipe.json"), Json.obj("kind" -> Json.Str("train"), "from" -> Json.Str(repo),
    "examples" -> Json.num(examples.size), "epochs" -> Json.num(epochs), "rank" -> Json.num(rank)).render)
  lora.close(); loaded.close()
  println(s"trained $repo+$adapter")
