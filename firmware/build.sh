#!/usr/bin/env bash
# Builds Clairix's Meshtastic firmware: the pinned upstream release plus the LoRa tracker sweep.
#
# Part of Clairix (firmware/README.md). Copyright (C) the Clairix contributors.
# SPDX-License-Identifier: GPL-3.0-only
#
# Usage:
#   firmware/build.sh test               host-side test of the channel plans and message codec only (g++)
#   firmware/build.sh prepare            test, then a patched Meshtastic tree, without building
#   firmware/build.sh ENV [ENV...]       test, prepare, then `pio run` for each PlatformIO env
#                                        (heltec-v3, heltec-v4, rak4631, tbeam, or any other Meshtastic env)
#
# Steps: compile and run firmware/test/test_sweep_plan.cpp; clone the tag in meshtastic.ref (shallow)
# and check it is the pinned commit; check the Meshtastic region codes the plans rely on; copy
# firmware/clairix/ to src/modules/clairix/; apply firmware/patches/*.patch with `git apply`; build.
# Firmware files land in firmware/out/ENV/, named clairix-firmware-ENV-VERSION.* (.bin and
# .factory.bin for ESP32 boards, .uf2/.hex/.zip for nRF52 boards).
#
# Environment:
#   CLAIRIX_FW_WORK   where the Meshtastic tree is kept (default firmware/.build); reused between
#                     runs, so PlatformIO's build cache survives. Its src/ is reset every run.
#   CLAIRIX_FW_OUT    where firmware files are copied (default firmware/out)
#   PIO               the PlatformIO command (default pio)
#   CLAIRIX_PIO_GIT_DEPS=1
#                     fetch the libraries Meshtastic names as github.com/O/R/archive/REF.zip with
#                     git instead (https://github.com/O/R.git#REF), the same commits. For networks
#                     that let git through to GitHub but refuse archive downloads.
#
# Needs git, g++, python3 and PlatformIO (firmware/requirements.txt). PlatformIO downloads the
# toolchains and libraries the Meshtastic tree names (registry.platformio.org, github.com archives).
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
WORK="${CLAIRIX_FW_WORK:-$HERE/.build}"
OUT="${CLAIRIX_FW_OUT:-$HERE/out}"
PIO="${PIO:-pio}"
TREE="$WORK/meshtastic"
UPSTREAM="https://github.com/meshtastic/firmware.git"

# meshtastic.ref holds two KEY=value lines; read them without sourcing the file.
ref() { sed -n "s/^$1=\\([A-Za-z0-9._-]*\\)\$/\\1/p" "$HERE/meshtastic.ref"; }
TAG="$(ref MESHTASTIC_TAG)"
COMMIT="$(ref MESHTASTIC_COMMIT)"
[ -n "$TAG" ] && [ -n "$COMMIT" ] || { echo "meshtastic.ref: MESHTASTIC_TAG and MESHTASTIC_COMMIT are required" >&2; exit 2; }

log() { echo "== $*"; }

run_test() {
    log "host test: channel plans and message codec"
    mkdir -p "$WORK"
    g++ -std=c++17 -O1 -Wall -Wextra -Werror -I "$HERE/clairix" \
        "$HERE/test/test_sweep_plan.cpp" "$HERE/clairix/ClairixSweepPlan.cpp" -o "$WORK/test_sweep_plan"
    "$WORK/test_sweep_plan"
}

# The plans map Meshtastic Config.LoRaConfig.RegionCode numbers without including the generated
# protobuf header; make sure the pinned tree still numbers them the same way.
check_region_codes() {
    local h="$TREE/src/mesh/generated/meshtastic/config.pb.h" name want got
    for pair in US=1 EU_868=3 JP=5 ANZ=6 KR=7 TW=8 IN=10 TH=12 MY_919=17 SG_923=18; do
        name="${pair%=*}"; want="${pair#*=}"
        got="$(sed -n "s/^ *meshtastic_Config_LoRaConfig_RegionCode_${name} = \\([0-9]*\\),\\{0,1\\}\$/\\1/p" "$h")"
        if [ "$got" != "$want" ]; then
            echo "RegionCode_$name is '$got' in the Meshtastic tree, ClairixSweepPlan.cpp expects $want" >&2
            exit 1
        fi
    done
}

prepare() {
    if [ ! -d "$TREE/.git" ]; then
        log "clone Meshtastic $TAG"
        mkdir -p "$WORK"
        git -c advice.detachedHead=false clone --quiet --depth 1 --branch "$TAG" "$UPSTREAM" "$TREE"
    fi
    local head
    head="$(git -C "$TREE" rev-parse HEAD)"
    if [ "$head" != "$COMMIT" ]; then
        if git -C "$TREE" fetch --quiet --depth 1 origin "refs/tags/$TAG:refs/tags/$TAG" 2>/dev/null; then
            git -C "$TREE" checkout --quiet --force "$TAG"
            head="$(git -C "$TREE" rev-parse HEAD)"
        fi
        if [ "$head" != "$COMMIT" ]; then
            echo "Meshtastic tree at $TREE is $head, expected $TAG = $COMMIT; remove it and run again" >&2
            exit 1
        fi
    fi

    log "reset src/ and apply the Clairix sweep"
    git -C "$TREE" checkout --quiet -- .
    git -C "$TREE" clean -fdq -- src
    check_region_codes
    mkdir -p "$TREE/src/modules/clairix"
    cp "$HERE"/clairix/*.h "$HERE"/clairix/*.cpp "$TREE/src/modules/clairix/"
    local p
    for p in "$HERE"/patches/*.patch; do
        git -C "$TREE" apply --check "$p"
        git -C "$TREE" apply "$p"
        echo "applied $(basename "$p")"
    done

    if [ "${CLAIRIX_PIO_GIT_DEPS:-0}" = 1 ]; then
        log "library archives -> git (CLAIRIX_PIO_GIT_DEPS=1)"
        (cd "$TREE" && git ls-files -z -- '*.ini' | xargs -0 sed -i -E \
            's#https://github\.com/([^/ ]+)/([^/ ]+)/archive/(refs/tags/)?([^ /]+)\.zip#https://github.com/\1/\2.git\#\4#g')
    fi
}

build_env() {
    local env="$1"
    log "build $env"
    (cd "$TREE" && "$PIO" run -e "$env")
    local dir="$TREE/.pio/build/$env" dest="$OUT/$env" f n=0
    rm -rf "$dest"
    mkdir -p "$dest"
    shopt -s nullglob
    for f in "$dir"/firmware-"$env"-*.{bin,uf2,hex,zip}; do
        cp "$f" "$dest/clairix-$(basename "$f")"
        n=$((n + 1))
    done
    shopt -u nullglob
    if [ "$n" -eq 0 ]; then
        echo "no firmware files for $env in $dir" >&2
        exit 1
    fi
    ls -l "$dest"
}

case "${1:-}" in
"" | -h | --help)
    sed -n '2,30p' "$0" | sed 's/^# \{0,1\}//'
    exit 0
    ;;
test)
    run_test
    ;;
prepare)
    run_test
    prepare
    ;;
*)
    run_test
    prepare
    for env in "$@"; do
        build_env "$env"
    done
    ;;
esac
