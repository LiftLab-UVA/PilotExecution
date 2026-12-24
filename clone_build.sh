#!/bin/bash
# Builds and tests the runtime library and the instrumentation engine.
# Usage: clone_build.sh [runtimelib | instrumentationengine]     (default: both)
source "$(dirname "${BASH_SOURCE[0]}")/scripts/cluster.sh"
set -e

what=${1:-all}
case $what in
  all | runtimelib | instrumentationengine) ;;
  *) die "usage: $0 [runtimelib | instrumentationengine]" ;;
esac

# The tests of the engine run instrumented code, so the runtime has to be installed first.
if [ $what != instrumentationengine ] || [ ! -f "$RUNTIME_JAR" ]; then
  echo "=== Building the runtime library ==="
  mvn -q -f "$REPO/Pilot/pom.xml" clean install
fi
if [ $what != runtimelib ]; then
  echo "=== Building the instrumentation engine ==="
  mvn -q -f "$REPO/pom.xml" clean package
fi
echo "=== All tasks completed ==="
