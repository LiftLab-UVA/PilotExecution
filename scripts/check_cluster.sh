#!/bin/bash
# Checks that the machines in conf/cluster.conf can run the experiments, and creates WORK_DIR.
source "$(dirname "${BASH_SOURCE[0]}")/cluster.sh"

ok=1
[ "$(on "${NODES[0]}" hostname)" == "$(hostname)" ] || { echo "Run the scripts on ${NODES[0]}"; ok=0; }
for tool in mvn ant git python3; do
  command -v $tool > /dev/null || { echo "[$(hostname)] $tool is missing"; ok=0; }
done
on_each "${NODES[*]}" "
  bad=0
  for t in curl jq rsync lsof; do command -v \$t > /dev/null || { echo \"\$t is missing\"; bad=1; }; done
  \$JAVA_HOME/bin/java -version 2>&1 | grep -q '\"1.8' || { echo \"no JDK 8 in \$JAVA_HOME\"; bad=1; }
  mkdir -p '$WORK_DIR' && [ -w '$WORK_DIR' ] || { echo 'cannot write to $WORK_DIR'; bad=1; }
  case \$(stat -f -c %T '$WORK_DIR') in nfs*) echo '$WORK_DIR is on NFS'; bad=1;; esac
  for n in ${NODES[*]}; do getent hosts \$n > /dev/null || { echo \"cannot resolve \$n\"; bad=1; }; done
  for p in $ZK_PORT $ZK_PEER_PORT $ZK_ELECTION_PORT $SOLR_PORT; do
    pid=\$(lsof -t -iTCP:\$p -sTCP:LISTEN | head -1)
    if [ -n \"\$(ss -Hltn \"sport = :\$p\")\" ] && ! tr '\\0' ' ' < /proc/\${pid:-0}/cmdline 2>/dev/null | grep -q '$WORK_DIR/'; then
      echo \"port \$p is used by another program\"; bad=1
    fi
  done
  exit \$bad" || ok=0
[ $ok -eq 1 ] || die "the cluster is not ready"
echo "Cluster is ready"
