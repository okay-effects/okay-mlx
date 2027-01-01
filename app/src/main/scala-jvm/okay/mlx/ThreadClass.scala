package okay.mlx

/** on the JVM a thread stays in the default class: the gateway is the native program */
private[mlx] object ThreadClass:
  def set(interactive: Boolean): Boolean = false
