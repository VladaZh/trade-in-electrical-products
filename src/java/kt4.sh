#!/usr/bin/env bash
set -euo pipefail

cd -- "$(dirname -- "${BASH_SOURCE[0]}")"
classpath='out:lib/*'
if [[ "$(uname -s)" == MINGW* || "$(uname -s)" == MSYS* ]]; then
    classpath='out;lib/*'
fi

download() {
    local artifact="$1"
    local target="lib/${artifact##*/}"
    local temporary
    [[ -s "$target" ]] && return 0
    temporary="$(mktemp "${target}.XXXXXX")"
    if curl --fail --silent --show-error --location --retry 2 \
        "https://repo.maven.apache.org/maven2/$artifact" -o "$temporary"; then
        mv -f -- "$temporary" "$target"
    else
        rm -f -- "$temporary"
        return 1
    fi
}

build() {
    mkdir -p lib
    download org/postgresql/postgresql/42.7.15/postgresql-42.7.15.jar
    javac -encoding UTF-8 --release 17 -d out @sources.txt
}

export PGHOST="${PGHOST:-127.0.0.1}"
export PGPORT="${PGPORT:-5432}"
export PGDATABASE="${PGDATABASE:-wholesale}"
export PGUSER="${PGUSER:-$(id -un)}"
export PGCLIENTENCODING=UTF8

case "${1:-}" in
    init)
        exec psql -X -v ON_ERROR_STOP=1 --single-transaction -f ../../db/schema.sql -f ../../db/seed.sql
        ;;
    build)
        build
        ;;
    test)
        build
        exec "${KT4_PYTHON:-python3}" ../../tests/run_console_tests.py
        ;;
    client|sales|warehouse|delivery|reset)
        if [[ ! -f out/wholesale/Main.class ]]; then
            printf '%s\n' 'Сначала выполните: bash kt4.sh build' >&2
            exit 1
        fi
        exec java -cp "$classpath" wholesale.Main "$1"
        ;;
    *)
        printf '%s\n' 'Использование: bash kt4.sh {init|build|test|client|sales|warehouse|delivery|reset}' >&2
        exit 1
        ;;
esac
