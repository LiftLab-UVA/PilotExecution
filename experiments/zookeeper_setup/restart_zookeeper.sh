#!/bin/bash
# Restarts the ZooKeeper installation in WORK_DIR with empty data.
source "$(dirname "${BASH_SOURCE[0]}")/../../scripts/cluster.sh"
set -e

for node in "${NODES[@]}"; do
  kill_own "$node" "$ZK_HOME"
done
on_each "${NODES[*]}" "rm -rf '$ZK_HOME/data' '$ZK_HOME/logs' && mkdir '$ZK_HOME/data' \
  && cp '$ZK_HOME/myid' '$ZK_HOME/data/myid' && '$ZK_HOME/bin/zkServer.sh' start < /dev/null | tail -1"

serving() {
  [[ "$(exec 3<> "/dev/tcp/$1/$ZK_PORT" && echo srvr >&3 && cat <&3)" == *Mode:* ]]
}
for node in "${NODES[@]}"; do
  wait_until 60 "ZooKeeper on $node" serving "$node"
done
echo "ZooKeeper is serving at $ZK_CONNECT"
