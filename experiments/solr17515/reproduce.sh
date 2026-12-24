#!/bin/bash
# Usage: reproduce.sh bug|fix
# Creates a collection with two replicas, lets one of them miss 500 updates, and restarts it. The
# replica is then out of date and waits for the recovery command of an operator.
# INDEX_MB is the size of the index that the replica has to download.
source "$(dirname "${BASH_SOURCE[0]}")/../../scripts/cluster.sh"
set -e
HERE=$REPO/experiments/solr17515
INDEX_MB=${INDEX_MB:-1700}
DOC_KB=$((INDEX_MB * 1024 / 500))
[ "$1" == bug ] || [ "$1" == fix ] || die "usage: $0 bug|fix"

echo "=== Step 0: Restarting ZooKeeper and Solr with empty data ==="
for node in "${SOLR_NODES[@]}"; do
  kill_own "$node" "$SOLR_DIST"
done
"$REPO/experiments/zookeeper_setup/restart_zookeeper.sh"
"$HERE/managesolr/restart_solr.sh"

admin() {
  curl -sf "http://${SOLR_NODES[0]}:$SOLR_PORT/solr/admin/collections?wt=json&$1"
}
replicas() {
  admin "action=CLUSTERSTATUS&collection=$COLLECTION" | jq -r \
    ".cluster.collections.$COLLECTION.shards.shard1.replicas | to_entries[] | \"\(.value.leader // false) \(.value.core) \(.value.node_name) \(.value.state)\""
}
all_active() {
  [ "$(replicas | grep -c ' active$')" -eq 2 ] && replicas | grep -q ^true
}
count() {
  curl -sf "http://$1:$SOLR_PORT/solr/$2/select?q=*:*&rows=0&distrib=false" | jq .response.numFound
}
update() {
  curl -sf -H 'Content-Type: application/json' --data-binary @- \
    "http://$LEADER_NODE:$SOLR_PORT/solr/$COLLECTION/update?$1" > /dev/null
}

# documents N: 25 documents from number N on
documents() {
  head -c $((DOC_KB * 768 * 25 + 25)) /dev/urandom | base64 -w $((DOC_KB * 1024 + 1)) | head -25 \
    | awk -v n="$1" 'BEGIN { print "[" }
      { printf "%s{\"id\":\"doc_%d\",\"title\":\"Document%d\",\"data_stored\":\"%s\"}\n", (NR > 1 ? "," : ""), n, n, $0; n++ }
      END { print "]" }'
}

echo "=== Step 1: Creating the collection ==="
admin "action=CREATE&name=$COLLECTION&numShards=1&replicationFactor=2&maxShardsPerNode=1&collection.configName=myconfig" \
  | jq -e '.responseHeader.status == 0' > /dev/null
wait_until 60 "two active replicas" all_active

echo "=== Step 2: Identifying leader and follower ==="
read -r _ LEADER_CORE LEADER_NODE _ <<< "$(replicas | grep ^true)"
read -r _ FOLLOWER_CORE FOLLOWER_NODE _ <<< "$(replicas | grep ^false)"
LEADER_NODE=${LEADER_NODE%%:*}
FOLLOWER_NODE=${FOLLOWER_NODE%%:*}
echo "Leader: $LEADER_CORE @ $LEADER_NODE, follower: $FOLLOWER_CORE @ $FOLLOWER_NODE"

echo "=== Step 3: Adding two documents to both ==="
echo '[{"id": "1", "title": "Document1"}, {"id": "2", "title": "Document2"}]' | update commit=true
[ "$(count "$FOLLOWER_NODE" "$FOLLOWER_CORE")" -eq 2 ] || die "the follower did not get the documents"

echo "=== Step 4: Stopping the follower ==="
kill_own "$FOLLOWER_NODE" "$SOLR_DIST"
wait_until 60 "the cluster to notice" bash -c "! curl -sf 'http://$LEADER_NODE:$SOLR_PORT/solr/admin/collections?action=CLUSTERSTATUS' | jq -e '.cluster.live_nodes | length == 2'"

echo "=== Step 5: Adding 500 documents ($INDEX_MB MB) to the leader, more than PeerSync can transfer ==="
[ "$LEADER_NODE" == "${SOLR_NODES[0]}" ] || admin() {
  curl -sf "http://$LEADER_NODE:$SOLR_PORT/solr/admin/collections?wt=json&$1"
}
for ((n = 100; n < 600; n += 25)); do
  documents $n | update "commit=$([ $((n % 100)) -eq 75 ] && echo true || echo false)"
done

echo "=== Step 6: Restarting the follower; its own recovery is on hold ==="
on "$FOLLOWER_NODE" "mkdir -p '$FAULT_DIR' && touch '$FAULT_DIR/hold.DefaultSolrCoreState.doRecovery'"
"$HERE/managesolr/start_solr.sh" "$FOLLOWER_NODE"
wait_until 60 "the core of the follower" count "$FOLLOWER_NODE" "$FOLLOWER_CORE"
"$HERE/inject_fault.sh" "$1"

cat > "$RECOVERY_CMD" << CMD
LEADER_NODE=$LEADER_NODE
LEADER_CORE=$LEADER_CORE
FOLLOWER_NODE=$FOLLOWER_NODE
FOLLOWER_CORE=$FOLLOWER_CORE
URL='http://$FOLLOWER_NODE:$SOLR_PORT/solr/admin/cores?action=REQUESTRECOVERY&core=$FOLLOWER_CORE'
CMD
echo "Documents: leader $(count "$LEADER_NODE" "$LEADER_CORE"), follower $(count "$FOLLOWER_NODE" "$FOLLOWER_CORE")"
echo "=== Ready for the recovery command ==="
