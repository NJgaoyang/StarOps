#!/usr/bin/env bash
# Load runtime settings without comparing locally edited files to the release.
source "$(dirname "${BASH_SOURCE[0]}")/common.sh"
"$JAVA" -version 2>&1 | grep -q 'version "21\.' || { echo "需要 Java 21"; exit 1; }
