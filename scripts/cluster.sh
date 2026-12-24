# Sourced by the other scripts: settings and helpers.

REPO=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
CLUSTER_CONF=${CLUSTER_CONF:-$REPO/conf/cluster.conf}
source "$CLUSTER_CONF" || exit 1

die() {
  echo "ERROR: $*" >&2
  exit 1
}

[ "${#NODES[@]}" -eq 3 ] || die "NODES in $CLUSTER_CONF must name three machines"
[[ "$WORK_DIR" == /*/* ]] || die "WORK_DIR in $CLUSTER_CONF must be an absolute path below a top-level directory"
[ -x "$JAVA_HOME/bin/javac" ] || die "no JDK in JAVA_HOME=$JAVA_HOME, see $CLUSTER_CONF"
export JAVA_HOME PATH="$JAVA_HOME/bin:$PATH"

SOLR_NODES=("${NODES[0]}" "${NODES[1]}")
ZK_HOME=$WORK_DIR/zookeeper
SOLR_SRC=$WORK_DIR/build/solr-8.11.4     # on the first machine only
SOLR_DIST=$WORK_DIR/solr                 # the instrumented Solr, on every Solr machine
SOLR_DATA=$WORK_DIR/solr-data
SOLR_LOGS=$WORK_DIR/solr-logs
SHADOW_DIR=$WORK_DIR/ShadowDirectory
CACHE_DIR=$WORK_DIR/pilot-cache
FAULT_DIR=$WORK_DIR/faults
RECOVERY_CMD=$WORK_DIR/recoverycmd
COLLECTION=mycollection
RUNTIME_JAR=$REPO/Pilot/target/Pilot-1.0-SNAPSHOT.jar
ENGINE_JAR=$REPO/target/RecoveryChecker-1.0-SNAPSHOT-jar-with-dependencies.jar

ZK_CONNECT=$(printf ",%s:$ZK_PORT" "${NODES[@]}")
ZK_CONNECT=${ZK_CONNECT:1}

SSH="ssh -o BatchMode=yes -o ConnectTimeout=10"

# on NODE COMMAND: runs a command line on one machine
on() {
  local node=$1
  shift
  $SSH "$node" "export JAVA_HOME='$JAVA_HOME'; $*"
}

# on_each "NODE..." COMMAND: in parallel; prefixes the output, fails if one of them fails
on_each() {
  local nodes=$1 node pids=() failed=0
  shift
  for node in $nodes; do
    (set -o pipefail; on "$node" "$@" 2>&1 | sed "s/^/[$node] /") &
    pids+=($!)
  done
  for pid in "${pids[@]}"; do
    wait "$pid" || failed=1
  done
  return $failed
}

# wait_until SECONDS DESCRIPTION COMMAND...
wait_until() {
  local end=$((SECONDS + $1)) what=$2
  shift 2
  until "$@" > /dev/null 2>&1; do
    [ $SECONDS -lt $end ] || die "timeout while waiting for $what"
    sleep 1
  done
}

# kill_own NODE DIRECTORY: stops the Java processes of this user that were started from a directory
kill_own() {
  on "$1" "for s in TERM KILL; do
      pids=\$(pgrep -u \$(id -u) -f '^[^ ]*java .*$2/' || true)
      [ -z \"\$pids\" ] && exit 0
      kill -\$s \$pids 2>/dev/null
      for i in \$(seq 20); do kill -0 \$pids 2>/dev/null || exit 0; sleep 0.5; done
    done"
}
