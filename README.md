# okay-mlx

[okay-llm](https://github.com/okay-effects/okay-llm)'s model on Apple's MLX: [mlx-scala](https://github.com/sergey-scherbina/mlx-scala)
as an `Llm.Backend` — the conversation through the model's own chat template, sampled as the request asks (greedy by
default), its prefix cached in memory and on disk — and the app on it: a question,
a benchmark, the gateway (OpenAI's and Anthropic's APIs). The JVM (FFM) and Scala Native.

```
curl -LO https://github.com/sergey-scherbina/mlx-scala/releases/download/v0.1.0/mlx-scala-native-0.1.0-macos-arm64.tar.gz
mkdir -p mlx-lib && tar xzf mlx-scala-native-0.1.0-macos-arm64.tar.gz -C mlx-lib   # or ../mlx-scala/native-lib/build.sh
export MLX_SCALA_LIB=$PWD/mlx-lib                                                  # the directory with libokm.dylib
sbt "appJVM/run ask What is a KV cache?"
MLX_MODEL=mlx-community/Qwen3.6-35B-A3B-4bit sbt "appNative/run serve 8090"
ANTHROPIC_BASE_URL=http://127.0.0.1:8090 ANTHROPIC_API_KEY=local claude -p "Create hello.txt with the word okay"
```

The model: `MLX_MODEL`, a HuggingFace repository in the cache — Qwen3 (`mlx-community/Qwen3-4B-4bit`),
Qwen3.5 (`mlx-community/Qwen3.5-4B-MLX-4bit`, the default: its own drafts once mlx-scala's `mtpFetch` made its pack),
Qwen3.6 (`mlx-community/Qwen3.6-35B-A3B-4bit`).

```scala
val backend = MlxBackend.open(repo, dir)   // the model on a thread of its own
Server.run(8090)((req, out) => run(Log.to(stderr, Level.Info)(Fresh.from(0)(Clock.system(Http.socket(out)(
  Llm.on(backend)(Gateway.route[Gw](req))))))))
```

## Install (the gateway, native)

```
curl -fsSL https://raw.githubusercontent.com/okay-effects/okay-mlx/master/install.sh | sh
okay-mlx service install mlx-community/Qwen3.6-35B-A3B-4bit    # serves 127.0.0.1:8090 now and with every login
```

The release's Scala Native binary and MLX's libraries in ~/.okay-mlx (the binary finds them in ../lib), the command
`okay-mlx` in ~/.local/bin: `ask`, `bench`, `serve [port]`, `service install [model] [port] | uninstall | status`
(a LaunchAgent; its log ~/.okay-mlx/serve.log). Models from the HuggingFace cache (`hf download …`).

### macOS control panel

[Download the macOS app](https://github.com/okay-effects/okay-mlx/releases/download/v0.1.1/okay-mlx-desktop-macos-arm64.zip).
Unzip it, move `okay-mlx.app` to Applications, and open it. The current server release requires Apple Silicon and
macOS 14.0 or later. This desktop build is ad-hoc signed and has not been notarized by Apple. If macOS blocks
the first launch, read [Apple's guidance](https://support.apple.com/102445) before deciding to open it.

To build the app from source with the Swift 6 toolchain:

```sh
desktop/build.sh
open target/desktop/okay-mlx.app
```

Create the downloadable ZIP and its SHA-256 checksum with `desktop/package.sh`.
The server archive is built by `scripts/package-server.sh` using mlx-scala's `native-lib/okm.c`
(`MLX_SCALA_SOURCE` defaults to `../mlx-scala`), mlx-c v0.8.0 and MLX v0.32.4. Both the native code and Metal
kernels target macOS 14 by default. Override `MACOSX_DEPLOYMENT_TARGET` to build for another deployment target.

The panel uses the same LaunchAgent as the CLI. It shows API status, the active model, available models, and the
latest service log. Stop unloads the agent for the current login. Turning off autostart stops the service and
disables it for future logins. Start enables autostart if it was disabled.

On first launch, Install server downloads the Apple Silicon release from `okay-effects/okay-mlx` on GitHub,
checks its SHA-256 digest, installs its executable and libraries under `~/.okay-mlx`, downloads the startup model
if needed, and starts the LaunchAgent. Models can also be downloaded by Hugging Face repository ID from the Models
tab, without a separate `hf` installation. Downloads show progress and can be cancelled. Retrying reuses completed
files, and only complete snapshots appear in the model cache. The cache follows the service's `HF_HUB_CACHE` /
`HF_HOME` configuration, with `~/.cache/huggingface/hub` as the default.

The interface follows the macOS language preference and is available in English, Ukrainian, and Russian.
The Resources tab shows live process memory footprint, CPU and disk I/O, and the Mac's memory pressure and swap usage.

A model's sampling, the owner's: ~/.config/okay-mlx/models.json (or `OKAY_MLX_MODELS`), by model, `"*"` for all —
over the model's generation_config.json, under a request's own fields; read when a model loads:

```json
{"*": {"presence_penalty": 1.5},
 "mlx-community/Qwen3.6-35B-A3B-4bit": {"temperature": 0.6, "top_p": 0.95, "top_k": 20, "presence_penalty": 0}}
```

## Abilities: what a local model has computed exactly

An agent's request (one with tools) and any model named `able/<model>` gets **abilities**: before the model answers, it
says which of the gateway's calculators gives what the message asks, fills it in from the message, and the calculator
computes. The answer shows how the message was understood (`UNDERSTOOD`) and how far to trust it (`SURE`). What no
calculator takes is computed by a short program, or left to the model. Nothing is configured in the agent.

- `plain/<model>`: the model as it is. `OKAY_MLX_ABLE=0`: abilities only by the `able/` prefix.
- `teach` (a tool of the model, and on `/mcp`) with a question alone has the model write a **new calculator**: a formula
  with typed inputs. Code checks the units and compares it with a formula written apart; until a person confirms it, every
  answer of it says so. In a terminal:

```
okay-mlx taught                        # what was taught, and what waits for you
okay-mlx confirm kinetic-energy        # shows the formula and an example, asks for the name typed again
okay-mlx suspend kinetic-energy "why"  # not used any more
```

The panel's **Abilities** tab has all the calculators, built in and made: how often each is used, how it ends and how long
it takes (counted, never the message's words); confirm, take out of use, remove, switch off, try on values, make a new
one. okay-remote has the same on a phone. `GET /admin/calculators` is what both read.

How it works and what was measured: `specs/abilities.md` in okay-weft.

## Get it

```scala
resolvers ++= Seq("okay-mlx" at "https://okay-effects.github.io/okay-mlx/maven",
  "mlx-scala" at "https://sergey-scherbina.github.io/mlx-scala/maven",
  "okay-llm" at "https://okay-effects.github.io/okay-llm/maven",
  "okay-scala" at "https://okay-effects.github.io/okay-scala/maven",
  "okay-simple" at "https://okay-effects.github.io/okay-simple/maven")
libraryDependencies += "io.github.okay-effects" %%% "okay-mlx" % "0.1.0"
```

The native libraries as mlx-scala's [release](https://github.com/sergey-scherbina/mlx-scala/releases/tag/v0.1.0) has
them, `MLX_SCALA_LIB` their directory.

## Measured

Qwen3.6-35B-A3B (4-bit), greedy, 256 tokens out, the median of 3 runs, tokens a second (prefill / decode), M4 Max,
2026-10-29 (mlx-scala 11f1b0f: mlx_lm's packed delta-rule kernel):

| prompt | JVM | Scala Native |
|---|---|---|
| 145 tokens | 946 / 100 | 966 / 98 |
| 5k | 1449 / 96 | 1511 / 94 |
| 9.9k | 1299 / 87 | 1246 / 89 |

For scale, the same model on the same machine (2026-10-28, through their HTTP APIs, a ~10k-token prompt): rozum
1171–1193 / 92, LM Studio 1259–1268 / 101.

The gateway's model is `MLX_MODEL`'s at first; a request naming another (its `model`: a repository in the cache
that loads, `/v1/models` lists them, the one loaded first) loads that one in its place — one in memory at a time,
the old one freed first (19.5 GB back after Qwen3.6-35B), a switch waiting for the old model's generations to end
(one not asked for a token in a minute, its client gone, closed). Any other name — Claude Code's `claude-…`,
rozum's `claude-rozum-…` for its small requests — is answered by the one loaded, so never switches it.

The weights are mapped (mlx-scala's `SafeTensors`; `OKAY_MLX_MMAP=0` reads them): a model loads in a fraction of a
second, and its pages are the file's — the gateway's process holds under 1 GB of its own with Qwen3.6-35B loaded,
the OS free to take pages back when memory is short. Once per model its files are aligned where they are — the
HuggingFace cache's own, their headers padded with spaces (as the format allows; any reader reads them as before):
Qwen3.6-35B ~35 s, no disk spent (`OKAY_MLX_ALIGN=copy`: a copy under ~/.cache/mlx-scala/aligned instead). The pages read ahead as a model maps (`madvise`): a
switch 35B ↔ 9B, its first answer with it, ~1 s when the files are in the OS's cache (it was 10–25 s read).

HOT EXPERTS (a mixture of experts — Qwen3.6-35B-A3B): `"expert_slots": 64` for a model in models.json (or
`OKAY_MLX_EXPERT_SLOTS`) keeps 64 of each layer's 256 experts in memory, the rest read from the files as a decode
picks them (mlx-scala's `ExpertCache`); a prompt runs on the file's pages. M4 Max, a short prompt, the files in the
OS's cache:

| a layer | the model's memory | hits | decode |
|---|---|---|---|
| 32 | 3.7 GB | 68% | 37 tok/s |
| 64 | 5.9 GB | 83% | 45 tok/s |
| 128 | 10.5 GB | 94.5% | 63 tok/s |
| all 256 | 19.5 GB (the file's pages) | — | 119 tok/s |

With no `expert_slots` set, the gateway decides by the machine's memory: a mixture of experts loads whole when its
files fit in the room the OS's file cache has (free, speculative and file-backed pages), with a tenth to spare; else
with 64 hot experts a layer (32 when not half of it fits, or the pressure is critical) — and before each request,
nothing running, a model whole that no longer fits is reloaded hot, a hot one whole again once there has been room
for a fifth more than it for ten minutes. (Seen: macOS's pressure said normal while others' compressed memory left
16.7 GB for Qwen3.6-35B's 19.5 — mapped whole, it paged at 0.2 tok/s.) A dense model that does not fit: a warning.
Hot is the last resort: a prompt's prefill reads the mapped experts whole — measured on Qwen3.6-35B, memory tight,
500 new tokens on 2.7k cached took 8.5 s hot against 0.4 s whole, decode 10 against 110 tok/s.

WHAT MLX KEEPS BEYOND THE WEIGHTS, bounded: its freed buffers at most 1 GB (`"cache_gb"` by
model in models.json, read at each request, else `OKAY_MLX_CACHE_GB`; MLX's own default
keeps a long prompt's buffers whole), the prefixes in memory at most 1.5 GB (`OKAY_MLX_PREFIX_GB`; they are on disk
too, an evicted one comes back from there; 4 GB with `OKAY_MLX_PREFIXES=off`). Unbounded, one 16k prompt on
Qwen3.6-35B left 23 GB active and 5–7 GB kept on a 38 GB machine with an IDE and a browser: it paged — 208 new tokens
on 19.5k cached took 16 s and decoded at 0.3 tok/s until a restart. Bounded (3 rounds, alternated, medians): the cold
19.7k prompt 16.7 s (was 40.9), then 0.32 s each (was 15.9), decode ~98 tok/s (was 0.3); the log says after each
request what MLX holds (`memory: MLX active …, kept for reuse …, peak …`).

Its price is a wait each layer — the router read to the CPU, to know what to read in (~70 tok/s at most): for a
machine the model does not fit, or two models at once, not for one that holds it. Off by default. The next layer's
experts are guessed (its router on this layer's input, right 82% of the time) and read ahead while the GPU computes.

Guesses checked (mlx-scala's `Session`, prompt lookup): up to 6 next tokens guessed from the text itself and checked
in one pass — an agent rewriting what it has read goes faster (Qwen3.6-35B, a piece of code rewritten: 117 → 157
tok/s, greedy; 142 drawn), the draws' distribution unchanged. `"guesses"` by model in models.json, or
`OKAY_MLX_GUESSES` (0: none); the log says how many were taken.

`"prefill_chunk"` by model (else 2048): how many tokens of a prompt are read at a time. Qwen4-35B on 36 GB, 2026-12-24,
one process, sizes alternated: 5.7k tokens at 2048 / 1024 / 512 / 256 — 311 / 338 / 357 / 339 tok/s, the most MLX held
36 / 30 / 28.5 / 26 GB; 19k tokens at 2048 / 512 — 213 / 245 tok/s, 37.4 / 29.5 GB. So 512 is set for it here: what a
chunk holds while it runs is taken from the pages of the mapped weights.

Requests are served at once: every MLX call runs on one thread of the backend's own, the generations taking turns a
token at a time — a short request does not wait for a long one. Tokens drawn as a request says (`temperature`,
`top_p`, `top_k`, `seed`, `presence_penalty`, `frequency_penalty`), else as the model's generation_config.json
does; penalties for clients that send none (Anthropic's API has none: Claude Code) by `OKAY_MLX_PRESENCE_PENALTY`,
`OKAY_MLX_FREQUENCY_PENALTY` — against a sampled loop (Qwen's card: presence 1.5 for general tasks, 0 for code). A prompt's first mark is kept on disk
too (`OKAY_MLX_PREFIXES`, `off` for memory alone; ~/.cache/okay-mlx/prefixes): after a restart Claude Code's first
request took 9k of its 13.5k tokens from there, prefill 6 s instead of 20; the task 13 s.

Prompts' prefixes are kept across requests (mlx-scala's `PrefixCache`): an agent's next turn computes only what is
new. Claude Code, Qwen3.6-35B-A3B, a task of three turns: the first 13.5k tokens' prefill 16.3 s; the next two
13.7k each, 13.5k of them cached — 0.27 s and 0.21 s; the task 26 s instead of 50–57. `OKAY_MLX_DUMP=<dir>` writes
each rendered prompt there: where two turns' prompts part is where a cache misses.

Claude Code ran against the gateway on Scala Native with it: a 13.6k-token prompt with its tools; the model called
`Write` and made the file.

## Measured

`bench/history.tsv`, appended to, never rewritten: each run's commit, the machine's load, the workload, ours, the
reference (mlx_lm), the ratio. 2026-11-03: decode at mlx_lm's — Qwen3.8-27B 18.8 against 19.4 tok/s, Qwen3.6-35B-A3B
105 against 109 (3 rounds alternated, the gateway stopped). A first generation after a cold start is slower (the
mapped weights paged in as they are read): 28 tok/s once, then 105.

