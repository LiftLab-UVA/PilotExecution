#!/bin/bash
# Usage: start_solr.sh NODE...
source "$(dirname "${BASH_SOURCE[0]}")/../../../scripts/cluster.sh"
for node in "$@"; do
  on "$node" "mkdir -p '$SOLR_DATA' '$SOLR_LOGS' '$FAULT_DIR'
    [ -f '$SOLR_DATA/solr.xml' ] || cp '$SOLR_DIST/server/solr/solr.xml' '$SOLR_DATA/'
    export SOLR_PID_DIR='$WORK_DIR' SOLR_LOGS_DIR='$SOLR_LOGS' SOLR_ULIMIT_CHECKS=false
    export SOLR_OPTS='-Dpilot.conf=$SOLR_DIST/pilot.conf'
    '$SOLR_DIST/bin/solr' start -c -z '$ZK_CONNECT' -p $SOLR_PORT -h $node -s '$SOLR_DATA' -m $SOLR_MEMORY \
      < /dev/null 2>&1 | grep -E 'Started|ERROR|Exception|not come'" \
    || die "Solr on $node did not start, see $SOLR_LOGS there"
done
