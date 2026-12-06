#!/usr/bin/env bash
# FX-ELIDED-FAN — GitHub #167 / jj-idea-a5lo: a visible merge whose hidden second parent is a chain of
# other-author merges forking from many different main-line commits. Filter Author = alice: before the
# fix the merge fanned out into one wavy lane per fork point; after, a single solid edge.
# See docs/manual-tests.md § Fixtures.
#
# Usage: scripts/fixtures/fx-elided-fan.sh [target-dir]

set -euo pipefail

target="${1:-/tmp/jj-elided-fan}"
forks="${FORKS:-8}" # number of bob branches, each forked from a different main-line commit

rm -rf "$target"
mkdir -p "$target" && cd "$target"
jj git init >/dev/null 2>&1

as_alice() { JJ_USER=alice JJ_EMAIL=alice@example.com "$@"; }
as_bob() { JJ_USER=bob JJ_EMAIL=bob@example.com "$@"; }

# Main line: alice's a1 .. a(forks*2), root-most first.
main_len=$((forks * 2))
as_alice jj new 'root()' -m "a1" && echo 1 >"a1.txt" && jj bookmark create a1 -r @
for i in $(seq 2 "$main_len"); do
    as_alice jj new "a$((i - 1))" -m "a$i" && echo "$i" >"a$i.txt" && jj bookmark create "a$i" -r @
done

# Bob's side branches, each forked from a different (every second) main-line commit, merged one after
# another into an integration chain.
prev=""
for k in $(seq 1 "$forks"); do
    fork_at=$((k * 2 - 1))
    as_bob jj new "a$fork_at" -m "bob feature $k" && echo "$k" >"bob$k.txt"
    jj bookmark create "bobf$k" -r @
    if [ -z "$prev" ]; then
        prev="bobf$k"
    else
        as_bob jj new "$prev" "bobf$k" -m "bob merge $k"
        jj bookmark create "bobm$k" -r @
        prev="bobm$k"
    fi
done

# Alice merges the whole integration chain into the tip of her main line: the one visible merge.
as_alice jj new "a$main_len" "$prev" -m "alice merges bob's integration"
jj bookmark create main -r @

# Bookmarks were only scaffolding; keep just main so the log isn't a wall of chips.
for i in $(seq 1 "$main_len"); do jj bookmark delete "a$i"; done
for k in $(seq 1 "$forks"); do jj bookmark delete "bobf$k"; done
for k in $(seq 2 "$forks"); do jj bookmark delete "bobm$k"; done

echo "Author-fan fixture created at $target: filter Author = alice (alice@example.com) in the log."
