#!/bin/sh
set -eu

state_dir=${MCP_STATE_DIR:-/data}
mkdir -p "$state_dir"
MCP_WRITER_GUARD="$(cd "$state_dir" && pwd -P)/writer.guard"
export MCP_WRITER_GUARD

# The command inherits the open descriptor, so the kernel releases the lock
# when the writer exits, including after SIGKILL.
exec 9>>"$MCP_WRITER_GUARD"
if ! flock -n 9; then
    echo "State directory already locked: $state_dir" >&2
    exit 1
fi
exec "$@"
