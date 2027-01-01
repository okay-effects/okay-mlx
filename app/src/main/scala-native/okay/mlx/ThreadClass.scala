package okay.mlx

import scala.scalanative.unsafe.*

@extern private object sched:
  // pthread.h, sched.h: part of libSystem
  def pthread_self(): Ptr[Byte] = extern
  def pthread_setschedparam(thread: Ptr[Byte], policy: CInt, param: Ptr[Byte]): CInt = extern

/** how soon the calling thread gets a core when every core is busy. Not by macOS's classes: Scala Native makes its
 * threads with a priority of their own, and such a thread is refused a class (EPERM) */
private[mlx] object ThreadClass:
  /** priority 47, as the interactive class has (true), or the usual 31; whether the system took it */
  def set(interactive: Boolean): Boolean =
    val param = stackalloc[CInt](2)   // struct sched_param: the priority, 4 bytes of its own
    param(0) = if interactive then 47 else 31
    param(1) = 0
    val took = sched.pthread_setschedparam(sched.pthread_self(), 1, param.asInstanceOf[Ptr[Byte]])   // SCHED_OTHER
    System.err.println(s"[Info] the MLX thread's priority ${param(0)}: ${if took == 0 then "set" else s"refused ($took)"}")
    took == 0
