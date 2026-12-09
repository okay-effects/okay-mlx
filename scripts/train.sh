#!/bin/bash
# scala-cli scripts/train.scala with the native libraries: scripts/train.sh <repo> <adapter> <data.jsonl> [--epochs N]
set -e
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
LIB="$(cd "${MLX_SCALA_LIB:-$ROOT/../mlx-scala/native-lib/out/lib}" && pwd)"
# the JDK of `java` on the PATH (MLX's FFM needs 22+; scala-cli would take its own default)
JAVA_HOME="${JAVA_HOME:-$(cd "$(dirname "$(command -v java)")/.." && pwd -P)}"
exec scala-cli run --java-home "$JAVA_HOME" "$ROOT/scripts/train.scala" --server=false --java-opt "-Dokm.lib=$LIB/libokm.dylib" -- "$@"
