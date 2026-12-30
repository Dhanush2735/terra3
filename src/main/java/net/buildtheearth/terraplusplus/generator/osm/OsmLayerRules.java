package net.buildtheearth.terraplusplus.generator.osm;

import java.util.Set;

/**
 * OpenStreetMap {@code layer=*}, {@code level=*}, and {@code tunnel=*} vertical-ordering
 * and shape classification rules
 * (<a href="https://wiki.openstreetmap.org/wiki/Key:layer">Key:layer</a>,
 *  <a href="https://wiki.openstreetmap.org/wiki/Key:level">Key:level</a>,
 *  <a href="https://wiki.openstreetmap.org/wiki/Key:tunnel">Key:tunnel</a>).
 *
 * <p>Core principles from the OSM specifications:
 * <ol>
 *   <li>{@code layer=*} is an outdoor vertical stacking hint in {@code [-5, 5]} (default {@code 0})
 *       for crossing ways/bridges/tunnels — never a building floor number and never proof by itself
 *       that an object floats or is underground.</li>
 *   <li>{@code level=*} is a zero-based indoor/station floor number ({@code 0} = ground floor,
 *       negative = underground basements/concourses such as {@code -1}, {@code -0.8}, {@code -2;-1}).
 *       Features whose entire {@code level=*} range is {@code < 0} are subterranean; staircases with
 *       {@code level=-1;0} span between basement {@code -1} and street level {@code 0}.</li>
 *   <li>Natural/physical group order wins first:
 *       {@code (location=underground, buried tunnel, level<0)} &lt; {@code (landuse, natural)}
 *       &lt; {@code waterways} &lt; {@code (highway, railway)}
 *       &lt; {@code (man_made, building)} &lt; {@code (bridge, location=overground/overhead)}.</li>
 *   <li>Bridges ({@code bridge=*}) always stay elevated above ground/water (minimum effective bridge
 *       layer {@code 1}), even when untagged ({@code layer=0}) or mis-tagged ({@code layer=-1}).</li>
 *   <li>Buried tunnels stack downward by {@code effectiveTunnelLevel(layer, level)} ({@code 1..MAX_LAYER})
 *       with an 8-block vertical stride so every stacked pair preserves solid rock separation.</li>
 *   <li>{@code tunnel=building_passage}, {@code tunnel=avalanche_protector}, and {@code covered=yes}
 *       ways remain on the ground surface with their own architectural cross-sections.</li>
 *   <li>Waterways in {@code tunnel=culvert}/{@code tunnel=flooded}/{@code tunnel=pipe} stay buried,
 *       whereas navigable {@code waterway=canal} + {@code tunnel=yes}/{@code tunnel=canal} ways carve
 *       an underground arched boat canal tunnel.</li>
 * </ol>
 */
public final class OsmLayerRules {

    /** World Studio's own range. Only guards against typing errors in the map such as {@code layer=100}. */
    public static final int MIN_LAYER = -12;
    public static final int MAX_LAYER = 12;

    private static final Set<String> NON_EXISTENT_LIFECYCLE = Set.of(
        "no", "false", "0", "none",
        "proposed", "planned", "construction",
        "razed", "dismantled", "demolished", "destroyed", "removed"
    );

    private static final Set<String> INACTIVE_TUNNEL_LIFECYCLE = Set.of(
        "no", "false", "0", "none",
        "proposed", "planned", "construction",
        "razed", "dismantled", "demolished", "destroyed", "removed",
        "abandoned", "disused"
    );

    private static final Set<String> NON_NAVIGABLE_WATER_TUNNELS = Set.of(
        "culvert", "flooded", "pipe", "drain", "siphon", "inverted_siphon"
    );

    private OsmLayerRules() {}

    // ── KEY:LAYER PARSING ─────────────────────────────────────

    /**
     * Parses an OSM {@code layer=*} value and clamps it to {@code [MIN_LAYER, MAX_LAYER]}.
     * Accepts leading {@code +}, whitespace, semicolon/comma lists (first valid token),
     * and decimals (rounded away from zero so {@code 0.5 -> 1}, {@code -0.5 -> -1}).
     * Invalid or missing values return {@code 0}.
     */
    public static int parseLayer(String raw) {
        if (raw == null || raw.isBlank()) return 0;
        String[] parts = raw.split("[;,]");
        for (String part : parts) {
            String s = part.trim();
            if (s.isEmpty()) continue;
            if (s.startsWith("+")) s = s.substring(1).trim();
            if (s.isEmpty()) continue;
            try {
                int v = Integer.parseInt(s);
                return clampLayer(v);
            } catch (NumberFormatException ignored) {
                try {
                    double d = Double.parseDouble(s);
                    if (!Double.isFinite(d)) continue;
                    int v = d > 0 ? (int) Math.ceil(d)
                          : d < 0 ? (int) Math.floor(d)
                          : 0;
                    return clampLayer(v);
                } catch (NumberFormatException ignoredAgain) {
                    // try next token if any
                }
            }
        }
        return 0;
    }

    public static int clampLayer(int layer) {
        return Math.max(MIN_LAYER, Math.min(MAX_LAYER, layer));
    }

    // ── KEY:LEVEL PARSING (OSM Wiki: Key:level) ───────────────

    /**
     * Level bounds used for depth decisions. When {@code layer <= -1} the outdoor
     * {@code layer} is the depth source, so {@code level=*} is ignored here
     * (layer wins over level). Otherwise behaves like {@link #parseLevelBounds(String)}.
     */
    public static double[] levelBoundsForDepth(int layer, String levelRaw) {
        if (layer <= -1) return null;
        return parseLevelBounds(levelRaw);
    }

    /**
     * Parses an OSM {@code level=*} string into {@code [minLevel, maxLevel]}, or {@code null}
     * if no numeric floor value is present.
     *
     * <p>Supports zero-based integers ({@code 0}, {@code -1}, {@code 2}), decimals for mezzanines
     * ({@code 0.5}, {@code -0.8}), semicolon/comma lists ({@code -1;0}, {@code -2;-1}), and
     * hyphen ranges ({@code 1-11}, {@code -2-32}, {@code -3--1}).
     */
    public static double[] parseLevelBounds(String raw) {
        if (raw == null || raw.isBlank()) return null;
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        boolean found = false;

        String[] parts = raw.split("[;,]");
        for (String part : parts) {
            String tok = part.trim();
            if (tok.isEmpty()) continue;

            // Real-world OSM typo inside semicolon/comma lists (e.g. Bank Station way 569024924
            // tagged level="-2;-1-5" instead of "-2;-1.5"): normalize "-D-d" -> "-D.d".
            if (parts.length > 1 && tok.length() >= 4 && tok.charAt(0) == '-' && !tok.contains("--")) {
                int secondDash = tok.indexOf('-', 1);
                if (secondDash > 1 && secondDash == tok.length() - 2
                        && Character.isDigit(tok.charAt(secondDash - 1))
                        && Character.isDigit(tok.charAt(secondDash + 1))) {
                    tok = tok.substring(0, secondDash) + "." + tok.substring(secondDash + 1);
                }
            }

            // Detect range hyphen A-B after the first character (so leading '-' on negative
            // numbers like "-1" or "-0.8" is kept, while "-2-32" splits into "-2" and "32"
            // and "-3--1" splits into "-3" and "-1").
            int rangeSep = -1;
            for (int i = 1; i < tok.length(); i++) {
                char c = tok.charAt(i);
                char prev = tok.charAt(i - 1);
                if (c == '-' && (Character.isDigit(prev) || prev == '.')) {
                    rangeSep = i;
                    break;
                }
            }

            if (rangeSep > 0) {
                Double a = parseSingleDouble(tok.substring(0, rangeSep));
                Double b = parseSingleDouble(tok.substring(rangeSep + 1));
                if (a != null && b != null) {
                    min = Math.min(min, Math.min(a, b));
                    max = Math.max(max, Math.max(a, b));
                    found = true;
                    continue;
                }
            }

            Double single = parseSingleDouble(tok);
            if (single != null) {
                min = Math.min(min, single);
                max = Math.max(max, single);
                found = true;
            }
        }
        return found ? new double[]{min, max} : null;
    }

    private static Double parseSingleDouble(String s) {
        if (s == null) return null;
        String t = s.trim();
        if (t.startsWith("+")) t = t.substring(1).trim();
        if (t.isEmpty()) return null;
        try {
            double d = Double.parseDouble(t);
            return Double.isFinite(d) ? d : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * True when {@code level=*} is present and EVERY referenced floor is strictly below ground
     * ({@code maxLevel < 0}, e.g. {@code level=-1}, {@code level=-0.8}, {@code level=-2;-1},
     * {@code level=-3--1}).
     */
    public static boolean isPurelySubterraneanLevel(String levelRaw) {
        double[] b = parseLevelBounds(levelRaw);
        return b != null && b[1] < 0.0;
    }

    /**
     * True when {@code level=*} spans from an underground basement ({@code < 0}) up to or above
     * ground level ({@code >= 0}), e.g. {@code level=-1;0} on a subway entrance staircase.
     */
    public static boolean spansGroundToUnderground(String levelRaw) {
        double[] b = parseLevelBounds(levelRaw);
        return b != null && b[0] < 0.0 && b[1] >= 0.0;
    }

    /**
     * True when {@code level=*} spans across at least half a floor ({@code maxLevel - minLevel >= 0.45},
     * e.g. {@code level=-2;-1}, {@code level=-1;0}, {@code level=0;1}, {@code level=1;2}).
     */
    public static boolean spansMultipleLevels(String levelRaw) {
        double[] b = parseLevelBounds(levelRaw);
        return b != null && (b[1] - b[0]) >= 0.45;
    }

    /**
     * True when an indoor element sits strictly on upper building floors ({@code minLevel >= 1})
     * and therefore must not paint roads/walls on the outdoor ground surface.
     */
    public static boolean isUpperIndoorLevel(String indoorTag, String levelRaw) {
        return isUpperIndoorLevel(null, indoorTag, levelRaw);
    }

    /**
     * Stair-aware overload: multi-level {@code highway=steps} ({@code level=1;2}, {@code level=0;1})
     * intentionally connect upper building floors and must NOT be dropped as flat upper-floor ways.
     */
    public static boolean isUpperIndoorLevel(
            String highwaySubType, String indoorTag, String levelRaw) {
        if (!isActiveIndoorTag(indoorTag)) return false;
        if (highwaySubType != null
                && "steps".equalsIgnoreCase(highwaySubType.trim())
                && spansMultipleLevels(levelRaw)) {
            return false;
        }
        double[] b = parseLevelBounds(levelRaw);
        return b != null && b[0] >= 1.0;
    }

    /**
     * True when {@code highway=steps} is an escalator ({@code conveying=yes/forward/backward/reversible}
     * or {@code escalator=yes}).
     */
    public static boolean isEscalator(String conveyingTag, String escalatorTag) {
        if (conveyingTag != null) {
            String c = conveyingTag.trim().toLowerCase();
            if (!c.isEmpty() && !c.equals("no") && !c.equals("false") && !c.equals("0")) {
                return true;
            }
        }
        if (escalatorTag != null) {
            String e = escalatorTag.trim().toLowerCase();
            return !e.isEmpty() && !e.equals("no") && !e.equals("false") && !e.equals("0");
        }
        return false;
    }

    /**
     * Parses OSM handrail tags ({@code handrail}, {@code handrail:left}, {@code handrail:right},
     * {@code handrail:center}) into {@code 1} (explicit handrail), {@code -1} (explicit {@code no}),
     * or {@code 0} (unspecified).
     */
    public static int parseHandrailMode(
            String handrail, String handrailLeft, String handrailRight, String handrailCenter) {
        for (String tag : new String[]{handrail, handrailLeft, handrailRight, handrailCenter}) {
            if (tag == null) continue;
            String v = tag.trim().toLowerCase();
            if (!v.isEmpty() && !v.equals("no") && !v.equals("false") && !v.equals("0")) {
                return 1;
            }
        }
        if (handrail != null) {
            String v = handrail.trim().toLowerCase();
            if (v.equals("no") || v.equals("false") || v.equals("0")) {
                return -1;
            }
        }
        return 0;
    }

    /**
     * Returns the deepest positive underground level index in {@code [1, MAX_LAYER]} implied by a negative
     * {@code level=*} tag ({@code -0.8 -> 1}, {@code -1 -> 1}, {@code -2 -> 2}, {@code -3 -> 3}),
     * or {@code 0} if {@code level=*} has no negative component.
     */
    public static int deepestUndergroundLevel(String levelRaw) {
        double[] b = parseLevelBounds(levelRaw);
        if (b == null || b[0] >= 0.0) return 0;
        int lvl = (int) Math.ceil(-b[0]);
        return Math.max(1, Math.min(lvl, MAX_LAYER));
    }

    // ── TUNNEL / INDOOR / LOCATION PREDICATES ─────────────────

    /** True when {@code tunnel=*} names an existing physical tunnel/passage. */
    public static boolean isActiveTunnelTag(String tunnelTag) {
        if (tunnelTag == null) return false;
        String t = tunnelTag.trim().toLowerCase();
        return !t.isEmpty() && !INACTIVE_TUNNEL_LIFECYCLE.contains(t);
    }

    /** True when {@code covered=*} indicates a covered feature (not {@code no}). */
    public static boolean isCoveredTag(String coveredTag) {
        if (coveredTag == null) return false;
        String c = coveredTag.trim().toLowerCase();
        return !c.isEmpty() && !NON_EXISTENT_LIFECYCLE.contains(c);
    }

    /** True when {@code indoor=*} marks an indoor element ({@code yes}, {@code corridor}, {@code room}, {@code wall}, {@code area}, {@code level}). */
    public static boolean isActiveIndoorTag(String indoorTag) {
        if (indoorTag == null) return false;
        String v = indoorTag.trim().toLowerCase();
        return !v.isEmpty() && !NON_EXISTENT_LIFECYCLE.contains(v);
    }

    /** True when a way is a mountain rock-shed / avalanche gallery ({@code tunnel=avalanche_protector}). */
    public static boolean isAvalancheProtector(String tunnelTag, String coveredTag) {
        if (tunnelTag != null) {
            String t = tunnelTag.trim().toLowerCase();
            if ("avalanche_protector".equals(t) || "rock_shelter".equals(t)) return true;
        }
        if (coveredTag != null) {
            String c = coveredTag.trim().toLowerCase();
            if ("avalanche_protector".equals(c) || "rock_shelter".equals(c)) return true;
        }
        return false;
    }

    /**
     * True when a way passes through a ground-level archway/gallery ({@code tunnel=building_passage},
     * {@code tunnel=avalanche_protector}, {@code tunnel=arcade}, {@code tunnel=passage}, or
     * {@code covered=*} without a buried {@code tunnel=*}).
     */
    public static boolean isSurfacePassage(String tunnelTag, String coveredTag, String locationTag) {
        if (isUndergroundLocation(locationTag)) return false;
        if (tunnelTag != null) {
            String t = tunnelTag.trim().toLowerCase();
            if ("building_passage".equals(t)
                    || "avalanche_protector".equals(t)
                    || "rock_shelter".equals(t)
                    || "arcade".equals(t)
                    || "colonnade".equals(t)
                    || "corridor".equals(t)
                    || "passage".equals(t)) {
                return true;
            }
            if (isActiveTunnelTag(t)) {
                return false;
            }
        }
        return isCoveredTag(coveredTag);
    }

    public static boolean isUndergroundLocation(String locationTag) {
        if (locationTag == null) return false;
        String loc = locationTag.trim().toLowerCase();
        return "underground".equals(loc) || "underwater".equals(loc);
    }

    public static boolean isUnderwaterLocation(String locationTag) {
        return locationTag != null && "underwater".equalsIgnoreCase(locationTag.trim());
    }

    public static boolean isOverheadOrOverground(String locationTag) {
        if (locationTag == null) return false;
        String loc = locationTag.trim().toLowerCase();
        return "overhead".equals(loc) || "overground".equals(loc) || "bridge".equals(loc);
    }

    /**
     * Backward-compatible 5-arg overload (no {@code level=*} tag).
     */
    public static boolean isBuriedWay(
            String tunnelTag, String coveredTag, String locationTag,
            String indoorTag, int layer) {
        return isBuriedWay(tunnelTag, coveredTag, locationTag, indoorTag, null, layer);
    }

    /**
     * True when a linear way is genuinely buried underground.
     * Bare {@code layer < 0} WITHOUT {@code tunnel=*}, {@code location=underground},
     * negative {@code level=*}, or {@code indoor=*} is NOT treated as underground per the OSM Wiki.
     * {@code layer} comes before {@code level}: a positive layer keeps a way above ground whatever its level says.
     */
    public static boolean isBuriedWay(
            String tunnelTag, String coveredTag, String locationTag,
            String indoorTag, String levelTag, int layer) {
        if (isUndergroundLocation(locationTag)) return true;
        if (layer <= 0 && isPurelySubterraneanLevel(levelTag)) return true;
        if (isSurfacePassage(tunnelTag, coveredTag, locationTag)) return false;
        if (isActiveTunnelTag(tunnelTag)) return true;
        return isActiveIndoorTag(indoorTag) && layer < 0;
    }

    /**
     * True when {@code highway=steps} is an underground/portal subway staircase
     * (either buried underground or spanning {@code level=-1;0} from basement to street).
     */
    public static boolean isSubwayStairs(
            String highwaySubType,
            String tunnelTag, String coveredTag, String locationTag,
            String indoorTag, String levelTag, int layer) {
        if (highwaySubType == null || !"steps".equalsIgnoreCase(highwaySubType.trim())) {
            return false;
        }
        if (layer <= 0 && spansGroundToUnderground(levelTag)) return true;
        return isBuriedWay(tunnelTag, coveredTag, locationTag, indoorTag, levelTag, layer);
    }

    /**
     * Subway rule: {@code railway=subway} (or {@code subway=yes}) when not on a bridge,
     * not in an open cutting/embankment, and not explicitly {@code tunnel=no} or {@code location=surface}.
     */
    public static boolean isBuriedSubway(
            boolean isSubway, boolean isBridge,
            String tunnelTag, String coveredTag, String locationTag,
            String indoorTag, String cuttingTag, String embankmentTag,
            int layer) {
        return isBuriedSubway(isSubway, isBridge, tunnelTag, coveredTag,
                locationTag, indoorTag, null, cuttingTag, embankmentTag, layer);
    }

    public static boolean isBuriedSubway(
            boolean isSubway, boolean isBridge,
            String tunnelTag, String coveredTag, String locationTag,
            String indoorTag, String levelTag, String cuttingTag, String embankmentTag,
            int layer) {
        if (!isSubway || isBridge) return false;
        if (tunnelTag != null && "no".equalsIgnoreCase(tunnelTag.trim())) return false;
        if (locationTag != null) {
            String loc = locationTag.trim().toLowerCase();
            if ("surface".equals(loc) || "overground".equals(loc) || "overhead".equals(loc)) {
                return false;
            }
        }
        if (cuttingTag != null && !NON_EXISTENT_LIFECYCLE.contains(cuttingTag.trim().toLowerCase())) {
            return false;
        }
        if (embankmentTag != null && !NON_EXISTENT_LIFECYCLE.contains(embankmentTag.trim().toLowerCase())) {
            return false;
        }
        if (isBuriedWay(tunnelTag, coveredTag, locationTag, indoorTag, levelTag, layer)) return true;
        return layer <= 0;
    }

    /**
     * Backward-compatible 3-arg overload.
     */
    /**
     * True when a building is fully underground by its level tags:
     * {@code building:levels=0} (no floors above ground) together with
     * {@code building:levels:underground=N} where N &gt;= 1 (OSM wiki, Key:building:levels).
     * Example: station hall way/relation 1158884368 (levels=0, levels:underground=2).
     */
    public static boolean isFullyUndergroundByLevelTags(
            String levelsRaw, String undergroundLevelsRaw) {
        if (levelsRaw == null || undergroundLevelsRaw == null) return false;
        try {
            int above = Integer.parseInt(levelsRaw.trim());
            int below = Integer.parseInt(undergroundLevelsRaw.trim());
            return above == 0 && below >= 1;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    public static boolean isUndergroundBuilding(
            String buildingSubType, String locationTag, String tunnelTag) {
        return isUndergroundBuilding(buildingSubType, locationTag, tunnelTag, null, null, 0);
    }

    /**
     * True ONLY when a building or building:part is genuinely subterranean:
     * <ul>
     *   <li>{@code location=underground} / {@code location=underwater},</li>
     *   <li>{@code building=underground} / {@code building=tunnel},</li>
     *   <li>{@code building=*} paired with an active buried {@code tunnel=yes} tag
     *       (e.g. Bank Station ticket-hall corridor {@code way 256573106}), or</li>
     *   <li>purely negative {@code level=*} ({@code maxLevel < 0}, e.g. {@code level=-0.8}, {@code level=-1})
     *       on an indoor/basement element without explicit multi-storey above-ground {@code building:levels}.</li>
     * </ul>
     * A bare {@code layer < 0} alone NEVER hides an above-ground building.
     */
    public static boolean isUndergroundBuilding(
            String buildingSubType, String locationTag, String tunnelTag,
            String indoorTag, String levelTag, int explicitAboveGroundLevels) {
        if (isUndergroundLocation(locationTag)) return true;
        if (buildingSubType != null) {
            String sub = buildingSubType.trim().toLowerCase();
            if ("underground".equals(sub) || "tunnel".equals(sub)) {
                return true;
            }
        }
        if (isActiveTunnelTag(tunnelTag) && !isSurfacePassage(tunnelTag, null, locationTag)) {
            return true;
        }
        return isPurelySubterraneanLevel(levelTag)
                && (isActiveIndoorTag(indoorTag) || explicitAboveGroundLevels <= 0);
    }

    /**
     * True when a non-building feature (e.g. {@code barrier=wall}, {@code fence}, {@code railway=platform})
     * is located in an underground basement/station (such as Bank Station's 22 {@code barrier=wall, indoor=yes, level=-1}
     * partition walls) and must not be placed on the street surface above.
     */
    public static boolean isUndergroundNonBuildingFeature(
            String tunnelTag, String coveredTag, String locationTag,
            String indoorTag, String levelTag, int layer) {
        if (isUndergroundLocation(locationTag)) return true;
        if (layer <= 0 && isPurelySubterraneanLevel(levelTag)) return true;
        if (isActiveIndoorTag(indoorTag) && layer < 0) return true;
        return isActiveTunnelTag(tunnelTag) && !isSurfacePassage(tunnelTag, coveredTag, locationTag);
    }

    /**
     * True when a waterway flows beneath the ground/built features (culvert, pipe, tunnel,
     * covered channel, or {@code location=underground}) and therefore must NOT be carved as an
     * open-air surface river. A bare {@code layer=-1} without those tags returns {@code false}.
     */
    public static boolean isSubsurfaceWaterway(
            String waterwayTag, String tunnelTag, String coveredTag, String locationTag) {
        if (isUndergroundLocation(locationTag)) return true;
        if (waterwayTag == null || "riverbank".equalsIgnoreCase(waterwayTag.trim())) {
            return false;
        }
        if (isActiveTunnelTag(tunnelTag)) return true;
        return isCoveredTag(coveredTag);
    }

    /**
     * True when a waterway is a navigable underground boat canal tunnel
     * ({@code waterway=canal} with {@code tunnel=yes} or {@code tunnel=canal}),
     * as opposed to a buried drainage pipe/culvert/flooded siphon.
     */
    public static boolean isNavigableCanalTunnel(
            String waterwayTag, String tunnelTag, String locationTag) {
        if (waterwayTag == null || !"canal".equalsIgnoreCase(waterwayTag.trim())) {
            return false;
        }
        if (tunnelTag != null) {
            String t = tunnelTag.trim().toLowerCase();
            if (NON_NAVIGABLE_WATER_TUNNELS.contains(t) || INACTIVE_TUNNEL_LIFECYCLE.contains(t)) {
                return false;
            }
            if ("yes".equals(t) || "canal".equals(t)) {
                return true;
            }
        }
        return isUndergroundLocation(locationTag);
    }

    /**
     * Effective positive bridge stacking level in {@code [1, MAX_LAYER]}.
     * Bridges without {@code layer=*} or with erroneous {@code layer <= 0}
     * default to level {@code 1} so they still span above ground and water.
     */
    public static int effectiveBridgeLayer(int rawLayer) {
        if (rawLayer >= 1) return Math.min(rawLayer, MAX_LAYER);
        return 1;
    }

    /** {@code building:levels=0}: nothing stands above ground, so no surface shell is built. */
    static boolean explicitlyNoAboveGroundLevels(java.util.Map<String, String> tags) {
        if (tags == null) return false;
        String raw = tags.get("building:levels");
        if (raw == null || raw.length() > 32) return false;
        try { return Double.parseDouble(raw.trim()) == 0.0; }
        catch (RuntimeException ignored) { return false; }
    }

    /** A local Studio layer edit is an explicit placement instruction for that building. */
    public static int studioBuildingLayer(int rawLayer,boolean explicitlyEdited) {
        if(!explicitlyEdited||rawLayer<=0)return 0;
        return Math.min(rawLayer,MAX_LAYER);
    }

    /**
     * Effective downward stacking level in {@code [1, MAX_LAYER]} for a confirmed buried tunnel.
     */
    public static int effectiveTunnelLevel(int rawLayer) {
        return effectiveTunnelLevel(rawLayer, null);
    }

    /**
     * Effective downward stacking level in {@code [1, MAX_LAYER]} combining {@code layer=*} and {@code level=*}.
     * Outdoor {@code layer < 0} takes priority; when {@code layer == 0} (common on {@code indoor=yes}
     * station corridors), negative {@code level=*} supplies the basement floor depth.
     */
    public static int effectiveTunnelLevel(int rawLayer, String levelRaw) {
        if (rawLayer <= -1) return Math.min(-rawLayer, MAX_LAYER);
        int fromLevel = deepestUndergroundLevel(levelRaw);
        return fromLevel >= 1 ? fromLevel : 1;
    }

    /**
     * Classifies the architectural 3D cross-section shape of a tunnel/passage way.
     */
    public static OsmStructureIndex.TunnelShape resolveTunnelShape(
            OsmStructureIndex.StructureType type,
            String subType,
            boolean buriedTunnel,
            boolean surfacePassage,
            String tunnelTag,
            String tunnelStructureTag,
            String coveredTag,
            String locationTag,
            String indoorTag,
            String levelTag,
            int layer,
            double approxLengthMeters) {
        if (type == OsmStructureIndex.StructureType.CANAL_TUNNEL) {
            return OsmStructureIndex.TunnelShape.CANAL_TUNNEL;
        }
        if (isAvalancheProtector(tunnelTag, coveredTag)) {
            return OsmStructureIndex.TunnelShape.AVALANCHE_GALLERY;
        }
        if (!buriedTunnel && surfacePassage) {
            return OsmStructureIndex.TunnelShape.BUILDING_PASSAGE;
        }
        if (isSubwayStairs(subType, tunnelTag, coveredTag, locationTag, indoorTag, levelTag, layer)) {
            return OsmStructureIndex.TunnelShape.SUBWAY_STAIRS;
        }
        if (!buriedTunnel) {
            return OsmStructureIndex.TunnelShape.NONE;
        }

        // Explicit structural hint if tagged by mapper
        if (tunnelStructureTag != null && !tunnelStructureTag.isBlank()) {
            String ts = tunnelStructureTag.trim().toLowerCase();
            switch (ts) {
                case "box", "cut_and_cover", "rectangular", "frame" -> {
                    return OsmStructureIndex.TunnelShape.BOX_UNDERPASS;
                }
                case "immersed", "immersed_tube", "underwater" -> {
                    return OsmStructureIndex.TunnelShape.UNDERWATER_TUBE;
                }
                case "tube", "circular", "shield", "bored", "tbm" -> {
                    return type == OsmStructureIndex.StructureType.RAILWAY
                        ? OsmStructureIndex.TunnelShape.SUBWAY_TUBE
                        : OsmStructureIndex.TunnelShape.UNDERWATER_TUBE;
                }
                case "arch", "horseshoe", "vault", "masonry", "brick" -> {
                    return type == OsmStructureIndex.StructureType.RAILWAY
                        ? OsmStructureIndex.TunnelShape.RAIL_HORSESHOE
                        : OsmStructureIndex.TunnelShape.ARCHED_ROAD;
                }
                default -> {}
            }
        }

        if (isUnderwaterLocation(locationTag)) {
            return OsmStructureIndex.TunnelShape.UNDERWATER_TUBE;
        }

        if (type == OsmStructureIndex.StructureType.FOOTWAY
                || type == OsmStructureIndex.StructureType.CYCLEWAY) {
            return OsmStructureIndex.TunnelShape.PEDESTRIAN_SUBWAY;
        }

        int effLevel = effectiveTunnelLevel(layer, levelTag);
        String sub = subType == null ? "" : subType.trim().toLowerCase();

        if (type == OsmStructureIndex.StructureType.RAILWAY) {
            if ("subway".equals(sub)
                    || "monorail".equals(sub)
                    || "funicular".equals(sub)
                    || effLevel >= 2) {
                return OsmStructureIndex.TunnelShape.SUBWAY_TUBE;
            }
            return OsmStructureIndex.TunnelShape.RAIL_HORSESHOE;
        }

        // Road / Runway tunnels: major highways & long mountain/arterial bores get vaulted arches;
        // short urban local underpasses get rectangular cut-and-cover concrete boxes.
        boolean majorRoad = switch (sub) {
            case "motorway", "trunk", "primary", "secondary",
                 "motorway_link", "trunk_link" -> true;
            default -> false;
        };
        if (majorRoad || approxLengthMeters >= 80.0) {
            return OsmStructureIndex.TunnelShape.ARCHED_ROAD;
        }
        return OsmStructureIndex.TunnelShape.BOX_UNDERPASS;
    }

    /**
     * True when {@code layer=*} on a way is paired with a valid vertical-relationship tag
     * per the OSM Wiki ({@code bridge=*}, {@code tunnel=*}, {@code covered=*}, {@code indoor=yes},
     * {@code location=*}, {@code highway=steps}, {@code highway=elevator}).
     */
    public static boolean hasValidWayLayerContext(
            boolean hasBridge, boolean buriedTunnel, boolean surfacePassage,
            String highwaySubType, String locationTag, String indoorTag) {
        if (hasBridge || buriedTunnel || surfacePassage) return true;
        if (locationTag != null && !locationTag.isBlank()) return true;
        if (isActiveIndoorTag(indoorTag)) return true;
        if (highwaySubType != null) {
            String h = highwaySubType.trim().toLowerCase();
            return "steps".equals(h) || "elevator".equals(h) || "corridor".equals(h);
        }
        return false;
    }

    /**
     * Relative rank for overlapping surface ways when both carriageways cover the same column.
     * Contextual {@code layer} breaks ties within the surface group; otherwise major roads
     * beat minor roads/footways so crossing paths do not slice highways in two.
     */
    public static int surfaceRoadRank(
            OsmStructureIndex.StructureType type,
            String subType,
            int rawLayer,
            boolean hasLayerContext) {
        int ctxLayer = hasLayerContext ? clampLayer(rawLayer) : 0;
        int classRank;
        if (type == OsmStructureIndex.StructureType.CYCLEWAY) {
            classRank = 2;
        } else if (type == OsmStructureIndex.StructureType.FOOTWAY) {
            classRank = "steps".equalsIgnoreCase(subType) ? 3 : 1;
        } else {
            String sub = subType == null ? "" : subType.toLowerCase();
            classRank = switch (sub) {
                case "motorway"                  -> 12;
                case "trunk"                     -> 11;
                case "motorway_link", "trunk_link" -> 10;
                case "primary"                   -> 9;
                case "primary_link"              -> 8;
                case "secondary"                 -> 7;
                case "secondary_link"            -> 6;
                case "tertiary", "tertiary_link" -> 5;
                case "residential", "living_street", "unclassified" -> 4;
                case "service"                   -> 3;
                case "track"                     -> 2;
                default                          -> 3;
            };
        }
        return ctxLayer * 20 + classRank;
    }
}
