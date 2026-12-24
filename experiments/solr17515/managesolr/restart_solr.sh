#!/bin/bash
# Starts Solr on both machines with empty data. ZooKeeper must be empty as well.
source "$(dirname "${BASH_SOURCE[0]}")/../../../scripts/cluster.sh"
set -e

for node in "${SOLR_NODES[@]}"; do
  kill_own "$node" "$SOLR_DIST"
done
on_each "${SOLR_NODES[*]}" "rm -rf '$SOLR_DATA' '$SOLR_LOGS' '$SHADOW_DIR' '$CACHE_DIR' '$FAULT_DIR' '$WORK_DIR/pilot-trace.txt'"
"$REPO/experiments/solr17515/managesolr/start_solr.sh" "${SOLR_NODES[@]}"
on "${SOLR_NODES[0]}" "'$SOLR_DIST/bin/solr' zk upconfig -n myconfig -d '$SOLR_DIST/conf' -z '$ZK_CONNECT'" | tail -1
