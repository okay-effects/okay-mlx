# KV cache: memory, speed, capabilities

2026-12-09. What the KV cache costs today, what each fix really buys, and the order to do them in. The cache is
mlx-scala's (`llm/src/main/scala/mlx/llm/Qwen3.scala`, `KvCache`, and each model's state); the gateway just runs it.

## Today

- `KvCache`: contiguous `keys`/`values` `[1, kvHeads, capacity, headDim]`, capacity grown 256 positions at a time,
  each new token written by `sliceUpdate`, the positions so far a view. Snapshots (marks, checkpoints) are
  whole-cache copies, 8-bit quantized by default; the prefix cache keeps them in memory (budget `OKAY_MLX_PREFIX_GB`,
  2 GB on the service) and on disk (`OKAY_MLX_PREFIX_DISK_GB`, 12 GB).
- Sizes on Qwen4-35B: 10 KV layers of 40 (30 are linear), kvHeads 2, headDim 256, 2 bytes a value: 2 KB a position a
  layer, ~2 GB live at 100k, ~1.2 GB a quantized snapshot.

## The three costs, confirmed

1. **The update copies the whole cache, per token, per layer, per row.** MLX's `SliceUpdate::eval_gpu` copies the
   source into a new buffer and never donates it, even when `in.is_donatable` (`mlx/backend/metal/indexing.cpp`,
   `mlx/array.h:284`). At 100k that is ~2 GB a row a round (8 GB at B=4).
2. **Growth copies O(n²/256)**: over a 100k prompt ~20 GB a layer-array, ~410 GB across 10 layers. At prefill's
   ~300 GB/s of copying that is ~1% of a 100k prefill: not worth a change (a bigger step trades memory for it).
3. **Each snapshot quantizes the whole cache** at 2 marks and every 16k-token checkpoint: O(n) a snapshot.

## Options

- **A. MLX donation patch** (small): in `SliceUpdate::eval_gpu`, when `in.is_donatable()`,
  `out.copy_shared_buffer(in)` and skip `copy_gpu`. Removes cost 1 with no paging, no format change. Needs a native-lib
  rebuild (the shared library the service runs) and a Qwen4 A/B.
- **B. Paged KV with block sharing**: blocks of positions, a block table, snapshots as block references
  (copy-on-write). The read path gathers (dense, prefill) or maps selected positions through the table (sparse).
  - Speed: neutral without a kernel - the update copy is bounded by a block, but the read gathers cost what the copy
    did (dense) or a mapped take (sparse, the same cost as today's take);
  - Memory: not free either. Shared blocks stay bf16 while any snapshot holds them, where today's snapshots are
    8-bit and freed on eviction. Real wins only from sharing between sessions (the same system prompt, ~400 MB a
    duplicate 20k session) and from quantized blocks;
  - Capabilities: cheap forks and snapshots are what "KV snapshots and forks" (BACKLOG) needs.
- **C. Quantized live KV (8-bit)**: halves the live cache (~1 GB at 100k). Needs attention over quantized K/V
  (MLX's quantized matmul is slower than the fused SDPA path) - only if memory, not speed, is the limit.
- **D. Paged attention kernel** (`okm_kernel_*` already exists): the speed endgame of B; a project.

## Order

1. A (the copy), with the A/B on a free machine - the only confirmed speed win that is small.
2. C if memory stays the limit at long contexts, or B if forks/shared prefixes are wanted first.
3. D only after B.

## Acceptance

- 4B (runs on this machine): logits and tokens equal - `BatchSuite`, `PrefixCacheSuite`, `PrefixLawSuite`,
  `KVSnap` (not the Qwen4 cases), `GuessSuite`; each fix with its test.
- Qwen4: `qwen4Peak` and the two-prompt batch A/B on a FREE machine (no other `okm.lib` process), peak memory from
  `/admin/status`.
- A KV layout change also re-checks: rewind for guesses/drafts, the prefix store's format (a version), and the
  snapshot bytes.
