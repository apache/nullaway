#!/bin/bash

set -euxo pipefail

: "${BENCHMARK_DIR:?BENCHMARK_DIR is required}"

cd -- "$BENCHMARK_DIR"
mkdir -- main
cd -- main
git clone https://github.com/apache/nullaway.git NullAway
cd -- NullAway

./gradlew jmh --no-daemon
