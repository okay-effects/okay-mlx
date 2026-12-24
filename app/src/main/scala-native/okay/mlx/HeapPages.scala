package okay.mlx

import scala.scalanative.unsafe.*

@extern private object okayHeap:
  // NOT @blocking: the thread stays managed, so no collection runs while the free blocks are given back
  def okay_heap_release(): CLongLong = extern

/** the heap's free blocks given back to the system: see okay_heap.c. The bytes of the blocks */
private[mlx] object HeapPages:
  def release(): Long = okayHeap.okay_heap_release()
