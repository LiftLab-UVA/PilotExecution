#!/bin/bash
# Usage: execute_recovery.sh pilot|normal
#   pilot   tries the recovery command out and prints the result
#   normal  executes it, and records its execution tree for pilot.sh compare
source "$(dirname "${BASH_SOURCE[0]}")/../../scripts/cluster.sh"
HERE=$REPO/experiments/solr17515
[ -f "$RECOVERY_CMD" ] || die "there is no recovery command, run reproduce.sh"
source "$RECOVERY_CMD"

pilot() {
  echo "curl '$URL&pilot=true'"
  curl -s "$URL&pilot=true" > "$WORK_DIR/answer" || die "no answer from Solr on $FOLLOWER_NODE"
  id=$(jq -e .pilot.id "$WORK_DIR/answer") || die "unexpected answer: $(cat "$WORK_DIR/answer")"

  echo "========================================"
  echo "     PILOT execution results"
  "$HERE/pilot.sh" report "$id"
}

# documents NODE CORE
documents() {
  echo "$2: $(curl -s "http://$1:$SOLR_PORT/solr/$2/select?q=*:*&rows=0&distrib=false" | jq .response.numFound) documents"
}

normal() {
  local log=$SOLR_LOGS/solr.log lines
  lines=$(on "$FOLLOWER_NODE" "rm -f '$FAULT_DIR/hold.DefaultSolrCoreState.doRecovery'; wc -l < '$log'")
  echo "curl '$URL&pilot.trace=true'"
  curl -sf "$URL&pilot.trace=true" > /dev/null || die "Solr on $FOLLOWER_NODE rejected the command"
  echo "========================================"
  echo "     NORMAL execution results"
  echo "========================================"
  # Waits for the first message about the end of the recovery and prints it with the following lines.
  on "$FOLLOWER_NODE" "for i in \$(seq 600); do
      tail -n +$((lines + 1)) '$log' | grep -A3 -E 'Error while trying to recover|Finished recovery process, successful=' && break
      sleep 0.5
    done | head -4
    tail -n +$((lines + 1)) '$log' | grep -oE 'Bytes downloaded: .*|Total time taken for download.*'
    tail -n +$((lines + 1)) '$log' | grep -oE 'Reusing [0-9]+ bytes' \\
      | awk '{ n++; b += \$2 } END { print \"Files reused from a pilot run: \" n + 0 \" (\" b + 0 \" bytes)\" }'"
  documents "$LEADER_NODE" "$LEADER_CORE"
  documents "$FOLLOWER_NODE" "$FOLLOWER_CORE"
  local state
  state=$(curl -s "http://$LEADER_NODE:$SOLR_PORT/solr/admin/collections?action=CLUSTERSTATUS" | jq -r \
    ".cluster.collections.$COLLECTION.shards.shard1.replicas[] | select(.core == \"$FOLLOWER_CORE\").state")
  echo "State of $FOLLOWER_CORE: $state"
  [ "$state" == active ]
}

case $1 in
  pilot | normal) $1 ;;
  *) die "usage: $0 pilot|normal" ;;
esac
