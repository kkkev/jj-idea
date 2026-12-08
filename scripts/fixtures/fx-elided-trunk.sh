#!/usr/bin/env bash
# FX-ELIDED-TRUNK — GitHub #131 / jj-idea-p5pq, jj-idea-6qmm: a long immutable trunk with a mutable commit forking
# off it every few commits, so that under jj's default-style log revset
#   present(@) | ancestors(immutable_heads().., 2) | trunk()
# the visible rows are the fork points (and their parents) with hidden trunk commits between them. With the defaults
# that is ~1000 hidden parents and ~3000 rows. The log pages in 500, then ~1000, then more rows, so page 2 alone has
# more hidden parents than the 256 one jj lookup used to answer (the jj-idea-p5pq bug), and edges on later pages and
# Scope handling are both exercised. See docs/manual-tests.md § Fixtures.
#
# Usage: scripts/fixtures/fx-elided-trunk.sh [target-dir]      (default /tmp/jj-elided-trunk; ~5 minutes)
# Env: TRUNK_LEN=<n> (default 3000), EVERY=<n> (default 3: a mutable commit forks off every EVERY-th trunk commit)

set -euo pipefail

target="${1:-/tmp/jj-elided-trunk}"
trunk_len="${TRUNK_LEN:-3000}"
every="${EVERY:-3}"
revset='present(@) | ancestors(immutable_heads().., 2) | trunk()'

rm -rf "$target"
mkdir -p "$target" && cd "$target"
jj git init >/dev/null 2>&1
# A bare local bookmark isn't trunk()/immutable without a remote: say so.
jj config set --repo 'revset-aliases."trunk()"' 'main'

jj new 'root()' -m "trunk 1" >/dev/null 2>&1
jj bookmark create main -r @ >/dev/null 2>&1
for i in $(seq 2 "$trunk_len"); do
    jj new main -m "trunk $i" >/dev/null 2>&1
    jj bookmark set main -r @ >/dev/null 2>&1
    if ((i % every == 0)); then
        jj new main -m "work $i" >/dev/null 2>&1 # a mutable child of trunk $i, never merged into main
    fi
done
jj new main -m "" >/dev/null 2>&1

rows=$(jj log --ignore-working-copy -r "$revset" --no-graph -T '"x\n"' | wc -l | tr -d ' ')
hidden=$(jj log --ignore-working-copy -r "parents($revset) ~ ($revset)" --no-graph -T '"x\n"' | wc -l | tr -d ' ')
echo "built $target: $rows rows under the revset, $hidden hidden parents"
((rows > 1500 && hidden > 512)) || {
    echo "fixture too small: need > 1500 rows (past the second page) and > 512 hidden parents" >&2
    exit 1
}
echo "revset: $revset"
