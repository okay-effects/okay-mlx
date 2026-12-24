package okay.mlx

/** the JVM's collector gives its heap back itself */
private[mlx] object HeapPages:
  def release(): Long = 0L
