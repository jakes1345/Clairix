#!/usr/bin/env bash
# Downloads a region's OpenStreetMap extract and the MD5 Geofabrik publishes beside it, and
# checks the one against the other. Used by the build job of the Maps workflow
# (.github/workflows/maps-build.yml).
#
#   fetch_extract.sh URL DIR
#
# writes DIR/region.osm.pbf, DIR/region.osm.pbf.md5 and DIR/region.headers (every response's
# headers, redirects included, for extract_info.py).
#
# Exit status:
#   0   downloaded and the MD5 matches
#   75  this machine could not reach the server at all: the connection was refused, reset,
#       timed out or its name did not resolve, on every try. download.geofabrik.de blocks
#       whole /24 networks that have made too many requests, and some GitHub runners share
#       a network with someone who has, so retrying on the same runner gets nowhere; the
#       workflow builds the region again on a new runner instead.
#       It also means the extract never matched its MD5, after MD5_TRIES downloads (below).
#   other: anything else (an HTTP error such as a 404, a full disk), which a new runner would
#       not fix.
#
# download.geofabrik.de redirects the extract and its MD5 separately, so the two can come from
# servers that do not hold the same copy: on 2 December six states' extracts failed their MD5,
# fetched seconds later, two hours after Geofabrik had published that day's extracts. So the
# MD5 is fetched from beside the file the extract came from where that server has one, and an
# extract that does not match is downloaded again, with its MD5, up to MD5_TRIES times in all,
# MD5_RETRY_DELAY seconds apart. Only a matching pair is ever kept.
#
# FETCH_RETRIES and FETCH_RETRY_DELAY (seconds) change curl's retries, MD5_TRIES and
# MD5_RETRY_DELAY the whole download's; the tests set them low.
set -uo pipefail

if [ $# -ne 2 ]; then
  echo "usage: fetch_extract.sh URL DIR" >&2
  exit 2
fi
url=$1
dir=$2
retries=${FETCH_RETRIES:-5}
delay=${FETCH_RETRY_DELAY:-10}

# curl's exit codes for "could not get through to the server": 6 name not resolved, 7 could
# not connect, 28 timed out, 35 TLS handshake failed, 52 empty reply, 55 send failed,
# 56 receive failed (a reset).
unreachable=" 6 7 28 35 52 55 56 "

md5_tries=${MD5_TRIES:-3}
md5_delay=${MD5_RETRY_DELAY:-60}

# Prints the URL curl ended up at, after redirects, on stdout.
fetch() {
  # --connect-timeout: a dropped SYN otherwise holds each try for minutes.
  curl -fL --connect-timeout 30 --retry "$retries" --retry-delay "$delay" --retry-all-errors \
    -w '%{url_effective}\n' "$@"
}

# Exits as described above when curl failed with exit status $1.
fail_fetch() {
  local rc=$1
  case "$unreachable" in
    *" $rc "*)
      echo "Could not reach the server for $url (curl exit $rc on every try)" >&2
      exit 75
      ;;
  esac
  echo "Downloading $url failed (curl exit $rc)" >&2
  exit "$rc"
}

# Fetches the MD5 Geofabrik publishes for the extract that was served from $1: from beside
# that file where the server has it there, otherwise from beside $url.
fetch_md5() {
  local served=$1 got rc
  if [ -n "$served" ] && [ "$served" != "$url" ]; then
    if got=$(fetch -sS --retry 0 -o "$dir/region.osm.pbf.md5" "$served.md5" 2>/dev/null); then
      echo "MD5 from $got" >&2
      return 0
    fi
  fi
  got=$(fetch -o "$dir/region.osm.pbf.md5" "$url.md5")
  rc=$?
  [ "$rc" = 0 ] && echo "MD5 from $got" >&2
  return "$rc"
}

mkdir -p "$dir"
try=1
while :; do
  served=$(fetch -D "$dir/region.headers" -o "$dir/region.osm.pbf" "$url")
  rc=$?
  [ "$rc" = 0 ] || fail_fetch "$rc"
  echo "Extract from $served" >&2
  fetch_md5 "$served" || fail_fetch "$?"

  # Geofabrik's file names the extract by its published name; check it against ours.
  if (cd "$dir" && sed 's#  .*#  region.osm.pbf#' region.osm.pbf.md5 | md5sum -c -); then
    ls -l "$dir/region.osm.pbf"
    exit 0
  fi
  if [ "$try" -ge "$md5_tries" ]; then
    echo "The extract did not match its MD5 in $try downloads" >&2
    exit 75
  fi
  echo "The extract does not match its MD5; downloading both again in ${md5_delay}s" >&2
  try=$((try + 1))
  sleep "$md5_delay"
done
