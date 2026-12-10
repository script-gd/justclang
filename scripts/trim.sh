#!/bin/sh
set -eu

if [ "$#" -lt 3 ]; then
    printf '%s\n' 'Usage: scripts/trim.sh INPUT.jar HOST OUTPUT.jar [--without-resources]' >&2
    exit 2
fi

input=$1
host=$2
output=$3
shift 3

exec python3 "$(dirname "$0")/trim_jar.py" --jar "$input" --host "$host" --out "$output" "$@"
