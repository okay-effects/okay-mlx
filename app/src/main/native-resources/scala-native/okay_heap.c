// THE HEAP'S FREE BLOCKS GIVEN BACK TO THE SYSTEM. Scala Native's Immix never does it: a heap that grew to 3.4 GB in
// an agent's work held 3.4 GB of the machine's memory with nothing in it (2026-12-24).
//
// Why it is safe: called as a plain extern from a managed thread, so no collection can begin before it returns (the
// collector waits for every managed thread); every free block is handed out under the allocator's lock, which is held
// here; and nothing reads a free block's contents before it is allocated: its state is in the block's metadata,
// elsewhere. The headers are the linked collector's own: a version that changes them does not compile.
#if !defined(SCALANATIVE_GC_IMMIX)
#error "okay_heap.c knows the Immix collector: another one is chosen, or scala-native.properties was not read"
#endif
#include <stdint.h>
#include "immix/BlockAllocator.h"
#include "immix/Heap.h"
#include <sys/mman.h>
#include <unistd.h>

// immix/State.h, without its threads' headers
extern Heap heap;
extern BlockAllocator blockAllocator;

// One run of free blocks: fresh empty pages mapped in place of its own. Not MADV_FREE: that leaves the pages counted
// as this process's until the system is short.
static int64_t okay_giveBack(char *from, char *to) {
    uintptr_t page = (uintptr_t)getpagesize();
    char *a = (char *)(((uintptr_t)from + page - 1) & ~(page - 1));
    char *b = (char *)((uintptr_t)to & ~(page - 1));
    if (b <= a) return 0;
    void *got = mmap(a, (size_t)(b - a), PROT_READ | PROT_WRITE,
                     MAP_FIXED | MAP_NORESERVE | MAP_PRIVATE | MAP_ANON, -1, 0);
    return got == MAP_FAILED ? 0 : (int64_t)(b - a);
}

// The bytes of the blocks given back (some of them may have been empty already).
int64_t okay_heap_release(void) {
    int64_t given = 0;
    BlockAllocator_Acquire(&blockAllocator);
    BlockMeta *first = (BlockMeta *)heap.blockMetaStart, *end = (BlockMeta *)heap.blockMetaEnd;
    char *base = (char *)heap.heapStart;
    for (BlockMeta *b = first; b < end;) {
        if (!BlockMeta_IsFree(b)) { b++; continue; }
        BlockMeta *run = b;
        while (b < end && BlockMeta_IsFree(b)) b++;
        given += okay_giveBack(base + (size_t)(run - first) * BLOCK_TOTAL_SIZE,
                               base + (size_t)(b - first) * BLOCK_TOTAL_SIZE);
    }
    BlockAllocator_Release(&blockAllocator);
    return given;
}
