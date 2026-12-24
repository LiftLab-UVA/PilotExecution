#!/bin/bash
# Usage: inject_fault.sh bug|fix     switches the NPE of SOLR-17515 on or off
source "$(dirname "${BASH_SOURCE[0]}")/../../scripts/cluster.sh"
MARKER=$FAULT_DIR/fault.RecoveryStrategy.buildRecoverySolrClient
case $1 in
  bug) on_each "${SOLR_NODES[*]}" "mkdir -p '$FAULT_DIR' && touch '$MARKER' && echo 'fault is on'" ;;
  fix) on_each "${SOLR_NODES[*]}" "rm -f '$MARKER' && echo 'fault is off'" ;;
  *) die "usage: $0 bug|fix" ;;
esac
