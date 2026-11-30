#!/usr/bin/env bash
# Pulls each image, trying a failed pull twice more after 15 s and then 30 s (#3225). A `docker run` of an image the
# runner lacks pulls it with no retry, so one 5xx from a registry failed the job; CI pulls first with this, and the
# `docker run` after it finds the image local. (Service containers need none: the runner retries their pulls itself.)
#
# Usage: scripts/docker-pull-with-retry.sh IMAGE...
set -uo pipefail

if [ $# -eq 0 ]; then
  echo "usage: $0 IMAGE..." >&2
  exit 2
fi

for image in "$@"; do
  attempt=1
  until docker pull --quiet "$image"; do
    if [ "$attempt" -ge 3 ]; then
      echo "docker-pull-with-retry: $image did not pull after $attempt attempts" >&2
      exit 1
    fi
    wait_seconds=$((15 * attempt))
    echo "::warning title=Transient network failure::docker pull $image failed (attempt $attempt of 3); retrying in ${wait_seconds}s" >&2
    sleep "$wait_seconds"
    attempt=$((attempt + 1))
  done
done
