# Offline maps

Each state can carry two downloads in Clairix: its **road map**, which routing
and turn-by-turn directions run on, and, optionally, its **offline map**, the
picture of the map itself. With a state's offline map on the phone, every map
in Clairix (the Map tab, a place's map from the Patterns page, and the Drive
tab) is drawn from the phone, with or without a signal, and no tile server
learns where you look.

## What works offline

| | Road map only | Road map and offline map |
|---|---|---|
| Routes, directions, spoken guidance | yes | yes |
| Searching the map's road names | yes | yes |
| The map picture: streets and their names, water, parks, buildings, house numbers | only areas looked at while online, kept up to 64 MB; blank elsewhere | everywhere in the installed states |
| The route line, your position, plate readers, work zones, reports, places | yes | yes |
| Live traffic, reports from others, an online address search | need the network | need the network |

Outside the installed states the map is blank (the route, your position and the
markers are still drawn): once one offline map is installed, Clairix asks no tile
server for anything, anywhere.

## Getting one

Drive tab, then the region list (the "<State> map" button under the search bar,
or the list itself before any state is downloaded): under
each state on the phone, **Offline map** downloads it. Before anything is
fetched, Clairix shows its size, the free space it needs, and, on a metered
connection (mobile data, a hotspot), that the download uses that much of your
allowance, with **Download anyway**; nothing downloads until you confirm. The
same row offers **Update** when a newer one is published (checked at most once
a week, on Wi-Fi only, by comparing the signed checksum) and **Delete**.
Deleting a state's road map deletes its offline map with it.

## Sizes

An offline map is roughly half to the same size as the state's OpenStreetMap
extract on Geofabrik, and takes exactly its download size on the phone (it is
read in place, not unpacked). The download dialog shows the exact figure, read
from the published file. Measured: the Providence, Rhode Island extract (11 MB)
makes a 5.7 MB map. The large states run to hundreds of megabytes; California's
is the biggest, around a gigabyte, so use Wi-Fi.

## Privacy

- **No tile server while it is installed.** The map style names only the files
  on the phone (`pmtiles://file://…`) and the label glyphs inside the app; it
  has no web address in it at all. Every request the map library makes goes
  through Clairix's own HTTP client (`android/app/src/main/java/app/clairix/nav/MapTiles.kt`),
  which sends nothing but tiles of the signed tile setting's server, and with an
  offline map installed the map asks it for nothing.
- **Private storage.** The offline maps live in the app's private no-backup
  directory (`no_backup/maps`), not in shared storage, and are excluded from
  backups and device transfer like everything else in Clairix: which states'
  maps a phone holds says where its owner lives and travels. Wiping Clairix
  deletes them.
- **No cache of where you looked.** The map library keeps no tile cache of its
  own (its ambient cache is set to nothing, and its database is in the no-backup
  directory). Without an offline map, the tiles the tile server sends are kept
  in `no_backup/maptiles`, capped at 64 MB and pruned with the rest of the
  history by the history retention setting.
- **The download** comes from this repository's GitHub releases, the same place
  as the road maps: GitHub sees that the phone downloaded a state's map, as it
  does for the road map. No new host is contacted (`docs/egress.json`).

## How they are built and checked

The Maps workflow (`.github/workflows/maps.yml` and `maps-build.yml`) builds
`map-<state>.pmtiles` every day from the same Geofabrik extract as the road map,
with [Planetiler](https://github.com/onthegomap/planetiler) 0.10.2 and its
OpenMapTiles profile: vector tiles from zoom 0 to 14 (closer zooms are drawn
from zoom 14's), with names in the local language and English only.

Besides the extract, Planetiler uses Natural Earth, OpenStreetMap's lake
centerlines and OpenStreetMap's water polygons (the sea). The map-sources job
downloads them once per run; `tools/graph-builder/map-sources.json` pins
Planetiler, Natural Earth and the lake centerlines by SHA-256 and the build
stops if one differs. The water polygons are rebuilt from OpenStreetMap every
day, like the extracts, so they cannot be pinned; their SHA-256, size and date
are printed in every region's release notes instead.

`tools/graph-builder/pmtiles_info.py` checks each map before it is signed:
vector tiles, zoom 0 to 14, a real area, every layer the app's style draws, and
nothing outside the file. Its checksum file, `map-<state>.pmtiles.sha256`, is
signed with the asset signing key like the road map's (`docs/KEYS.md`), and
published with the map and the signature on the region's `maps-<state>`
release. The app installs a download only when the signature checks against
the key it was built with, the file matches the signed checksum, and its header
passes the same checks (`nav/VectorMapStore.kt`, `nav/Pmtiles.kt`).

## Drawing it

The app draws every map with [MapLibre Native](https://maplibre.org) (BSD-2-Clause,
no telemetry, no Google services; the OpenGL ES build), which reads the PMTiles
file in place. The style (`android/app/src/main/assets/map/style.json`) is
written for the OpenMapTiles schema; the label glyphs (Noto Sans Regular and
Medium, SIL Open Font License 1.1) are in the app's assets, written by
`tools/graph-builder/map_glyphs.py`: Latin, Greek, Cyrillic, Hebrew, Arabic,
Cherokee and Canadian syllabics, with Chinese, Japanese and Korean names drawn
from the phone's own fonts. The map has no sprite: the base map draws no icons,
and the icons drawn over it (your position, the destination, plate readers,
reports) come from the app's own drawables.

The map credits © OpenMapTiles and © OpenStreetMap contributors on screen, as
the OpenMapTiles schema's licence (CC-BY 4.0) and the ODbL ask.
