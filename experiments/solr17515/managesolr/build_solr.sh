#!/bin/bash
# Compiles the unmodified Solr 8.11.4 sources on this machine.
source "$(dirname "${BASH_SOURCE[0]}")/../../../scripts/cluster.sh"
set -e

TGZ=$WORK_DIR/download/solr-8.11.4-src.tgz
mkdir -p "$WORK_DIR/download" "$WORK_DIR/build"
if [ ! -f "$TGZ" ]; then
  curl -fL -o "$TGZ.part" https://archive.apache.org/dist/lucene/solr/8.11.4/solr-8.11.4-src.tgz
  mv "$TGZ.part" "$TGZ"
fi
rm -rf "$SOLR_SRC"
tar -xzf "$TGZ" -C "$WORK_DIR/build"
cd "$SOLR_SRC"
[ -n "$(ls ~/.ant/lib/ivy-*.jar 2> /dev/null)" ] || ant ivy-bootstrap
cd solr
ant server
echo "=== Build Completed ==="
