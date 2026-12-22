# Station layer fix — source update

## What changed

A way's Studio edits were previously treated as one all-or-nothing bundle. If any edited tag no longer matched the value recorded when the edit was made, **none** of the edits for that way would be applied. That could silently discard `layer=1` along with another mismatched tag.

The patch now applies each tag edit independently. A stale `building:levels` edit will not prevent a matching `layer=1` edit, and unedited OSM tags remain unchanged. The station placement rule gives a matching explicit Studio layer priority over automatic station-to-viaduct alignment.

The Dec. 16 trace exposed the specific failure: the patch and OSM parser both reported `layer=3`, but a later structure-copy step dropped the `studioLayerOverride` flag. Placement therefore treated the tag as automatic and the station-only fallback forced layer 1. I fixed the copy/enrichment paths to preserve that flag, so an explicit `layer=3` should now reach placement as an explicit override and use offset 24.

The narrowly scoped fallback remains: if way `500394344` reaches placement without any explicit Studio layer edit, force layer 1 (offset 8) rather than snapping it to the layer-4 viaduct. Any explicit Studio layer edit still takes priority. No other way is affected.

Added a regression test for per-tag application and targeted logs to confirm the edit at startup, parsing, and placement.

## Expected log on success

- `[World Studio] station layer trace build=trace-v1`
- station way `500394344` edit `present=true value=1`
- parsed station `layerTag=1 parsedLayer=1 layerEditPresent=true`
- placement input `explicitStudioLayerOverride=true computedOffset=8`
- `STUDIO LAYER OVERRIDE: building 500394344 placed at explicit layer 1 (offset 8)`

If the Studio patch is absent, the fallback should instead log `STATION HARD OVERRIDE: building 500394344 forced to layer 1 (offset 8)`. There should be no `STATION ALIGN` line for that station in either case.

## Changed source files

- `src/main/java/net/buildtheearth/terraplusplus/config/WayEdits.java`
- `src/main/java/net/buildtheearth/terraplusplus/config/WorldWayPatch.java`
- `src/main/java/net/buildtheearth/terraplusplus/generator/TerraChunkGenerator.java`
- `src/main/java/net/buildtheearth/terraplusplus/generator/osm/OsmStructureIndex.java`
- `src/main/java/net/buildtheearth/terraplusplus/generator/osm/OsmStructureGenerator.java`
- `tools/StudioIntegrationCheck.java`
- `tools/StudioWorldCheck.java`

## Verification status

The standalone World Studio and codec checks pass, including the station tag-edit regression test. A source inspection confirms each OSM structure clone/enrichment path now copies `studioLayerOverride`; `git diff --check` passes. These checks do not execute the full parser-to-placement path.

A Forge `compileJava` build was attempted earlier, but Gradle's daemon was killed during Minecraft/Forge mapping setup in this limited-memory environment. **This ZIP contains source files only; it is not an installable JAR.** The `layer=3` placement behavior still requires a successful build and in-game/runtime log verification. Do not change or replace any world save for this test; back up saves you care about.
