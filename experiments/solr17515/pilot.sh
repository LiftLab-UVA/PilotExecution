#!/bin/bash
# Usage: pilot.sh report|compare|observe|abort [ID] | list
#   report    result, resources and context tree of a pilot run
#   compare   similarity of the execution trees of a pilot run and of the real recovery after it
#   observe   prints what happens in a run on all machines until it is over
#   abort     ends a run on all machines
#   list      all recorded runs
# Without an ID, the last run is meant.
source "$(dirname "${BASH_SOURCE[0]}")/../../scripts/cluster.sh"
exec java -Dpilot.conf="$SOLR_DIST/pilot.conf" \
  -cp "$SOLR_DIST/server/solr-webapp/webapp/WEB-INF/lib/*:$SOLR_DIST/server/lib/ext/*" org.pilot.Main "$@"
