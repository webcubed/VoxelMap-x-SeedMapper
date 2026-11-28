package com.mamiyaotaru.voxelmap.seedmapper;

import com.github.cubiomes.Cubiomes;
import com.mamiyaotaru.voxelmap.seedmapper.SeedMapperGearScanService.Candidate;
import com.mamiyaotaru.voxelmap.seedmapper.SeedMapperGearScanService.EnchantRequirement;
import com.mamiyaotaru.voxelmap.seedmapper.SeedMapperGearScanService.GearItem;
import com.mamiyaotaru.voxelmap.seedmapper.SeedMapperGearScanService.Query;
import com.mamiyaotaru.voxelmap.seedmapper.SeedMapperGearScanService.ScanRequest;
import com.mamiyaotaru.voxelmap.seedmapper.SeedMapperGearScanService.ScanResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Pins the parts of the gear scan that are easy to break silently: the ring split, the radius
 * arithmetic above the int limit, curse filtering and the expanding-search stop rule.
 */
class SeedMapperGearScanServiceTest {
    private static final int MC_VERSION = Cubiomes.MC_26_3();
    private static final long SEED = 0L;
    private static final List<Integer> END_CITY = List.of(Cubiomes.End_City());
    private static Boolean nativeAvailable;

    /**
     * The scan needs the bundled cubiomes library. Skips instead of failing on a platform where it
     * cannot be loaded, so the other tests still describe the contract there.
     */
    private static boolean nativeAvailable() {
        if (nativeAvailable == null) {
            try {
                SeedMapperNative.ensureLoaded();
                nativeAvailable = true;
            } catch (Throwable ignored) {
                nativeAvailable = false;
            }
        }
        return nativeAvailable;
    }

    private static ScanResult scan(int radius, int minRadius, List<Query> queries) {
        ScanRequest request = new ScanRequest(SEED, MC_VERSION, Cubiomes.DIM_END(), 0, 0, 0,
                radius, minRadius, END_CITY, queries, 40);
        return SeedMapperGearScanService.scan(request, Map.of(), (handled, total) -> true);
    }

    @Test
    void reportsStructureTypesTheNativeSideCannotRead() {
        assumeTrue(nativeAvailable(), "cubiomes native library is unavailable");
        ScanRequest request = new ScanRequest(SEED, MC_VERSION, Cubiomes.DIM_OVERWORLD(), 0, 0, 0,
                2048, -1, List.of(Cubiomes.Ancient_City(), Cubiomes.End_City()),
                List.of(queryFor("diamond_sword")), 5);
        ScanResult result = SeedMapperGearScanService.scan(request, Map.of(), null);

        // The native side has no salt config for ancient cities, so they are named rather than
        // silently dropped from a scan that claims to cover them.
        assertEquals(List.of(Cubiomes.Ancient_City()), result.skippedStructureIds());
        assertEquals(0, result.structures());
        assertEquals("ancient city", SeedMapperGearScanService.structureNames(result.skippedStructureIds()));
    }

    @Test
    void ringPartitionSeesExactlyTheSameChestsAsOnePass() {
        assumeTrue(nativeAvailable(), "cubiomes native library is unavailable");
        List<Query> queries = SeedMapperGearScanService.maxSetQueries();

        // Ring index zero covers [0, radius), so one ring over 4096 is the same area as the two
        // rings an expanding search would run.
        ScanResult oneRing = scan(4096, 0, queries);
        List<ScanResult> steps = List.of(scan(2048, 0, queries), scan(4096, 2048, queries));
        ScanResult merged = SeedMapperGearScanService.merge(steps, queries, 40, false);

        assertTrue(oneRing.structures() > 0, "the fixture radius should contain end cities");
        assertEquals(oneRing.structures(), merged.structures(), "rings must not rescan a region");
        assertEquals(oneRing.chests(), merged.chests());
        assertArrayEquals(oneRing.matchCounts(), merged.matchCounts(), "rings must not double count");
    }

    @Test
    void ringBeyondTheIntRadiusLimitStillFindsStructures() {
        assumeTrue(nativeAvailable(), "cubiomes native library is unavailable");
        // 50_000^2 does not fit in an int. Computing it in int made every region look out of range
        // and the scan returned nothing at 65536 blocks.
        ScanResult result = scan(50_000, 49_600, SeedMapperGearScanService.maxSetQueries());

        assertEquals(50_000, result.radius());
        assertTrue(result.structures() > 0, "a 50k ring should still contain end cities");
        assertTrue(result.chests() > 0);
    }

    @Test
    void cursesAreRejectedUnderBothNamingConventions() {
        Query helmet = SeedMapperGearScanService.maxSetQueries().getFirst();

        assertTrue(helmet.matches(item("diamond_helmet", "protection", 4, "unbreaking", 3, "mending", 1)));
        assertFalse(helmet.matches(item("diamond_helmet", "protection", 4, "curse_of_binding", 1)));
        assertFalse(helmet.matches(item("diamond_helmet", "protection", 4, "curse_of_vanishing", 1)));
        assertFalse(helmet.matches(item("diamond_helmet", "protection", 4, "binding_curse", 1)));
        assertFalse(helmet.matches(item("diamond_helmet", "protection", 4, "vanishing_curse", 1)));
    }

    @Test
    void missingEnchantmentsNamesTheClausesThatAreNotMet() {
        Query boots = queryFor("diamond_boots");

        GearItem almost = item("diamond_boots", "protection", 4, "unbreaking", 3, "mending", 1, "depth_strider", 3);
        assertEquals(List.of("feather_falling 4"), SeedMapperGearScanService.missingEnchantments(boots, almost));

        GearItem lowLevel = item("diamond_boots", "protection", 4, "unbreaking", 3, "mending", 1,
                "depth_strider", 3, "feather_falling", 3);
        assertEquals(List.of("feather_falling 4"), SeedMapperGearScanService.missingEnchantments(boots, lowLevel));

        GearItem full = item("diamond_boots", "protection", 4, "unbreaking", 3, "mending", 1,
                "depth_strider", 3, "feather_falling", 4);
        assertTrue(SeedMapperGearScanService.missingEnchantments(boots, full).isEmpty());
    }

    @Test
    void maxSetOnlyListsEnchantmentsEndCitiesActuallyRoll() {
        // Sampled end city loot: chestplate thorns tops out at II, and swift sneak and soul speed
        // never appear at all, so a set that asks for them could never be completed there.
        List<String> impossible = List.of("thorns", "swift_sneak", "soul_speed");
        for (Query query : SeedMapperGearScanService.maxSetQueries()) {
            for (EnchantRequirement requirement : query.required()) {
                assertFalse(impossible.contains(requirement.enchantment()),
                        query.item() + " must not ask for " + requirement.enchantment());
            }
        }

        assertEquals(3, queryFor("diamond_chestplate").required().size());
        assertEquals(3, queryFor("diamond_leggings").required().size());
        assertEquals(5, queryFor("diamond_boots").required().size());
    }

    @Test
    void swordQueryRejectsFireAspectAndKnockback() {
        Query sword = SeedMapperGearScanService.maxSetQueries().stream()
                .filter(query -> query.item().equals("diamond_sword"))
                .findFirst()
                .orElseThrow();

        assertTrue(sword.matches(item("diamond_sword", "sharpness", 5, "looting", 3)));
        assertFalse(sword.matches(item("diamond_sword", "sharpness", 5, "fire_aspect", 2)));
        assertFalse(sword.matches(item("diamond_sword", "sharpness", 5, "knockback", 2)));
    }

    @Test
    void setStopRuleWantsThreeEnchantmentsOnEverySlot() {
        List<Query> queries = List.of(
                Query.bestOf("diamond_helmet", requirements("protection 4", "unbreaking 3", "mending *"), List.of()),
                Query.bestOf("diamond_sword", requirements("sharpness 5", "unbreaking 3", "mending *"), List.of()));

        assertFalse(SeedMapperGearScanService.allQueriesCovered(
                result(queries.size(), candidate(2, 5), candidate(3, 12)), queries, 3));
        assertTrue(SeedMapperGearScanService.allQueriesCovered(
                result(queries.size(), candidate(3, 12), candidate(3, 15)), queries, 3));
        assertFalse(SeedMapperGearScanService.allQueriesCovered(
                result(queries.size(), candidate(3, 12)), queries, 3), "a slot with no piece still blocks");
    }

    @Test
    void exactQueryStopRuleStillNeedsItsSingleClause() {
        List<Query> queries = List.of(Query.exactMatch("diamond_helmet",
                requirements("protection 4"), List.of(), false));

        assertTrue(SeedMapperGearScanService.allQueriesCovered(
                result(1, candidate(1, 0, 4)), queries, Integer.MAX_VALUE));
        assertFalse(SeedMapperGearScanService.allQueriesCovered(result(1), queries, Integer.MAX_VALUE));
    }

    private static Query queryFor(String item) {
        return SeedMapperGearScanService.maxSetQueries().stream()
                .filter(query -> query.item().equals(item))
                .findFirst()
                .orElseThrow();
    }

    private static ScanResult result(int queryCount, Candidate... candidates) {
        List<List<Candidate>> matches = new ArrayList<>(queryCount);
        int[] counts = new int[queryCount];
        for (int i = 0; i < queryCount; i++) {
            if (i < candidates.length && candidates[i] != null) {
                matches.add(List.of(candidates[i]));
                counts[i] = 1;
            } else {
                matches.add(List.of());
            }
        }
        return new ScanResult(List.copyOf(matches), counts, 0, 0, 4096, 0L, false, List.of());
    }

    /** A candidate whose score encodes {@code matched * 1000 + levels}, the way a real scan ranks. */
    private static Candidate candidate(int matched, int levels) {
        return candidate(matched, levels, 100 * matched);
    }

    private static Candidate candidate(int matched, int levels, int distance) {
        return new Candidate("end_city", 0, 0, "piece", 0, 0, 0, distance,
                matched * 1000 + levels, new GearItem("diamond_helmet", 1, List.of(), List.of()));
    }

    private static List<EnchantRequirement> requirements(String... clauses) {
        List<EnchantRequirement> requirements = new ArrayList<>(clauses.length);
        for (String clause : clauses) {
            String[] parts = clause.split("\\s+");
            requirements.add(EnchantRequirement.parse(parts[0], parts[1]));
        }
        return List.copyOf(requirements);
    }

    private static GearItem item(String itemId, Object... enchantments) {
        List<String> names = new ArrayList<>();
        List<Integer> levels = new ArrayList<>();
        for (int i = 0; i + 1 < enchantments.length; i += 2) {
            names.add((String) enchantments[i]);
            levels.add((Integer) enchantments[i + 1]);
        }
        return new GearItem(itemId, 1, names, levels);
    }
}
