#!/bin/bash
# Lists the files in the shadow directories of the last pilot runs.
source "$(dirname "${BASH_SOURCE[0]}")/../scripts/cluster.sh"
for node in "${SOLR_NODES[@]}"; do
  echo "=== $node ==="
  on "$node" "[ -d '$SHADOW_DIR' ] && find '$SHADOW_DIR' | sort | sed -e 's|[^/]*/|  |g' || echo '(none)'"
done
