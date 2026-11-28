package com.mamiyaotaru.voxelmap.seedmapper;

import com.github.cubiomes.Cubiomes;
import com.github.cubiomes.EnchantInstance;
import com.github.cubiomes.Generator;
import com.github.cubiomes.ItemStack;
import com.github.cubiomes.LootTableContext;
import com.github.cubiomes.Piece;
import com.github.cubiomes.Pos;
import com.github.cubiomes.StructureConfig;
import com.github.cubiomes.StructureSaltConfig;
import com.github.cubiomes.StructureVariant;
import com.github.cubiomes.SurfaceNoise;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Finds chests that contain an item matching an enchantment filter by predicting loot.
 *
 * <p>Cubiomes already reverses Minecraft's loot generation: a structure's pieces carry the exact
 * loot seed of every chest in them, and re-rolling a table with that seed reproduces the chest
 * contents. This service walks the structure positions around the player, predicts the loot of
 * every chest in range once, and tests the generated stacks against the filter, so looking for a
 * whole set of gear costs a single pass instead of one pass per item.</p>
 *
 * <p>Measured on a desktop CPU: a 4096 block End scan (49 end cities, 170 chests) takes about 75 ms,
 * 16384 blocks (759 end cities, 3007 chests) about 1.1 s, and an 8192 block Overworld scan across
 * eleven structure types (2144 structures, 1980 chests) about 0.4 s. Most of that is the structure
 * position, biome and terrain checks, which is why the same pass can test any number of items.</p>
 *
 * <p>This class deliberately avoids Minecraft types so a scan can be timed outside the game.</p>
 */
public final class SeedMapperGearScanService {
    /**
     * Hard budget so a mistyped radius cannot enumerate an unbounded number of structure regions.
     * At roughly 5 microseconds per region this is about 20 seconds of work in the worst case.
     */
    private static final long MAX_REGIONS = 4_000_000L;
    /**
     * Only the best few candidates of a query are worth keeping, and a query like {@code *} over a
     * huge radius can match millions of stacks. The total match count stays exact either way.
     */
    private static final int MAX_STORED_CANDIDATES = 5_000;
    private static final int MIN_RADIUS = 256;

    private SeedMapperGearScanService() {
    }

    /**
     * The levels of an enchantment a requirement accepts.
     *
     * <p>Levels start at one, and an enchantment that is not on the stack is reported as level 0,
     * so the minimum is never below one: that keeps {@code without <enchantment> *} from matching
     * every stack that simply lacks the enchantment.</p>
     */
    public record LevelRange(int min, int max) {
        public static final LevelRange ANY = new LevelRange(1, Integer.MAX_VALUE);

        public boolean matches(int level) {
            return level >= Math.max(1, this.min) && level <= this.max;
        }

        public static LevelRange parse(String token) {
            String text = token == null ? "" : token.trim().toLowerCase(Locale.ROOT);
            if (text.equals("*")) {
                return ANY;
            }
            int rangeStart = text.indexOf("..");
            if (rangeStart >= 0) {
                String low = text.substring(0, rangeStart);
                String high = text.substring(rangeStart + 2);
                int min = low.isBlank() ? 1 : parseLevel(low);
                int max = high.isBlank() ? Integer.MAX_VALUE : parseLevel(high);
                return new LevelRange(Math.min(min, max), Math.max(min, max));
            }
            int level = parseLevel(text);
            return new LevelRange(level, level);
        }

        private static int parseLevel(String text) {
            Integer level = parseNumericLevel(text);
            if (level == null) {
                throw new IllegalArgumentException("'" + text.trim() + "' is not an enchantment level");
            }
            return level;
        }

        public static Integer parseNumericLevel(String text) {
            if (text == null || text.isBlank()) {
                return null;
            }
            try {
                int value = Integer.parseInt(text.trim());
                return value > 0 ? value : null;
            } catch (NumberFormatException ignored) {
            }
            return switch (text.trim().toLowerCase(Locale.ROOT)) {
                case "i" -> 1;
                case "ii" -> 2;
                case "iii" -> 3;
                case "iv" -> 4;
                case "v" -> 5;
                case "vi" -> 6;
                case "vii" -> 7;
                case "viii" -> 8;
                case "ix" -> 9;
                case "x" -> 10;
                default -> null;
            };
        }
    }

    /** A single {@code with} or {@code without} clause. */
    public record EnchantRequirement(String enchantment, LevelRange level) {
        public EnchantRequirement {
            enchantment = normalizePath(enchantment);
        }

        public static EnchantRequirement parse(String enchantment, String levelToken) {
            return new EnchantRequirement(enchantment, LevelRange.parse(levelToken));
        }
    }

    /**
     * An enchantment filter over generated items, mirroring clientcommands' {@code /cenchant}
     * predicate: {@code with}/{@code without} clauses plus an optional {@code exactly}.
     */
    public record Query(String item, List<EnchantRequirement> required, List<EnchantRequirement> forbidden,
                        boolean exact, int minimumRequired, boolean rankByCoverage) {
        public Query {
            item = normalizePath(item);
            required = List.copyOf(required);
            forbidden = List.copyOf(forbidden);
        }

        /** Every {@code with} clause must be present, no {@code without} clause may be. */
        public static Query exactMatch(String item, List<EnchantRequirement> required,
                                       List<EnchantRequirement> forbidden, boolean exact) {
            return new Query(item, required, forbidden, exact, required.size(), false);
        }

        /** Any item of this kind; the enchantments only rank the finds, they are not required. */
        public static Query bestOf(String item, List<EnchantRequirement> ideal, List<EnchantRequirement> forbidden) {
            return new Query(item, ideal, forbidden, false, 0, true);
        }

        public boolean matchesItem(String itemId) {
            String path = normalizePath(itemId);
            if (this.item.equals("*") || this.item.equals("any")) {
                return true;
            }
            return path.equals(this.item) || path.endsWith("_" + this.item);
        }

        public boolean matches(GearItem stack) {
            if (!matchesItem(stack.itemId())) {
                return false;
            }
            int matched = 0;
            for (EnchantRequirement requirement : this.required) {
                if (requirement.level().matches(stack.levelOf(requirement.enchantment()))) {
                    matched++;
                }
            }
            if (matched < this.minimumRequired) {
                return false;
            }
            if (this.exact && stack.enchantments().size() != this.required.size()) {
                return false;
            }
            for (EnchantRequirement requirement : this.forbidden) {
                if (requirement.level().matches(stack.levelOf(requirement.enchantment()))) {
                    return false;
                }
            }
            return true;
        }

        /** Ranks how close a stack is to the filter: coverage of the clauses first, then levels. */
        public int score(GearItem stack) {
            int matched = 0;
            int levels = 0;
            for (EnchantRequirement requirement : this.required) {
                int level = stack.levelOf(requirement.enchantment());
                if (requirement.level().matches(level)) {
                    matched++;
                    levels += level;
                }
            }
            return matched * 1000 + levels;
        }
    }

    /** One piece of a gear set, the enchantments worth the most on it, and any it must not have. */
    public record GearSlot(String item, String label, List<EnchantRequirement> ideal,
                           List<EnchantRequirement> forbidden) {
        public GearSlot {
            ideal = List.copyOf(ideal);
            forbidden = List.copyOf(forbidden);
        }
    }

    /**
     * A max set never wants curses on it. Both spellings are listed because newer versions of the
     * game, and therefore cubiomes, report {@code curse_of_binding}/{@code curse_of_vanishing} while
     * older players and commands write {@code binding_curse}/{@code vanishing_curse}.
     */
    public static final List<EnchantRequirement> CURSES = List.of(
            EnchantRequirement.parse("binding_curse", "*"),
            EnchantRequirement.parse("vanishing_curse", "*"),
            EnchantRequirement.parse("curse_of_binding", "*"),
            EnchantRequirement.parse("curse_of_vanishing", "*"));

    /**
     * The pieces a max diamond set is made of, and the enchantments that matter most on each. End
     * cities hand out randomly enchanted diamond gear, so ranking by how many of these a piece has
     * finds the best piece of every kind in one pass.
     */
    /**
     * The pieces of a max diamond set, listing only enchantments these structures actually roll.
     *
     * <p>Sampled end city loot never puts thorns above II on a chestplate, and never puts swift
     * sneak or soul speed on anything (those come from ancient cities and bastions), so asking for
     * them would leave a slot permanently short of its maximum. No scanned loot table rolls a
     * diamond axe either, so there is no axe slot: the sword and spear cover melee.</p>
     */
    private static final List<GearSlot> MAX_SET_SLOTS = List.of(
            slot("diamond_helmet", "helmet",
                    "protection 4, unbreaking 3, mending *, respiration 3, aqua_affinity *"),
            slot("diamond_chestplate", "chestplate",
                    "protection 4, unbreaking 3, mending *"),
            slot("diamond_leggings", "leggings",
                    "protection 4, unbreaking 3, mending *"),
            slot("diamond_boots", "boots",
                    "protection 4, unbreaking 3, mending *, feather_falling 4, depth_strider 3"),
            // A maxed sword is usually wanted without fire aspect (it cooks drops) and without
            // knockback (it pushes mobs out of reach), so those are excluded, not merely unranked.
            slot("diamond_sword", "sword",
                    "sharpness 5, unbreaking 3, mending *, looting 3, sweeping_edge 3",
                    "fire_aspect *, knockback *"),
            slot("diamond_spear", "spear",
                    "sharpness 5, unbreaking 3, mending *, looting 3, lunge 3"),
            slot("diamond_pickaxe", "pickaxe (fortune)",
                    "efficiency 5, unbreaking 3, mending *, fortune 3"),
            slot("diamond_pickaxe", "pickaxe (silk touch)",
                    "efficiency 5, unbreaking 3, mending *, silk_touch *"),
            slot("diamond_shovel", "shovel",
                    "efficiency 5, unbreaking 3, mending *, fortune 3"));

    public static List<GearSlot> maxSetSlots() {
        return MAX_SET_SLOTS;
    }

    /** One ranked query per max-set slot, with curses (and each slot's own exclusions) excluded. */
    public static List<Query> maxSetQueries() {
        List<Query> queries = new ArrayList<>(MAX_SET_SLOTS.size());
        for (GearSlot slot : MAX_SET_SLOTS) {
            List<EnchantRequirement> forbidden = new ArrayList<>(CURSES);
            forbidden.addAll(slot.forbidden());
            queries.add(Query.bestOf(slot.item(), slot.ideal(), forbidden));
        }
        return List.copyOf(queries);
    }

    private static GearSlot slot(String item, String label, String ideal) {
        return slot(item, label, ideal, "");
    }

    private static GearSlot slot(String item, String label, String ideal, String forbidden) {
        return new GearSlot(item, label, parseRequirements(ideal), parseRequirements(forbidden));
    }

    private static List<EnchantRequirement> parseRequirements(String text) {
        List<EnchantRequirement> requirements = new ArrayList<>();
        for (String clause : text.split(",")) {
            String[] parts = clause.trim().split("\\s+");
            if (parts.length >= 2) {
                requirements.add(EnchantRequirement.parse(parts[0], parts[1]));
            }
        }
        return List.copyOf(requirements);
    }

    /** One predicted item stack with the enchantments that were rolled onto it. */
    public record GearItem(String itemId, int count, List<String> enchantments, List<Integer> levels) {
        public GearItem {
            enchantments = List.copyOf(enchantments);
            levels = List.copyOf(levels);
        }

        public int levelOf(String enchantment) {
            int level = 0;
            for (int i = 0; i < this.enchantments.size(); i++) {
                if (this.enchantments.get(i).equals(enchantment)) {
                    level = Math.max(level, i < this.levels.size() ? this.levels.get(i) : 0);
                }
            }
            return level;
        }
    }

    /** One matching stack and where it is. */
    public record Candidate(String structure, int structureX, int structureZ, String piece, int chestIndex,
                            int chestX, int chestZ, int distance, int score, GearItem item) {
    }

    /**
     * What to look for: every query is tested against the same loot pass.
     *
     * <p>{@code minRadius} makes the pass a ring: only structure regions whose centre lies in
     * {@code [minRadius, radius)} are scanned, and every structure in them is kept. A ring-expanding
     * search runs one pass per ring with {@code minRadius} set to the previous radius, so every
     * region is scanned exactly once and the match counts stay exact. A negative {@code minRadius}
     * means a single pass over everything within {@code radius}.</p>
     */
    public record ScanRequest(long seed, int mcVersion, int dimension, int generatorFlags,
                              int centerX, int centerZ, int radius, int minRadius,
                              List<Integer> structureIds, List<Query> queries, int limitPerQuery) {
        public ScanRequest {
            structureIds = List.copyOf(structureIds);
            queries = List.copyOf(queries);
            limitPerQuery = Math.max(1, limitPerQuery);
        }
    }

    /**
     * @param matches       per query: the best {@code limitPerQuery} candidates, nearest first unless
     *                      the query ranks by coverage
     * @param matchCounts   per query: how many stacks matched in total, before trimming
     * @param radius        the radius actually scanned, which may be smaller than requested
     * @param cancelled     true when the progress listener stopped the scan
     * @param skippedStructureIds structure types with no native salt config; their chests were
     *                      never visited, so a miss is not evidence of absence there
     */
    public record ScanResult(List<List<Candidate>> matches, int[] matchCounts, int structures, int chests,
                             int radius, long elapsedMs, boolean cancelled, List<Integer> skippedStructureIds) {
        public ScanResult {
            skippedStructureIds = List.copyOf(skippedStructureIds);
        }
    }

    /** Reports progress and may cancel; returning {@code false} stops the scan. */
    @FunctionalInterface
    public interface Progress {
        boolean update(int handledRegions, int totalRegions);
    }

    /**
     * Runs one loot pass over every structure of the requested kinds within the radius.
     *
     * <p>The caller resolves the seed, version, dimension and the structure ids that exist there.</p>
     */
    public static ScanResult scan(ScanRequest request, Map<Integer, Integer> salts, Progress progress) {
        long startedAt = System.nanoTime();
        SeedMapperNative.ensureLoaded();

        if (request.structureIds().isEmpty() || request.queries().isEmpty() || request.radius() <= 0) {
            return emptyResult(request, startedAt);
        }

        synchronized (SeedMapperNative.cubiomesLock()) {
            return SeedMapperNative.withStructureSalts(salts,
                    () -> scanLocked(request, progress, startedAt));
        }
    }

    private static ScanResult emptyResult(ScanRequest request, long startedAt) {
        List<List<Candidate>> matches = new ArrayList<>(request.queries().size());
        for (int i = 0; i < request.queries().size(); i++) {
            matches.add(List.of());
        }
        return new ScanResult(List.copyOf(matches), new int[request.queries().size()], 0, 0,
                Math.max(0, request.radius()), (System.nanoTime() - startedAt) / 1_000_000L, false, List.of());
    }

    private static ScanResult scanLocked(ScanRequest request, Progress progress, long startedAt) {
        int mcVersion = request.mcVersion();
        List<Query> queries = request.queries();
        // Negative means a single pass; zero or more means one ring of an expanding search.
        boolean ringMode = request.minRadius() >= 0;
        int minRadius = ringMode ? Math.max(0, Math.min(request.minRadius(), request.radius())) : 0;
        long minRadiusSquared = (long) minRadius * minRadius;

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment generator = Generator.allocate(arena);
            Cubiomes.setupGenerator(generator, mcVersion, request.generatorFlags());
            Cubiomes.applySeed(generator, request.dimension(), request.seed());

            MemorySegment surfaceNoise = SurfaceNoise.allocate(arena);
            Cubiomes.initSurfaceNoise(surfaceNoise, request.dimension(), request.seed());

            MemorySegment structureConfig = StructureConfig.allocate(arena);
            MemorySegment structurePos = Pos.allocate(arena);
            MemorySegment structureVariant = StructureVariant.allocate(arena);
            MemorySegment saltConfig = StructureSaltConfig.allocate(arena);
            int maxPieces = Math.max(Cubiomes.END_CITY_PIECES_MAX(), 1024);
            MemorySegment pieces = Piece.allocateArray(maxPieces, arena);
            int maxChests = Math.max(1, (int) Piece.chestPoses$dimensions()[0]);

            List<StructurePlan> plans = new ArrayList<>();
            for (int structureId : request.structureIds()) {
                if (Cubiomes.getStructureConfig(structureId, mcVersion, structureConfig) == 0) {
                    continue;
                }
                int regionSize = StructureConfig.regionSize(structureConfig) << 4;
                if (regionSize > 0) {
                    plans.add(new StructurePlan(structureId, regionSize));
                }
            }

            // A huge radius would enumerate more regions than the scan can finish, so the radius is
            // reduced until it fits the budget and the reduced radius is reported back.
            int radius = Math.max(MIN_RADIUS, request.radius());
            // A long here matters: 46341^2 already overflows an int, and a large radius would then
            // silently reject every structure.
            long radiusSquared = (long) radius * radius;
            long totalRegions = countRegions(plans, radius, minRadius);
            while (totalRegions > MAX_REGIONS && radius > Math.max(MIN_RADIUS, minRadius + MIN_RADIUS)) {
                radius = Math.max(minRadius + MIN_RADIUS, radius * 3 / 4);
                radiusSquared = (long) radius * radius;
                totalRegions = countRegions(plans, radius, minRadius);
            }

            MemorySegment contextPtrPtr = arena.allocate(Cubiomes.C_POINTER);
            // Some structure types have no loot salt in this cubiomes build (trail ruins, ancient
            // cities and trial chambers at 26.3, for example). Remember them so the type is skipped
            // instead of retried per structure -- that would log one native error for every
            // structure found -- and so a report can name what it could not read. Insertion order
            // is the request order, because the structure plans are scanned in that order.
            Set<Integer> skippedStructureTypes = new LinkedHashSet<>();
            Map<Integer, String> itemNames = new HashMap<>();
            Map<Integer, String> enchantmentNames = new HashMap<>();
            LootCache lootCache = new LootCache(arena);

            List<PriorityQueue<Candidate>> matches = new ArrayList<>(queries.size());
            List<Comparator<Candidate>> orders = new ArrayList<>(queries.size());
            int[] matchCounts = new int[queries.size()];
            for (int i = 0; i < queries.size(); i++) {
                Comparator<Candidate> order = candidateOrder(queries.get(i));
                orders.add(order);
                // The queue keeps its worst candidate at the head, so polling evicts the worst.
                matches.add(new PriorityQueue<>(MAX_STORED_CANDIDATES, order.reversed()));
            }

            int regionsHandled = 0;
            int lastReported = 0;
            long progressStep = Math.max(1L, totalRegions / 40L);
            int reportedTotal = (int) Math.min(Integer.MAX_VALUE, totalRegions);
            int structures = 0;
            int chests = 0;
            boolean cancelled = false;

            scan:
            for (StructurePlan plan : plans) {
                int span = (int) Math.ceil((double) radius / plan.regionSize()) + 1;
                int centerRegionX = Math.floorDiv(request.centerX(), plan.regionSize());
                int centerRegionZ = Math.floorDiv(request.centerZ(), plan.regionSize());

                for (int regionX = centerRegionX - span; regionX <= centerRegionX + span; regionX++) {
                    for (int regionZ = centerRegionZ - span; regionZ <= centerRegionZ + span; regionZ++) {
                        regionsHandled++;
                        if (progress != null && regionsHandled - lastReported >= progressStep) {
                            lastReported = regionsHandled;
                            if (!progress.update(regionsHandled, Math.max(regionsHandled, reportedTotal))) {
                                cancelled = true;
                                break scan;
                            }
                        }

                        if (ringMode) {
                            // The region that holds a structure is a box, so rings are split by the
                            // region centre and every region belongs to exactly one of them. No
                            // region is rescanned and no match is counted twice when the search
                            // expands, and nothing in a scanned region is skipped by distance.
                            int regionCenterX = regionX * plan.regionSize() + plan.regionSize() / 2;
                            int regionCenterZ = regionZ * plan.regionSize() + plan.regionSize() / 2;
                            long regionDx = (long) regionCenterX - request.centerX();
                            long regionDz = (long) regionCenterZ - request.centerZ();
                            long regionDistanceSquared = regionDx * regionDx + regionDz * regionDz;
                            if (regionDistanceSquared < minRadiusSquared || regionDistanceSquared >= radiusSquared) {
                                continue;
                            }
                        }

                        if (Cubiomes.getStructurePos(plan.structureId(), mcVersion, request.seed(),
                                regionX, regionZ, structurePos) == 0) {
                            continue;
                        }
                        int structureX = Pos.x(structurePos);
                        int structureZ = Pos.z(structurePos);
                        long dx = (long) structureX - request.centerX();
                        long dz = (long) structureZ - request.centerZ();
                        if (!ringMode && dx * dx + dz * dz > radiusSquared) {
                            continue;
                        }
                        if (Cubiomes.isViableStructurePos(plan.structureId(), generator, structureX, structureZ, 0) == 0) {
                            continue;
                        }
                        if (Cubiomes.isViableStructureTerrain(plan.structureId(), generator, structureX, structureZ) == 0) {
                            continue;
                        }
                        if (plan.structureId() == Cubiomes.End_City()
                                && Cubiomes.isViableEndCityTerrain(generator, surfaceNoise, structureX, structureZ) == 0) {
                            continue;
                        }

                        if (skippedStructureTypes.contains(plan.structureId())) {
                            continue;
                        }
                        int biome = Cubiomes.getBiomeAt(generator, 4,
                                Math.floorDiv(structureX, 4), 320 >> 2, Math.floorDiv(structureZ, 4));
                        if (Cubiomes.getVariant(structureVariant, plan.structureId(), mcVersion, request.seed(),
                                structureX, structureZ, biome) != 0) {
                            int variantBiome = StructureVariant.biome(structureVariant);
                            if (variantBiome != -1) {
                                biome = variantBiome;
                            }
                        }
                        if (Cubiomes.getStructureSaltConfig(plan.structureId(), mcVersion, biome, saltConfig) == 0) {
                            skippedStructureTypes.add(plan.structureId());
                            continue;
                        }

                        structures++;
                        String structureName = structureName(plan.structureId());

                        int pieceCount = Cubiomes.getStructurePieces(pieces, maxPieces, plan.structureId(), saltConfig,
                                structureVariant, mcVersion, request.seed(), structureX, structureZ);
                        if (pieceCount <= 0) {
                            continue;
                        }

                        for (int pieceIndex = 0; pieceIndex < pieceCount; pieceIndex++) {
                            MemorySegment piece = Piece.asSlice(pieces, pieceIndex);
                            int chestCount = Math.min(maxChests, Math.max(0, Piece.chestCount(piece)));
                            if (chestCount <= 0) {
                                continue;
                            }
                            String pieceName = pieceName(piece);
                            MemorySegment chestPoses = Piece.chestPoses(piece);
                            MemorySegment lootTables = Piece.lootTables(piece);
                            MemorySegment lootSeeds = Piece.lootSeeds(piece);

                            for (int chestIndex = 0; chestIndex < chestCount; chestIndex++) {
                                MemorySegment lootTablePtr = lootTables.getAtIndex(Cubiomes.C_POINTER, chestIndex)
                                        .reinterpret(Long.MAX_VALUE);
                                if (lootTablePtr == null || lootTablePtr.address() == 0L) {
                                    continue;
                                }
                                String lootTableName = lootTablePtr.getString(0);
                                if (!SeedMapperLootService.isTableSupported(mcVersion, lootTableName)) {
                                    continue;
                                }
                                MemorySegment lootContext = lootCache.contextFor(contextPtrPtr, lootTablePtr,
                                        lootTableName, mcVersion);
                                if (lootContext == null) {
                                    continue;
                                }

                                long lootSeed = lootSeeds.getAtIndex(Cubiomes.C_LONG_LONG, chestIndex);
                                Cubiomes.set_loot_seed(lootContext, lootSeed);
                                Cubiomes.generate_loot(lootContext);
                                chests++;

                                MemorySegment chestPos = Pos.asSlice(chestPoses, chestIndex);
                                int chestX = Pos.x(chestPos);
                                int chestZ = Pos.z(chestPos);
                                int distance = (int) Math.round(Math.hypot(dx, dz));

                                int itemCount = LootTableContext.generated_item_count(lootContext);
                                for (int itemIndex = 0; itemIndex < itemCount; itemIndex++) {
                                    MemorySegment stack = ItemStack.asSlice(LootTableContext.generated_items(lootContext), itemIndex);
                                    String itemId = itemId(lootContext, stack, mcVersion, itemNames);

                                    int interestedQueries = 0;
                                    for (int queryIndex = 0; queryIndex < queries.size(); queryIndex++) {
                                        if (queries.get(queryIndex).matchesItem(itemId)) {
                                            interestedQueries |= 1 << queryIndex;
                                        }
                                    }
                                    if (interestedQueries == 0) {
                                        continue;
                                    }

                                    GearItem gearItem = gearItem(stack, itemId, enchantmentNames);
                                    for (int queryIndex = 0; queryIndex < queries.size(); queryIndex++) {
                                        if ((interestedQueries & (1 << queryIndex)) == 0) {
                                            continue;
                                        }
                                        Query query = queries.get(queryIndex);
                                        if (!query.matches(gearItem)) {
                                            continue;
                                        }
                                        matchCounts[queryIndex]++;
                                        PriorityQueue<Candidate> bucket = matches.get(queryIndex);
                                        bucket.add(new Candidate(structureName, structureX, structureZ,
                                                pieceName, chestIndex, chestX, chestZ, distance, query.score(gearItem), gearItem));
                                        if (bucket.size() > MAX_STORED_CANDIDATES) {
                                            bucket.poll();
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            List<List<Candidate>> trimmed = new ArrayList<>(queries.size());
            for (int queryIndex = 0; queryIndex < queries.size(); queryIndex++) {
                List<Candidate> candidates = new ArrayList<>(matches.get(queryIndex));
                candidates.sort(orders.get(queryIndex));
                trimmed.add(List.copyOf(candidates.subList(0, Math.min(request.limitPerQuery(), candidates.size()))));
            }

            return new ScanResult(List.copyOf(trimmed), matchCounts, structures, chests, radius,
                    (System.nanoTime() - startedAt) / 1_000_000L, cancelled, List.copyOf(skippedStructureTypes));
        }
    }

    /** Formats a level range the way the commands write it: {@code *}, {@code 3}, {@code 3..5}, {@code 2..*}. */
    public static String describeLevel(LevelRange range) {
        if (range.max() == Integer.MAX_VALUE) {
            return range.min() <= 1 ? "*" : range.min() + "..*";
        }
        return range.min() == range.max() ? Integer.toString(range.min()) : range.min() + ".." + range.max();
    }

    /** Formats one clause for a report, e.g. {@code thorns 3}, or {@code mending} when any level counts. */
    public static String describeRequirement(EnchantRequirement requirement) {
        String level = describeLevel(requirement.level());
        return level.equals("*") ? requirement.enchantment() : requirement.enchantment() + " " + level;
    }

    /**
     * The clauses of {@code query} that {@code item} does not satisfy, in the order the query lists
     * them, and empty when the item has every listed enchantment.
     */
    public static List<String> missingEnchantments(Query query, GearItem item) {
        List<String> missing = new ArrayList<>();
        for (EnchantRequirement requirement : query.required()) {
            if (!requirement.level().matches(item.levelOf(requirement.enchantment()))) {
                missing.add(describeRequirement(requirement));
            }
        }
        return List.copyOf(missing);
    }

    /**
     * Combines the per-ring results of an expanding search into one result.
     *
     * <p>The counts add up because the rings do not overlap; the candidate lists are merged and
     * re-ranked with the same order a single pass would have used.</p>
     */
    public static ScanResult merge(List<ScanResult> steps, List<Query> queries, int limitPerQuery,
                                   boolean cancelled) {
        int queryCount = queries.size();
        List<List<Candidate>> merged = new ArrayList<>(queryCount);
        int[] matchCounts = new int[queryCount];
        int structures = 0;
        int chests = 0;
        long elapsedMs = 0L;
        int radius = 0;
        Set<Integer> skippedStructureIds = new LinkedHashSet<>();
        for (ScanResult step : steps) {
            structures += step.structures();
            chests += step.chests();
            skippedStructureIds.addAll(step.skippedStructureIds());
            elapsedMs += step.elapsedMs();
            radius = Math.max(radius, step.radius());
            for (int i = 0; i < queryCount; i++) {
                if (i < step.matchCounts().length) {
                    matchCounts[i] += step.matchCounts()[i];
                }
            }
        }
        for (int i = 0; i < queryCount; i++) {
            List<Candidate> candidates = new ArrayList<>();
            for (ScanResult step : steps) {
                if (i < step.matches().size()) {
                    candidates.addAll(step.matches().get(i));
                }
            }
            candidates.sort(candidateOrder(queries.get(i)));
            merged.add(List.copyOf(candidates.subList(0, Math.min(Math.max(1, limitPerQuery), candidates.size()))));
        }
        return new ScanResult(List.copyOf(merged), matchCounts, structures, chests, radius, elapsedMs, cancelled,
                List.copyOf(skippedStructureIds));
    }

    /**
     * The display names of structure types, without duplicates, so a report can name them: e.g.
     * {@code [ancient city, trial chambers]}.
     */
    public static List<String> structureNameList(List<Integer> structureIds) {
        List<String> names = new ArrayList<>(structureIds.size());
        for (int structureId : structureIds) {
            String name;
            try {
                MemorySegment pointer = Cubiomes.struct2str(structureId);
                name = pointer == null || pointer.address() == 0L
                        ? "structure"
                        : pointer.getString(0).replace('_', ' ');
            } catch (RuntimeException | LinkageError ignored) {
                name = "structure";
            }
            if (!names.contains(name)) {
                names.add(name);
            }
        }
        return List.copyOf(names);
    }

    /** The display names of structure types joined for a sentence, e.g. {@code ancient city, trail ruins}. */
    public static String structureNames(List<Integer> structureIds) {
        return String.join(", ", structureNameList(structureIds));
    }

    /**
     * True when every query has a candidate covering at least {@code minimumCoverage} of its
     * {@code with} clauses (or all of them, if it has fewer).
     *
     * <p>This is the stop condition of an expanding search. An exact query already only matches
     * stacks with every clause, so there it means "found"; a set query only ranks pieces, so
     * "found" has to mean a piece with enough of the listed enchantments rather than any diamond
     * piece of that kind.</p>
     */
    public static boolean allQueriesCovered(ScanResult result, List<Query> queries, int minimumCoverage) {
        if (result.matches().size() < queries.size()) {
            return false;
        }
        for (int i = 0; i < queries.size(); i++) {
            int required = Math.min(Math.max(1, minimumCoverage), queries.get(i).required().size());
            boolean covered = false;
            for (Candidate candidate : result.matches().get(i)) {
                if (candidate.score() / 1000 >= required) {
                    covered = true;
                    break;
                }
            }
            if (!covered) {
                return false;
            }
        }
        return true;
    }

    /** Nearest first, unless the query ranks finds by how well they cover its ideal enchantments. */
    private static Comparator<Candidate> candidateOrder(Query query) {
        return query.rankByCoverage()
                ? Comparator.comparingInt(Candidate::score).reversed().thenComparingInt(Candidate::distance)
                : Comparator.comparingInt(Candidate::distance)
                        .thenComparing(Comparator.comparingInt(Candidate::score).reversed());
    }

    private static long countRegions(List<StructurePlan> plans, int radius, int minRadius) {
        long total = 0;
        for (StructurePlan plan : plans) {
            long span = (long) Math.ceil((double) radius / plan.regionSize()) + 1L;
            long side = 2L * span + 1L;
            long all = side * side;
            if (minRadius > 0) {
                // Only the annulus between the previous ring and this one is scanned.
                long innerSpan = (long) Math.ceil((double) minRadius / plan.regionSize());
                long innerSide = 2L * innerSpan + 1L;
                all = Math.max(0L, all - innerSide * innerSide);
            }
            total += all;
            if (total > MAX_REGIONS) {
                return MAX_REGIONS + 1L;
            }
        }
        return total;
    }

    private record StructurePlan(int structureId, int regionSize) {
    }

    /**
     * Cubiomes keeps one loot table context per table name, so re-initialising it for every chest
     * is wasted work. Reuse the context until a chest with a different table shows up.
     */
    private static final class LootCache {
        private final Arena arena;
        private String tableName = "";
        private MemorySegment context = MemorySegment.NULL;

        private LootCache(Arena arena) {
            this.arena = arena;
        }

        private MemorySegment contextFor(MemorySegment contextPtrPtr, MemorySegment lootTablePtr,
                                         String name, int mcVersion) {
            if (name.equals(this.tableName) && this.context.address() != 0L) {
                return this.context;
            }
            MemorySegment context = SeedMapperLootService.initLootTableContext(contextPtrPtr, lootTablePtr,
                    this.arena, name, mcVersion);
            if (context == null) {
                return null;
            }
            this.tableName = name;
            this.context = context;
            return context;
        }
    }

    private static String pieceName(MemorySegment piece) {
        MemorySegment name = Piece.name(piece);
        return name == null || name.address() == 0L ? "piece" : name.getString(0);
    }

    private static String structureName(int structureId) {
        MemorySegment name = Cubiomes.struct2str(structureId);
        return name == null || name.address() == 0L ? "structure" : name.getString(0);
    }

    private static String itemId(MemorySegment lootContext, MemorySegment stack, int mcVersion,
                                 Map<Integer, String> itemNames) {
        int globalId = Cubiomes.get_global_item_id(lootContext, ItemStack.item(stack));
        String cached = itemNames.get(globalId);
        if (cached != null) {
            return cached;
        }
        MemorySegment name = Cubiomes.global_id2item_name(globalId, mcVersion);
        String resolved = name == null || name.address() == 0L ? "" : normalizePath(name.getString(0));
        itemNames.put(globalId, resolved);
        return resolved;
    }

    private static GearItem gearItem(MemorySegment stack, String itemId, Map<Integer, String> enchantmentNames) {
        int count = Math.max(1, ItemStack.count(stack));
        int enchantmentCount = ItemStack.enchantment_count(stack);
        if (enchantmentCount <= 0) {
            return new GearItem(itemId, count, List.of(), List.of());
        }
        MemorySegment enchantments = ItemStack.enchantments(stack);
        List<String> names = new ArrayList<>(enchantmentCount);
        List<Integer> levels = new ArrayList<>(enchantmentCount);
        for (int i = 0; i < enchantmentCount; i++) {
            MemorySegment instance = EnchantInstance.asSlice(enchantments, i);
            int enchantment = EnchantInstance.enchantment(instance);
            String name = enchantmentNames.get(enchantment);
            if (name == null) {
                MemorySegment pointer = Cubiomes.get_enchantment_name(enchantment);
                name = pointer == null || pointer.address() == 0L
                        ? "unknown_" + enchantment
                        : normalizePath(pointer.getString(0));
                enchantmentNames.put(enchantment, name);
            }
            names.add(name);
            levels.add(EnchantInstance.level(instance));
        }
        return new GearItem(itemId, count, names, levels);
    }

    /** Drops the {@code minecraft:} namespace so names can be written the way players type them. */
    public static String normalizePath(String name) {
        String normalized = name == null ? "" : name.trim().toLowerCase(Locale.ROOT).replace(' ', '_');
        return normalized.startsWith("minecraft:") ? normalized.substring("minecraft:".length()) : normalized;
    }
}
