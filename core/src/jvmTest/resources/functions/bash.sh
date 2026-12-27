#!/bin/bash
set -e

NAME=notes

greet() {
    echo "hello"
    if [ -n "$1" ]; then
        echo "$1"
    fi
}

function cleanup {
    rm -f /tmp/x
    for f in *.txt; do
        echo "$f"
    done
}

function both() {
    case "$1" in
        a) echo a ;;
    esac
}

main () {
    greet "$@"
    cleanup
}

main "$@"
