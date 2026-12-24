#!/bin/bash
# Installs a three-node ZooKeeper in WORK_DIR and starts it with empty data.
source "$(dirname "${BASH_SOURCE[0]}")/../../scripts/cluster.sh"
set -e

NAME=apache-zookeeper-3.6.2-bin
mkdir -p "$WORK_DIR/download"
if [ ! -f "$WORK_DIR/download/$NAME.tar.gz" ]; then
  curl -fL -o "$WORK_DIR/download/$NAME.tar.gz.part" \
    "https://archive.apache.org/dist/zookeeper/zookeeper-3.6.2/$NAME.tar.gz"
  mv "$WORK_DIR/download/$NAME.tar.gz.part" "$WORK_DIR/download/$NAME.tar.gz"
fi

i=0
for node in "${NODES[@]}"; do
  i=$((i + 1))
  kill_own "$node" "$ZK_HOME"
  on "$node" "mkdir -p '$WORK_DIR' && rm -rf '$ZK_HOME' && mkdir '$ZK_HOME'"
  on "$node" "tar -xz --strip-components=1 -C '$ZK_HOME'" < "$WORK_DIR/download/$NAME.tar.gz"
  on "$node" "cat > '$ZK_HOME/conf/zoo.cfg'" << CFG
tickTime=2000
initLimit=10
syncLimit=5
dataDir=$ZK_HOME/data
clientPort=$ZK_PORT
admin.enableServer=false
4lw.commands.whitelist=ruok,srvr
$(n=0; for s in "${NODES[@]}"; do n=$((n + 1)); echo "server.$n=$s:$ZK_PEER_PORT:$ZK_ELECTION_PORT"; done)
CFG
  on "$node" "echo $i > '$ZK_HOME/myid'"
  echo "[$node] installed as server $i"
done
"$REPO/experiments/zookeeper_setup/restart_zookeeper.sh"
echo "=== ZooKeeper Cluster Deployment Completed ==="
