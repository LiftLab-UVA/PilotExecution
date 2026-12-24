#!/bin/bash
# Instruments the Lucene and Solr jars and deploys the result to the Solr machines.
source "$(dirname "${BASH_SOURCE[0]}")/../../scripts/cluster.sh"
set -e

SERVER=$SOLR_SRC/solr/server
LIB=$SERVER/solr-webapp/webapp/WEB-INF/lib
STAGE=$WORK_DIR/build/dist
[ -d "$LIB" ] || die "Solr is not built, run managesolr/build_solr.sh"
[ -f "$ENGINE_JAR" ] && [ -f "$RUNTIME_JAR" ] || die "PILOT is not built, run clone_build.sh"

rm -rf "$STAGE"
mkdir -p "$STAGE"
# The build creates links to jars in the Ivy cache of this machine, so the files are copied.
rsync -a --copy-links --exclude /server/logs "$SOLR_SRC/solr/bin" "$SERVER" "$STAGE/"
chmod +x "$STAGE/bin/solr" # not executable in the source archive

# Instrumented jars replace the originals, in the web application and in the server.
APP=server/solr-webapp/webapp/WEB-INF/lib
jars=("$LIB"/{lucene-core,solr-core,solr-solrj}-8.11.4-SNAPSHOT.jar "$LIB"/hppc-*.jar "$LIB"/t-digest-*.jar
  "$SERVER"/lib/metrics-*.jar)
java -Xmx12g -jar "$ENGINE_JAR" -c "$REPO/experiments/solr17515/conf/pilot-engine.conf" \
  -x "$LIB/*:$SERVER/lib/*:$SERVER/lib/ext/*:$RUNTIME_JAR" -o "$STAGE/instrumented" "${jars[@]}" \
  > "$WORK_DIR/instrument.log" 2>&1 || die "the instrumentation failed, see $WORK_DIR/instrument.log"
for jar in "${jars[@]}"; do
  mv "$STAGE/instrumented/$(basename "$jar")" "$STAGE${jar#"$SOLR_SRC/solr"}"
done
rmdir "$STAGE/instrumented"

# The metrics library is part of the server, so the runtime and the libraries that its hooks share
# with Solr have to be visible there.
cp "$RUNTIME_JAR" "$STAGE/server/lib/ext/"
mv "$STAGE/$APP"/zookeeper-*.jar "$STAGE/$APP"/commons-io-*.jar "$STAGE/server/lib/ext/"
cp -r "$REPO/experiments/solr17515/conf" "$STAGE/conf"
# Adds the id of the run to the log messages of pilot runs.
sed -i 's/%X{core}\]/%X{core}]%notEmpty{ [%X{pilot}]}/' "$STAGE"/server/resources/log4j2*.xml

cat > "$STAGE/pilot.conf" << CONF
pilot.zk.connect=$ZK_CONNECT
pilot.engine.conf=$SOLR_DIST/conf/pilot-engine.conf
pilot.servers=${SOLR_NODES[*]}
pilot.shadow.dir=$SHADOW_DIR
pilot.cache.dir=$CACHE_DIR
pilot.trace.file=$WORK_DIR/pilot-trace.txt
pilot.fault.dir=$FAULT_DIR
CONF
for node in "${SOLR_NODES[@]}"; do
  kill_own "$node" "$SOLR_DIST"
  on "$node" "mkdir -p '$SOLR_DIST'"
  rsync -a --delete -e "$SSH" "$STAGE/" "$node:$SOLR_DIST/"
  echo "[$node] updated"
done
echo "=== Update task completed ==="
