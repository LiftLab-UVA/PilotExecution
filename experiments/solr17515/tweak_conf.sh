#!/bin/bash
# The operator's workaround for SOLR-17515: unset the property that causes the NPE.
exec "$(dirname "${BASH_SOURCE[0]}")/inject_fault.sh" fix
