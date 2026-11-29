package com.botfury;

import com.google.gson.Gson;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.ChestBlock;
import net.minecraft.block.FallingBlock;
import net.minecraft.block.FenceGateBlock;
import net.minecraft.block.SlabBlock;
import net.minecraft.block.TrapdoorBlock;
import net.minecraft.block.enums.ChestType;
import net.minecraft.client.MinecraftClient;
import net.minecraft.nbt.*;
import net.minecraft.registry.Registries;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.BlockView;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.*;
import java.util.function.Predicate;
import java.util.zip.GZIPInputStream;

/** Compiles a structure into leased excavation, placement and verification jobs. */
final class StructureProject {
    private static final Gson JSON = new Gson();
    private static final int CELL_LIMIT = 32_768;
    private static final int INDIVIDUAL_INSPECTION_LIMIT = 128;
    private static final Identifier AIR = Identifier.of("minecraft", "air");

    record Plan(List<ProjectQueue.Work> jobs, Map<Identifier, Integer> materials, ProjectGather.Area area) {}
    record AccessRepair(ProjectQueue.Work placement, List<ProjectQueue.Work> before, List<ProjectQueue.Work> cleanup,
                        int stone) {}
    private record Cell(BlockPos pos, BlockState desired, BlockState observed) {}
    private record BuildPose(BlockPos stand, Direction face, BlockPos support, boolean exposedBeforeBuild,
                             BuildAccess access) {
        BuildPose(BlockPos stand, Direction face, BlockPos support, boolean exposedBeforeBuild) {
            this(stand, face, support, exposedBeforeBuild, null);
        }
    }
    private record BuildAccess(Set<String> needs, Set<String> locks) {}
    private record AccessStep(BlockPos pos, AccessStep previous, int distance) {}
    private record TemporarySupport(BuildPose pillar, BlockPos stand) {}
    private record ScaffoldStep(BlockPos block, ProjectQueue.Work placement, BlockPos removalStand) {}
    private record Scaffold(List<ProjectQueue.Work> jobs, List<ScaffoldStep> blocks,
                            Map<BlockPos, BlockState> layout, Map<BlockPos, String> placed) {
        String lastPlacement() { return blocks.get(blocks.size() - 1).placement.id(); }
    }
    private static final BlockState SCAFFOLD = Blocks.COBBLESTONE.getDefaultState();

    private StructureProject() {}

    static int submit(MinecraftClient client, String file, BlockPos origin, boolean supplied) {
        return submitProject(client, file, origin, supplied) == null ? 0 : 1;
    }

    static String submitProject(MinecraftClient client, String file, BlockPos origin, boolean supplied) {
        return submitProject(client, file, origin, supplied, Map.of());
    }

    static String submitProject(MinecraftClient client, String file, BlockPos origin, boolean supplied,
                                Map<Block, BlockState> replacements) {
        var here = LocalFormation.here();
        int port = BotFuryMod.controlPort();
        if (here == null || client.world == null || port < 1024 || Boolean.getBoolean("botfury.managedHttp")) {
            ClientActions.message(client, "Join the build site on the controller first");
            return null;
        }
        try {
            Plan plan = plan(client, file, origin, replacements);
            String id = file.substring(0, Math.min(file.lastIndexOf('.'), 48)) + "-" + UUID.randomUUID().toString().substring(0, 8);
            var supply = supplied && !plan.materials().isEmpty() ? StructureSupply.compile(client, plan) : null;
            ProjectBroker.submitStructure(id, here, plan, supply);
            int jobCount = supply == null ? plan.jobs().size() : supply.jobs().size();
            int workers = BotTracker.sendSelected("project:worker " + port + " " + id);
            ClientActions.message(client, "Queued " + id + " (" + jobCount + " jobs, " + workers + " bots requested)");
            if (!plan.materials().isEmpty()) ClientActions.message(client, "Building materials: " + plan.materials());
            return id;
        } catch (IOException | RuntimeException error) {
            ClientActions.message(client, "Could not queue structure: " + error.getMessage());
            return null;
        }
    }

    static boolean supportedFilename(String file) {
        return file.matches("[A-Za-z0-9_-]{1,64}\\.(nbt|schem|schematic)");
    }

    static Map<BlockPos, BlockState> readBlueprint(String file, BlockPos origin) throws IOException {
        if (!supportedFilename(file)) {
            throw new IllegalArgumentException("Use a structure filename ending in .nbt, .schem, or .schematic");
        }
        var folder = FabricLoader.getInstance().getConfigDir().resolve("botfury-structures");
        Files.createDirectories(folder);
        var root = folder.toRealPath();
        var path = root.resolve(file).toRealPath();
        if (!root.equals(path.getParent()) || !Files.isRegularFile(path) || Files.size(path) > 256 * 1024) {
            throw new IllegalArgumentException("Use a structure in the BotFury structures folder under 256 KiB");
        }
        NbtCompound structure;
        try (var input = new DataInputStream(new GZIPInputStream(Files.newInputStream(path)))) {
            structure = NbtIo.read(input, new NbtTagSizeTracker(2 * 1024 * 1024));
        }
        if (file.endsWith(".schem")) return schematicCells(structure, origin);
        if (file.endsWith(".schematic")) structure = LegacySchematic.convert(structure, CELL_LIMIT);
        return cells(structure, origin);
    }

    static boolean canSubstitute(BlockState state, net.minecraft.world.BlockView world, BlockPos pos) {
        return !state.isAir() && !state.hasBlockEntity() && state.getProperties().isEmpty()
                && state.getFluidState().isEmpty() && !(state.getBlock() instanceof FallingBlock) && state.isFullCube(world, pos);
    }

    static Map<BlockPos, BlockState> substitute(Map<BlockPos, BlockState> blueprint, Map<Block, BlockState> replacements) {
        if (replacements.isEmpty()) return blueprint;
        var materialized = new HashMap<>(blueprint);
        materialized.replaceAll((pos, block) -> replacements.getOrDefault(block.getBlock(), block));
        return materialized;
    }

    private static Plan plan(MinecraftClient client, String file, BlockPos origin,
                             Map<Block, BlockState> replacements) throws IOException {
        var desired = substitute(readBlueprint(file, origin), replacements);
        var cells = new ArrayList<Cell>();
        for (var entry : desired.entrySet()) {
            var pos = entry.getKey();
            if (!loaded(client, pos)) throw new IllegalArgumentException("Load the entire build site first");
            var state = client.world.getBlockState(pos);
            if (!sameState(entry.getValue(), state) && BuildProtection.blocked(pos)) {
                throw new IllegalArgumentException("Schematic overlaps an exclusion zone at " + pos.toShortString());
            }
            var partner = ProjectPlacement.chestPartner(pos, entry.getValue());
            boolean reusable = partner != null && state.equals(ProjectPlacement.singleChest(entry.getValue()));
            boolean sameWater = ProjectWater.water(entry.getValue()) && ProjectWater.water(state)
                    && (!ProjectWater.source(state) || ProjectWater.source(entry.getValue()));
            if (!sameState(entry.getValue(), state) && !sameWater && !reusable && !state.isAir()
                    && (state.hasBlockEntity() || !state.getFluidState().isEmpty() || state.getHardness(client.world, pos) < 0)) {
                throw new IllegalArgumentException("Protected block or fluid at " + pos.toShortString());
            }
            cells.add(new Cell(pos, entry.getValue(), state));
        }
        cells.sort(Comparator.comparingInt((Cell cell) -> cell.pos.getY())
                .thenComparingInt(cell -> cell.pos.getX()).thenComparingInt(cell -> cell.pos.getZ()));
        return compile(client, cells, desired);
    }

    private static Map<BlockPos, BlockState> cells(NbtCompound structure, BlockPos origin) {
        NbtList size = structure.getList("size", NbtElement.INT_TYPE);
        NbtList palette = structure.getList("palette", NbtElement.COMPOUND_TYPE);
        NbtList blocks = structure.getList("blocks", NbtElement.COMPOUND_TYPE);
        if (size.size() != 3 || palette.isEmpty() || blocks.isEmpty() || blocks.size() > CELL_LIMIT
                || !structure.getList("entities", NbtElement.COMPOUND_TYPE).isEmpty()) {
            throw new IllegalArgumentException("Expected a single-palette structure with at most " + CELL_LIMIT + " blocks and no entities");
        }
        Map<BlockPos, BlockState> result = new HashMap<>();
        for (int i = 0; i < blocks.size(); i++) {
            var block = blocks.getCompound(i);
            var position = block.getList("pos", NbtElement.INT_TYPE);
            int index = block.getInt("state");
            if (!block.contains("state", NbtElement.INT_TYPE)
                    || index < 0 || index >= palette.size() || position.size() != 3) {
                throw new IllegalArgumentException("Invalid structure block or block entity");
            }
            for (int axis = 0; axis < 3; axis++) {
                if (position.getInt(axis) < 0 || position.getInt(axis) >= size.getInt(axis)) {
                    throw new IllegalArgumentException("Structure block lies outside its size");
                }
            }
            var state = palette.getCompound(index);
            var properties = new HashMap<String, String>();
            var tag = state.getCompound("Properties");
            for (String key : tag.getKeys()) {
                if (!tag.contains(key, NbtElement.STRING_TYPE)) throw new IllegalArgumentException("Invalid block property " + key);
                properties.put(key, tag.getString(key));
            }
            String name = state.getString("Name");
            if (block.contains("nbt") && (!SpongeSchematic.survivalContainer(name)
                    || !name.equals(block.getCompound("nbt").getString("id")))) {
                throw new IllegalArgumentException("Unsupported structure block entity " + name);
            }
            var blockState = supportedBlock(name, properties);
            var pos = absolute(origin, position.getInt(0), position.getInt(1), position.getInt(2));
            if (result.put(pos, blockState) != null) throw new IllegalArgumentException("Duplicate structure position");
        }
        return result;
    }

    private static Map<BlockPos, BlockState> schematicCells(NbtCompound schematic, BlockPos origin) {
        var result = new HashMap<BlockPos, BlockState>();
        SpongeSchematic.blocks(schematic, CELL_LIMIT).forEach((pos, text) -> {
            var properties = new HashMap<String, String>();
            int open = text.indexOf('[');
            String name = open < 0 ? text : text.substring(0, open);
            if (open >= 0) {
                if (!text.endsWith("]")) throw new IllegalArgumentException("Invalid schematic block state " + text);
                for (String pair : text.substring(open + 1, text.length() - 1).split(",", -1)) {
                    var parts = pair.split("=", -1);
                    if (parts.length != 2 || properties.put(parts[0], parts[1]) != null) {
                        throw new IllegalArgumentException("Invalid schematic block state " + text);
                    }
                }
            }
            result.put(absolute(origin, pos.getX(), pos.getY(), pos.getZ()), supportedBlock(name, properties));
        });
        return result;
    }

    private static BlockState supportedBlock(String name, Map<String, String> properties) {
        var state = ProjectBlock.state(Identifier.tryParse(name), properties);
        if (state.isAir()) return Registries.BLOCK.get(AIR).getDefaultState();
        if (!ProjectWater.water(state) && !ProjectPlacement.supported(state)) {
            throw new IllegalArgumentException("Unsupported structure block " + state);
        }
        return state;
    }

    private static boolean sameState(BlockState wanted, BlockState actual) {
        return wanted.isAir() ? actual.isAir() : wanted.equals(actual);
    }

    private static BlockPos absolute(BlockPos origin, int x, int y, int z) {
        return new ProjectBlock.Position(Math.addExact(origin.getX(), x), Math.addExact(origin.getY(), y),
                Math.addExact(origin.getZ(), z)).checked();
    }

    private static Plan compile(MinecraftClient client, List<Cell> cells, Map<BlockPos, BlockState> desired) {
        var jobs = new ArrayList<ProjectQueue.Work>();
        var changes = new ArrayList<String>();
        var placed = new HashMap<BlockPos, String>();
        var ready = new HashMap<BlockPos, BlockState>();
        var obstructing = new LinkedHashMap<Integer, Cell>();
        var removed = new HashSet<BlockPos>();
        var materials = new TreeMap<Identifier, Integer>();
        var pending = new LinkedHashMap<Integer, Cell>();
        var waterSources = new LinkedHashMap<Integer, Cell>();
        boolean hasWater = cells.stream().anyMatch(cell -> ProjectWater.water(cell.desired));
        if (hasWater && cells.stream().noneMatch(cell -> ProjectWater.source(cell.desired))) {
            throw new IllegalArgumentException("Flowing water requires a source in the structure");
        }
        var cleanup = new ArrayList<ProjectQueue.Work>();
        var layout = new HashMap<>(desired);
        var deferredWater = dryWaterCells(cells);
        for (var pos : deferredWater) layout.put(pos, Blocks.AIR.getDefaultState());
        var origin = cells.get(0).pos;
        var area = new ProjectGather.Area(origin, origin);
        for (int i = 0; i < cells.size(); i++) {
            var cell = cells.get(i);
            area = StructureSupply.include(StructureSupply.include(area, cell.pos), cell.pos.down());
            var partner = ProjectPlacement.chestPartner(cell.pos, cell.desired);
            if (partner != null) {
                var other = desired.get(partner);
                if (other == null || !cell.pos.equals(ProjectPlacement.chestPartner(partner, other))
                        || other.get(ChestBlock.FACING) != cell.desired.get(ChestBlock.FACING)) {
                    throw new IllegalArgumentException("Missing matching double chest half at " + partner.toShortString());
                }
                var single = ProjectPlacement.singleChest(cell.desired);
                if (cell.observed.equals(single) && client.world.getBlockState(partner).equals(single)) {
                    throw new IllegalArgumentException("Two existing single chests cannot be joined in place at " + cell.pos.toShortString());
                }
            }
            if (sameState(cell.desired, cell.observed)
                    || partner != null && cell.observed.equals(ProjectPlacement.singleChest(cell.desired))) {
                ready.put(cell.pos, cell.observed);
                continue;
            }
            if (!cell.observed.isAir() && !ProjectWater.water(cell.observed)) {
                obstructing.put(i, cell);
                removed.add(cell.pos);
            }
            if (cell.desired.isAir()) continue;
            if (ProjectWater.water(cell.desired)) {
                if (ProjectWater.source(cell.desired)) waterSources.put(i, cell);
                continue;
            }
            if (!ProjectPlacement.placeable(cell.desired, client.world, cell.pos)) {
                throw new IllegalArgumentException("Unsupported placement geometry: " + cell.desired);
            }
            pending.put(i, cell);
        }
        var inspectionChunks = new LinkedHashMap<Long, List<Cell>>();
        if (hasWater || cells.size() > INDIVIDUAL_INSPECTION_LIMIT) {
            for (Cell cell : cells) inspectionChunks.computeIfAbsent(ChunkPos.toLong(cell.pos),
                    ignored -> new ArrayList<>()).add(cell);
        }
        int verificationJobs = inspectionChunks.isEmpty() ? cells.size() : inspectionChunks.values().stream()
                .mapToInt(chunk -> (chunk.size() + ProjectInspection.MAX_CELLS - 1) / ProjectInspection.MAX_CELLS).sum();
        boolean groupedMutations = !inspectionChunks.isEmpty() && (!obstructing.isEmpty() || !pending.isEmpty() || !waterSources.isEmpty());
        if (groupedMutations) verificationJobs++;
        int wetJobs = waterSources.size() + (waterSources.isEmpty() ? 0 : 1);
        requireJobBudget(obstructing.size() + pending.size() + verificationJobs + wetJobs);
        var cleared = new HashMap<BlockPos, BlockState>();
        var scaffolds = new ArrayList<Scaffold>();
        var excavationScaffolds = new ArrayList<Scaffold>();
        List<String> excavationFrontier = List.of();
        while (!obstructing.isEmpty()) {
            var wave = new ArrayList<String>();
            var clearedThisWave = new ArrayList<BlockPos>();
            for (boolean allowTemporaryFooting : new boolean[]{false, true}) {
                // A fallback wave contains one cut, so its footing cannot be removed concurrently.
                if (!wave.isEmpty()) break;
                for (var iterator = obstructing.entrySet().iterator(); iterator.hasNext(); ) {
                    var entry = iterator.next();
                    var cell = entry.getValue();
                    var stand = findExcavationStand(client, cell.pos, pos ->
                            (allowTemporaryFooting || !removed.contains(pos.down()) || cleared.get(pos.down()) == SCAFFOLD)
                                    && safeStand(client, pos, cleared)
                                    && canRemoveBlock(client, pos, cell.pos, cleared));
                    if (stand == null) continue;
                    String id = "clear-" + entry.getKey();
                    jobs.add(work(id, ProjectQueue.Kind.EXCAVATE, cell.pos, cell.observed, stand, Direction.UP, excavationFrontier));
                    wave.add(id);
                    clearedThisWave.add(cell.pos);
                    area = StructureSupply.union(area, new ProjectBlock(cell.pos, stand, AIR));
                    iterator.remove();
                    if (allowTemporaryFooting) break;
                }
            }
            if (wave.isEmpty()) {
                var blocked = obstructing.values().iterator().next();
                // A casing or canopy can block the first cell while another exposes access to it.
                var candidates = obstructing.values().stream().sorted(Comparator.comparing(cell ->
                        cell.observed.getCollisionShape(client.world, cell.pos).isEmpty())).toList();
                Scaffold access = null;
                for (var candidate : candidates) {
                    access = excavationScaffold(client, candidate.pos, cleared, ready, placed, deferredWater,
                            excavationFrontier, excavationScaffolds.size());
                    if (access != null) break;
                }
                if (access == null) {
                    throw new IllegalArgumentException("No reachable excavation face for "
                            + Registries.BLOCK.getId(blocked.observed.getBlock()) + " at " + blocked.pos.toShortString());
                }
                excavationScaffolds.add(access);
                jobs.addAll(access.jobs);
                cleared.putAll(access.layout);
                ready.putAll(access.layout);
                placed.putAll(access.placed);
                excavationFrontier = List.of(access.lastPlacement());
                changes.add(access.lastPlacement());
                materials.merge(Registries.ITEM.getId(Blocks.COBBLESTONE.asItem()), access.blocks.size(), Integer::sum);
                area = includeScaffoldArea(area, access);
                requireJobBudget(jobs.size() + obstructing.size() + pending.size() + verificationJobs + wetJobs);
                continue;
            }
            for (var pos : clearedThisWave) cleared.put(pos, Blocks.AIR.getDefaultState());
            changes.addAll(wave);
            excavationFrontier = List.copyOf(wave);
        }

        if (!excavationScaffolds.isEmpty()) {
            String gate = "before-excavation-access-cleanup";
            jobs.add(new ProjectQueue.Work(gate, ProjectQueue.Kind.SETTLEMENT_BARRIER, "",
                    List.copyOf(changes), Set.of()));
            String previous = gate;
            for (int i = excavationScaffolds.size() - 1; i >= 0; i--) {
                var access = excavationScaffolds.get(i);
                var steps = new ArrayList<>(access.blocks);
                for (int j = steps.size() - 1; j >= 0; j--) {
                    var step = steps.get(j);
                    var stand = findExcavationStand(client, step.block,
                            feet -> safeStand(client, feet, cleared)
                                    && canRemoveBlock(client, feet, step.block, cleared));
                    if (stand == null) throw new IllegalArgumentException("No reachable excavation scaffold cleanup face at "
                            + step.block.toShortString());
                    steps.set(j, new ScaffoldStep(step.block, step.placement, stand));
                    area = StructureSupply.union(area, new ProjectBlock(step.block, stand, AIR));
                    cleared.put(step.block, Blocks.AIR.getDefaultState());
                    ready.remove(step.block);
                    placed.remove(step.block);
                }
                previous = appendScaffoldCleanup(jobs, new Scaffold(access.jobs, steps, access.layout, access.placed),
                        gate, previous);
            }
            changes.add(previous);
            // Cleanup may proceed after a failed cut; permanent placement requires every cut to succeed.
            String complete = "after-excavation";
            jobs.add(new ProjectQueue.Work(complete, ProjectQueue.Kind.BARRIER, "", List.copyOf(changes), Set.of()));
            excavationFrontier = List.of(complete);
        }

        String lastExposedPlacement = null;
        int scaffoldFrontier = 0;
        boolean allowTemporarySupport = false;
        boolean allowJumpPlacement = false;
        long entryClosures = pending.values().stream().filter(StructureProject::closesEntry).count();
        String entryBarrier = null;
        while (!pending.isEmpty()) {
            // Leave usable entrances open until the workers finish the rest of the dry structure.
            if (entryBarrier == null && pending.size() == entryClosures) {
                entryBarrier = "before-sealing-entries";
                jobs.add(new ProjectQueue.Work(entryBarrier, ProjectQueue.Kind.BARRIER, "", List.copyOf(changes), Set.of()));
            }
            int before = pending.size();
            for (var iterator = pending.entrySet().iterator(); iterator.hasNext(); ) {
                var entry = iterator.next();
                var cell = entry.getValue();
                if (entryBarrier == null && closesEntry(cell)) continue;
                var placementState = placementState(cell, ready);
                if (placementState == null) continue;
                var pose = buildPose(client, cell, layout, ready, cleared, placed, !scaffolds.isEmpty());
                if (pose == null && allowJumpPlacement) {
                    var current = new HashMap<>(cleared);
                    current.putAll(ready);
                    pose = jumpBuildPose(client, cell, placementState, cleared, current, placed, !scaffolds.isEmpty());
                    if (pose != null) allowJumpPlacement = false;
                }
                var temporary = pose == null && allowTemporarySupport
                        ? temporarySupport(client, new Cell(cell.pos, placementState, cell.observed), layout, cleared) : null;
                if (temporary != null && deferredWater.contains(temporary.pillar.support)) temporary = null;
                if (temporary != null) pose = temporary.pillar;
                if (pose == null) continue;
                var approachNeeds = new ArrayList<>(excavationFrontier);
                if (entryBarrier != null) approachNeeds.add(entryBarrier);
                // Each exposed placement already depends on the previous one.
                if (lastExposedPlacement != null) approachNeeds.add(lastExposedPlacement);
                if (!scaffolds.isEmpty()) approachNeeds.add(scaffolds.get(scaffolds.size() - 1).lastPlacement());
                var needs = new LinkedHashSet<>(approachNeeds);
                if (placed.containsKey(pose.support)) needs.add(placed.get(pose.support));
                String id = "place-" + entry.getKey();
                if (temporary != null) {
                    var support = pose.support;
                    var state = Blocks.COBBLESTONE.getDefaultState();
                    layout.put(support, state);
                    String check = "check-support-" + entry.getKey();
                    String place = "place-support-" + entry.getKey();
                    String remove = "remove-support-" + entry.getKey();
                    jobs.add(work(check, ProjectQueue.Kind.VERIFY, support, Blocks.AIR.getDefaultState(),
                            temporary.stand, Direction.UP, approachNeeds));
                    jobs.add(work(place, ProjectQueue.Kind.BUILD, support, state, temporary.stand, Direction.UP, List.of(check)));
                    var removal = work(remove, ProjectQueue.Kind.EXCAVATE, support, state, temporary.stand,
                            Direction.UP, List.of(place));
                    cleanup.add(new ProjectQueue.Work(removal.id(), removal.kind(), removal.payload(), removal.needs(),
                            removal.locks(), null, new ProjectQueue.Cleanup(ProjectBlock.key(support), id)));
                    needs.add(place);
                    materials.merge(Registries.ITEM.getId(state.getBlock().asItem()), 1, Integer::sum);
                    area = StructureSupply.union(area, new ProjectBlock(support.down(), temporary.stand, AIR));
                    allowTemporarySupport = false;
                }
                placed.put(cell.pos, id);
                ready.put(cell.pos, placementState);
                var partner = ProjectPlacement.chestPartner(cell.pos, cell.desired);
                if (partner != null && placementState.equals(cell.desired)) {
                    ready.put(partner, desired.get(partner));
                    placed.put(partner, id);
                }
                changes.add(id);
                if (pose.access != null) needs.addAll(pose.access.needs);
                var placement = work(id, ProjectQueue.Kind.BUILD, cell.pos, placementState, pose.stand, pose.face, List.copyOf(needs));
                if (pose.access != null || partner != null) {
                    var locks = new LinkedHashSet<>(placement.locks());
                    if (pose.access != null) locks.addAll(pose.access.locks);
                    if (partner != null) locks.add(ProjectBlock.key(partner));
                    placement = new ProjectQueue.Work(id, placement.kind(), placement.payload(), placement.needs(), locks);
                }
                jobs.add(placement);
                if (pose.exposedBeforeBuild) lastExposedPlacement = id;
                materials.merge(Registries.ITEM.getId(cell.desired.getBlock().asItem()), 1, Integer::sum);
                area = StructureSupply.union(area, new ProjectBlock(pose.support, pose.stand, AIR));
                iterator.remove();
            }
            if (pending.size() == before) {
                if (!allowTemporarySupport) {
                    allowTemporarySupport = true;
                    continue;
                }
                if (!allowJumpPlacement) {
                    allowJumpPlacement = true;
                    continue;
                }
                // A deferred gate cannot be the reason the current placement pass stalled.
                boolean entriesReady = entryBarrier != null;
                var eligible = pending.values().stream().filter(cell -> entriesReady || !closesEntry(cell)).toList();
                var cell = eligible.get(0);
                int cleanupJobs = scaffolds.stream().mapToInt(entry -> entry.blocks.size()).sum() + cleanup.size();
                int cleanupGates = cleanup.isEmpty() ? 1 : 2;
                int room = ProjectQueue.MAX_JOBS - jobs.size() - cleanupJobs - pending.size()
                        - verificationJobs - wetJobs - cleanupGates;
                var scaffold = scaffold(client, cell, eligible, layout, cleared, ready, placed, deferredWater,
                        List.copyOf(changes.subList(scaffoldFrontier, changes.size())),
                        excavationScaffolds.size() + scaffolds.size(), room);
                if (scaffold != null) {
                    scaffolds.add(scaffold);
                    jobs.addAll(scaffold.jobs);
                    layout.putAll(scaffold.layout);
                    ready.putAll(scaffold.layout);
                    placed.putAll(scaffold.placed);
                    // The new scaffold gates earlier work, so future scaffolds can depend on this tail.
                    scaffoldFrontier = changes.size();
                    changes.add(scaffold.lastPlacement());
                    materials.merge(Registries.ITEM.getId(Blocks.COBBLESTONE.asItem()), scaffold.blocks.size(), Integer::sum);
                    area = includeScaffoldArea(area, scaffold);
                    allowTemporarySupport = false;
                    allowJumpPlacement = false;
                    continue;
                }
                throw new IllegalArgumentException("No reachable support face for " + cell.desired + " at " + cell.pos.toShortString());
            }
        }
        if (!cleanup.isEmpty()) {
            String dryCleanup = "before-support-cleanup";
            jobs.add(new ProjectQueue.Work(dryCleanup, ProjectQueue.Kind.SETTLEMENT_BARRIER, "",
                    List.copyOf(changes), Set.of()));
            for (var removal : cleanup) {
                var support = removal.cleanup();
                jobs.add(new ProjectQueue.Work(removal.id(), removal.kind(), removal.payload(), removal.needs(),
                        removal.locks(), null, new ProjectQueue.Cleanup(support.site(), dryCleanup)));
                changes.add(removal.id());
            }
        }
        if (!waterSources.isEmpty()) {
            for (var pos : deferredWater) layout.put(pos, desired.get(pos));
            String dryBarrier = "before-water";
            jobs.add(new ProjectQueue.Work(dryBarrier, ProjectQueue.Kind.BARRIER, "", List.copyOf(changes), Set.of()));
            for (var entry : waterSources.entrySet()) {
                var cell = entry.getValue();
                var pose = buildPose(client, cell, layout, ready, cleared, placed, !scaffolds.isEmpty());
                if (pose == null) throw new IllegalArgumentException("No reachable water placement face at " + cell.pos.toShortString());
                String id = "fill-source-" + entry.getKey();
                var job = work(id, ProjectQueue.Kind.BUILD, cell.pos, cell.desired, pose.stand, pose.face, List.of(dryBarrier));
                if (pose.access != null) {
                    var locks = new LinkedHashSet<>(job.locks());
                    locks.addAll(pose.access.locks);
                    job = new ProjectQueue.Work(id, job.kind(), job.payload(), job.needs(), locks);
                }
                jobs.add(job);
                changes.add(id);
                materials.merge(Registries.ITEM.getId(ProjectPlacement.material(cell.desired)), 1, Integer::sum);
                area = StructureSupply.union(area, new ProjectBlock(pose.support, pose.stand, AIR));
            }
        }
        List<String> prerequisites = List.copyOf(changes);
        if (groupedMutations) {
            jobs.add(new ProjectQueue.Work("before-inspection", ProjectQueue.Kind.BARRIER, "", prerequisites, Set.of()));
            prerequisites = List.of("before-inspection");
        }
        var verificationLayout = new HashMap<>(desired);
        var temporaryAccessCells = new HashSet<BlockPos>();
        for (var scaffold : scaffolds) {
            verificationLayout.putAll(scaffold.layout);
            temporaryAccessCells.addAll(scaffold.layout.keySet());
        }
        var inspections = new ArrayList<String>();
        if (!inspectionChunks.isEmpty()) {
            for (var group : inspectionChunks.values()) {
                // Stair removal observes air in any schematic cells temporarily used for access.
                var chunk = group.stream().filter(cell -> !temporaryAccessCells.contains(cell.pos)).toList();
                if (chunk.isEmpty()) continue;
                var stand = inspectionStand(client, chunk, verificationLayout);
                if (stand == null) throw new IllegalArgumentException("No safe inspection position in or near the chunk at " + chunk.get(0).pos.toShortString());
                area = StructureSupply.include(StructureSupply.include(area, stand), stand.down());
                for (int i = 0; i < chunk.size(); i += ProjectInspection.MAX_CELLS) {
                    var checks = chunk.subList(i, Math.min(i + ProjectInspection.MAX_CELLS, chunk.size())).stream()
                            .map(cell -> ProjectInspection.Check.of(cell.pos, cell.desired)).toList();
                    String id = "inspect-" + inspections.size();
                    String payload = ProjectInspection.payload(stand, checks, hasWater);
                    var work = new ProjectQueue.Work(id, ProjectQueue.Kind.INSPECT, payload, prerequisites, Set.of());
                    jobs.add(ProjectInspection.parse(payload).reserve(work));
                    inspections.add(id);
                }
            }
        } else {
            for (int i = 0; i < cells.size(); i++) {
                var cell = cells.get(i);
                if (temporaryAccessCells.contains(cell.pos)) continue;
                var stand = verificationStand(client, cell.pos, verificationLayout);
                if (stand == null) throw new IllegalArgumentException("No safe verification position near " + cell.pos.toShortString());
                String id = "verify-" + i;
                jobs.add(work(id, ProjectQueue.Kind.VERIFY, cell.pos, cell.desired, stand, Direction.UP, prerequisites));
                inspections.add(id);
                area = StructureSupply.union(area, new ProjectBlock(cell.pos, stand, AIR));
            }
        }
        if (!scaffolds.isEmpty()) {
            var settledWork = new ArrayList<>(changes);
            settledWork.addAll(inspections);
            String scaffoldCleanup = "before-access-cleanup";
            jobs.add(new ProjectQueue.Work(scaffoldCleanup, ProjectQueue.Kind.SETTLEMENT_BARRIER, "", settledWork, Set.of()));
            String previousCleanup = scaffoldCleanup;
            for (int i = scaffolds.size() - 1; i >= 0; i--) {
                previousCleanup = appendScaffoldCleanup(jobs, scaffolds.get(i), scaffoldCleanup, previousCleanup);
            }
        }
        requireJobBudget(jobs.size());
        // The planning area includes supporting terrain and the team's approved approach stands.
        var min = area.min().withY(Math.max(client.world.getBottomY(), area.min().getY()));
        var max = area.max().withY(Math.min(client.world.getTopY() - 1, area.max().getY()));
        return new Plan(List.copyOf(jobs), Map.copyOf(materials), new ProjectGather.Area(min, max));
    }

    private static void requireJobBudget(int jobs) {
        if (jobs > ProjectQueue.MAX_JOBS) {
            throw new IllegalArgumentException("Structure needs more than " + ProjectQueue.MAX_JOBS + " jobs");
        }
    }

    private static boolean closesEntry(Cell cell) {
        return cell.desired.getBlock() instanceof FenceGateBlock && !cell.desired.get(FenceGateBlock.OPEN);
    }

    /** Reserve future water cells while allowing dry work to cross channels that have no water yet. */
    private static Set<BlockPos> dryWaterCells(List<Cell> cells) {
        var dry = new HashSet<BlockPos>();
        var wet = new ArrayDeque<BlockPos>();
        for (var cell : cells) {
            if (!ProjectWater.water(cell.desired)) continue;
            if (ProjectWater.water(cell.observed)) wet.addLast(cell.pos);
            else dry.add(cell.pos);
        }
        // A channel connected to existing water can refill as soon as an obstruction is removed.
        while (!wet.isEmpty()) {
            var pos = wet.removeFirst();
            for (var direction : Direction.values()) {
                var adjacent = pos.offset(direction);
                if (dry.remove(adjacent)) wet.addLast(adjacent);
            }
        }
        return dry;
    }

    private static ProjectGather.Area includeScaffoldArea(ProjectGather.Area area, Scaffold scaffold) {
        for (var step : scaffold.blocks) {
            var stand = ProjectBlock.parse(step.placement.payload()).stand();
            area = StructureSupply.union(area, new ProjectBlock(step.block, stand, AIR),
                    new ProjectBlock(step.block, step.removalStand, AIR));
        }
        return area;
    }

    private static Scaffold excavationScaffold(MinecraftClient client, BlockPos target,
                                               Map<BlockPos, BlockState> cleared,
                                               Map<BlockPos, BlockState> ready, Map<BlockPos, String> placed,
                                               Set<BlockPos> deferredWater, List<String> prerequisites, int index) {
        String suffix = index == 0 ? "" : index + "-";
        // Scaffold footing must cover the same elevated reach as natural footing.
        for (int depth = 2; depth <= 6; depth++) {
            var access = excavationScaffoldAt(client, target, target.down(depth), cleared, ready, placed,
                    deferredWater, prerequisites, suffix);
            if (access != null) return access;
        }
        for (int dy : new int[]{-2, -1, -3, -4, -5, -6, 0, 1}) for (int distance : new int[]{2, 3, 1}) {
            for (var side : Direction.Type.HORIZONTAL) for (int lateral : new int[]{0, 1, -1, 2, -2}) {
                var stand = target.offset(side, distance).offset(side.rotateYClockwise(), lateral).up(dy);
                var access = excavationScaffoldAt(client, target, stand, cleared, ready, placed,
                        deferredWater, prerequisites, suffix);
                if (access != null) return access;
            }
        }
        return null;
    }

    private static Scaffold excavationScaffoldAt(MinecraftClient client, BlockPos target, BlockPos stand,
                                                 Map<BlockPos, BlockState> cleared,
                                                 Map<BlockPos, BlockState> ready, Map<BlockPos, String> placed,
                                                 Set<BlockPos> deferredWater, List<String> prerequisites, String suffix) {
        if (!ProjectBlock.validActionStand(target, stand) || !loaded(client, stand.up())
                || !clearStandingSpace(client, stand, cleared)
                || !clearStandingSpace(client, stand.up(), cleared)
                || !canRemoveBlock(client, stand, target, cleared)) return null;
        for (int rise = 1; rise <= 5; rise++) {
            for (var ascent : Direction.Type.HORIZONTAL) {
                var access = planScaffold(client, stand.down(), ascent, rise, cleared, cleared, cleared,
                        ready, placed, deferredWater, prerequisites, suffix);
                if (access == null) continue;
                var physical = new HashMap<>(cleared);
                physical.putAll(access.layout);
                if (safeStand(client, stand, physical)
                        && canRemoveBlock(client, stand, target, physical)) return access;
            }
        }
        return null;
    }

    private static Scaffold scaffold(MinecraftClient client, Cell first, Collection<Cell> pending,
                                     Map<BlockPos, BlockState> layout, Map<BlockPos, BlockState> cleared,
                                     Map<BlockPos, BlockState> ready, Map<BlockPos, String> placed, Set<BlockPos> deferredWater,
                                     List<String> prerequisites, int index, int room) {
        if (room < 3) return null;
        // A staircase is useful only around the work that can be reached from its upper steps.
        var nearby = pending.stream().filter(cell -> horizontalDistance(first.pos, cell.pos) <= 36
                && cell.pos.getY() <= first.pos.getY() + 6).toList();
        BlockPos highTarget = nearby.stream().filter(cell -> horizontalDistance(first.pos, cell.pos) <= 4
                        && cell.pos.getY() <= first.pos.getY() + 4)
                .max(Comparator.comparingInt(cell -> cell.pos.getY())).orElseThrow().pos;
        String suffix = index == 0 ? "" : index + "-";
        var anchor = scaffoldAnchor(client, first, nearby, layout, cleared, ready, placed,
                deferredWater, prerequisites, suffix, room);
        if (anchor != null) return anchor;
        var current = new HashMap<>(cleared);
        current.putAll(ready);
        var stairs = new HashSet<List<BlockPos>>();
        Scaffold alternative = null;
        for (var target : new LinkedHashSet<>(List.of(first.pos, highTarget))) {
            for (int rise = 1; rise <= 5 && 3 * rise * (rise + 1) / 2 <= room; rise++) {
                for (int yOffset : new int[]{-2, -1, 0, 1, 2}) {
                    for (var side : Direction.Type.HORIZONTAL) {
                        for (var ascent : List.of(side.getOpposite(), side.rotateYClockwise(), side.rotateYCounterclockwise())) {
                            for (int gap : new int[]{1, 2, 3}) for (int lateral : new int[]{0, 1, -1}) {
                                var top = target.up(yOffset - 1).offset(side, gap)
                                        .offset(side.rotateYClockwise(), lateral);
                                var bottom = top.down(rise - 1).offset(ascent.getOpposite(), rise - 1);
                                if (!stairs.add(List.of(bottom, top))) continue;
                                var trial = planScaffold(client, top, ascent, rise, layout, cleared, current,
                                        ready, placed, deferredWater, prerequisites, suffix);
                                if (trial == null || trial.blocks.size() * 3 > room) continue;
                                var expanded = new HashMap<>(layout);
                                expanded.putAll(trial.layout);
                                var expandedReady = new HashMap<>(ready);
                                expandedReady.putAll(trial.layout);
                                var expandedPlaced = new HashMap<>(placed);
                                expandedPlaced.putAll(trial.placed);
                                if (buildPose(client, first, expanded, expandedReady, cleared, expandedPlaced, true) != null) {
                                    return trial;
                                }
                                if (alternative == null && nearby.stream().filter(cell -> cell != first).anyMatch(cell ->
                                        buildPose(client, cell, expanded, expandedReady, cleared, expandedPlaced, true) != null)) {
                                    alternative = trial;
                                }
                            }
                        }
                    }
                }
            }
        }
        return alternative;
    }

    private static Scaffold scaffoldAnchor(MinecraftClient client, Cell first, Collection<Cell> nearby,
                                           Map<BlockPos, BlockState> layout, Map<BlockPos, BlockState> cleared,
                                           Map<BlockPos, BlockState> ready, Map<BlockPos, String> placed, Set<BlockPos> deferredWater,
                                           List<String> prerequisites, String suffix, int room) {
        var current = new HashMap<>(cleared);
        current.putAll(ready);
        var triedPillars = new HashSet<BlockPos>();
        var overhead = new HashMap<BlockPos, Scaffold>();
        for (var cell : nearby) {
            if (horizontalDistance(first.pos, cell.pos) > 9 || Math.abs(cell.pos.getY() - first.pos.getY()) > 4
                    || cell.desired.getBlock() instanceof FallingBlock) continue;
            for (var face : ProjectPlacement.faces(cell.desired)) {
                var top = cell.pos.offset(face.getOpposite());
                if (deferredWater.contains(top)) continue;
                Scaffold trial;
                if (face == Direction.DOWN) {
                    // A slab or trapdoor can take its orientation from the underside of a temporary block.
                    if (!loaded(client, top) || !airAt(client, top, layout) || !airAt(client, top, current)
                            || BuildProtection.blocked(top)) continue;
                    if (!overhead.containsKey(top)) {
                        overhead.put(top, planScaffoldBlocks(client, Map.of(top, SCAFFOLD), layout, cleared,
                                ready, placed, prerequisites, suffix));
                    }
                    trial = overhead.get(top);
                } else {
                    if (!cell.desired.isFullCube(client.world, cell.pos) || !triedPillars.add(top)) continue;
                    var base = top;
                    int maxHeight = Math.min(4, room / 3);
                    while (top.getY() - base.getY() < maxHeight && loaded(client, base)
                            && airAt(client, base, layout) && airAt(client, base, current)
                            && !deferredWater.contains(base) && !BuildProtection.blocked(base)) {
                        base = base.down();
                    }
                    if (!loaded(client, base) || !current.getOrDefault(base, client.world.getBlockState(base))
                            .isFullCube(client.world, base)) continue;
                    var blocks = new LinkedHashMap<BlockPos, BlockState>();
                    for (var pos = base.up(); pos.getY() <= top.getY(); pos = pos.up()) blocks.put(pos, SCAFFOLD);
                    if (blocks.isEmpty()) continue;
                    trial = planScaffoldBlocks(client, blocks, layout, cleared, ready, placed, prerequisites, suffix);
                }
                if (trial == null) continue;
                var expanded = new HashMap<>(layout);
                expanded.putAll(trial.layout);
                var expandedReady = new HashMap<>(ready);
                expandedReady.putAll(trial.layout);
                var expandedPlaced = new HashMap<>(placed);
                expandedPlaced.putAll(trial.placed);
                if (buildPose(client, cell, expanded, expandedReady, cleared, expandedPlaced, true) != null) return trial;
            }
        }
        return null;
    }

    private static long horizontalDistance(BlockPos first, BlockPos other) {
        int dx = first.getX() - other.getX();
        int dz = first.getZ() - other.getZ();
        return (long) dx * dx + (long) dz * dz;
    }

    private static Scaffold planScaffold(MinecraftClient client, BlockPos top, Direction ascent, int rise,
                                         Map<BlockPos, BlockState> layout, Map<BlockPos, BlockState> cleared,
                                         Map<BlockPos, BlockState> current, Map<BlockPos, BlockState> ready,
                                         Map<BlockPos, String> placed, Set<BlockPos> deferredWater,
                                         List<String> prerequisites, String suffix) {
        var scaffold = new LinkedHashMap<BlockPos, BlockState>();
        int baseY = top.getY() - rise + 1;
        for (int height = 1; height <= rise; height++) {
            var step = top.down(rise - height).offset(ascent.getOpposite(), rise - height);
            if (!loaded(client, step.up(2)) || !clearStandingSpace(client, step.up(), current)
                    || !clearStandingSpace(client, step.up(2), current)
                    || !clearStandingSpace(client, step.up(), layout)
                    || !clearStandingSpace(client, step.up(2), layout)) return null;
            // Each step can reuse its own natural foundation on a slope.
            var foundation = step;
            while (foundation.getY() >= baseY - 2 && loaded(client, foundation)
                    && airAt(client, foundation, current) && airAt(client, foundation, layout)) {
                foundation = foundation.down();
            }
            if (!loaded(client, foundation) || !ProjectPlacement.flushFloor(
                    current.getOrDefault(foundation, client.world.getBlockState(foundation)), client.world, foundation)
                    || !ProjectPlacement.flushFloor(
                    layout.getOrDefault(foundation, client.world.getBlockState(foundation)), client.world, foundation)) return null;
            for (var pos = foundation.up(); pos.getY() <= step.getY(); pos = pos.up()) {
                if (!loaded(client, pos) || deferredWater.contains(pos) || BuildProtection.blocked(pos)
                        || !airAt(client, pos, layout) || !airAt(client, pos, current)) return null;
                scaffold.put(pos, SCAFFOLD);
            }
        }
        return scaffold.isEmpty() ? null : planScaffoldBlocks(client, scaffold, layout, cleared,
                ready, placed, prerequisites, suffix);
    }

    static ProjectQueue.Work repairPlacementPose(MinecraftClient client, ProjectQueue.Work work,
                                                Set<String> temporaryFooting) {
        return repairPlacementPose(client, work, temporaryFooting, null, false);
    }

    static BlockPos groundedScaffoldCleanup(MinecraftClient client, ProjectBlock block,
                                            Set<String> temporaryFooting, ProjectQueue.ResourceSite worker) {
        var start = new BlockPos(worker.x(), worker.y(), worker.z());
        var target = block.target();
        if (!start.isWithinDistance(target, 10) || !loaded(client, target)
                || !block.matches(client.world.getBlockState(target))) return null;
        return locallyReachableStands(client, start, stand -> dryCleanupFooting(client, stand)).stream()
                .filter(stand -> ProjectBlock.validStand(target, stand) && !temporaryFooting.contains(ProjectBlock.key(stand.down()))
                        && (stand.equals(start) || !stand.equals(block.stand()))
                        && canRemoveBlock(client, stand, target, Map.of()))
                .min(Comparator.comparingDouble(stand -> stand.getSquaredDistance(start))).orElse(null);
    }

    private static boolean dryCleanupFooting(MinecraftClient client, BlockPos stand) {
        var world = client.world;
        var floor = stand.down();
        return ProjectPlacement.flushFloor(world.getBlockState(floor), world, floor)
                && world.getFluidState(stand).isEmpty() && world.getFluidState(stand.up()).isEmpty()
                && world.getBlockState(stand).getCollisionShape(world, stand).isEmpty()
                && world.getBlockState(stand.up()).getCollisionShape(world, stand.up()).isEmpty();
    }

    static ProjectQueue.Work groundedPlacementPose(MinecraftClient client, ProjectQueue.Work work,
                                                  Set<String> temporaryFooting, ProjectQueue.ResourceSite worker,
                                                  boolean allowExistingPose) {
        var start = new BlockPos(worker.x(), worker.y(), worker.z());
        if (!start.isWithinDistance(ProjectBlock.parse(work.payload()).target(), 10)) return null;
        var reachable = locallyReachableStands(client, start);
        return reachable.isEmpty() ? null : repairPlacementPose(client, work, temporaryFooting, reachable, allowExistingPose);
    }

    static boolean betterPlacementFooting(MinecraftClient client, BlockPos target,
                                          ProjectQueue.ResourceSite candidate, ProjectQueue.ResourceSite previous) {
        if (previous == null) return false;
        var stand = new BlockPos(candidate.x(), candidate.y(), candidate.z());
        var oldStand = new BlockPos(previous.x(), previous.y(), previous.z());
        return stand.isWithinDistance(target, 6) && stand.getSquaredDistance(target) < oldStand.getSquaredDistance(target)
                && Math.abs(stand.getY() - target.getY()) < Math.abs(oldStand.getY() - target.getY())
                && loaded(client, stand.up()) && safeStand(client, stand, Map.of());
    }

    private static ProjectQueue.Work repairPlacementPose(MinecraftClient client, ProjectQueue.Work work,
                                                         Set<String> temporaryFooting, Set<BlockPos> reachable,
                                                         boolean allowExistingPose) {
        var original = ProjectBlock.parse(work.payload());
        var target = original.target();
        var desired = original.desired();
        if (!loaded(client, target) || !client.world.isAir(target)) return null;

        ProjectBlock best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (var face : ProjectPlacement.faces(desired)) {
            var support = target.offset(face.getOpposite());
            if (!loaded(client, support) || temporaryFooting.contains(ProjectBlock.key(support))
                    || !ProjectPlacement.support(client.world.getBlockState(support), desired, face, client.world, support)) continue;
            for (var candidate : BlockPos.iterateOutwards(target, 4, 6, 4)) {
                var stand = candidate.toImmutable();
                if (reachable != null && !reachable.contains(stand) || !ProjectBlock.validActionStand(target, stand)
                        || !allowExistingPose && stand.equals(original.stand()) && face == original.face()
                        || stand.equals(support.up()) && face.getAxis().isHorizontal()
                        || !loaded(client, stand.up()) || temporaryFooting.contains(ProjectBlock.key(stand.down()))
                        || !safeStand(client, stand, Map.of())) continue;
                var pose = new ProjectBlock(target, stand, original.block(), original.properties(), face);
                var eye = Vec3d.ofBottomCenter(stand).add(0, 1.62, 0);
                boolean jump = !clearBuildFace(client, eye, pose, Map.of());
                if (jump && (ProjectWater.source(desired) || Vec3d.ofBottomCenter(stand).squaredDistanceTo(Vec3d.ofCenter(target)) > 25
                        || !loaded(client, stand.up(2)) || target.equals(stand.up(2)) || !client.world.isAir(stand.up(2))
                        || !clearBuildFace(client, eye.add(0, 1.15, 0), pose, Map.of()))) continue;
                int approaches = 0;
                for (var direction : Direction.Type.HORIZONTAL) {
                    var adjacent = stand.offset(direction);
                    if (loaded(client, adjacent) && (safeStand(client, adjacent, Map.of())
                            || safeStand(client, adjacent.down(), Map.of()) && client.world.isAir(adjacent.up()))) approaches++;
                }
                if (approaches == 0) continue;
                double score = target.getSquaredDistance(stand) - approaches * 3 + (jump ? 8 : 0);
                if (score >= bestScore) continue;
                bestScore = score;
                best = pose;
            }
        }
        if (best == null) return null;
        var replacement = work(work.id(), work.kind(), target, desired, best.stand(), best.face(), work.needs());
        var locks = new LinkedHashSet<>(work.locks());
        locks.addAll(replacement.locks());
        return new ProjectQueue.Work(replacement.id(), replacement.kind(), replacement.payload(), replacement.needs(),
                locks, work.sameWorkerAs());
    }

    static AccessRepair repairPlacementAccess(MinecraftClient client, ProjectQueue.Work work,
                                               ProjectQueue.ResourceSite worker, Set<String> reserved,
                                               String repairId, boolean replacement) {
        var original = ProjectBlock.parse(work.payload());
        var target = original.target();
        var start = new BlockPos(worker.x(), worker.y(), worker.z());
        if (!loaded(client, target) || !client.world.isAir(target) || !start.isWithinDistance(target, 10)) return null;
        var faces = replacement ? ProjectPlacement.faces(original.desired()) : List.of(original.face());
        var grounded = replacement ? locallyReachableStands(client, start) : Set.<BlockPos>of();
        AccessRepair best = null;
        for (var face : faces) {
            var placement = new ProjectBlock(target, original.stand(), original.block(), original.properties(), face);
            var repair = repairPlacementAccess(client, work, placement, start, reserved, "repair-" + repairId, grounded, replacement);
            if (repair == null) continue;
            if (!replacement || repair.stone() == 1) return repair;
            if (best == null || repair.stone() < best.stone()) best = repair;
        }
        return best;
    }

    private static AccessRepair repairPlacementAccess(MinecraftClient client, ProjectQueue.Work work, ProjectBlock original,
                                                       BlockPos start, Set<String> reserved, String prefix,
                                                       Set<BlockPos> grounded, boolean replacement) {
        var target = original.target();
        String pickup = prefix + "-stock";
        var tops = BlockPos.iterateOutwards(target, 4, replacement ? 4 : 2, 4);
        if (replacement) {
            var sorted = new ArrayList<BlockPos>();
            for (var top : tops) sorted.add(top.toImmutable());
            sorted.sort(Comparator.comparingInt(BlockPos::getY));
            tops = sorted;
        }
        for (var top : tops) {
            var stand = top.up();
            int rise = stand.getY() - start.getY();
            if (rise < 1 || rise > 4 || stand.equals(original.stand()) || stand.equals(target)
                    || stand.up().equals(target) || top.equals(target) || target.getSquaredDistance(stand) > 16
                    || !loaded(client, stand.up()) || !client.world.isAir(stand) || !client.world.isAir(stand.up())
                    || !scaffoldPlacementVisible(client, stand, original, Map.of(), replacement)) continue;
            for (var ascent : Direction.Type.HORIZONTAL) {
                var base = top.down(rise - 1).offset(ascent.getOpposite(), rise - 1);
                if (!base.isWithinDistance(start, 6) || !safeStand(client, base, Map.of())
                        || replacement && !grounded.contains(base)) continue;
                var scaffold = planScaffold(client, top, ascent, rise, Map.of(), Map.of(), Map.of(), Map.of(),
                        Map.of(), Set.of(), List.of(pickup), prefix + "-");
                if (scaffold == null || scaffold.layout.keySet().stream().anyMatch(pos -> pos.equals(target)
                        || pos.equals(original.support()) || reserved.contains(ProjectBlock.key(pos)))
                        || !safeStand(client, stand, scaffold.layout)
                        || !scaffoldPlacementVisible(client, stand, original, scaffold.layout, replacement)) continue;
                var firstStand = ProjectBlock.parse(scaffold.jobs.get(0).payload()).stand();
                if (!firstStand.isWithinDistance(start, 7) || Math.abs(firstStand.getY() - start.getY()) > 1
                        || replacement && !grounded.contains(firstStand)) continue;
                var depends = new ArrayList<>(work.needs());
                depends.add(scaffold.lastPlacement());
                var built = work(work.id(), ProjectQueue.Kind.BUILD, target, original.desired(), stand,
                        original.face(), depends);
                built = new ProjectQueue.Work(built.id(), built.kind(), built.payload(), built.needs(), built.locks(),
                        work.sameWorkerAs());
                var before = scaffold.jobs.stream().map(step -> {
                    if (step.kind() != ProjectQueue.Kind.BUILD) return step;
                    var needs = new ArrayList<>(step.needs());
                    needs.add(pickup);
                    return new ProjectQueue.Work(step.id(), step.kind(), step.payload(), needs, step.locks(), pickup);
                }).toList();
                String settled = prefix + "-settled";
                var cleanup = new ArrayList<ProjectQueue.Work>();
                cleanup.add(new ProjectQueue.Work(settled, ProjectQueue.Kind.SETTLEMENT_BARRIER, "",
                        List.of(work.id()), Set.of()));
                appendScaffoldCleanup(cleanup, scaffold, settled, settled);
                return new AccessRepair(built, before, cleanup, scaffold.blocks.size());
            }
        }
        return null;
    }

    private static boolean scaffoldPlacementVisible(MinecraftClient client, BlockPos stand, ProjectBlock block,
                                                       Map<BlockPos, BlockState> layout, boolean tryJump) {
        var eye = Vec3d.ofBottomCenter(stand).add(0, 1.62, 0);
        if (clearBuildFace(client, eye, block, layout)) return true;
        if (!tryJump || ProjectWater.source(block.desired())
                || !airAt(client, stand.up(2), layout)) return false;
        for (double height : new double[]{.42, .76, 1, 1.15}) {
            if (clearBuildFace(client, eye.add(0, height, 0), block, layout)) return true;
        }
        return false;
    }

    private static Set<BlockPos> locallyReachableStands(MinecraftClient client, BlockPos start) {
        return locallyReachableStands(client, start, stand -> safeStand(client, stand, Map.of()));
    }

    private static Set<BlockPos> locallyReachableStands(MinecraftClient client, BlockPos start,
                                                        Predicate<BlockPos> safeFooting) {
        var seen = new HashSet<BlockPos>();
        var open = new ArrayDeque<BlockPos>();
        if (!loaded(client, start.up()) || !safeFooting.test(start)) return seen;
        seen.add(start);
        open.add(start);
        while (!open.isEmpty()) {
            var from = open.removeFirst();
            for (var direction : Direction.Type.HORIZONTAL) {
                var adjacent = from.offset(direction);
                for (int height = -1; height <= 1; height++) {
                    var next = adjacent.up(height);
                    if (!next.isWithinDistance(start, 12) || !loaded(client, next.up())
                            || !safeFooting.test(next)
                            || height > 0 && !client.world.isAir(from.up(2))
                            || height < 0 && !client.world.isAir(adjacent.up())) continue;
                    if (seen.add(next)) open.addLast(next);
                }
            }
        }
        return seen;
    }

    private static Scaffold planScaffoldBlocks(MinecraftClient client, Map<BlockPos, BlockState> scaffold,
                                               Map<BlockPos, BlockState> layout, Map<BlockPos, BlockState> cleared,
                                               Map<BlockPos, BlockState> ready, Map<BlockPos, String> placedBefore,
                                               List<String> prerequisites, String suffix) {
        var finalLayout = new HashMap<>(layout);
        finalLayout.putAll(scaffold);
        var built = new HashMap<>(ready);
        var placed = new LinkedHashMap<>(placedBefore);
        var anchors = new LinkedHashMap<BlockPos, String>();
        var jobs = new ArrayList<ProjectQueue.Work>();
        var placements = new ArrayList<ProjectQueue.Work>();
        List<String> next = prerequisites;
        for (var pos : scaffold.keySet()) {
            var pose = buildPose(client, new Cell(pos, SCAFFOLD, Blocks.AIR.getDefaultState()), finalLayout, built, cleared, placed, false);
            if (pose == null) return null;
            int index = placements.size();
            var approach = new LinkedHashSet<>(next);
            String support = placed.get(pose.support);
            if (support != null) approach.add(support);
            if (pose.access != null) approach.addAll(pose.access.needs);
            String check = "check-access-" + suffix + index;
            var verification = work(check, ProjectQueue.Kind.VERIFY, pos, Blocks.AIR.getDefaultState(), pose.stand,
                    Direction.UP, List.copyOf(approach));
            jobs.add(reserveApproach(verification, pose.access));
            String id = "place-access-" + suffix + index;
            var placement = reserveApproach(
                    work(id, ProjectQueue.Kind.BUILD, pos, SCAFFOLD, pose.stand, pose.face, List.of(check)), pose.access);
            placements.add(placement);
            jobs.add(placement);
            built.put(pos, SCAFFOLD);
            placed.put(pos, id);
            anchors.put(pos, id);
            next = List.of(id);
        }

        var reverse = new ArrayList<>(scaffold.keySet());
        Collections.reverse(reverse);
        var steps = new ArrayList<ScaffoldStep>();
        for (var pos : reverse) {
            var existing = new HashMap<>(cleared);
            existing.putAll(built);
            var simulated = new HashMap<>(layout);
            simulated.putAll(built);
            var accessSearch = new BuildAccessSearch(client, pos, cleared, existing, simulated, placed);
            Predicate<BlockPos> removalStand = feet ->
                    safeStand(client, feet, existing) && safeStand(client, feet, simulated)
                            && canRemoveBlock(client, feet, pos, existing)
                            && canRemoveBlock(client, feet, pos, simulated)
                            && (safeStand(client, feet, cleared)
                            || accessSearch.find(feet) != null);
            var placement = placements.get(placements.size() - 1 - steps.size());
            // Prefer the proven construction approach when it still has a clear removal face.
            var stand = ProjectBlock.parse(placement.payload()).stand();
            if (!removalStand.test(stand)) stand = findPlacementStand(client, pos, null, removalStand);
            if (stand == null) return null;
            built.remove(pos);
            steps.add(new ScaffoldStep(pos, placement, stand));
        }
        Collections.reverse(steps);
        return new Scaffold(jobs, steps, scaffold, anchors);
    }

    private static ProjectQueue.Work reserveApproach(ProjectQueue.Work work, BuildAccess access) {
        if (access == null) return work;
        var locks = new LinkedHashSet<>(work.locks());
        locks.addAll(access.locks);
        return new ProjectQueue.Work(work.id(), work.kind(), work.payload(), work.needs(), locks);
    }

    private static String appendScaffoldCleanup(List<ProjectQueue.Work> jobs, Scaffold scaffold,
                                                String scaffoldCleanup, String previousCleanup) {
        String settled = previousCleanup;
        for (int i = scaffold.blocks.size() - 1; i >= 0; i--) {
            var step = scaffold.blocks.get(i);
            String id = "remove-" + step.placement.id().substring("place-".length());
            var removal = work(id, ProjectQueue.Kind.EXCAVATE, step.block, SCAFFOLD,
                    step.removalStand, Direction.UP, List.of(step.placement.id()));
            jobs.add(new ProjectQueue.Work(id, removal.kind(), removal.payload(), removal.needs(), removal.locks(),
                    null, new ProjectQueue.Cleanup(ProjectBlock.key(step.block), settled,
                            settled.equals(scaffoldCleanup) ? List.of() : List.of(scaffoldCleanup))));
            settled = id;
        }
        return settled;
    }

    private static BlockState placementState(Cell cell, Map<BlockPos, BlockState> ready) {
        var partner = ProjectPlacement.chestPartner(cell.pos, cell.desired);
        if (partner == null) return cell.desired;
        var single = ProjectPlacement.singleChest(cell.desired);
        var other = ready.get(partner);
        if (single.equals(other)) return cell.desired;
        return other == null && cell.desired.get(ChestBlock.CHEST_TYPE) == ChestType.LEFT ? single : null;
    }

    private static BuildPose buildPose(MinecraftClient client, Cell cell, Map<BlockPos, BlockState> desired,
                                       Map<BlockPos, BlockState> ready, Map<BlockPos, BlockState> cleared,
                                       Map<BlockPos, String> placed, boolean avoidCorners) {
        var placement = placementState(cell, ready);
        if (placement == null) return null;
        Map<BlockPos, BlockState> current = null;
        BuildAccessSearch plannedAccess = null;
        BuildAccessSearch exposedAccess = null;
        for (Direction face : ProjectPlacement.faces(placement)) {
            var support = cell.pos.offset(face.getOpposite());
            if (!loaded(client, support)) continue;
            var state = desired.containsKey(support) ? ready.get(support) : client.world.getBlockState(support);
            if (state == null || !ProjectPlacement.support(state, placement, face, client.world, support)) continue;
            Predicate<BlockPos> visible = pos -> clearBuildFace(client, pos, cell.pos, support, face, desired, placement, avoidCorners);
            var stand = findPlacementStand(client, cell.pos, face, pos ->
                    !desired.containsKey(pos) && !desired.containsKey(pos.up()) && !desired.containsKey(pos.down())
                            && safeStand(client, pos, Map.of()) && visible.test(pos));
            if (stand == null) {
                stand = findPlacementStand(client, cell.pos, face, pos ->
                        safeStand(client, pos, cleared) && safeStand(client, pos, desired) && visible.test(pos));
            }
            if (stand != null) return new BuildPose(stand, face, support, false);
            if (current == null) {
                current = new HashMap<>(cleared);
                current.putAll(ready);
                plannedAccess = new BuildAccessSearch(client, cell.pos, cleared, current, desired, placed);
                exposedAccess = new BuildAccessSearch(client, cell.pos, cleared, current, current, placed);
            }
            var built = current;
            stand = findPlacementStand(client, cell.pos, face, pos ->
                    safeStand(client, pos, cleared) && safeStand(client, pos, built)
                            && clearBuildFace(client, pos, cell.pos, support, face, built, placement, avoidCorners));
            // Later placements wait until a face or stand that will be covered has been used.
            if (stand != null) return new BuildPose(stand, face, support, true);
            for (boolean exposed : new boolean[]{false, true}) {
                var visibleLayout = exposed ? built : desired;
                var accessSearch = exposed ? exposedAccess : plannedAccess;
                var accessRoutes = new HashMap<BlockPos, BuildAccess>();
                stand = findPlacementStand(client, cell.pos, face, pos -> {
                    if (!placed.containsKey(pos.down()) || !safeStand(client, pos, built)
                            || !safeStand(client, pos, visibleLayout)
                            || !clearBuildFace(client, pos, cell.pos, support, face, visibleLayout, placement, avoidCorners)) return false;
                    var access = accessSearch.find(pos);
                    if (access == null) return false;
                    accessRoutes.put(pos, access);
                    return true;
                });
                if (stand != null) return new BuildPose(stand, face, support, exposed, accessRoutes.get(stand));
            }
        }
        boolean supportsEdgePlacement = placement.getBlock() instanceof TrapdoorBlock || placement.getBlock() instanceof SlabBlock
                || placement.isFullCube(client.world, cell.pos) && !(placement.getBlock() instanceof FallingBlock);
        if (current == null || !supportsEdgePlacement) return null;
        for (Direction face : ProjectPlacement.faces(placement)) {
            if (!face.getAxis().isHorizontal()) continue;
            var support = cell.pos.offset(face.getOpposite());
            var stand = support.up();
            if (!loaded(client, support) || !loaded(client, stand.up()) || !loaded(client, cell.pos.up(2))
                    || !safeStand(client, stand, current)
                    || !airAt(client, cell.pos.up(), current) || !airAt(client, cell.pos.up(2), current)) continue;
            var floor = current.getOrDefault(support, client.world.getBlockState(support));
            if (!ProjectPlacement.support(floor, placement, face, client.world, support)) continue;
            // A crouched player can reach the side while their feet still overlap the supporting block.
            var eye = ProjectBlock.edgePosition(stand, face).add(0, 1.27, 0);
            var click = ProjectPlacement.facePoint(support, face, floor, placement);
            for (boolean exposed : new boolean[]{false, true}) {
                var layout = exposed ? current : desired;
                if (!safeStand(client, stand, layout)
                        || !airAt(client, cell.pos.up(), layout) || !airAt(client, cell.pos.up(2), layout)
                        || !hitsFace(client, eye, click, cell.pos, support, face, layout)) continue;
                var access = (exposed ? exposedAccess : plannedAccess).find(stand);
                if (access != null) return new BuildPose(stand, face, support, exposed, access);
            }
        }
        return null;
    }

    private static BuildPose jumpBuildPose(MinecraftClient client, Cell cell, BlockState placement,
                                          Map<BlockPos, BlockState> cleared, Map<BlockPos, BlockState> current,
                                          Map<BlockPos, String> placed, boolean avoidCorners) {
        if (ProjectWater.source(placement)) return null;
        var accessSearch = new BuildAccessSearch(client, cell.pos, cleared, current, current, placed);
        for (var face : ProjectPlacement.faces(placement)) {
            var support = cell.pos.offset(face.getOpposite());
            if (!loaded(client, support)) continue;
            var floor = current.getOrDefault(support, client.world.getBlockState(support));
            if (!ProjectPlacement.support(floor, placement, face, client.world, support)) continue;
            var routes = new HashMap<BlockPos, BuildAccess>();
            var stand = findPlacementStand(client, cell.pos, face, feet -> {
                if (!ProjectBlock.validActionStand(cell.pos, feet)
                        || Vec3d.ofBottomCenter(feet).squaredDistanceTo(Vec3d.ofCenter(cell.pos)) > 25
                        || face.getAxis().isHorizontal() && feet.equals(support.up())
                        || !loaded(client, feet.up(2)) || feet.up(2).equals(cell.pos)
                        || !safeStand(client, feet, current) || !clearStandingSpace(client, feet.up(2), current)) return false;
                var eye = Vec3d.ofBottomCenter(feet).add(0, 2.62, 0);
                if (!clearBuildFace(client, eye, cell.pos, support, face, current, placement, avoidCorners)) return false;
                var route = accessSearch.find(feet);
                if (route == null) return false;
                routes.put(feet, route);
                return true;
            });
            if (stand != null) return new BuildPose(stand, face, support, true, routes.get(stand));
        }
        return null;
    }

    private static BlockPos findPlacementStand(MinecraftClient client, BlockPos target, Direction face,
                                                Predicate<BlockPos> suitable) {
        // Minecraft measures placement reach from the eyes, which can reach upward from lower floors.
        int[] heights = {0, 1, -1, -2, -3};
        var stand = findStand(client, target, face, true, heights, suitable);
        if (stand != null) return stand;
        if (face != null && face.getAxis().isHorizontal()) {
            // The target cell is already on the exposed side of the supporting face.
            var side = face.rotateYClockwise();
            for (int dy : heights) for (int lateral : new int[]{1, -1, 2, -2, 3, -3}) {
                var beside = target.offset(side, lateral).up(dy);
                if (beside.getSquaredDistance(target) <= 16 && loaded(client, beside) && loaded(client, beside.up())
                        && loaded(client, beside.down()) && suitable.test(beside)) return beside;
            }
        }
        return findLowerActionStand(client, target, suitable);
    }

    /**
     * A single target's access search against fixed layouts. Nearby starting stands
     * repeatedly visit the same cells, especially while testing a scaffold.
     */
    private static final class BuildAccessSearch {
        private final MinecraftClient client;
        private final BlockPos target;
        private final Map<BlockPos, BlockState> cleared;
        private final Map<BlockPos, BlockState> current;
        private final Map<BlockPos, BlockState> desired;
        private final Map<BlockPos, String> placed;
        private final Map<BlockPos, Boolean> anchors = new HashMap<>();
        private final Map<BlockPos, Boolean> walkable = new HashMap<>();
        private final Map<BlockPos, Boolean> stepClearance = new HashMap<>();
        private final Map<BlockPos, BuildAccess> routes = new HashMap<>();

        BuildAccessSearch(MinecraftClient client, BlockPos target, Map<BlockPos, BlockState> cleared,
                          Map<BlockPos, BlockState> current, Map<BlockPos, BlockState> desired,
                          Map<BlockPos, String> placed) {
            this.client = client;
            this.target = target;
            this.cleared = cleared;
            this.current = current;
            this.desired = desired;
            this.placed = placed;
        }

        BuildAccess find(BlockPos stand) {
            // A failed route is also stable while these layouts are unchanged.
            if (!routes.containsKey(stand)) routes.put(stand, search(stand));
            return routes.get(stand);
        }

        private boolean walkable(BlockPos pos) {
            return !pos.equals(target) && !pos.up().equals(target)
                    && loaded(client, pos) && loaded(client, pos.up()) && loaded(client, pos.down())
                    && safeStand(client, pos, current) && (current == desired || safeStand(client, pos, desired));
        }

        private BuildAccess search(BlockPos stand) {
            var visited = new HashSet<BlockPos>();
            var candidates = new ArrayDeque<AccessStep>();
            candidates.add(new AccessStep(stand, null, 0));
            visited.add(stand);
            while (!candidates.isEmpty()) {
                var candidate = candidates.removeFirst();
                var step = candidate.pos;
                if (anchors.computeIfAbsent(step, pos -> safeStand(client, pos, cleared))) {
                    var needs = new LinkedHashSet<String>();
                    var locks = new LinkedHashSet<String>();
                    for (var node = candidate; node != null; node = node.previous) {
                        var route = node.pos;
                        var dependency = placed.get(route.down());
                        if (dependency != null) needs.add(dependency);
                        locks.add(ProjectBlock.key(route));
                        locks.add(ProjectBlock.key(route.up()));
                        locks.add(ProjectBlock.key(route.down()));
                    }
                    return new BuildAccess(needs, locks);
                }
                if (candidate.distance >= 16) continue;
                for (var direction : Direction.Type.HORIZONTAL) for (int dy : new int[]{0, -1, 1}) {
                    var next = step.offset(direction).up(dy);
                    if (visited.contains(next) || !walkable.computeIfAbsent(next, this::walkable)) continue;
                    if (dy != 0) {
                        var clearance = (dy < 0 ? next : step).up(2);
                        if (!stepClearance.computeIfAbsent(clearance, pos -> airAt(client, pos, current)
                                && (current == desired || airAt(client, pos, desired)))) continue;
                    }
                    visited.add(next);
                    candidates.addLast(new AccessStep(next, candidate, candidate.distance + 1));
                }
            }
            return null;
        }
    }

    private static BlockState layoutState(MinecraftClient client, BlockPos pos, Map<BlockPos, BlockState> layout) {
        var planned = layout.get(pos);
        return planned != null ? planned : client.world.getBlockState(pos);
    }

    private static boolean airAt(MinecraftClient client, BlockPos pos, Map<BlockPos, BlockState> layout) {
        return layoutState(client, pos, layout).isAir();
    }

    private static TemporarySupport temporarySupport(MinecraftClient client, Cell cell, Map<BlockPos, BlockState> layout,
                                                       Map<BlockPos, BlockState> cleared) {
        if (cell.desired.getBlock() instanceof FallingBlock
                || !cell.desired.isFullCube(client.world, cell.pos)) return null;
        for (var face : ProjectPlacement.faces(cell.desired)) {
            var support = cell.pos.offset(face.getOpposite());
            var floorPos = support.down();
            if (!loaded(client, support) || !loaded(client, floorPos) || BuildProtection.blocked(support)) continue;
            var planned = layout.get(support);
            if ((planned != null && !planned.isAir()) || !cleared.getOrDefault(support, client.world.getBlockState(support)).isAir()) continue;
            var floor = client.world.getBlockState(floorPos);
            if (floor.hasBlockEntity() || !floor.isFullCube(client.world, floorPos)
                    || !cleared.getOrDefault(floorPos, floor).equals(floor)
                    || !layout.getOrDefault(floorPos, floor).equals(floor)) continue;
            var simulated = new HashMap<>(layout);
            simulated.put(support, Blocks.COBBLESTONE.getDefaultState());
            var supportStand = findStand(client, support, Direction.UP, true,
                    pos -> safeStand(client, pos, cleared) && safeStand(client, pos, simulated)
                            && clearBuildFace(client, pos, support, floorPos, Direction.UP, simulated)
                            && canRemoveBlock(client, pos, support, simulated));
            if (supportStand == null) continue;
            var pillarStand = findStand(client, cell.pos, face, true,
                    pos -> safeStand(client, pos, cleared) && safeStand(client, pos, simulated)
                            && clearBuildFace(client, pos, cell.pos, support, face, simulated));
            if (pillarStand != null) return new TemporarySupport(new BuildPose(pillarStand, face, support, false), supportStand);
        }
        return null;
    }

    private static boolean clearBuildFace(MinecraftClient client, BlockPos stand, BlockPos target,
                                          BlockPos support, Direction face, Map<BlockPos, BlockState> desired) {
        return clearBuildFace(client, stand, target, support, face, desired,
                desired.getOrDefault(target, Blocks.AIR.getDefaultState()), false);
    }

    private static boolean clearBuildFace(MinecraftClient client, BlockPos stand, BlockPos target,
                                          BlockPos support, Direction face, Map<BlockPos, BlockState> desired,
                                          BlockState placement, boolean avoidCorners) {
        return clearBuildFace(client, Vec3d.ofBottomCenter(stand).add(0, 1.62, 0), target, support, face,
                desired, placement, avoidCorners);
    }

    static boolean clearBuildFace(MinecraftClient client, Vec3d eye, ProjectBlock block,
                                  Map<BlockPos, BlockState> changes) {
        var support = block.support();
        var state = changes.getOrDefault(support, client.world.getBlockState(support));
        var desired = block.desired();
        return ProjectPlacement.support(state, desired, block.face(), client.world, support)
                && clearBuildFace(client, eye, block.target(), support, block.face(), changes, desired, false);
    }

    private static boolean clearBuildFace(MinecraftClient client, Vec3d eye, BlockPos target, BlockPos support,
                                          Direction face, Map<BlockPos, BlockState> desired,
                                          BlockState placement, boolean avoidCorners) {
        var state = desired.getOrDefault(support, client.world.getBlockState(support));
        return ProjectPlacement.findSupportHit(client.world, support, face, state, placement, point -> {
            if (!hitsFace(client, eye, point, target, support, face, desired)) return null;
            if (!avoidCorners) return point;
            // A ray that only slips past the exact corner of a block is too fragile in game.
            for (double dx : new double[]{-.08, .08}) for (double dz : new double[]{-.08, .08}) {
                if (!hitsFace(client, eye.add(dx, 0, dz), point, target, support, face, desired)) return null;
            }
            return point;
        }) != null;
    }

    private static boolean hitsFace(MinecraftClient client, Vec3d eye, Vec3d point, BlockPos target,
                                    BlockPos support, Direction face, Map<BlockPos, BlockState> layout) {
        var hit = plannedRay(client, eye, point, layout, target);
        return hit != null && hit.getBlockPos().equals(support) && hit.getSide() == face;
    }

    private static boolean canRemoveBlock(MinecraftClient client, BlockPos stand, BlockPos support,
                                            Map<BlockPos, BlockState> layout) {
        var eye = Vec3d.ofBottomCenter(stand).add(0, 1.62, 0);
        var state = layout.getOrDefault(support, client.world.getBlockState(support));
        return ProjectPlacement.findExcavationHit(support, eye, state.getOutlineShape(client.world, support), point -> {
            var hit = plannedRay(client, eye, point, layout, null);
            return hit != null && hit.getBlockPos().equals(support) ? hit : null;
        }) != null;
    }

    private static BlockHitResult plannedRay(MinecraftClient client, Vec3d eye, Vec3d point,
                                            Map<BlockPos, BlockState> layout, BlockPos ignoredBlock) {
        if (eye.squaredDistanceTo(point) > 4.4 * 4.4) return null;
        return BlockView.raycast(eye, point, client.world, (world, pos) -> {
            if (pos.equals(ignoredBlock)) return null;
            var state = layout.getOrDefault(pos, world.getBlockState(pos));
            return state.getOutlineShape(world, pos).raycast(eye, point, pos);
        }, ignored -> null);
    }

    private static ProjectQueue.Work work(String id, ProjectQueue.Kind kind, BlockPos target, BlockState state,
                                          BlockPos stand, Direction face, List<String> needs) {
        var blockId = Registries.BLOCK.getId(state.getBlock());
        var properties = ProjectBlock.properties(state);
        var location = new ProjectBlock(target, stand, blockId, properties, face);
        var payload = new ProjectBlock.Payload(position(target), position(stand), blockId.toString(),
                properties.isEmpty() ? null : properties, face == Direction.UP ? null : face.getName());
        return location.reserve(new ProjectQueue.Work(id, kind, JSON.toJson(payload), needs, Set.of()));
    }

    private static ProjectBlock.Position position(BlockPos pos) {
        return new ProjectBlock.Position(pos.getX(), pos.getY(), pos.getZ());
    }

    static BlockPos chooseStand(MinecraftClient client, BlockPos target, Map<BlockPos, ?> cells) {
        return chooseStand(client, target, cells, null, ignored -> true);
    }

    static BlockPos chooseStand(MinecraftClient client, BlockPos target, Map<BlockPos, ?> cells, Direction face, Predicate<BlockPos> suitable) {
        return findStand(client, target, face, face != null, pos ->
                !cells.containsKey(pos) && !cells.containsKey(pos.up()) && !cells.containsKey(pos.down())
                        && safeStand(client, pos, Map.of()) && suitable.test(pos));
    }

    private static BlockPos inspectionStand(MinecraftClient client, List<Cell> chunk, Map<BlockPos, BlockState> desired) {
        for (Cell cell : chunk) {
            var stand = verificationStand(client, cell.pos, desired);
            if (stand != null) return stand;
        }
        // A chunk of empty space high above the ground can be inspected from its surface.
        var anchor = chunk.get(0).pos;
        for (int y = anchor.getY() - 4; y > client.world.getBottomY(); y--) {
            var stand = verificationStand(client, anchor.withY(y), desired);
            if (stand != null) return stand;
        }
        return null;
    }

    private static BlockPos verificationStand(MinecraftClient client, BlockPos target, Map<BlockPos, BlockState> desired) {
        int[] heights = {-1, -2, -3, 0, 1, 2, 3};
        var exterior = findStand(client, target, null, true, heights, pos ->
                !desired.containsKey(pos) && !desired.containsKey(pos.up()) && !desired.containsKey(pos.down())
                        && safeStand(client, pos, Map.of()));
        return exterior != null ? exterior
                : findStand(client, target, null, true, heights, pos -> safeStand(client, pos, desired));
    }

    private static BlockPos findStand(MinecraftClient client, BlockPos target, Direction face,
                                      boolean allowDiagonal, Predicate<BlockPos> suitable) {
        return findStand(client, target, face, allowDiagonal, new int[]{0, 1, -1}, suitable);
    }

    private static BlockPos findStand(MinecraftClient client, BlockPos target, Direction face,
                                      boolean allowDiagonal, int[] heights, Predicate<BlockPos> suitable) {
        for (int dy : heights) for (int distance : new int[]{2, 1, 3}) {
            for (var direction : Direction.Type.HORIZONTAL) {
                if (face != null && face.getAxis().isHorizontal() && direction != face) continue;
                for (int lateral : allowDiagonal ? new int[]{0, 1, -1, 2, -2} : new int[]{0}) {
                    var stand = target.offset(direction, distance).offset(direction.rotateYClockwise(), lateral).up(dy);
                    if (stand.getSquaredDistance(target) <= 16 && !stand.up().equals(target)
                            && loaded(client, stand) && loaded(client, stand.up()) && loaded(client, stand.down())
                            && suitable.test(stand)) return stand;
                }
            }
        }
        return null;
    }

    private static BlockPos findExcavationStand(MinecraftClient client, BlockPos target, Predicate<BlockPos> suitable) {
        var side = findStand(client, target, null, true, new int[]{0, 1, -1, 2, -2, 3, -3},
                stand -> ProjectBlock.validActionStand(target, stand) && suitable.test(stand));
        return side != null ? side : findLowerActionStand(client, target, suitable);
    }

    private static BlockPos findLowerActionStand(MinecraftClient client, BlockPos target, Predicate<BlockPos> suitable) {
        // A standing worker can reach higher from eye level than from feet level.
        for (var candidate : BlockPos.iterateOutwards(target, 4, 6, 4)) {
            if (target.getY() - candidate.getY() < 2 || !ProjectBlock.validActionStand(target, candidate)
                    || !loaded(client, candidate.down())) continue;
            var stand = candidate.toImmutable();
            if (suitable.test(stand)) return stand;
        }
        return null;
    }

    private static boolean clearStandingSpace(MinecraftClient client, BlockPos pos, Map<BlockPos, BlockState> layout) {
        var state = layoutState(client, pos, layout);
        return state.getFluidState().isEmpty() && !(state.getBlock() instanceof net.minecraft.block.AbstractFireBlock)
                && !state.isOf(Blocks.POWDER_SNOW) && !state.isOf(Blocks.SWEET_BERRY_BUSH) && !state.isOf(Blocks.WITHER_ROSE)
                && state.getCollisionShape(client.world, pos).isEmpty();
    }

    private static boolean safeStand(MinecraftClient client, BlockPos stand, Map<BlockPos, BlockState> layout) {
        var world = client.world;
        var below = stand.down();
        var above = stand.up();
        var floor = layoutState(client, below, layout);
        return ProjectPlacement.flushFloor(floor, world, below)
                && clearStandingSpace(client, stand, layout) && clearStandingSpace(client, above, layout);
    }

    private static boolean loaded(MinecraftClient client, BlockPos pos) {
        return client.world.isInBuildLimit(pos) && client.world.getWorldBorder().contains(pos)
                && client.world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4);
    }
}
