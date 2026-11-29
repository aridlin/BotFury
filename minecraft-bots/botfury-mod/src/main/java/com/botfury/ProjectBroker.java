package com.botfury;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.sun.net.httpserver.HttpExchange;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.Heightmap;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Local coordinator API. Workers must stop acting when their lease can no longer be renewed. */
final class ProjectBroker {
    private static final Gson JSON = new Gson();
    static final String CLEAR_PLACEMENT_HEADER = "X-BotFury-Clear-Placement";
    private static final int MAX_BODY = 512 * 1024;
    private static ProjectQueue queue;
    private static long nextStationCheck;
    private static long nextAccessCheck;
    private static long nextScaffoldCleanupCheck;
    private static int ownedPlacementCursor;
    private static String inspectionWorld;
    private static ClientWorld inspectionView;
    private static Map<ProjectQueue.LocalInspection, Long> matchingInspections = new HashMap<>();
    record Overview(List<ProjectQueue.Project> projects, Map<String, ProjectQueue.ChestObservation> stock) {}

    private record Request(String action, String project, String worker, Set<ProjectQueue.Kind> kinds,
                           List<ProjectQueue.Work> work, String job, UUID token, Boolean success,
                           String evidence, ProjectQueue.ChestReport chest, ProjectQueue.ChestReport routeStock, ProjectQueue.ResourceSite resourceSite,
                           ProjectQueue.FurnaceSite loadedFurnace,
                           boolean needsRouteSticks,
                           boolean receivedRouteSticks,
                           boolean pickupShortfall, Map<String, Integer> toolUses, int returnRouteRevision, boolean needsRouteTool, int routeCraftTarget, boolean needsRouteBench, boolean canSupplyBench, boolean receivedRouteBench,
                           boolean supportsPickupReserve, boolean supportsStickResupply, boolean needsMeal, boolean carryingMeal, String spareMeal,
                           boolean supportsMealTrail, List<ProjectQueue.ResourceSite> mealTrail,
                           FieldForage.Source forageSource, boolean checkpointApproach, Set<String> stickCraftInputs,
                           List<ProjectQueue.ReachableOre> reachableOre, boolean groundedGatherRetry, List<String> localStarterLogs,
                           Map<String, Integer> claimItems, List<ProjectQueue.ResourceSite> occupiedCells,
                           boolean readyToBank, boolean supportsStagedFurnace, Boolean furnaceStaged) {}

    private static synchronized ProjectQueue queue() throws IOException {
        if (queue == null) {
            queue = new ProjectQueue(net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir().resolve("botfury-projects.json"));
        }
        return queue;
    }

    static java.util.Set<String> activeStorageKeys() throws IOException {
        var here = LocalFormation.here();
        return here == null ? java.util.Set.of() : queue().activeStorageKeys(here.server() + "|" + here.dimension());
    }

    static Overview overview(String world) throws IOException {
        var board = queue();
        var projects = board.snapshot(System.currentTimeMillis()).stream()
                .filter(project -> project.world().equals(world)).toList();
        return new Overview(projects, board.chestStock(world));
    }

    static void submitStructure(String id, LocalFormation.Peer here, StructureProject.Plan plan,
                                StructureSupply.Supplied supply) throws IOException {
        String world = here.server() + "|" + here.dimension();
        boolean mutatesWorld = plan.jobs().stream().anyMatch(job ->
                job.kind() == ProjectQueue.Kind.BUILD || job.kind() == ProjectQueue.Kind.EXCAVATE);
        if (mutatesWorld) BuildProtection.reserve(world, id, plan.area());
        try {
            if (supply == null) queue().submit(id, world, plan.jobs());
            else queue().submitSupplied(id, world, supply.jobs(), supply.chest());
        } catch (IOException | RuntimeException failure) {
            if (mutatesWorld) {
                try { BuildProtection.remove(world, id); }
                catch (IOException | RuntimeException rollback) { failure.addSuppressed(rollback); }
            }
            throw failure;
        }
    }

    static void submitManifest(String id, LocalFormation.Peer here, List<ProjectQueue.Work> jobs, String chest) throws IOException {
        queue().submitSupplied(id, here.server() + "|" + here.dimension(), jobs, chest);
    }

    static void checkOwnedWork(net.minecraft.client.MinecraftClient client) {
        if (Boolean.getBoolean("botfury.managedHttp")) return;
        if (client.world == null || client.player == null) {
            matchingInspections.clear();
            inspectionView = null;
            return;
        }
        long now = System.nanoTime();
        boolean stationCheckDue = now >= nextStationCheck;
        boolean cleanupCheckDue = now >= nextScaffoldCleanupCheck;
        if (!stationCheckDue && !cleanupCheckDue) return;
        var here = LocalFormation.here();
        if (here == null) return;
        String world = here.server() + "|" + here.dimension();
        try {
            var board = queue();
            if (cleanupCheckDue) {
                nextScaffoldCleanupCheck = now + java.time.Duration.ofSeconds(1).toNanos();
                retryLocalStationPlacements(client, board, world);
                for (var carrier : idleStockCarriers()) {
                    long recoveryTime = System.currentTimeMillis();
                    if (board.rescueTravelingDeposit(world, carrier, recoveryTime, worker -> workerPosition(worker, true))
                            || board.rotateStalledDeposits(world, carrier, recoveryTime,
                            ProjectBroker::workerPosition, ProjectBroker::heldCount)
                            || board.rescueFailedDeposit(world, carrier, recoveryTime)) {
                        BotEvents.add("info", "projects", carrier.worker() + " took over a stalled delivery nearby");
                        break;
                    }
                }
                recoverScaffoldCleanups(client, board, world);
            }
            if (!stationCheckDue) return;
            nextStationCheck = now + java.time.Duration.ofSeconds(5).toNanos();
            board.releasePortableCraftStations(world, recipe -> ProjectProduction.fitsInventory(client, Identifier.tryParse(recipe)));
            for (var station : board.ownedStations(world)) {
                var block = ProjectBlock.parse(station.payload());
                var target = block.target();
                if (!client.world.getChunkManager().isChunkLoaded(target.getX() >> 4, target.getZ() >> 4)
                        || !client.world.isAir(target)) continue;
                if (BuildProtection.blocked(world, target, station.project())) continue;
                var footing = ProjectWorkstations.repairFooting(client, world, station, block);
                if (footing == null) continue;
                if (board.restoreOwnedStation(world, station.project(), station.job(), footing)) {
                    BotEvents.add("info", "projects", "Rebuilding missing station at " + target.toShortString());
                }
            }
            if (board.reopenLostManifestStock(world, System.currentTimeMillis())) {
                BotEvents.add("info", "projects", "Reopened completed supply batches missing from rebuilt storage");
            }
            if (board.refreshUnderfilledStockGather(world, ProjectBroker::heldCount)) {
                BotEvents.add("info", "projects", "Refreshed a gathering quota using observed chest stock");
            }
            recoverObservedSurfaceGathering(client.world, client.player.getBlockPos(), board, world);
            reuseCarriedStationWood(board, world);
            checkOwnedPlacements(client, board, world);
            confirmLocalScaffoldClearance(client, board, world);
            confirmLocalInspections(client, board, world, now);
            reuseRetainedToolMaterials(client, board, world);
            reuseCarriedSmeltingOutputs(client, board, world);
            resumeCarriedSmelting(client, board, world);
            retryFailedWorkstationCrafts(client, board, world);
            useCarriedCraftingIngredients(client, board, world);
            if (now >= nextAccessCheck) {
                nextAccessCheck = now + java.time.Duration.ofSeconds(20).toNanos();
                repairBlockedAccess(client, board, world);
            }
        } catch (IOException | IllegalArgumentException failure) {
            BotEvents.add("warn", "projects", "Could not check owned project work. " + failure.getMessage());
        }
    }

    private static void reuseCarriedStationWood(ProjectQueue board, String world) throws IOException {
        long now = System.currentTimeMillis();
        for (var bot : BotTracker.all()) {
            if (!bot.fresh() || !bot.connected() || !bot.alive() || !bot.sameWorld() || bot.items().isEmpty()) continue;
            if (board.reuseCarriedStationWood(world, bot.name(), bot.items(), now, ProjectBroker::heldCount)) {
                BotEvents.add("info", "projects", bot.name() + " already carries wood for station repair");
                return;
            }
        }
    }

    private static void useCarriedCraftingIngredients(net.minecraft.client.MinecraftClient client, ProjectQueue board,
                                                       String world) throws IOException {
        for (var request : board.carriedCraftCandidates(world, System.currentTimeMillis())) {
            var bot = liveWorker(request.worker());
            if (bot == null || !bot.sameWorld()) continue;
            var spec = ProjectProduction.parse(request.work().payload(), ProjectQueue.Kind.CRAFT);
            if (!bot.items().isEmpty() && canUseCraftingStation(client, spec, bot)) {
                var inputs = ProjectProduction.carriedCraftingIngredients(client, request.work().payload(), bot.items());
                if (board.useCarriedCraftingIngredients(world, request, inputs, System.currentTimeMillis())) {
                    BotEvents.add("info", "projects", bot.name() + " already carries the ingredients for " + request.work().id());
                    return;
                }
            }
            for (var helper : BotTracker.all()) {
                if (!helper.fresh() || !helper.connected() || !helper.alive() || !helper.sameWorld()
                        || helper.name().equalsIgnoreCase(bot.name()) || helper.items().isEmpty()
                        || !canUseCraftingStation(client, spec, helper)) continue;
                var inputs = ProjectProduction.carriedCraftingIngredients(client, request.work().payload(), helper.items());
                if (board.offerCarriedCraftHandoff(world, request, helper.name(), inputs,
                        ProjectBroker::heldCount, System.currentTimeMillis())) {
                    BotEvents.add("info", "projects", helper.name() + " can supply the recipe for " + request.work().id());
                    return;
                }
            }
        }
    }

    private static boolean canUseCraftingStation(net.minecraft.client.MinecraftClient client,
                                                  ProjectProduction.Spec spec, BotTracker.Bot bot) {
        if (spec.station() == null || ProjectProduction.fitsInventory(client, spec.recipe())) return true;
        var station = spec.station().target();
        var worker = BlockPos.ofFloored(bot.x(), bot.y(), bot.z());
        boolean portable = bot.items().getOrDefault(spec.station().block().toString(), 0) > 0;
        return craftingStationIsLocal(worker, station, portable);
    }

    static boolean craftingStationIsLocal(BlockPos worker, BlockPos station, boolean portable) {
        return portable || (Math.abs(worker.getY() - station.getY()) <= 6
                && worker.getSquaredDistance(station) <= 24 * 24);
    }

    private static void retryFailedWorkstationCrafts(net.minecraft.client.MinecraftClient client, ProjectQueue board,
                                                     String world) throws IOException {
        long now = System.currentTimeMillis();
        for (var request : board.failedWorkstationCrafts(world)) {
            var spec = ProjectProduction.parse(request.work().payload(), ProjectQueue.Kind.CRAFT);
            if (spec.station() == null) continue;
            var table = spec.station().target();
            boolean fixedTable = client.world.isChunkLoaded(table.getX() >> 4, table.getZ() >> 4)
                    && spec.station().matches(client.world.getBlockState(table));
            var previous = liveWorker(request.previousWorker());
            double previousDistance = previous == null || !previous.sameWorld() ? Double.POSITIVE_INFINITY
                    : table.getSquaredDistance(previous.x(), previous.y(), previous.z());
            var candidates = BotTracker.all().stream()
                    .filter(bot -> bot.fresh() && bot.connected() && bot.alive() && bot.sameWorld()
                            && !bot.items().isEmpty())
                    .sorted(java.util.Comparator.<BotTracker.Bot, Boolean>comparing(
                            bot -> bot.name().equalsIgnoreCase(request.previousWorker()))
                            .thenComparingDouble(bot -> table.getSquaredDistance(bot.x(), bot.y(), bot.z())))
                    .toList();
            for (var bot : candidates) {
                boolean previousWorker = bot.name().equalsIgnoreCase(request.previousWorker());
                var feet = BlockPos.ofFloored(bot.x(), bot.y(), bot.z());
                double distance = table.getSquaredDistance(bot.x(), bot.y(), bot.z());
                boolean portable = bot.items().getOrDefault(spec.station().block().toString(), 0) > 0
                        && FieldWorkstation.shouldUseFieldStation(table, feet);
                if (!portable && !(fixedTable && !previousWorker && distance <= 144 && distance < previousDistance)) {
                    continue;
                }
                var inputs = ProjectProduction.carriedCraftingIngredients(client, request.work().payload(), bot.items());
                if (board.reassignTimedOutCraft(world, request, bot.name(), inputs, portable, now)) {
                    BotEvents.add("info", "projects", bot.name() + " resumed " + request.work().id()
                            + (portable ? " with a portable workbench" : " with ingredients near the workbench"));
                    return;
                }
            }
        }
    }

    private static void retryLocalStationPlacements(net.minecraft.client.MinecraftClient client, ProjectQueue board,
                                                    String world) throws IOException {
        for (var request : board.stalledStations(world)) {
            var station = ProjectBlock.parse(request.placement().payload());
            var target = station.target();
            var level = client.world;
            if (!level.isChunkLoaded(target.getX() >> 4, target.getZ() >> 4)
                    || !level.isAir(target) || BuildProtection.blocked(world, target, request.project())) {
                continue;
            }
            java.util.function.Predicate<BlockPos> usable = pos ->
                    level.isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)
                    && !BuildProtection.blocked(world, pos, request.project())
                    && ProjectWorker.usableInteractionStand(client, pos, target)
                    && ProjectPlacement.supportHit(client, station, Vec3d.ofBottomCenter(pos).add(0, 1.62, 0)) != null;
            var stand = usable.test(station.stand()) ? station.stand()
                    : StructureProject.chooseStand(client, target, Map.of(), station.face(), usable);
            if (stand == null) continue;
            var replacement = new ProjectBlock.Position(stand.getX(), stand.getY(), stand.getZ());
            var material = station.block().toString();
            var recipe = ProjectProduction.parse(request.recipe().payload(), ProjectQueue.Kind.CRAFT);
            var candidates = BotTracker.all().stream()
                    .filter(bot -> bot.fresh() && bot.connected() && bot.alive() && bot.sameWorld() && !bot.items().isEmpty())
                    .filter(bot -> Math.abs(bot.y() - stand.getY()) <= 4
                            && stand.getSquaredDistance(bot.x(), bot.y(), bot.z()) <= 12 * 12)
                    .sorted(java.util.Comparator.<BotTracker.Bot>comparingInt(bot -> bot.items().containsKey(material) ? 0 : 1)
                            .thenComparingDouble(bot -> stand.getSquaredDistance(bot.x(), bot.y(), bot.z())))
                    .toList();
            for (var bot : candidates) {
                boolean carries = bot.items().getOrDefault(material, 0) > 0;
                if (!carries && !canUseCraftingStation(client, recipe, bot)) continue;
                var ingredients = carries ? Set.<String>of()
                        : ProjectProduction.carriedCraftingIngredients(client, request.recipe().payload(), bot.items());
                if (board.handoffStalledStation(world, request, replacement, bot.name(), carries, ingredients,
                        System.currentTimeMillis())) {
                    BotEvents.add("info", "projects", bot.name() + " took over station setup at " + target.toShortString());
                    return;
                }
            }
        }
    }

    private static void reuseRetainedToolMaterials(net.minecraft.client.MinecraftClient client, ProjectQueue board,
                                                   String world) throws IOException {
        long now = System.currentTimeMillis();
        for (var bot : BotTracker.all()) {
            if (!bot.fresh() || !bot.connected() || !bot.alive() || !bot.sameWorld() || bot.items().isEmpty()) continue;
            var pos = BlockPos.ofFloored(bot.x(), bot.y(), bot.z());
            var site = new ProjectQueue.ResourceSite(pos.getX(), pos.getY(), pos.getZ());
            if (board.reuseRetainedToolMaterials(world, bot.name(), site, bot.items(), now,
                    (pickaxe, furnace) -> ProjectProduction.retainedPickaxeMaterial(client, pickaxe.payload(), furnace.payload()))) {
                BotEvents.add("info", "projects", bot.name() + " is preparing replacement tools with carried furnace output");
                return;
            }
        }
    }

    private static void reuseCarriedSmeltingOutputs(net.minecraft.client.MinecraftClient client, ProjectQueue board,
                                                     String world) throws IOException {
        long now = System.currentTimeMillis();
        for (var candidate : board.reusableSmeltingOutputs(world)) {
            var item = ProjectProduction.smeltingOutput(client, candidate.work().payload());
            if (item == null) continue;
            for (var bot : BotTracker.all()) {
                if (!bot.fresh() || !bot.connected() || !bot.alive() || !bot.sameWorld()
                        || bot.items() == null || bot.items().getOrDefault(item.toString(), 0) < 1) continue;
                if (board.reuseCarriedSmeltingOutput(world, candidate, bot.name(), item.toString(), now,
                        ProjectBroker::heldCount)) {
                    BotEvents.add("info", "projects", bot.name() + " already carries furnace output for " + candidate.work().id());
                    return;
                }
            }
        }
    }

    private static void resumeCarriedSmelting(net.minecraft.client.MinecraftClient client, ProjectQueue board,
                                              String world) throws IOException {
        for (var request : board.resumableSmelting(world, System.currentTimeMillis())) {
            for (var bot : BotTracker.all()) {
                if (!bot.fresh() || !bot.connected() || !bot.alive() || !bot.sameWorld() || bot.items().isEmpty()) continue;
                var reserved = board.reservedSmeltingInputs(world, bot.name(), bot.items().keySet());
                var fuel = ProjectProduction.carriedSmeltingFuel(client, request.work().payload(), bot.items(),
                        reserved, bot.fuelChoicesCapable());
                if (fuel != null && board.resumeCarriedSmelting(world, request, bot.name(), fuel.first().toString(),
                        fuel.choices(), System.currentTimeMillis())) {
                    BotEvents.add("info", "projects", "Resumed " + request.work().id() + " with supplies carried by " + bot.name());
                    return;
                }
            }
        }
    }

    private static void confirmLocalInspections(net.minecraft.client.MinecraftClient client, ProjectQueue board,
                                                String world, long now) throws IOException {
        if (!world.equals(inspectionWorld) || inspectionView != client.world) {
            matchingInspections.clear();
            inspectionWorld = world;
            inspectionView = client.world;
        }
        var matching = new HashMap<ProjectQueue.LocalInspection, Long>();
        for (var check : board.localInspections(world)) {
            var inspection = ProjectInspection.parse(check.job().payload());
            if (!inspection.loaded(client.world)
                    || inspection.expected().keySet().stream().anyMatch(pos -> !client.world.isInBuildLimit(pos)
                        || !client.world.getWorldBorder().contains(pos))
                    || inspection.mismatch(client.world) != null) continue;
            long firstMatch = matchingInspections.getOrDefault(check, now);
            long stableFor = java.time.Duration.ofSeconds(inspection.settleFlow() ? 3 : 1).toNanos();
            if (now - firstMatch < stableFor || !board.confirmLocalInspection(world, check,
                    "Coordinator verified " + inspection.expected().size() + " loaded block states")) {
                matching.put(check, firstMatch);
            }
        }
        matchingInspections = matching;
    }

    private static void confirmLocalScaffoldClearance(net.minecraft.client.MinecraftClient client, ProjectQueue board,
                                                       String world) throws IOException {
        for (var check : board.scaffoldClearances(world)) {
            var block = ProjectBlock.parse(check.job().payload());
            var target = block.target();
            if (!client.world.getChunkManager().isChunkLoaded(target.getX() >> 4, target.getZ() >> 4)
                    || !client.world.isInBuildLimit(target) || !client.world.getWorldBorder().contains(target)
                    || !client.world.isAir(target)) continue;
            board.confirmScaffoldClearance(world, check, "Observed clear scaffold cell at " + target.toShortString());
        }
    }

    private record SurfaceWorker(String name, BlockPos feet) {}

    private static void recoverObservedSurfaceGathering(ClientWorld view, BlockPos observer, ProjectQueue board,
                                                         String world) throws IOException {
        if (!view.getRegistryKey().equals(net.minecraft.world.World.OVERWORLD)) return;
        long now = System.currentTimeMillis();
        for (var request : board.exhaustedSurfaceGatherings(world, now)) {
            ProjectGather gather;
            try {
                gather = ProjectGather.parse(request.work().payload());
            } catch (IllegalArgumentException | JsonParseException invalid) {
                continue;
            }
            if (gather.fromDrops()) continue;
            var resource = request.pinnedWorker() == null ? gather.resource() : "any_logs";
            var blocks = ResourceCatalog.blocks(resource, gather.variant()).stream()
                    .map(id -> Registries.BLOCK.get(new Identifier(id))).collect(java.util.stream.Collectors.toSet());
            if (blocks.isEmpty() || !blocks.stream().allMatch(MiningTask::isSurfaceResource)) continue;
            var workers = BotTracker.all().stream()
                    .filter(bot -> bot.fresh() && bot.connected() && bot.alive() && bot.sameWorld() && bot.baritone()
                            && bot.health() > bot.maxHealth() / 2 && "Waiting for project jobs".equals(bot.inventory()))
                    .filter(bot -> request.pinnedWorker() == null || request.pinnedWorker().equalsIgnoreCase(bot.name()))
                    .map(bot -> new SurfaceWorker(bot.name(), BlockPos.ofFloored(bot.x(), bot.y(), bot.z())))
                    .filter(bot -> view.isChunkLoaded(bot.feet.getX() >> 4, bot.feet.getZ() >> 4) && view.isSkyVisible(bot.feet)
                            && view.getBlockState(bot.feet.down()).isSideSolidFullSquare(view, bot.feet.down(), Direction.UP))
                    .toList();
            for (var bot : workers) {
                for (var target : BlockPos.iterateOutwards(bot.feet, 16, 6, 16)) {
                    if (!view.isChunkLoaded(target.getX() >> 4, target.getZ() >> 4)
                            || !blocks.contains(view.getBlockState(target).getBlock())
                            || !permittedSurfaceCell(world, gather, target)) continue;
                    if (assignObservedSurface(board, world, request, bot, bot.feet, now)) return;
                    break;
                }
            }
            if (!workers.isEmpty() && recoverLoadedSurfaceGather(view, observer, board, world, request,
                    gather, blocks, workers, now)) return;
        }
    }

    private static boolean recoverLoadedSurfaceGather(ClientWorld view, BlockPos observer, ProjectQueue board,
                                                       String world, ProjectQueue.SurfaceGatherRecovery request,
                                                       ProjectGather gather, Set<net.minecraft.block.Block> blocks,
                                                       List<SurfaceWorker> workers, long now) throws IOException {
        // Survey each loaded column once. The heightmap keeps the fallback away from caves.
        for (var column : BlockPos.iterateOutwards(observer, 48, 0, 48)) {
            if (!view.isChunkLoaded(column.getX() >> 4, column.getZ() >> 4)) continue;
            int top = view.getTopY(Heightmap.Type.WORLD_SURFACE, column.getX(), column.getZ());
            for (int dy = -1; dy >= -12; dy--) {
                var target = column.withY(top + dy);
                if (!blocks.contains(view.getBlockState(target).getBlock())) continue;
                // Follow a trunk to its base before looking for a safe approach.
                for (int step = 0; step < 32 && blocks.contains(view.getBlockState(target.down()).getBlock()); step++) {
                    target = target.down();
                }
                if (!permittedSurfaceCell(world, gather, target)) continue;
                var stand = observedSurfaceStand(view, world, gather, target);
                if (stand == null) continue;
                for (var bot : workers.stream().filter(worker -> worker.feet.isWithinDistance(stand, 56)
                                && Math.abs(worker.feet.getY() - stand.getY()) <= 24)
                        .sorted(java.util.Comparator.comparingDouble(worker -> worker.feet.getSquaredDistance(stand))).toList()) {
                    if (assignObservedSurface(board, world, request, bot, stand, now)) return true;
                }
                break;
            }
        }
        return false;
    }

    private static BlockPos observedSurfaceStand(ClientWorld view, String world, ProjectGather gather, BlockPos target) {
        for (var feet : BlockPos.iterateOutwards(target, 4, 2, 4)) {
            if (feet.equals(target) || !view.isChunkLoaded(feet.getX() >> 4, feet.getZ() >> 4)) continue;
            var floor = feet.down();
            if (!view.getWorldBorder().contains(feet)
                    || !permittedSurfaceCell(world, gather, feet) || !permittedSurfaceCell(world, gather, feet.up())
                    || view.getBlockState(floor).isIn(net.minecraft.registry.tag.BlockTags.LOGS)
                    || !ProjectPlacement.flushFloor(view.getBlockState(floor), view, floor)
                    || !view.getFluidState(feet).isEmpty() || !view.getFluidState(floor).isEmpty()
                    || !view.getBlockState(feet).getCollisionShape(view, feet).isEmpty()
                    || !view.getBlockState(feet.up()).getCollisionShape(view, feet.up()).isEmpty()) continue;
            return feet.toImmutable();
        }
        return null;
    }

    private static boolean permittedSurfaceCell(String world, ProjectGather gather, BlockPos pos) {
        return (gather.exclude() == null || !gather.exclude().contains(pos)) && !BuildProtection.blocked(world, pos, null);
    }

    private static boolean assignObservedSurface(ProjectQueue board, String world, ProjectQueue.SurfaceGatherRecovery request,
                                                 SurfaceWorker bot, BlockPos stand, long now) throws IOException {
        if (!board.recoverObservedGather(world, request, bot.name,
                new ProjectQueue.ResourceSite(stand.getX(), stand.getY(), stand.getZ()), now, ProjectBroker::heldCount)) return false;
        BotEvents.add("info", "projects", bot.name + " is retrying surface gathering near " + stand.toShortString());
        return true;
    }

    private static void recoverScaffoldCleanups(net.minecraft.client.MinecraftClient client, ProjectQueue board,
                                               String world) throws IOException {
        var pending = board.failedScaffoldCleanups(world);
        for (var request : pending) {
            var target = ProjectBlock.parse(request.placementPayload());
            if (BuildProtection.blocked(world, target.target(), request.project())) continue;
            var temporary = board.temporaryFooting(request.project());
            var nearby = BotTracker.all().stream().filter(bot -> bot.fresh() && bot.connected() && bot.alive()
                    && bot.sameWorld() && bot.baritone() && bot.health() > 4)
                    .filter(bot -> bot.scaffoldCleanupCapable() || hasExcavationTool(bot.items(), target.block().toString()))
                    .sorted(java.util.Comparator.comparing(bot -> !hasExcavationTool(bot.items(), target.block().toString())))
                    .toList();
            for (var bot : nearby) {
                var position = workerPosition(bot.name());
                if (position == null) continue;
                var stand = StructureProject.groundedScaffoldCleanup(client, target, temporary, position);
                if (stand == null) continue;
                if (bot.scaffoldBatchCapable()) {
                    var steps = new java.util.ArrayList<ProjectQueue.CleanupStep>();
                    for (var candidate : pending) {
                        if (!candidate.project().equals(request.project())) continue;
                        var block = ProjectBlock.parse(candidate.placementPayload());
                        if (BuildProtection.blocked(world, block.target(), candidate.project())) continue;
                        var feet = candidate.equals(request) ? stand
                                : StructureProject.groundedScaffoldCleanup(client, block, temporary, position);
                        if (feet == null) continue;
                        steps.add(new ProjectQueue.CleanupStep(candidate,
                                new ProjectQueue.ResourceSite(feet.getX(), feet.getY(), feet.getZ())));
                        if (steps.size() >= ProjectQueue.MAX_BATCH_STEPS) break;
                    }
                    int assigned = board.recoverScaffoldBatch(world, steps, bot.name(), System.currentTimeMillis());
                    if (assigned > 0) {
                        BotEvents.add("info", "projects", bot.name() + " reserved a scaffold cleanup batch of " + assigned);
                        return;
                    }
                }
                if (board.recoverScaffoldCleanup(world, request,
                        new ProjectQueue.ResourceSite(stand.getX(), stand.getY(), stand.getZ()),
                        bot.name(), System.currentTimeMillis())) {
                    BotEvents.add("info", "projects", bot.name() + " is clearing temporary scaffold " + target.target().toShortString());
                    return;
                }
            }
        }
    }

    private static void repairBlockedAccess(net.minecraft.client.MinecraftClient client, ProjectQueue board, String world)
            throws IOException {
        repairBlockedDepositStand(client, board, world);
        for (var request : board.blockedPlacementPoses(world)) {
            var placement = ProjectBlock.parse(request.job().payload());
            if (BuildProtection.blocked(world, placement.target(), request.project())) continue;
            var temporary = board.temporaryFooting(request.project());
            var worker = workerPosition(request.builder());
            var pose = worker == null ? null : StructureProject.groundedPlacementPose(client, request.job(), temporary, worker, false);
            if (pose == null) pose = StructureProject.repairPlacementPose(client, request.job(), temporary);
            if (pose != null && board.installPlacementPose(world, request, pose,
                    heldCount(request.builder(), Registries.ITEM.getId(ProjectPlacement.material(placement.desired())).toString()),
                    System.currentTimeMillis())) {
                BotEvents.add("info", "projects", "Found another placement approach for " + request.job().id());
                return;
            }
        }
        for (var request : board.blockedLocalHandoffs(world)) {
            var placement = ProjectBlock.parse(request.job().payload());
            if (BuildProtection.blocked(world, placement.target(), request.project())) continue;
            var temporary = board.temporaryFooting(request.project());
            String material = Registries.ITEM.getId(ProjectPlacement.material(placement.desired())).toString();
            var previous = workerPosition(request.builder());
            var nearby = new java.util.ArrayList<String>();
            for (var bot : BotTracker.all()) {
                if (request.builder().equalsIgnoreCase(bot.name())) continue;
                var position = workerPosition(bot.name());
                if (position == null) continue;
                var pose = StructureProject.groundedPlacementPose(client, request.job(), temporary, position, true);
                if (pose != null && board.installLocalHandoff(world, request, pose, bot.name(),
                        heldCount(bot.name(), material), System.currentTimeMillis())) {
                    BotEvents.add("info", "projects", "Assigned " + request.job().id() + " to " + bot.name()
                            + " with a verified local approach");
                    return;
                }
                if (pose == null && StructureProject.betterPlacementFooting(client, placement.target(), position, previous)) {
                    nearby.add(bot.name());
                }
            }
            for (var worker : nearby) {
                if (board.installLocalHandoff(world, request, request.job(), worker,
                        heldCount(worker, material), System.currentTimeMillis())) {
                    BotEvents.add("info", "projects", "Assigned " + request.job().id() + " to " + worker + " from better local footing");
                    return;
                }
            }
        }
        var blocked = board.blockedAccess(world);
        if (blocked.isEmpty()) return;
        var reservations = board.accessReservations(world);
        for (var request : blocked) {
            var builder = workerPosition(request.builder());
            if (builder == null) continue;
            var plan = StructureProject.repairPlacementAccess(client, request.job(), builder, reservations,
                    request.repairId(), request.replacementScaffold());
            if (plan != null && board.installAccess(world, request, plan, System.currentTimeMillis())) {
                BotEvents.add("info", "projects", "Planned temporary scaffold for " + request.job().id());
                return;
            }
        }
    }

    private static void repairBlockedDepositStand(net.minecraft.client.MinecraftClient client, ProjectQueue board, String world)
            throws IOException {
        for (var request : board.blockedDepositStands(world)) {
            var spec = ProjectChest.parse(request.work().payload());
            var target = spec.location().target();
            for (var bot : BotTracker.all()) {
                if (!bot.fresh() || !bot.connected() || !bot.alive() || !bot.sameWorld()
                        || spec.item().count(bot.items()) <= 0) continue;
                var position = net.minecraft.util.math.BlockPos.ofFloored(bot.x(), bot.y(), bot.z());
                if (!position.isWithinDistance(target, 16)) continue;
                var stand = ProjectChest.replacementStand(client, spec, position);
                if (stand == null) continue;
                if (board.installDepositStand(world, request, StructureSupply.position(stand), System.currentTimeMillis())) {
                    BotEvents.add("info", "projects", "Changed the deposit approach to " + stand.toShortString());
                    return;
                }
            }
        }
    }

    private static void checkOwnedPlacements(net.minecraft.client.MinecraftClient client, ProjectQueue board, String world)
            throws IOException {
        var placements = board.ownedPlacements(world);
        if (placements.isEmpty()) return;
        int repaired = 0;
        int limit = Math.min(128, placements.size());
        for (int checked = 0; checked < limit; checked++) {
            ownedPlacementCursor = Math.floorMod(ownedPlacementCursor, placements.size());
            var placement = placements.get(ownedPlacementCursor++);
            var block = ProjectBlock.parse(placement.payload());
            var target = block.target();
            if (!client.world.getChunkManager().isChunkLoaded(target.getX() >> 4, target.getZ() >> 4)
                    || !client.world.isAir(target) || BuildProtection.blocked(world, target, placement.project())) continue;
            var support = block.support();
            if (!ProjectPlacement.support(client.world.getBlockState(support), block.desired(), block.face(), client.world, support)) continue;
            if (board.repairMissingPlacement(world, placement.project(), placement.job())) {
                BotEvents.add("info", "projects", "Rebuilding missing schematic block at " + target.toShortString());
                if (++repaired >= 4) return;
            }
        }
    }

    static int retryExcavation(net.minecraft.client.MinecraftClient client, String project) {
        var here = LocalFormation.here();
        if (here == null || Boolean.getBoolean("botfury.managedHttp")) return 0;
        try {
            int count = queue().retryExcavation(here.server() + "|" + here.dimension(), project);
            ClientActions.message(client, "Reopened " + count + " failed excavation jobs");
            return count;
        } catch (IOException | IllegalArgumentException failure) {
            ClientActions.message(client, "Could not retry excavation. " + failure.getMessage());
            return 0;
        }
    }

    static int retryDeliveries(net.minecraft.client.MinecraftClient client, String project) {
        var here = LocalFormation.here();
        if (here == null || Boolean.getBoolean("botfury.managedHttp")) return 0;
        try {
            int count = queue().retryDeliveries(here.server() + "|" + here.dimension(), project);
            ClientActions.message(client, "Reopened " + count + " failed delivery jobs");
            return count;
        } catch (IOException | IllegalArgumentException failure) {
            ClientActions.message(client, "Could not retry delivery. " + failure.getMessage());
            return 0;
        }
    }

    static int retryInterruptedGathering(net.minecraft.client.MinecraftClient client, String project) {
        var here = LocalFormation.here();
        if (here == null || Boolean.getBoolean("botfury.managedHttp")) return 0;
        try {
            int count = queue().retryInterruptedGathering(here.server() + "|" + here.dimension(), project);
            ClientActions.message(client, "Reopened " + count + " interrupted gathering jobs");
            return count;
        } catch (IOException | IllegalArgumentException failure) {
            ClientActions.message(client, "Could not retry gathering. " + failure.getMessage());
            return 0;
        }
    }

    static int retryPlacementApproaches(net.minecraft.client.MinecraftClient client, String project) {
        var here = LocalFormation.here();
        if (here == null || Boolean.getBoolean("botfury.managedHttp")) return 0;
        try {
            int count = queue().retryPlacementApproaches(here.server() + "|" + here.dimension(), project);
            ClientActions.message(client, "Reopened " + count + " failed placement approaches");
            return count;
        } catch (IOException | IllegalArgumentException failure) {
            ClientActions.message(client, "Could not retry placement approaches. " + failure.getMessage());
            return 0;
        }
    }

    static int retryInterruptedProduction(net.minecraft.client.MinecraftClient client, String project) {
        var here = LocalFormation.here();
        if (here == null || Boolean.getBoolean("botfury.managedHttp")) return 0;
        try {
            int count = queue().retryInterruptedProduction(here.server() + "|" + here.dimension(), project);
            ClientActions.message(client, "Reopened " + count + " interrupted production jobs");
            return count;
        } catch (IOException | IllegalArgumentException failure) {
            ClientActions.message(client, "Could not retry production. " + failure.getMessage());
            return 0;
        }
    }

    static void submitOutput(String id, LocalFormation.Peer here, OutputOrder.Plan plan) throws IOException {
        queue().submitOutput(id, here.server() + "|" + here.dimension(), plan.jobs(), plan.repeat());
    }

    static boolean cancelOutput(LocalFormation.Peer here, String chest) throws IOException {
        return queue().cancelOutput(here.server() + "|" + here.dimension(), chest);
    }

    static boolean cancelOutput(LocalFormation.Peer here, ProjectQueue.Project project) throws IOException {
        return queue().cancelOutput(here.server() + "|" + here.dimension(), project.repeat().chest(), project.id());
    }

    private static String brokerWorld() {
        var here = LocalFormation.here();
        if (here != null) return here.server() + "|" + here.dimension();
        String configured = System.getProperty("botfury.projectWorld");
        if (configured == null || configured.isBlank()) return null;
        if (!configured.matches("[a-z0-9.\\[\\]:_-]+:[0-9]{1,5}\\|[a-z0-9_.-]+:[a-z0-9_./-]+")) {
            throw new IllegalArgumentException("Invalid botfury.projectWorld; expected server:port|namespace:dimension");
        }
        int separator = configured.indexOf('|');
        int port = Integer.parseInt(configured.substring(configured.lastIndexOf(':', separator) + 1, separator));
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid project world port");
        return configured;
    }

    static void handle(HttpExchange exchange) throws IOException {
        String host = exchange.getRequestHeaders().getFirst("Host");
        if (!exchange.getRemoteAddress().getAddress().isLoopbackAddress()
                || host == null || !host.matches("(127\\.0\\.0\\.1|localhost)(:[0-9]+)?")
                || exchange.getRequestHeaders().containsKey("Origin")) {
            reply(exchange, 403, "Local project clients only");
            return;
        }
        try {
            if ("GET".equals(exchange.getRequestMethod())) {
                String query = exchange.getRequestURI().getQuery();
                if ("summary".equals(query)) {
                    var board = queue();
                    var details = summarize(board.snapshot(System.currentTimeMillis()));
                    int archived = board.history().size();
                    text(exchange, archived == 0 ? details : details + "\nArchived projects: " + archived);
                    return;
                }
                if ("history".equals(query)) {
                    reply(exchange, 200, queue().history());
                    return;
                }
                if (query != null && query.startsWith("history=")) {
                    var archived = queue().archived(query.substring("history=".length()));
                    if (archived == null) reply(exchange, 404, "Archived project not found");
                    else reply(exchange, 200, archived);
                    return;
                }
                if ("stock".equals(query) || "stock-summary".equals(query)) {
                    String world = brokerWorld();
                    if (world == null) {
                        reply(exchange, 409, "Join the project world first");
                        return;
                    }
                    var stock = queue().chestStock(world);
                    if ("stock-summary".equals(query)) {
                        var lines = new java.util.ArrayList<String>();
                        stock.forEach((chest, observation) -> lines.add(chest + " " + observation.report().items()
                                + " (observed " + java.time.Instant.ofEpochMilli(observation.observedAt()) + ")"));
                        text(exchange, lines.isEmpty() ? "No observed chest stock" : String.join("\n", lines));
                    } else reply(exchange, 200, stock);
                } else reply(exchange, 200, queue().snapshot(System.currentTimeMillis()));
                return;
            }
            if (!"POST".equals(exchange.getRequestMethod())) {
                reply(exchange, 405, "Use GET or POST");
                return;
            }
            byte[] bytes = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
            if (bytes.length > MAX_BODY) {
                reply(exchange, 413, "Project request is too large");
                return;
            }
            Request request = JSON.fromJson(new String(bytes, StandardCharsets.UTF_8), Request.class);
            if (request == null || request.action == null) {
                reply(exchange, 400, "Missing project action");
                return;
            }
            String world = brokerWorld();
            if (world == null) {
                reply(exchange, 409, "Join the project world first");
                return;
            }
            ProjectQueue board = queue();
            long now = System.currentTimeMillis();
            if (request.receivedRouteBench && ("renew".equals(request.action) || "finish".equals(request.action))) {
                board.recordRouteBenchReceipt(request.project, request.job, request.token, now);
            }
            switch (request.action) {
                case "submit" -> {
                    if (request.work == null) throw new IllegalArgumentException("Missing project jobs");
                    var work = request.work.stream().map(item -> {
                        if (item == null) throw new IllegalArgumentException("Missing project job");
                        if (item.kind() == ProjectQueue.Kind.RESUPPLY) {
                            throw new IllegalArgumentException("Route resupply is assigned by the coordinator");
                        }
                        if (item.kind() == ProjectQueue.Kind.GATHER) {
                            ProjectGather.parse(item.payload());
                            return item;
                        }
                        if (item.kind() == ProjectQueue.Kind.FILL_BUCKETS) {
                            return ProjectWater.Fill.parse(item.payload()).reserve(item);
                        }
                        if (item.kind() == ProjectQueue.Kind.INSPECT) {
                            return ProjectInspection.parse(item.payload()).reserve(item);
                        }
                        if (item.kind() == ProjectQueue.Kind.TRANSFER) {
                            return ProjectChest.parse(item.payload()).reserve(item);
                        }
                        if (item.kind() == ProjectQueue.Kind.CRAFT || item.kind() == ProjectQueue.Kind.SMELT) {
                            var station = ProjectProduction.parse(item.payload(), item.kind()).station();
                            return station == null ? item : station.reserve(item);
                        }
                        return ProjectWorker.supports(item.kind()) ? ProjectBlock.parse(item.payload()).reserve(item) : item;
                    }).toList();
                    board.submit(request.project, world, work);
                    reply(exchange, 201, request.project);
                }
                case "safety-wait" -> {
                    board.reportSafetyWait(world, request.worker, request.project, now);
                    reply(exchange, 200, true);
                }
                case "claim-return-cargo" -> {
                    int revision = Math.max(0, Math.min(request.returnRouteRevision, SubsurfaceAccess.RETURN_ROUTE_REVISION));
                    var assignment = board.offerUrgentMiningDeposit(world, request.worker, request.project, now,
                            workerPosition(request.worker), ProjectBroker::heldCount, revision);
                    if (assignment == null) board.reportSafetyWait(world, request.worker, request.project, now);
                    reply(exchange, 200, assignment);
                }
                case "claim" -> {
                    var obstruction = board.obstructedPlacement(world, request.worker, request.occupiedCells, now);
                    if (obstruction != null) {
                        exchange.getResponseHeaders().set(CLEAR_PLACEMENT_HEADER, Long.toString(obstruction.checked().asLong()));
                        reply(exchange, 200, null);
                        break;
                    }
                    var position = workerPosition(request.worker);
                    var reported = reportedInventory(request.claimItems);
                    java.util.function.ToIntBiFunction<String, String> claimStock = (worker, item) ->
                            reported != null && request.worker.equalsIgnoreCase(worker)
                                    ? ProjectItem.parse(item).count(reported) : heldCount(worker, item);
                    int returnRevision = Math.max(0, Math.min(request.returnRouteRevision, SubsurfaceAccess.RETURN_ROUTE_REVISION));
                    var assignment = request.kinds.contains(ProjectQueue.Kind.TRANSFER)
                            ? board.offerUrgentMiningDeposit(world, request.worker, request.project, now,
                                position, claimStock, returnRevision) : null;
                    if (assignment == null && request.kinds.contains(ProjectQueue.Kind.TRANSFER)
                            && (board.awaitingContributionRetry(world, request.worker, request.project, now, claimStock)
                                || board.awaitingMiningCheckpoint(world, request.worker, request.project, now, claimStock))) {
                        reply(exchange, 200, null);
                        break;
                    }
                    if (assignment == null) assignment = board.claim(world, request.worker, request.kinds,
                            request.project, now, position, material -> hasExcavationTool(request.toolUses, material),
                            claimStock, request.toolUses, returnRevision, request.supportsPickupReserve,
                            ProjectBroker::workerPosition, request.supportsStagedFurnace);
                    if (assignment == null && request.kinds.contains(ProjectQueue.Kind.TRANSFER)) {
                        assignment = board.offerInterruptedDeposit(world, request.worker, request.project, now,
                                position, ProjectBroker::heldCount, returnRevision);
                    }
                    if (assignment == null && request.kinds.contains(ProjectQueue.Kind.RESUPPLY)) {
                        assignment = board.offerRouteTool(world, request.worker, request.project, now, request.toolUses, request.routeCraftTarget, request.canSupplyBench,
                                ProjectBroker::workerPosition, ProjectBroker::heldCount, returnRevision >= 8);
                        var meal = request.spareMeal == null ? null : Identifier.tryParse(request.spareMeal);
                        var offeredFood = meal == null ? null : Registries.ITEM.getOrEmpty(meal)
                                .filter(TaskDefense::emergencyFood).orElse(null);
                        if (assignment == null && offeredFood != null) {
                            assignment = board.offerMealResupply(world, request.worker, request.project, now, meal.toString(),
                                    ProjectBroker::workerPosition, ProjectBroker::heldCount, request.supportsMealTrail,
                                    TaskDefense.rawForageFood(offeredFood) ? 1 : 3, null);
                        }
                        if (assignment == null && request.forageSource != null && request.forageSource.item() != null) {
                            var meat = Identifier.tryParse(request.forageSource.item());
                            if (meat != null && Registries.ITEM.getOrEmpty(meat).filter(TaskDefense::rawForageFood).isPresent()) {
                                assignment = board.offerMealResupply(world, request.worker, request.project, now,
                                        meat.toString(), ProjectBroker::workerPosition, ProjectBroker::heldCount,
                                        request.supportsMealTrail, 0, request.forageSource);
                            }
                        }
                        if (assignment == null && request.supportsStickResupply) {
                            assignment = board.offerStickResupply(world, request.worker, request.project, now,
                                    ProjectBroker::workerPosition, ProjectBroker::heldCount, request.stickCraftInputs);
                        }
                    }
                    if (assignment == null && request.kinds.contains(ProjectQueue.Kind.TRANSFER)) {
                        assignment = board.offerGatheringStock(world, request.worker, request.project, now, position,
                                ProjectBroker::heldCount);
                    }
                    if (assignment == null && request.kinds.contains(ProjectQueue.Kind.GATHER)) {
                        assignment = board.offerObservedOreRecovery(world, request.worker, request.project, position,
                                request.toolUses, request.reachableOre, now);
                        if (assignment == null && request.groundedGatherRetry) {
                            assignment = board.offerRelocatedMiner(world, request.worker, request.project, position,
                                    request.toolUses, now);
                        }
                        if (assignment == null) {
                            assignment = board.offerEquippedMiner(world, request.worker, request.project, request.toolUses, now,
                                    position, request.checkpointApproach, item -> claimStock.applyAsInt(request.worker, item));
                        }
                        if (assignment == null) {
                            assignment = board.offerSmeltingRefill(world, request.worker, request.project, request.toolUses, now);
                        }
                        if (assignment == null) {
                            assignment = board.offerGatheringHandoff(world, request.worker, request.project, now, ProjectBroker::heldCount);
                        }
                        if (assignment == null) {
                            assignment = board.offerStarterMiner(world, request.worker, request.project, position,
                                    request.localStarterLogs, work -> {
                                        if (position == null || !request.kinds.contains(ProjectQueue.Kind.CRAFT)) return false;
                                        var station = ProjectProduction.parse(work.payload(), ProjectQueue.Kind.CRAFT).station();
                                        if (station == null) return false;
                                        boolean portable = heldCount(request.worker, station.block().toString()) > 0;
                                        return craftingStationIsLocal(new BlockPos(position.x(), position.y(), position.z()),
                                                station.target(), portable);
                                    }, now);
                        }
                    }
                    if (assignment == null && request.kinds.contains(ProjectQueue.Kind.BUILD)
                            && board.offerConstructionHandoff(world, request.worker, request.project,
                                    request.kinds, now, ProjectBroker::workerPosition, ProjectBroker::heldCount)) {
                        assignment = board.claim(world, request.worker, request.kinds, request.project, now, position,
                                material -> hasExcavationTool(request.toolUses, material), ProjectBroker::heldCount, request.toolUses, returnRevision, request.supportsPickupReserve);
                    }
                    if (assignment == null && request.kinds.containsAll(java.util.Set.of(ProjectQueue.Kind.GATHER,
                            ProjectQueue.Kind.CRAFT, ProjectQueue.Kind.SMELT, ProjectQueue.Kind.TRANSFER))
                            && board.shareBlockedStock(world, request.worker, request.project, now)) {
                        assignment = board.claim(world, request.worker, request.kinds, request.project, now, position,
                                material -> hasExcavationTool(request.toolUses, material), ProjectBroker::heldCount, request.toolUses, returnRevision, request.supportsPickupReserve);
                    }
                    reply(exchange, 200, assignment);
                }
                case "renew" -> {
                    var reported = reportedInventory(request.claimItems);
                    if (board.reuseToolDuringGathering(request.project, request.job, request.token, request.toolUses,
                            item -> reported == null ? 0 : reported.getOrDefault(item, 0), now)) {
                        BotEvents.add("info", "projects", "Skipped private tool preparation for an equipped worker");
                        reply(exchange, 409, "Gathering tool already carried");
                        break;
                    }
                    board.recordRouteStock(request.project, request.job, request.token, now, request.routeStock);
                    board.recordMealNeed(request.project, request.job, request.token, request.needsMeal, request.carryingMeal, request.mealTrail, now);
                    board.recordRouteStickNeed(request.project, request.job, request.token, request.needsRouteSticks, now);
                    if (request.receivedRouteSticks) board.recordRouteStickReceipt(request.project, request.job, request.token, now);
                    var renewed = board.renew(request.project, request.job, request.token, request.resourceSite, now,
                            request.needsRouteTool, request.needsRouteBench,
                            request.readyToBank ? worker -> workerPosition(worker, true) : null, request.furnaceStaged);
                    reply(exchange, renewed == null ? 409 : 200, renewed);
                }
                case "recover-furnace" -> {
                    boolean recovered = board.recoverLegacyFurnace(world, request.project, request.job, request.loadedFurnace);
                    reply(exchange, recovered ? 200 : 409, recovered);
                }
                case "resupply-location" -> {
                    var recipient = board.routeResupplyRecipient(world, request.project, request.job, request.token, now);
                    var tracked = recipient == null ? null : liveWorker(recipient);
                    reply(exchange, 200, tracked != null && tracked.sameWorld() && now - tracked.positionAt() < 3000
                            ? new net.minecraft.util.math.Vec3d(tracked.x(), tracked.y(), tracked.z()) : null);
                }
                case "finish" -> {
                    if (request.success == null) throw new IllegalArgumentException("Report a success or failure");
                    board.recordRouteStock(request.project, request.job, request.token, now, request.routeStock);
                    var delivery = board.routeToolDelivery(request.project, request.job, request.token, now);
                    if (request.success && delivery != null
                            && heldCount(delivery.recipient(), delivery.item()) < delivery.previousCount() + delivery.quantity()) {
                        if (board.resupplySourceCompleted(request.project, request.job, request.token, now)) {
                            boolean ended = board.finish(request.project, request.job, request.token, false,
                                    "Recipient finished the job before pickup was confirmed", now);
                            reply(exchange, ended ? 200 : 409, ended);
                            return;
                        }
                        var renewed = board.renew(request.project, request.job, request.token, null, now);
                        reply(exchange, renewed == null ? 409 : 202, renewed);
                        return;
                    }
                    var carriers = request.pickupShortfall && request.chest != null
                            ? idleStockCarriers() : List.<ProjectQueue.StockCarrier>of();
                    boolean accepted = board.finish(request.project, request.job, request.token,
                            request.success, request.evidence, request.chest, request.resourceSite, request.pickupShortfall,
                            carriers, request.loadedFurnace, now);
                    var next = accepted && request.success ? board.batchContinuation(request.project, request.token, now) : null;
                    reply(exchange, accepted ? 200 : 409, next == null ? accepted : next);
                }
                default -> reply(exchange, 400, "Unknown project action");
            }
        } catch (JsonParseException | IllegalArgumentException error) {
            reply(exchange, 400, error instanceof JsonParseException ? "Invalid project request" : error.getMessage());
        } catch (IOException error) {
            BotEvents.add("warn", "projects", "Could not read or save the project journal");
            reply(exchange, 503, "Project journal unavailable");
        }
    }

    private static boolean hasExcavationTool(Map<String, Integer> uses, String material) {
        if (uses == null || uses.isEmpty() || uses.size() > 36) return false;
        var block = Registries.BLOCK.getOrEmpty(new Identifier(material)).orElse(null);
        if (block == null) return false;
        var state = block.getDefaultState();
        return uses.entrySet().stream().anyMatch(tool -> {
            var id = Identifier.tryParse(tool.getKey());
            return id != null && tool.getValue() != null && tool.getValue() > 0
                    && Registries.ITEM.getOrEmpty(id).map(item -> new ItemStack(item).isSuitableFor(state)).orElse(false);
        });
    }

    private static List<ProjectQueue.StockCarrier> idleStockCarriers() {
        return BotTracker.all().stream().filter(bot -> bot.fresh() && bot.connected() && bot.alive() && bot.sameWorld()
                        && bot.health() > bot.maxHealth() / 2 && "Waiting for project jobs".equals(bot.inventory())
                        && bot.items() != null && !bot.items().isEmpty())
                .map(bot -> new ProjectQueue.StockCarrier(bot.name(),
                        new ProjectQueue.ResourceSite((int)Math.floor(bot.x()), (int)Math.floor(bot.y()), (int)Math.floor(bot.z())),
                        bot.items()))
                .toList();
    }

    private static Map<String, Integer> reportedInventory(Map<String, Integer> items) {
        return items != null && items.size() <= 36
                && items.values().stream().allMatch(count -> count != null && count > 0 && count <= 36 * 64)
                ? items : null;
    }

    private static int heldCount(String worker, String item) {
        var bot = liveWorker(worker);
        if (bot == null || bot.items() == null) return -1;
        return ProjectItem.parse(item).count(bot.items());
    }

    private static ProjectQueue.ResourceSite workerPosition(String worker) {
        return workerPosition(worker, false);
    }

    private static ProjectQueue.ResourceSite workerPosition(String worker, boolean requireRecentPosition) {
        var bot = liveWorker(worker);
        return bot == null || (requireRecentPosition && System.currentTimeMillis() - bot.positionAt() >= 3000) ? null
                : new ProjectQueue.ResourceSite((int)Math.floor(bot.x()), (int)Math.floor(bot.y()), (int)Math.floor(bot.z()));
    }

    private static BotTracker.Bot liveWorker(String worker) {
        var bot = BotTracker.trackedPlayer(worker);
        return bot != null && bot.fresh() && bot.connected() && bot.alive() ? bot : null;
    }

    private static String summarize(List<ProjectQueue.Project> projects) {
        var lines = new java.util.ArrayList<String>();
        for (var project : projects) {
            long done = project.jobs().stream().filter(job -> job.state() == ProjectQueue.State.DONE).count();
            var repeat = project.repeat();
            String label = project.id() + " " + done + "/" + project.jobs().size() + " done";
            if (repeat != null) label += ", " + repeat.completed() + " batches" + (repeat.cancelled() ? " (cancelled)" : "");
            lines.add(label);
            for (var job : project.jobs()) {
                if (job.state() == ProjectQueue.State.LEASED) lines.add("  " + job.worker() + ": " + job.work().id());
                if (job.state() == ProjectQueue.State.FAILED) lines.add("  Failed " + job.work().id() + ": " + job.evidence());
            }
        }
        return lines.isEmpty() ? "No queued projects" : String.join("\n", lines);
    }

    private static void text(HttpExchange exchange, String body) throws IOException {
        send(exchange, 200, "text/plain; charset=utf-8", body);
    }

    private static void reply(HttpExchange exchange, int status, Object body) throws IOException {
        send(exchange, status, "application/json", JSON.toJson(body));
    }

    private static void send(HttpExchange exchange, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, bytes.length);
        try (var stream = exchange.getResponseBody()) { stream.write(bytes); }
    }
}
