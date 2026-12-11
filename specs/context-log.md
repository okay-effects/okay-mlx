# Contexts as files: the model read-only, a context a snapshot on disk

2026-12-11. The design of stateless contexts for the gateway: a model's weights are files mapped read-only and shared
by every request; each context (a conversation's KV and token history) is a chain of snapshots on disk, updated by
appending a block and switching a pointer; the history is a DAG of references to immutable blocks. Short answer to
"can it work": **yes**, under the invariants below.

## Why it works at all

- **A snapshot is self-sufficient.** It is the state after a whole prefix, not a delta: reading it needs no replay. So
  the read depth is one - the latest valid snapshot - and "is it enough?" is not a question of depth but of validity
  (the chain from the snapshot to the root is complete and its hash matches).
- **What changes is small.** A turn appends tokens: the new tail block is written, the block table is copied (small),
  and the `current` pointer is switched. Old blocks are untouched and shared.
- **The model is read-only, the context read-write**: exactly the mmap split - weights shared and never written, a
  context private to its session.

## Files

```
~/.cache/okay-mlx/contexts/<model-key>/<context-id>/
  current                 the snapshot in use: its id (a file switched by rename, or a symlink)
  text.jsonl              the token history: one line a message {role, content, tokens, snapshot}
  snapshots/<n>.json      {id, parent, offset, tokens, prefixHash, model, created, summary?, blocks: [...]}
  blocks/<hash>           the KV of up to B positions for all layers (immutable once full)
  gc/                     blocks unreferenced, kept a while
```

`<model-key>`: the model's repository and weights' hash - **a context belongs to one model** (its KV is that model's
shapes and values; another model cannot read it).

## Invariants

1. **A snapshot is a consistent prefix**: its block table covers positions `0..offset` exactly, in order; the text
   covers the same tokens. Never a partially loaded state.
2. **A sealed block is immutable**, shared by any number of snapshots (refcount). The tail block is copy-on-write: a
   snapshot that shares it with a newer one keeps its own copy at its offset.
3. **Crash safety, in this order**: write blocks and fsync → write the snapshot's json and fsync → switch `current` by
   an atomic rename → older blocks may be collected. Anything not reachable from a snapshot is garbage, whatever the
   crash left.
4. **The KV and the text are the same prefix.** A compaction (a summary replacing old messages) drops both together
   and rebuilds the state from the summary; never one without the other.
5. **One writer a context**; a reader takes a snapshot (immutable) - no locks beyond the rename.

## Reading, lazily

- Open `current`, read the snapshot's table, validate (its parent chain exists; the stored hash matches the text's
  token hash). Then map the blocks: the OS pages them in on use, so a restart or a fork to an old place reads only
  what the attention touches.
- Lazy loading helps a restart, a fork and an evicted context; it does not help a running generation: attention reads
  every position each token (Qwen4's indexer even needs the raw keys of all of them), so the working set must be
  resident then. The page cache is the real cache, and it shares the machine with the weights.

## Sharing, forks, compaction

- Two contexts with the same beginning (a fork, a retry, a title request) share their blocks: the second's table
  points at the first's blocks, refcounted.
- A compaction writes a snapshot whose first entry is a summary text node with a rebuilt offset; the blocks before it
  are unreferenced and collected. That is auto-compaction with the text and the KV kept in step.
- Refcounts are recovered at startup by scanning the snapshots (a counter per block is an optimisation with a
  journal), so a crash never needs a repair step.

## Garbage collection

Mark and sweep over the snapshots. **Mark**: a block is live while any live snapshot's table names it (plus the
snapshots a reader pinned). **Sweep**: an unmarked block file goes to `gc/` and is deleted after a grace period (a
reader that opened a block a moment before pinning its snapshot). Nothing is a block's truth but the scan: reference
counters are an optimisation, checked against it, so a crash never needs a repair step.

- **When**: at startup (the scan is the recovery), in idle time, and under pressure — when the gateway's ceiling or
  the disk budget wants the room back.
- **What goes**: a snapshot is dropped by an LRU budget (the prefix cache's policy today), a TTL, or because a
  compaction retired it; its blocks go with it when the last snapshot lets go. Blocks written before a crash's
  snapshot are garbage at once.
- **What it frees**: the disk file and its page cache, so a GC pass is also how RAM comes back.

## What it does not give

- More RAM: blocks are shared, not smaller. A context's KV at 100k is still ~2.4 GB on Qwen4; several contexts are
  several KV sets, summed under the gateway's ceiling.
- Faster attention: the per-token cost is the model's, not the store's.

## Subagents and compaction are one operation

A context is a prefix (text and KV) with a parent. Forking it - a subagent - shares the prefix's blocks, writes its
own tail and returns a summary appended to the parent as a message. Compacting - the context grew past what is
reasonable - forks a summary of the prefix as a new root and retires the old one. Both are: share the blocks, keep
the text and the KV in step, move the pointer. The block store serves both; what differs is only the summary's
purpose and who reads it.


## Tests (no model needed)

A simulator over a fake small KV (arrays of ints, a block of 4 positions): append turns; snapshot; fork; reopen after
a simulated crash (a snapshot written but `current` not switched; `current` switched but a block missing is impossible
by the order); refcounts after GC equal a scan of the tables; a compacted snapshot's offset and text agree.

## The retrieval index, written as it is saved

Each text entry kept beside its snapshot carries what an index needs: `{snapshot, role, text, entities, files, tool
links}`. The index is written at save time, not rebuilt later. A query scores an entry by the words it shares (1
each) and the names it shares (an entity, or a token of a file path: 2 each); newer entries first on a tie. The top
entries say how far back a question reaches, and their snapshots are where to fork from.

It answers "what is missing?" for the TEXT (not for the KV): an answer that needs an old fact has no entry in the
loaded window whose index score covers the question, while an older one does - then that part is loaded (or
summarized into the prompt), never the KV alone.

Simulated in mlx-scala's `ContextLogSuite`: entries noted with their snapshot, a query finding the beam by a word, the
resistors by an entity, a file by its path, and the newest of two sharing a word.
