// okay-mlx: okay-llm's model on Apple's MLX — mlx-scala as an `Llm.Backend`; and the app: ask, bench, serve (the
// gateway). okay-llm has the effects, the gateway, the server; this module the hardware
import sbtcrossproject.CrossPlugin.autoImport.{crossProject, CrossType}
import scala.scalanative.build.*

ThisBuild / scalaVersion := "3.3.8"
ThisBuild / organization := "io.github.okay-effects"
ThisBuild / version := "0.1.1"
ThisBuild / scalacOptions ++= Seq("-deprecation", "-feature", "-unchecked", "-Wunused:imports,privates,locals")
ThisBuild / resolvers ++= Seq(Resolver.defaultLocal, "mlx-scala" at "https://sergey-scherbina.github.io/mlx-scala/maven",
  "okay-llm" at "https://okay-effects.github.io/okay-llm/maven",
  "okay-weft" at "https://okay-effects.github.io/okay-weft/maven",
  "okay-calc" at "https://okay-effects.github.io/okay-calc/maven",
  "okay-datalog" at "https://okay-effects.github.io/okay-datalog/maven",
  "okay-frames" at "https://okay-effects.github.io/okay-frames/maven",
  "okay-mcp" at "https://okay-effects.github.io/okay-mcp/maven",
  "okay-prolog" at "https://okay-effects.github.io/okay-prolog/maven",
  "okay-proof" at "https://okay-effects.github.io/okay-proof/maven",
  "okay-scala" at "https://okay-effects.github.io/okay-scala/maven",
  "okay-simple" at "https://okay-effects.github.io/okay-simple/maven")
ThisBuild / licenses := List("Apache-2.0" -> url("https://www.apache.org/licenses/LICENSE-2.0.txt"))
ThisBuild / homepage := Some(url("https://github.com/okay-effects/okay-mlx"))
ThisBuild / developers := List(Developer("sergey-scherbina", "Sergiy Shcherbyna", "sergey.scherbina@gmail.com",
  url("https://github.com/sergey-scherbina")))
ThisBuild / scmInfo := Some(ScmInfo(url("https://github.com/okay-effects/okay-mlx"),
  "scm:git@github.com:okay-effects/okay-mlx.git"))
ThisBuild / versionScheme := Some("early-semver")
// `sbt --client` (code_check) leaves a server of 1 GB beside the model, for 7 days by default: here for 10 minutes
Global / serverIdleTimeout := Some(scala.concurrent.duration.DurationInt(10).minutes)

/** RELEASES, ON GITHUB PAGES: `sbt publish` writes the Maven repository into target/pages-maven, which goes to the
 * gh-pages branch under maven/ — https://okay-effects.github.io/okay-mlx/maven */
val pagesRepository = settingKey[File]("the Maven repository a release is written to, for GitHub Pages")
ThisBuild / pagesRepository := (ThisBuild / baseDirectory).value / "target" / "pages-maven"
ThisBuild / publishTo := Some(MavenCache("pages", (ThisBuild / pagesRepository).value))
ThisBuild / Compile / packageDoc / publishArtifact := false

/** mlx-scala's native libraries (its native-lib/build.sh): MLX_SCALA_LIB, else ../mlx-scala/native-lib/out/lib */
val nativeLib = sys.env.get("MLX_SCALA_LIB").map(file).getOrElse(file("../mlx-scala/native-lib/out/lib"))
  .getAbsoluteFile
val okayLlm = sys.env.getOrElse("OKAY_LLM_VERSION", "0.1.0")   // the same for okay-llm
val weftAbilities = sys.env.getOrElse("WEFT_ABILITIES_VERSION", "0.1.0")   // the same for okay-weft's abilities
val mlxScala = sys.env.getOrElse("MLX_SCALA_VERSION", "0.1.0")   // a local dev build: publishLocal under its own version
val macosTarget = sys.env.getOrElse("MACOSX_DEPLOYMENT_TARGET", "14.0")

val jvmNative = Seq(
  Test / fork := true,
  run / fork := true,
  javaOptions ++= Seq("--enable-native-access=ALL-UNNAMED", s"-Dokm.lib=$nativeLib/libokm.dylib", "-Xss16m"),
  run / connectInput := true)
val nativeLinking = Seq(
  nativeConfig ~= (_.withMode(Mode.releaseFast).withLTO(LTO.none).withEmbedResources(true)
    .withCompileOptions(_ :+ s"-mmacosx-version-min=$macosTarget")
    .withLinkingOptions(Seq(s"-mmacosx-version-min=$macosTarget", s"-L$nativeLib", "-lmlxc", s"-Wl,-rpath,$nativeLib",
      // installed (install.sh): the libraries in ../lib beside bin/okay-mlx
      "-Wl,-rpath,@executable_path/../lib"))))

/** THE APP: generation and its measurement — `sbt "appJVM/run ask <question>"`, `sbt "appNative/run bench 3"` */
lazy val app = crossProject(JVMPlatform, NativePlatform).crossType(CrossType.Pure).in(file("app"))
  .settings(name := "okay-mlx",
    libraryDependencies ++= Seq("io.github.sergey-scherbina" %%% "mlx-scala-llm" % mlxScala,
      "io.github.okay-effects" %%% "okay-llm" % okayLlm,
      "io.github.okay-effects" %%% "okay-weft-llm" % "0.1.0",
      "io.github.okay-effects" %%% "okay-weft-organs-door" % weftAbilities,
      "io.github.okay-effects" %%% "okay-weft-abilities" % weftAbilities,
      "io.github.okay-effects" %%% "okay-weft-graph" % weftAbilities,
      "io.github.okay-effects" %%% "okay-prolog-llm" % "0.1.0",   // `BookPort`
      "io.github.okay-effects" %%% "okay-prolog-code" % "0.1.0",   // `Checks.ask`
      "io.github.okay-effects" %%% "okay-effects-json-value" % "0.1.1",
      "org.scalameta" %%% "munit" % "1.2.3" % Test),
    // a dev build of mlx-scala (MLX_SCALA_VERSION) or okay-llm (OKAY_LLM_VERSION) beats the release the weft jars
    // ask for
    dependencyOverrides ++= Seq("io.github.sergey-scherbina" %%% "mlx-scala" % mlxScala,
      "io.github.sergey-scherbina" %%% "mlx-scala-llm" % mlxScala, "io.github.okay-effects" %%% "okay-llm" % okayLlm) ++
      Seq("okay-weft", "okay-weft-graph", "okay-weft-organs", "okay-weft-organs-engines", "okay-weft-organs-door")
        .map(m => "io.github.okay-effects" %%% m % weftAbilities))
  .jvmSettings(jvmNative)
  .jvmSettings(Compile / unmanagedSourceDirectories += file("app/src/main/scala-jvm").getAbsoluteFile)
  .nativeSettings(nativeLinking)
  // okay_heap.c and its door: the heap's free pages given back
  .nativeSettings(Compile / unmanagedSourceDirectories += file("app/src/main/scala-native").getAbsoluteFile,
    Compile / unmanagedResourceDirectories += file("app/src/main/native-resources").getAbsoluteFile,
    // the headers of the very collector that is linked
    nativeConfig := {
      val jar = (Compile / externalDependencyClasspath).value.map(_.data).find(_.getName.startsWith("nativelib_"))
        .getOrElse(sys.error("no nativelib on the class path"))
      val dir = target.value / "gc-headers" / jar.getName.stripSuffix(".jar")
      if (!dir.exists) IO.unzip(jar, dir, new SimpleFilter(n => n.startsWith("scala-native/gc/") && n.endsWith(".h")))
      nativeConfig.value.withCompileOptions(_ :+ s"-I$dir/scala-native/gc")
    })
  // weft's typed loop reads dates (java.time) and the transitive dependency does not reach this link
  .nativeSettings(libraryDependencies += "io.github.cquiroz" %%% "scala-java-time" % "2.6.0")

lazy val root = (project in file(".")).aggregate(app.componentProjects.map(p => p: ProjectReference): _*)
  .settings(publish / skip := true)
