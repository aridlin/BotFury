package com.botfury;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** The coordinator persists each transition before acknowledging it to a worker. */
final class ProjectQueue {
    static final int MAX_JOBS = 4096;
    enum Kind { EXCAVATE, GATHER, CRAFT, SMELT, TRANSFER, BUILD, VERIFY, INSPECT, BARRIER, SETTLEMENT_BARRIER, FILL_BUCKETS, RESUPPLY;

        boolean coordinatorOnly() { return this == BARRIER || this == SETTLEMENT_BARRIER; }
    }
    enum State { WAITING, LEASED, DONE, FAILED }

    record Cleanup(String site, String afterSettled, List<String> alsoSettled) {
        Cleanup(String site, String afterSettled) {
            this(site, afterSettled, List.of());
        }

        Cleanup {
            alsoSettled = alsoSettled == null ? List.of() : List.copyOf(alsoSettled);
            if (alsoSettled.size() > MAX_JOBS || alsoSettled.stream().anyMatch(id -> !validId(id))) {
                throw new IllegalArgumentException("Invalid temporary support cleanup dependencies");
            }
            if (site == null || !site.matches("block:-?[0-9]+,-?[0-9]+,-?[0-9]+") || !validId(afterSettled)) {
                throw new IllegalArgumentException("Invalid temporary support cleanup");
            }
        }
    }

    record Work(String id, Kind kind, String payload, List<String> needs, Set<String> locks, String sameWorkerAs,
                Cleanup cleanup, String constructionMaterial) {
        Work(String id, Kind kind, String payload, List<String> needs, Set<String> locks, String sameWorkerAs,
             Cleanup cleanup) {
            this(id, kind, payload, needs, locks, sameWorkerAs, cleanup, null);
        }
        Work(String id, Kind kind, String payload, List<String> needs, Set<String> locks, String sameWorkerAs) {
            this(id, kind, payload, needs, locks, sameWorkerAs, null);
        }

        Work(String id, Kind kind, String payload, List<String> needs, Set<String> locks) {
            this(id, kind, payload, needs, locks, null);
        }
        Work withPayload(String replacement) {
            return new Work(id, kind, replacement, needs, locks, sameWorkerAs, cleanup, constructionMaterial);
        }
        Work {
            if (!validId(id) || kind == null || payload == null || payload.length() > 8192
                    || needs == null || locks == null || needs.size() > MAX_JOBS || locks.size() > 128
                    || kind.coordinatorOnly() && (!payload.isEmpty() || !locks.isEmpty()
                    || sameWorkerAs != null || cleanup != null || constructionMaterial != null)
                    || needs.stream().anyMatch(dep -> !validId(dep))
                    || sameWorkerAs != null && !needs.contains(sameWorkerAs)
                    || cleanup != null && (kind != Kind.EXCAVATE || needs.size() != 1
                    || sameWorkerAs != null || !locks.contains(cleanup.site))
                    || constructionMaterial != null && (kind != Kind.TRANSFER || needs.size() != 1
                    || sameWorkerAs != null || !constructionMaterial.matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))
                    || locks.stream().anyMatch(key -> key == null || key.isBlank() || key.length() > 240)) {
                throw new IllegalArgumentException("Invalid project job");
            }
            needs = List.copyOf(needs);
            locks = Set.copyOf(locks);
        }
    }

    record Job(Work work, State state, int attempts, String worker, UUID lease, long expiresAt,
               String evidence, ChestObservation chest, ResourceSite resourceSite, Work gatheringAfterPickup) {
        Job(Work work, State state, int attempts, String worker, UUID lease, long expiresAt,
            String evidence, ChestObservation chest, ResourceSite resourceSite) {
            this(work, state, attempts, worker, lease, expiresAt, evidence, chest, resourceSite, null);
        }
        Job(Work work, State state, int attempts, String worker, UUID lease, long expiresAt,
            String evidence, ChestObservation chest) {
            this(work, state, attempts, worker, lease, expiresAt, evidence, chest, null);
        }
    }
    record ResourceSite(int x, int y, int z) {
        ResourceSite {
            if (x < -30_000_000 || x > 30_000_000 || z < -30_000_000 || z > 30_000_000 || y < -2048 || y > 2048) {
                throw new IllegalArgumentException("Invalid gathering site");
            }
        }
    }
    record FurnaceSite(ResourceSite target, ResourceSite stand) {}
    private record GatherSource(String resource, String variant, String item) {}
    private record GatherQuantity(Integer count, ProjectGather.Bounds exclude) {}
    record ChestReport(String location, Map<String, Integer> items, Integer free) {
        ChestReport(String location, Map<String, Integer> items) { this(location, items, null); }

        ChestReport {
            if (location == null || !location.matches("block:-?[0-9]+,-?[0-9]+,-?[0-9]+")
                    || items == null || items.size() > 54 || free != null && (free < 0 || free > 3456)
                    || items.entrySet().stream().anyMatch(item -> !item.getKey().matches("[a-z0-9_.-]+:[a-z0-9_./-]+")
                    || item.getValue() == null || item.getValue() < 1 || item.getValue() > 3456)
                    || items.values().stream().mapToInt(Integer::intValue).sum() > 3456) {
                throw new IllegalArgumentException("Invalid chest observation");
            }
            items = Map.copyOf(items);
        }
    }
    record ChestObservation(ChestReport report, long observedAt) {}
    record StockCarrier(String worker, ResourceSite position, Map<String, Integer> items) {}
    record Repeat(int batch, String item, String chest, int completed, ChestObservation lastStock,
                  boolean cancelled, int capacity) {
        Repeat(int batch, String item, String chest, int completed, ChestObservation lastStock, boolean cancelled) {
            this(batch, item, chest, completed, lastStock, cancelled, 1728);
        }

        int limit() { return capacity > 0 ? capacity : 1728; }
    }
    record Project(String id, String world, List<Job> jobs, Repeat repeat, String supplyChest,
                   Map<String, Integer> supplyRecoveries, Map<String, ResourceSite> contributionOrigins) {
        Project(String id, String world, List<Job> jobs, Repeat repeat, String supplyChest,
                Map<String, Integer> supplyRecoveries) {
            this(id, world, jobs, repeat, supplyChest, supplyRecoveries, Map.of());
        }

        Project {
            jobs = List.copyOf(jobs);
            supplyRecoveries = supplyRecoveries == null ? Map.of() : Map.copyOf(supplyRecoveries);
            contributionOrigins = contributionOrigins == null ? Map.of() : Map.copyOf(contributionOrigins);
        }

        Project withJobs(List<Job> updated) {
            return withRecovery(updated, supplyRecoveries);
        }

        Project withRecovery(List<Job> updated, Map<String, Integer> recovery) {
            return new Project(id, world, updated, repeat, supplyChest, recovery, contributionOrigins);
        }

        Project withRepeat(List<Job> updated, Repeat value) {
            return new Project(id, world, updated, value, supplyChest, supplyRecoveries, contributionOrigins);
        }

        Project withContribution(List<Job> updated, String key, int count, ResourceSite origin, int stock, int returnRevision) {
            var amounts = new HashMap<>(supplyRecoveries);
            var origins = new HashMap<>(contributionOrigins);
            if (count > 0) {
                amounts.put(key, count);
                amounts.put(key + ":stock", stock);
                if (returnRevision > 0) amounts.merge(key + ":route", returnRevision, Math::max);
            } else {
                amounts.remove(key);
                amounts.remove(key + ":stock");
            }
            if (origin != null) origins.put(key, origin);
            else origins.remove(key);
            return new Project(id, world, updated, repeat, supplyChest, amounts, origins);
        }
    }
    record Assignment(String project, String world, Job job, FuelUse fuelFor, List<ResourceSite> accessRoute,
                      int cargoCheckpoint, int previousCheckpointCargo, List<ResourceSite> peerStands, int flexibleStickCount) {
        Assignment {
            peerStands = peerStands == null ? List.of() : List.copyOf(peerStands);
            accessRoute = accessRoute == null ? List.of() : List.copyOf(accessRoute);
        }
        Assignment(String project, String world, Job job) { this(project, world, job, null, List.of(), 0, 0, List.of(), 0); }
    }
    record RouteBenchStock(String payload, String location, int reserve, Set<String> locks) {}
    record RouteToolDelivery(String recipient, ResourceSite position, String item, int previousCount, int craftTarget,
                             RouteBenchStock benchStock, int count, List<ResourceSite> waypoints, FieldForage.Source forage) {
        RouteToolDelivery {
            waypoints = waypoints == null ? List.of() : List.copyOf(waypoints);
        }
        RouteToolDelivery(String recipient, ResourceSite position, String item, int previousCount, int craftTarget,
                          RouteBenchStock benchStock, int count, List<ResourceSite> waypoints) {
            this(recipient, position, item, previousCount, craftTarget, benchStock, count, waypoints, null);
        }
        RouteToolDelivery(String recipient, ResourceSite position, String item, int previousCount, int craftTarget,
                          RouteBenchStock benchStock, int count) {
            this(recipient, position, item, previousCount, craftTarget, benchStock, count, List.of());
        }
        RouteToolDelivery(String recipient, ResourceSite position, String item, int previousCount, int craftTarget,
                          RouteBenchStock benchStock) {
            this(recipient, position, item, previousCount, craftTarget, benchStock, 1);
        }

        int quantity() { return Math.max(1, count); }
    }
    private final Map<UUID, Boolean> routeToolRequests = new HashMap<>();
    private final Map<UUID, List<ResourceSite>> mealRequests = new HashMap<>();
    private final Set<UUID> routeStickRequests = new HashSet<>();

    record FuelUse(String job, String recipe, String input, String expectedFuel, int count) {}
    private record SmeltFuel(String recipe, String input, String fuel, String plannedFuel, int count) {}
    record OwnedStation(String project, String job, String payload) {}
    record StalledStation(String project, Work placement, Work recipe) {}
    record BlockedDeposit(String project, Work work) {}
    private static final String OWNED_STATION_MISSING = "Owned station is missing";
    record OwnedPlacement(String project, String job, String payload) {}
    record CarriedSmelt(String project, Work work) {}
    record ReachableOre(String block, ResourceSite site, ResourceSite stand) {
        ReachableOre(String block, ResourceSite site) { this(block, site, null); }
    }
    record SurfaceGatherRecovery(String project, Work work, String pinnedWorker) {}
    record CarriedCraft(String project, Work work, String worker, UUID gatheringLease) {}
    record FailedWorkstationCraft(String project, Work work, String previousWorker) {}
    record BlockedAccess(String project, Work job, String builder, boolean replacementScaffold) {
        String repairId() { return job.id + (replacementScaffold ? "-v2" : ""); }
    }
    record ScaffoldClearance(String project, Work job) {}
    record LocalInspection(String project, Work job) {}
    record CleanupRecovery(String project, Work job, String placementPayload) {}
    record CleanupStep(CleanupRecovery request, ResourceSite stand) {}
    private static final String BATCH_ACTIVE = "Executing reserved batch";
    private static final String BATCH_RESERVED = "Reserved for batch";
    static final int MAX_BATCH_STEPS = 8;
    private static final java.util.regex.Pattern SCHEMATIC_PLACEMENT = java.util.regex.Pattern.compile("place-[0-9]+");
    private static final java.util.regex.Pattern SCAFFOLD_PLACEMENT = java.util.regex.Pattern.compile("place-access-(?:[0-9]+-)?[0-9]+");
    private static final java.util.regex.Pattern MANIFEST_PRODUCTION = java.util.regex.Pattern.compile(
            "stock-[0-9]{1,4}-([0-9]{1,4})-(?:gather|produce-[0-9]+)");
    private static final java.util.regex.Pattern PRODUCED_INVENTORY = java.util.regex.Pattern.compile(
            "Observed [0-9]+ ([a-z0-9_.-]+:[a-z0-9_./-]+) "
                    + "(?:in worker inventory|already carried by the worker|carried for replacement tools)");
    private record StationTarget(ProjectBlock.Position target, ProjectBlock.Position stand, String block) {}
    private record Board(int schema, Map<String, Project> projects) {}
    private record PickupTarget(String direction, String item, int stock) {}
    private record ToolRecipe(String recipe) {}
    private record InventoryRecipe(String recipe, Integer count, boolean inventory) {}
    private record StickPreparation(Job planks, Job sticks, int count) {}
    private enum CargoRecovery { ANY, CHECKPOINT, TOOL_FAILURE, CARRIED_GOAL }

    private static final Gson JSON = new Gson();
    private static final long LEASE_MS = 15_000;
    private static final int MAX_ATTEMPTS = 3;
    private static final int CONSTRUCTION_PICKUP_RETRY_RADIUS = 48;
    private static final int CONSTRUCTION_PICKUP_RETRY_CLIMB = 12;
    private static final int STOCK_RECOVERY_RADIUS = 64;
    private static final int PLACEMENT_HANDOFF_SEPARATION = 6;
    static final long PLACEMENT_HANDOFF_WINDOW_MS = 8_000;
    private static final long SUPPLIER_OFFLINE_MS = 60_000;
    private static final int MAX_SUPPLY_RECOVERIES = 2;
    private static final int MAX_PROJECTS = 32;
    private static final int MAX_DEPENDENCIES = 250_000;
    static final String FURNACE_BATCH_STAGED = "Full batch staged at the furnace";
    static final String LEASE_EXPIRED = "Worker lease expired";
    private static final String COORDINATOR_RESTARTED = "Coordinator restarted during work";
    private static final String GATHER_STOCK_CONFIRMED = "Gathering target confirmed by chest stock";
    private static final String GATHER_HANDOFF = "Gathering handoff to ";
    private static final String PREPARATION_STOCK_PICKUP = "Collecting available preparation stock";
    private static final String CARRIED_SMELT_ASSIGNED = "Assigned smelting to a worker with observed supplies";
    private static final String GATHER_REASSIGNED = "Gathering reassigned to a worker with cargo";
    private static final String CONTRIBUTION_ACTIVE = "Delivering a partial stock contribution";
    private static final String CONTRIBUTION_TRAVEL = "Traveling with a partial stock contribution";
    static final int STAGED_STOCK_RETURN_REVISION = 14;
    private static final int STOCK_CONTACT_RADIUS = 8;
    private static final String CONTRIBUTION_RETRY = "Partial deposit ended before chest observation";
    private static final String CONTRIBUTION_SETTLED = "Partial stock contribution settled";
    static final String CARGO_CHECKPOINT = "Banking a mining checkpoint";
    private static final int MINING_CARGO_LIMIT = 4;
    private static final int WOOD_CARGO_LIMIT = 16;
    private static final String CONSTRUCTION_PICKUP = "Collecting replacement materials for a nearby builder";
    static final String ALTERNATIVE_FUEL = "Using carried smelting fuel ";
    static final String PREPARED_COMPATIBLE_STICKS = "Prepared sticks from compatible wood";
    static final String PREPARED_REQUIRED_STICKS = "Prepared the required sticks";
    static final String TARGET_TIMEOUT = "Timed out approaching or changing the target";
    private static final String REPAIRED_STORAGE_INSPECTION = "inspect-repaired-storage";
    static final String PLACEMENT_REJECTED = "Placement was rejected at ";
    static final String GATHER_STALLED = "Gathering stalled without item or route progress";
    static final String GATHER_PICKUP_MISSED = "Mined block but did not collect the drop";
    static final String EXCAVATION_TOOL_NEEDED = "No suitable tool in inventory for ";
    static final String GATHER_TOOLS_NEEDED = "Gathering needs renewed tools";
    private static final String EXHAUSTED_TOOLS = GATHER_TOOLS_NEEDED + " after " + MAX_SUPPLY_RECOVERIES
            + " supply recoveries";
    private static final String RECOVERING_TOOLS = GATHER_TOOLS_NEEDED + "; reacquiring materials";
    private static final String RETAINED_TOOL_MATERIALS = "Preparing replacement tools from retained materials";
    private static final List<String> PICKAXE_TIERS = List.of("minecraft:wooden_pickaxe", "minecraft:stone_pickaxe",
            "minecraft:iron_pickaxe", "minecraft:diamond_pickaxe", "minecraft:netherite_pickaxe");
    private static final long STALLED_WORKER_COOLDOWN_MS = 30_000;
    private static final int GATHERING_RETRY_RADIUS = 64;
    private static final int GATHERING_RETRY_CLIMB = 12;
    private static final int FAILED_SITE_RADIUS = 12;
    private static final int DEEP_SITE_REUSE_RADIUS = 320;
    private static final int DEEP_SITE_DEPTH_MARGIN = 12;
    private static final int DEEP_SITE_WORK_RADIUS = 24;
    private static final long WORKER_RECONNECT_GRACE_MS = 30_000;
    private final Path journal;
    private final Path archive;
    private final Map<String, Long> workerSeen = new HashMap<>();
    private final Map<String, Long> safetyWaits = new HashMap<>();
    private final Set<String> unscopedWorkers = new HashSet<>();
    private final Set<UUID> restoredLeases = new HashSet<>();
    private Map<String, Project> projects;

    ProjectQueue(Path journal) throws IOException {
        this.journal = journal.toAbsolutePath();
        archive = this.journal.resolveSibling(this.journal.getFileName() + ".history");
        try {
            Board board = JSON.fromJson(Files.readString(this.journal), Board.class);
            if (board == null || board.schema != 1 || board.projects == null) {
                throw new IOException("Invalid project journal schema");
            }
            projects = new LinkedHashMap<>(board.projects);
            var upgraded = new LinkedHashMap<>(projects);
            boolean changed = false;
            for (var entry : projects.entrySet()) {
                var current = entry.getValue();
                var revised = parallelizeSavedManifest(releaseRebuiltFurnaces(current));
                if (revised != current) {
                    upgraded.put(entry.getKey(), revised);
                    changed = true;
                }
            }
            if (changed) persist(upgraded);
            for (var project : projects.values()) for (var job : project.jobs) {
                if (job.state == State.LEASED && job.lease != null) restoredLeases.add(job.lease);
            }
        } catch (NoSuchFileException ignored) {
            projects = new LinkedHashMap<>();
        } catch (JsonParseException | IllegalArgumentException error) {
            throw new IOException("Invalid project journal", error);
        }
    }

    synchronized List<Project> snapshot(long now) throws IOException {
        expire(now);
        return List.copyOf(projects.values());
    }

    private static Project releaseRebuiltFurnaces(Project project) {
        var jobs = new ArrayList<>(project.jobs);
        boolean changed = false;
        for (int i = 0; i < jobs.size(); i++) {
            var job = jobs.get(i);
            if (job.state != State.WAITING || job.evidence == null || !job.evidence.endsWith("; reacquiring materials")
                    || !resumesLoadedFurnace(job.work)) continue;
            jobs.set(i, new Job(rebuildSmeltingWork(job.work), job.state, job.attempts, job.worker, job.lease,
                    job.expiresAt, job.evidence, job.chest, job.resourceSite, job.gatheringAfterPickup));
            changed = true;
        }
        return changed ? project.withJobs(jobs) : project;
    }

    private static Work rebuildSmeltingWork(Work work) {
        var payload = JSON.fromJson(work.payload, com.google.gson.JsonObject.class);
        payload.remove("resumeLoadedFurnace");
        return work.withPayload(JSON.toJson(payload));
    }

    private static Work resetCarriedFuel(Work work) {
        if (work.kind != Kind.SMELT || !work.payload.contains("\"fuelChoices\"")) return work;
        var payload = JSON.fromJson(work.payload, com.google.gson.JsonObject.class);
        if (!payload.has("fuelChoices")) return work;
        payload.remove("fuelChoices");
        if (payload.has("plannedFuel")) payload.add("fuel", payload.remove("plannedFuel"));
        return work.withPayload(JSON.toJson(payload));
    }

    private static Project parallelizeSavedManifest(Project project) {
        if (!project.id.startsWith("manifest-") || project.supplyChest == null || project.repeat != null) return project;
        var jobs = new LinkedHashMap<String, Job>();
        project.jobs.forEach(job -> jobs.put(job.work.id, job));
        boolean changed = false;
        for (var deposit : project.jobs) {
            if (deposit.state != State.WAITING || deposit.work.needs.size() != 1 || deposit.work.sameWorkerAs == null
                    || !deposit.work.locks.contains(project.supplyChest)) continue;
            var target = transferTarget(deposit);
            if (target == null || !"DEPOSIT".equals(target.direction) || target.item == null) continue;
            var root = cargoRoot(jobs, deposit);
            if (root == null || root.work.kind != Kind.GATHER || root.state != State.WAITING) continue;
            for (String need : root.work.needs) {
                var earlier = jobs.get(need);
                var previous = transferTarget(earlier);
                if (previous == null || !"DEPOSIT".equals(previous.direction) || !target.item.equals(previous.item)
                        || previous.stock >= target.stock || !earlier.work.locks.contains(project.supplyChest)) continue;
                jobs.put(root.work.id, withNeeds(root, root.work.needs.stream().filter(id -> !id.equals(need)).toList()));
                jobs.put(deposit.work.id, withNeeds(deposit, List.of(deposit.work.sameWorkerAs, need)));
                changed = true;
                break;
            }
        }
        return changed ? project.withJobs(List.copyOf(jobs.values())) : project;
    }

    private static PickupTarget transferTarget(Job job) {
        return job != null && job.work.kind == Kind.TRANSFER ? JSON.fromJson(job.work.payload, PickupTarget.class) : null;
    }

    private static Job cargoRoot(Map<String, Job> jobs, Job job) {
        var stage = jobs.get(job.work.sameWorkerAs);
        while (stage != null && stage.work.sameWorkerAs != null) stage = jobs.get(stage.work.sameWorkerAs);
        return stage;
    }

    private static Job withNeeds(Job job, List<String> needs) {
        var w = job.work;
        var work = new Work(w.id, w.kind, w.payload, needs, w.locks, w.sameWorkerAs, w.cleanup, w.constructionMaterial);
        return new Job(work, job.state, job.attempts, job.worker, job.lease, job.expiresAt, job.evidence, job.chest, job.resourceSite);
    }

    /** Older planners included the table coordinates even for inventory-grid recipes. */
    synchronized void releasePortableCraftStations(String world, java.util.function.Predicate<String> fitsInventory)
            throws IOException {
        var next = new LinkedHashMap<>(projects);
        boolean changed = false;
        for (var project : projects.values()) {
            if (!world.equals(project.world) || cancelled(project)) continue;
            List<Job> updated = null;
            for (int i = 0; i < project.jobs.size(); i++) {
                var job = project.jobs.get(i);
                var work = job.work;
                if (job.state != State.WAITING || work.kind != Kind.CRAFT || work.locks.isEmpty()) continue;
                var location = JSON.fromJson(work.payload, StationTarget.class);
                if (location == null || !"minecraft:crafting_table".equals(location.block)
                        || location.stand == null || location.target == null) continue;
                var payload = JSON.fromJson(work.payload, com.google.gson.JsonObject.class);
                if (!payload.has("recipe") || !fitsInventory.test(payload.get("recipe").getAsString())) continue;
                var locks = new HashSet<>(work.locks);
                locks.removeAll(ProjectBlock.stationCells(location.target.checked(), location.stand.checked()));
                for (var key : List.of("target", "stand", "block", "properties", "face")) payload.remove(key);
                payload.addProperty("inventory", true);
                var portable = new Work(work.id, work.kind, JSON.toJson(payload), work.needs, locks, work.sameWorkerAs,
                        work.cleanup, work.constructionMaterial);
                if (updated == null) updated = new ArrayList<>(project.jobs);
                updated.set(i, new Job(portable, job.state, job.attempts, job.worker, job.lease, job.expiresAt,
                        job.evidence, job.chest, job.resourceSite, job.gatheringAfterPickup));
            }
            if (updated != null) {
                next.put(project.id, project.withJobs(updated));
                changed = true;
            }
        }
        if (changed) persist(next);
    }

    synchronized List<OwnedStation> ownedStations(String world) {
        var result = new ArrayList<OwnedStation>();
        for (var project : projects.values()) {
            if (!project.world.equals(world) || cancelled(project)
                    || project.jobs.stream().allMatch(job -> job.state == State.DONE)) continue;
            for (var job : project.jobs) {
                if (canRepairOwnedStation(project, job) && stationKey(job) != null) {
                    result.add(new OwnedStation(project.id, job.work.id, job.work.payload));
                }
            }
        }
        return result;
    }

    synchronized List<OwnedPlacement> ownedPlacements(String world) {
        var result = new ArrayList<OwnedPlacement>();
        for (var project : projects.values()) {
            if (!project.world.equals(world) || project.supplyChest == null || cancelled(project)
                    || project.jobs.stream().allMatch(job -> job.state == State.DONE)) continue;
            for (var job : project.jobs) {
                if (repairablePlacement(job)) result.add(new OwnedPlacement(project.id, job.work.id, job.work.payload));
            }
        }
        return result;
    }

    synchronized List<BlockedDeposit> blockedDepositStands(String world) {
        var result = new ArrayList<BlockedDeposit>();
        for (var project : projects.values()) {
            if (!world.equals(project.world) || project.supplyChest == null || project.repeat != null || cancelled(project)) {
                continue;
            }
            for (var job : project.jobs) {
                if (blockedDepositStand(project, job)) result.add(new BlockedDeposit(project.id, job.work));
            }
        }
        return result;
    }

    private static boolean blockedDepositStand(Project project, Job job) {
        return job != null && job.work.kind == Kind.TRANSFER && job.work.sameWorkerAs != null
                && job.state == State.WAITING && job.chest == null && job.attempts > 0
                && CONTRIBUTION_SETTLED.equals(job.evidence) && job.work.locks.contains(project.supplyChest)
                && depositTarget(job);
    }

    synchronized boolean installDepositStand(String world, BlockedDeposit request, ProjectBlock.Position replacement,
                                             long now) throws IOException {
        var project = projects.get(request.project);
        var deposit = find(project, request.work.id);
        if (project == null || !world.equals(project.world) || project.supplyChest == null || cancelled(project)
                || !blockedDepositStand(project, deposit) || !deposit.work.equals(request.work)) return false;
        var gather = find(project, deposit.work.sameWorkerAs);
        if (gather == null || gather.work.kind != Kind.GATHER || ownChestContributionBlocked(project, gather, deposit)) return false;
        var target = JSON.fromJson(deposit.work.payload, StationTarget.class);
        var block = target.target.checked();
        var original = target.stand.checked();
        var stand = replacement.checked();
        if (!project.supplyChest.equals(ProjectBlock.key(block))
                || stand.equals(original) || !ProjectBlock.validStand(block, stand)) return false;
        var work = withStorageStand(deposit.work, target, replacement);
        if (!Collections.disjoint(work.locks, leasedKeys(world, now))) return false;
        replace(project, new Job(work, State.WAITING, 1, null, null, 0, CONTRIBUTION_RETRY, null));
        return true;
    }

    private static Work withStorageStand(Work work, StationTarget target, ProjectBlock.Position replacement) {
        var block = target.target.checked();
        var payload = JSON.fromJson(work.payload, com.google.gson.JsonObject.class);
        var locks = new HashSet<>(work.locks);
        locks.removeAll(ProjectBlock.stationCells(block, target.stand.checked()));
        locks.addAll(ProjectBlock.stationCells(block, replacement.checked()));
        var partner = JSON.fromJson(payload.get("partner"), ProjectBlock.Position.class);
        if (partner != null) locks.add(ProjectBlock.key(partner.checked()));
        payload.add("stand", JSON.toJsonTree(replacement));
        return new Work(work.id, work.kind, payload.toString(), work.needs, locks, work.sameWorkerAs,
                work.cleanup, work.constructionMaterial);
    }

    synchronized List<BlockedAccess> blockedAccess(String world) {
        return blockedAccess(world, false);
    }

    synchronized List<BlockedAccess> blockedPlacementPoses(String world) {
        return blockedAccess(world, true);
    }

    synchronized List<BlockedAccess> blockedLocalHandoffs(String world) {
        var result = new ArrayList<BlockedAccess>();
        for (var project : projects.values()) {
            if (!project.world.equals(world) || project.supplyChest == null || cancelled(project)) continue;
            for (var job : project.jobs) {
                String id = job.work.id;
                if (job.state != State.FAILED || !placementApproachFailure(job)
                        || !project.supplyRecoveries.containsKey("pose-handoff:" + id)
                        || project.supplyRecoveries.containsKey("local-handoff:" + id)
                        || !("recovery-" + id + "-cargo").equals(job.work.sameWorkerAs)
                        || job.work.needs.stream().anyMatch(need -> find(project, need).state != State.DONE)) continue;
                var pickup = find(project, job.work.sameWorkerAs);
                if (pickup.worker != null && pickup.work.constructionMaterial != null) {
                    result.add(new BlockedAccess(project.id, job.work, pickup.worker, false));
                }
            }
        }
        return result;
    }

    synchronized boolean installLocalHandoff(String world, BlockedAccess request, Work replacement,
                                               String worker, int held, long now) throws IOException {
        var project = projects.get(request.project);
        if (held < 0 || request.builder.equalsIgnoreCase(worker)
                || !blockedLocalHandoffs(world).contains(request) || !replacement.id.equals(request.job.id)
                || !replacement.needs.equals(request.job.needs)
                || !Objects.equals(replacement.sameWorkerAs, request.job.sameWorkerAs)) return false;
        if (!availableProjectWorker(project, worker, now)) return false;
        var pickup = find(project, replacement.sameWorkerAs);
        String material = pickup.work.constructionMaterial;
        if (hasPendingDepositOf(world, worker, material)
                || pendingBuildMaterials(world, worker).contains(material)
                    && !recoveryPickupPrecedesReservations(project, pickup, worker)) return false;
        var freshPickup = held >= 1
                ? new Job(pickup.work, State.DONE, pickup.attempts, worker, null, 0,
                        "Observed carried material for the local placement", pickup.chest)
                : replacementConstructionPickup(project, pickup, worker, 1, held, now);
        if (freshPickup == null) return false;
        var waiting = find(project, replacement.id);
        var jobs = new ArrayList<>(project.jobs);
        jobs.set(jobs.indexOf(pickup), freshPickup);
        jobs.set(jobs.indexOf(waiting), new Job(replacement, State.WAITING, 0, null, null, 0,
                "Assigned to a builder for a new local approach", waiting.chest, waiting.resourceSite));
        var counts = new HashMap<>(project.supplyRecoveries);
        counts.put("local-handoff:" + replacement.id, 1);
        commit(project.withRecovery(jobs, counts));
        return true;
    }

    private List<BlockedAccess> blockedAccess(String world, boolean alternatePose) {
        var result = new ArrayList<BlockedAccess>();
        for (var project : projects.values()) {
            if (!project.world.equals(world) || project.supplyChest == null || project.repeat != null) continue;
            boolean activeCleanup = project.jobs.stream().anyMatch(job -> (job.state == State.LEASED || job.state == State.WAITING)
                    && job.work.id.startsWith("remove-access-repair-"));
            for (var job : project.jobs) {
                if (job.state != State.FAILED || !placementApproachFailure(job) || job.work.kind != Kind.BUILD
                        || !SCHEMATIC_PLACEMENT.matcher(job.work.id).matches() || job.work.sameWorkerAs == null
                        || job.work.needs.stream().anyMatch(id -> find(project, id).state != State.DONE)) continue;
                boolean replanned = project.supplyRecoveries.containsKey("pose:" + job.work.id);
                boolean priorScaffold = project.supplyRecoveries.containsKey("access:" + job.work.id);
                boolean replacement = !alternatePose && priorScaffold;
                if (alternatePose ? replanned : activeCleanup || replacement && (!replanned
                        || project.supplyRecoveries.containsKey("access:" + job.work.id + "-v2"))) continue;
                var cargo = find(project, job.work.sameWorkerAs);
                if (cargo.state == State.DONE && cargo.worker != null && cargo.work.constructionMaterial != null) {
                    result.add(new BlockedAccess(project.id, job.work, cargo.worker, replacement));
                }
            }
        }
        return result;
    }

    synchronized List<CleanupRecovery> failedScaffoldCleanups(String world) {
        var result = new ArrayList<CleanupRecovery>();
        for (var project : projects.values()) {
            if (!world.equals(project.world) || cancelled(project)) continue;
            var done = new HashSet<String>();
            for (var job : project.jobs) if (job.state == State.DONE) done.add(job.work.id);
            var blocked = blockedJobs(project);
            for (var job : project.jobs) {
                if (job.state != State.FAILED || job.work.cleanup == null
                        || !(TARGET_TIMEOUT.equals(job.evidence) || job.evidence != null
                            && job.evidence.startsWith(EXCAVATION_TOOL_NEEDED)
                            || "Target obstructed or out of reach from the approved stand".equals(job.evidence)
                            || "Invalid project job payload".equals(job.evidence)
                                && project.supplyRecoveries.containsKey("cleanup-pose:" + job.work.id))
                        || project.supplyRecoveries.getOrDefault("validated-cleanup-pose:" + job.work.id, 0) >= MAX_SUPPLY_RECOVERIES
                        || !done.containsAll(job.work.needs)
                        || !settled(job.work.cleanup.afterSettled, done, blocked)
                        || job.work.cleanup.alsoSettled.stream().anyMatch(id -> !settled(id, done, blocked))
                        || !ownsCobblestoneScaffold(project, job.work)) continue;
                var placement = find(project, job.work.needs.get(0));
                result.add(new CleanupRecovery(project.id, job.work, placement.work.payload));
            }
        }
        return result;
    }

    private static boolean ownsCobblestoneScaffold(Project project, Work cleanup) {
        var placement = find(project, cleanup.needs.get(0));
        var expected = JSON.fromJson(cleanup.payload, StationTarget.class);
        if (expected == null || expected.target == null || !"minecraft:cobblestone".equals(expected.block)
                || !cleanup.cleanup.site.equals(ProjectBlock.key(expected.target.checked()))
                || placement.work.kind != Kind.BUILD) return false;
        var placed = JSON.fromJson(placement.work.payload, StationTarget.class);
        return placed != null && expected.target.equals(placed.target) && expected.block.equals(placed.block);
    }

    synchronized boolean recoverScaffoldCleanup(String world, CleanupRecovery request, ResourceSite stand,
                                                String worker, long now) throws IOException {
        if (!failedScaffoldCleanups(world).contains(request)) return false;
        var project = projects.get(request.project);
        if (!availableProjectWorker(project, worker, now)) return false;
        var current = find(project, request.job.id);
        var work = scaffoldRecoveryWork(project, current, stand);
        if (work == null) return false;
        var lease = new Job(work, State.LEASED, current.attempts + 1, worker, UUID.randomUUID(),
                now + LEASE_MS, "Assigned scaffold cleanup from reachable footing", null);
        var counts = new HashMap<>(project.supplyRecoveries);
        counts.merge("validated-cleanup-pose:" + work.id, 1, Integer::sum);
        commit(project.withRecovery(project.jobs.stream().map(job -> job == current ? lease : job).toList(), counts));
        return true;
    }

    private Work scaffoldRecoveryWork(Project project, Job current, ResourceSite stand) {
        var payload = JSON.fromJson(current.work.payload, com.google.gson.JsonObject.class);
        var target = JSON.fromJson(current.work.payload, StationTarget.class).target.checked();
        if (!ProjectBlock.validStand(target, new net.minecraft.util.math.BlockPos(stand.x, stand.y, stand.z))) return null;
        payload.add("stand", JSON.toJsonTree(stand));
        var locks = new HashSet<>(current.work.locks);
        for (int y = stand.y - 1; y <= stand.y + 1; y++) locks.add("block:" + stand.x + "," + y + "," + stand.z);
        for (var other : projects.values()) {
            if (!project.world.equals(other.world)) continue;
            if (!Collections.disjoint(locks, temporaryFooting(other.id)) && !other.id.equals(project.id)) return null;
            if (other.jobs.stream().anyMatch(job -> holdsWorkLocks(job)
                    && !Collections.disjoint(locks, job.work.locks))) return null;
        }
        return new Work(current.work.id, current.work.kind, JSON.toJson(payload), current.work.needs,
                locks, null, current.work.cleanup);
    }

    synchronized int recoverScaffoldBatch(String world, List<CleanupStep> steps, String worker, long now) throws IOException {
        if (steps.isEmpty() || steps.size() > MAX_BATCH_STEPS) return 0;
        var project = projects.get(steps.get(0).request.project);
        if (project == null || !availableProjectWorker(project, worker, now)) return 0;
        var candidates = new HashMap<String, Work>();
        var ready = Set.copyOf(failedScaffoldCleanups(world));
        for (var step : steps) {
            if (!project.id.equals(step.request.project) || !ready.contains(step.request)) continue;
            var job = find(project, step.request.job.id);
            var work = scaffoldRecoveryWork(project, job, step.stand);
            if (work != null) candidates.put(work.id, work);
        }
        if (candidates.size() < 2) return 0;
        var token = UUID.randomUUID();
        var jobs = new ArrayList<Job>();
        var counts = new HashMap<>(project.supplyRecoveries);
        boolean first = true;
        for (var job : project.jobs) {
            var work = candidates.get(job.work.id);
            if (work == null) {
                jobs.add(job);
            } else {
                jobs.add(new Job(work, State.LEASED, job.attempts + (first ? 1 : 0), worker, token,
                        now + LEASE_MS, first ? BATCH_ACTIVE : BATCH_RESERVED, job.chest));
                if (first) counts.merge("validated-cleanup-pose:" + work.id, 1, Integer::sum);
                first = false;
            }
        }
        commit(project.withRecovery(jobs, counts));
        return candidates.size();
    }

    synchronized Assignment batchContinuation(String projectId, UUID token, long now) {
        var project = projects.get(projectId);
        if (project == null || cancelled(project)) return null;
        for (var job : project.jobs) {
            if (BATCH_ACTIVE.equals(job.evidence) && owns(job, token, now)) return assignment(project, job);
        }
        return null;
    }

    private static Job releasedBatchStep(Job job) {
        return new Job(job.work, State.FAILED, job.attempts, null, null, 0, TARGET_TIMEOUT, job.chest);
    }

    private boolean finishBatchStep(Project project, Job current, boolean success, String evidence, long now) throws IOException {
        var jobs = new ArrayList<Job>();
        var counts = new HashMap<>(project.supplyRecoveries);
        boolean promote = success;
        for (var job : project.jobs) {
            if (job == current) {
                jobs.add(success ? new Job(job.work, State.DONE, job.attempts, job.worker, job.lease, 0, evidence, job.chest)
                        : new Job(job.work, State.FAILED, job.attempts, null, null, 0, evidence, job.chest));
            } else if (BATCH_RESERVED.equals(job.evidence) && current.lease.equals(job.lease)) {
                if (promote) {
                    jobs.add(new Job(job.work, State.LEASED, job.attempts + 1, job.worker, job.lease,
                            now + LEASE_MS, BATCH_ACTIVE, job.chest));
                    counts.merge("validated-cleanup-pose:" + job.work.id, 1, Integer::sum);
                    promote = false;
                } else {
                    jobs.add(success ? new Job(job.work, State.LEASED, job.attempts, job.worker, job.lease,
                            now + LEASE_MS, BATCH_RESERVED, job.chest) : releasedBatchStep(job));
                }
            } else jobs.add(job);
        }
        commit(project.withRecovery(jobs, counts));
        restoredLeases.remove(current.lease);
        markAssignmentSeen(project, current.worker, now);
        return true;
    }

    synchronized Set<String> temporaryFooting(String projectId) {
        var project = projects.get(projectId);
        if (project == null) return Set.of();
        var cells = new HashSet<String>();
        for (var job : project.jobs) {
            if (job.work.cleanup != null && job.state != State.DONE) cells.add(job.work.cleanup.site);
        }
        return cells;
    }

    synchronized boolean installPlacementPose(String world, BlockedAccess request, Work replacement,
                                              int held, long now) throws IOException {
        var project = projects.get(request.project);
        if (!blockedPlacementPoses(world).contains(request) || !replacement.id.equals(request.job.id)
                || !replacement.needs.equals(request.job.needs)
                || !Objects.equals(replacement.sameWorkerAs, request.job.sameWorkerAs) || held < 0) return false;
        var waiting = find(project, request.job.id);
        var pickup = find(project, waiting.work.sameWorkerAs);
        var batch = project.jobs.stream().filter(job -> job.state != State.DONE
                && pickup.work.id.equals(job.work.sameWorkerAs)).toList();
        if (batch.stream().anyMatch(job -> job.state == State.LEASED)) return false;
        var freshPickup = held >= batch.size() ? pickup
                : replacementConstructionPickup(project, pickup, request.builder, batch.size(), held, now);
        if (freshPickup == null) return false;
        var jobs = new ArrayList<>(project.jobs);
        jobs.set(jobs.indexOf(pickup), freshPickup);
        jobs.set(jobs.indexOf(waiting), new Job(replacement, State.WAITING, 0, null, null, 0,
                "Retrying placement from a newly observed approach", waiting.chest, waiting.resourceSite));
        var recoveries = new HashMap<>(project.supplyRecoveries);
        recoveries.put("pose:" + waiting.work.id, 1);
        commit(project.withRecovery(jobs, recoveries));
        return true;
    }

    synchronized ProjectBlock.Position obstructedPlacement(String world, String worker, List<ResourceSite> occupied, long now) {
        if (!validId(worker) || occupied == null || occupied.isEmpty() || occupied.size() > 12
                || occupied.stream().anyMatch(Objects::isNull)) return null;
        for (var project : projects.values()) {
            if (project.jobs.stream().anyMatch(job -> workerCommittedToLease(job, worker) && job.expiresAt > now)) return null;
        }
        for (var project : projects.values()) {
            if (!project.world.equals(world) || cancelled(project)) continue;
            for (var job : project.jobs) {
                if (job.state != State.LEASED || job.work.kind != Kind.BUILD || job.expiresAt <= now
                        || BATCH_RESERVED.equals(job.evidence)) continue;
                var placement = JSON.fromJson(job.work.payload, StationTarget.class);
                if (placement == null || placement.target == null) continue;
                var target = placement.target.checked();
                if (occupied.contains(new ResourceSite(target.getX(), target.getY(), target.getZ()))) {
                    return placement.target;
                }
            }
        }
        return null;
    }

    synchronized Set<String> accessReservations(String world) {
        var reserved = new HashSet<String>();
        for (var project : projects.values()) {
            if (project.world.equals(world)) {
                for (var job : project.jobs) {
                    // Finished jobs no longer need their former standing and interaction space.
                    if (job.state == State.WAITING || job.state == State.LEASED) {
                        reserved.addAll(job.work.locks);
                    } else if (job.work.kind == Kind.BUILD && SCHEMATIC_PLACEMENT.matcher(job.work.id).matches()) {
                        var placement = JSON.fromJson(job.work.payload, StationTarget.class);
                        if (placement != null && placement.target != null) {
                            reserved.add(ProjectBlock.key(placement.target.checked()));
                        }
                    }
                }
            }
        }
        return reserved;
    }

    synchronized List<LocalInspection> localInspections(String world) {
        var result = new ArrayList<LocalInspection>();
        var writes = activeInspectionWrites(world);
        for (var project : projects.values()) {
            if (!project.world.equals(world) || cancelled(project)) continue;
            for (var job : project.jobs) {
                if (localInspectionReady(project, job, writes)) result.add(new LocalInspection(project.id, job.work));
            }
        }
        return result;
    }

    synchronized boolean confirmLocalInspection(String world, LocalInspection check, String evidence) throws IOException {
        var project = projects.get(check.project);
        if (project == null || !world.equals(project.world) || cancelled(project)) return false;
        var job = find(project, check.job.id);
        if (job == null || !job.work.equals(check.job) || !localInspectionReady(project, job, activeInspectionWrites(world))) {
            return false;
        }
        replace(project, new Job(job.work, State.DONE, job.attempts, null, null, 0, evidence, null));
        restoredLeases.remove(job.lease);
        return true;
    }

    private Set<String> activeInspectionWrites(String world) {
        var writes = new HashSet<String>();
        for (var project : projects.values()) {
            if (!world.equals(project.world)) continue;
            for (var job : project.jobs) {
                if (job.state == State.LEASED && (job.work.kind == Kind.BUILD || job.work.kind == Kind.EXCAVATE
                        || job.work.kind == Kind.FILL_BUCKETS || job.work.kind == Kind.SMELT)) {
                    writes.addAll(job.work.locks);
                }
            }
        }
        return writes;
    }

    private static boolean localInspectionReady(Project project, Job job, Set<String> writes) {
        return job.work.kind == Kind.INSPECT && job.state != State.DONE && job.work.sameWorkerAs == null
                && Collections.disjoint(job.work.locks, writes)
                && job.work.needs.stream().allMatch(need -> find(project, need).state == State.DONE)
                && project.jobs.stream().noneMatch(other -> job.work.id.equals(other.work.sameWorkerAs));
    }

    synchronized List<ScaffoldClearance> scaffoldClearances(String world) {
        var ready = new ArrayList<ScaffoldClearance>();
        var writes = activeInspectionWrites(world);
        for (var project : projects.values()) {
            if (!project.world.equals(world) || cancelled(project)) continue;
            for (var job : project.jobs) {
                if (scaffoldClearanceReady(project, job, writes)) ready.add(new ScaffoldClearance(project.id, job.work));
            }
        }
        return ready;
    }

    synchronized boolean confirmScaffoldClearance(String world, ScaffoldClearance check, String evidence) throws IOException {
        var project = projects.get(check.project);
        if (project == null || !world.equals(project.world) || cancelled(project)) return false;
        var current = find(project, check.job.id);
        if (current == null || !current.work.equals(check.job)
                || !scaffoldClearanceReady(project, current, activeInspectionWrites(world))) return false;
        replace(project, new Job(current.work, State.DONE, current.attempts, null, null, 0, evidence, null));
        restoredLeases.remove(current.lease);
        return true;
    }

    private static boolean scaffoldClearanceReady(Project project, Job job, Set<String> writes) {
        String prefix = "check-access-";
        if (job.work.kind != Kind.VERIFY || job.state == State.DONE || job.work.sameWorkerAs != null
                || !job.work.id.startsWith(prefix) || !job.work.needs.stream().allMatch(need -> find(project, need).state == State.DONE)) {
            return false;
        }
        var placement = find(project, "place-access-" + job.work.id.substring(prefix.length()));
        if (placement == null || placement.work.kind != Kind.BUILD || !placement.work.needs.contains(job.work.id)
                || project.jobs.stream().anyMatch(other -> job.work.id.equals(other.work.sameWorkerAs))) return false;
        var check = JSON.fromJson(job.work.payload, StationTarget.class);
        var build = JSON.fromJson(placement.work.payload, StationTarget.class);
        return check != null && check.target != null && "minecraft:air".equals(check.block)
                && build != null && "minecraft:cobblestone".equals(build.block) && check.target.equals(build.target)
                && !writes.contains(ProjectBlock.key(check.target.checked()));
    }

    synchronized boolean installAccess(String world, BlockedAccess request, StructureProject.AccessRepair repair,
                                       long now) throws IOException {
        var project = projects.get(request.project);
        var waiting = find(project, request.job.id);
        if (waiting == null || !waiting.work.equals(request.job) || !blockedAccess(world).contains(request)
                || project.jobs.size() + repair.before().size() + repair.cleanup().size() >= MAX_JOBS
                || projects.values().stream().anyMatch(other -> other != project && other.world.equals(world)
                    && project.supplyChest.equals(reservedStorage(other)))) return false;
        var cargo = find(project, waiting.work.sameWorkerAs);
        var stockByChest = new HashMap<String, ChestObservation>();
        collectChestStock(world, project, stockByChest);
        var stock = stockByChest.get(project.supplyChest);
        String item = "minecraft:cobblestone";
        if (stock == null || stockCount(stock.report, item) < repair.stone()
                || item.equals(cargo.work.constructionMaterial)
                || pendingBuildMaterials(world, request.builder).contains(item)
                || hasPendingDepositOf(world, request.builder, item)) return false;
        for (var job : project.jobs) {
            if (job.work.kind != Kind.TRANSFER || !job.work.locks.contains(project.supplyChest)) continue;
            var transfer = transferTarget(job);
            if (transfer != null && ("VERIFY_STOCK".equals(transfer.direction)
                    || job.state != State.DONE && ("TAKE".equals(transfer.direction) || "WITHDRAW".equals(transfer.direction)))
                    && (transfer.item == null || transfer.item.equals(item))) return false;
        }
        var payload = JSON.fromJson(cargo.work.payload, com.google.gson.JsonObject.class);
        payload.addProperty("item", item);
        payload.addProperty("direction", "TAKE");
        payload.addProperty("stock", repair.stone());
        var pickup = new Work("repair-" + request.repairId() + "-stock", Kind.TRANSFER, JSON.toJson(payload),
                cargo.work.needs, cargo.work.locks, null, null, item);
        var jobs = new ArrayList<>(project.jobs);
        int index = jobs.indexOf(waiting);
        jobs.set(index, new Job(repair.placement(), State.WAITING, 0, null, null, 0,
                "Waiting for temporary scaffold", waiting.chest, waiting.resourceSite));
        jobs.add(index++, new Job(pickup, State.WAITING, 0, request.builder, null,
                now + LEASE_MS, CONSTRUCTION_PICKUP, null));
        for (var work : repair.before()) jobs.add(index++, new Job(work, State.WAITING, 0, null, null, 0, null, null));
        for (var work : repair.cleanup()) jobs.add(new Job(work, State.WAITING, 0, null, null, 0, null, null));
        var counts = new HashMap<>(project.supplyRecoveries);
        counts.put("access:" + request.repairId(), 1);
        commit(project.withRecovery(jobs, counts));
        return true;
    }

    private static boolean repairablePlacement(Job job) {
        return job != null && job.state == State.DONE && job.work.kind == Kind.BUILD && job.work.sameWorkerAs != null
                && SCHEMATIC_PLACEMENT.matcher(job.work.id).matches();
    }

    synchronized boolean repairMissingPlacement(String world, String projectId, String jobId) throws IOException {
        var project = projects.get(projectId);
        var lost = find(project, jobId);
        if (project == null || !world.equals(project.world) || project.supplyChest == null || cancelled(project)
                || !repairablePlacement(lost)
                || project.jobs.stream().anyMatch(job -> job.state == State.LEASED && job.work.needs.contains(jobId))) return false;
        var repairCounts = new HashMap<>(project.supplyRecoveries);
        String key = "placement:" + jobId;
        int repairs = repairCounts.getOrDefault(key, 0);
        if (repairs >= MAX_SUPPLY_RECOVERIES) return false;
        var jobs = new ArrayList<Job>();
        for (var job : project.jobs) {
            if (job == lost || job.state == State.FAILED && job.work.kind == Kind.BUILD
                    && job.work.needs.contains(jobId) && placementApproachFailure(job)) {
                job = new Job(job.work, State.WAITING, 0, null, null, 0,
                        job == lost ? "Previously built block is missing" : "Waiting for missing support to be rebuilt",
                        job.chest, job.resourceSite);
            }
            jobs.add(job);
        }
        repairCounts.put(key, repairs + 1);
        commit(project.withRecovery(jobs, repairCounts));
        return true;
    }

    synchronized boolean restoreOwnedStation(String world, String projectId, String jobId) throws IOException {
        return restoreOwnedStation(world, projectId, jobId, List.of());
    }

    private static String stationRepairKey(Job job) { return "station-repair:" + job.work.id; }

    synchronized boolean refreshUnderfilledStockGather(String world,
                                                      java.util.function.ToIntBiFunction<String, String> heldCount) throws IOException {
        for (var project : projects.values()) {
            if (!world.equals(project.world) || project.supplyChest == null || project.repeat != null || cancelled(project)) continue;
            var stock = new HashMap<String, ChestObservation>();
            collectChestStock(world, project, stock);
            var observation = stock.get(project.supplyChest);
            if (observation == null) continue;
            for (var gather : project.jobs) {
                if (gather.work.kind != Kind.GATHER || gather.state != State.DONE || gather.work.sameWorkerAs != null
                        || gather.worker == null) continue;
                var deposit = contributionDeposit(project, gather);
                if (deposit == null || !deposit.work.locks.contains(project.supplyChest)
                        || !depositPrerequisitesReady(project, gather, deposit)
                        || project.jobs.stream().anyMatch(job -> job != deposit && job.work.needs.contains(gather.work.id))) continue;
                var target = transferTarget(deposit);
                var source = gatherSource(gather.work.payload);
                if (target == null || source == null || !source.item.equals(target.item)) continue;
                var payload = JSON.fromJson(gather.work.payload, com.google.gson.JsonObject.class);
                var count = payload.get("count");
                int missing = Math.min(ProjectGather.MAX_COUNT, target.stock - stockCount(observation.report, target.item));
                if (count == null || count.isJsonNull() || missing <= count.getAsInt()) continue;
                int held = heldCount.applyAsInt(gather.worker, target.item);
                if (held < 0 || held >= missing) continue;

                payload.addProperty("count", missing);
                var refill = freshStockWork(gather.work.withPayload(JSON.toJson(payload)));
                var waiting = new Job(deposit.work, State.WAITING, deposit.attempts, null, null,
                        deposit.expiresAt, CONTRIBUTION_SETTLED, observation);
                var jobs = project.jobs.stream().map(job -> job == gather ? refill : job == deposit ? waiting : job).toList();
                commit(project.withJobs(jobs));
                return true;
            }
        }
        return false;
    }

    synchronized boolean reopenLostManifestStock(String world, long now) throws IOException {
        for (var project : projects.values()) {
            if (!world.equals(project.world) || project.supplyChest == null || project.repeat != null || cancelled(project)) continue;
            var storage = find(project, "setup-storage");
            if (storage == null || storage.state != State.DONE || !project.supplyChest.equals(stationKey(storage))
                    || !project.supplyRecoveries.containsKey(stationRepairKey(storage))
                    || leasedKeys(world, now).contains(project.supplyChest)) continue;
            if (projects.values().stream().anyMatch(other -> other != project && world.equals(other.world)
                    && project.supplyChest.equals(reservedStorage(other)))) continue;
            var pendingVerifications = project.jobs.stream().filter(verify -> {
                if (verify.work.kind != Kind.TRANSFER || verify.state != State.WAITING
                        || !verify.work.locks.contains(project.supplyChest)) return false;
                var target = transferTarget(verify);
                return target != null && "VERIFY_STOCK".equals(target.direction) && target.item != null;
            }).toList();
            if (pendingVerifications.isEmpty()) continue;
            var observed = project.jobs.stream().filter(job -> job.work.kind == Kind.TRANSFER && job.chest != null
                            && job.chest.observedAt >= 1 && project.supplyChest.equals(job.chest.report.location))
                    .max(Comparator.comparingLong(job -> job.chest.observedAt)).orElse(null);
            if (observed == null) {
                if (requestRepairedStorageInspection(project, storage)) return true;
                continue;
            }
            var access = JSON.fromJson(observed.work.payload, StationTarget.class);
            if (access == null || access.target == null || access.stand == null
                    || !project.supplyChest.equals(ProjectBlock.key(access.target.checked()))
                    || !ProjectBlock.validStand(access.target.checked(), access.stand.checked())) continue;
            for (var verify : pendingVerifications) {
                var target = transferTarget(verify);
                int current = stockCount(observed.chest.report, target.item);
                if (current < target.stock && reopenLostManifestStock(project, verify, target, current, access.stand)) return true;
            }
        }
        return false;
    }

    private boolean requestRepairedStorageInspection(Project project, Job storage) throws IOException {
        if (project.jobs.size() >= MAX_JOBS || find(project, REPAIRED_STORAGE_INSPECTION) != null) return false;
        var location = JSON.fromJson(storage.work.payload, StationTarget.class);
        if (location.target == null || location.stand == null
                || !ProjectBlock.validStand(location.target.checked(), location.stand.checked())) return false;
        var payload = JSON.fromJson(storage.work.payload, com.google.gson.JsonObject.class);
        payload.addProperty("direction", "INSPECT");
        var locks = Set.copyOf(ProjectBlock.stationCells(location.target.checked(), location.stand.checked()));
        var inspect = new Work(REPAIRED_STORAGE_INSPECTION, Kind.TRANSFER, JSON.toJson(payload),
                List.of(storage.work.id), locks);
        var jobs = new ArrayList<>(project.jobs);
        jobs.add(freshStockWork(inspect));
        commit(project.withJobs(jobs));
        return true;
    }

    private boolean reopenLostManifestStock(Project project, Job verify, PickupTarget target, int current,
                                            ProjectBlock.Position stand) throws IOException {
        var deposits = new HashSet<Job>();
        boolean finalDeposit = false;
        for (var job : project.jobs) {
            if (!job.work.locks.contains(project.supplyChest) || job.work.sameWorkerAs == null) continue;
            var transfer = transferTarget(job);
            if (transfer == null || !"DEPOSIT".equals(transfer.direction) || !target.item.equals(transfer.item)
                    || transfer.stock <= current || transfer.stock > target.stock) continue;
            if (job.state != State.DONE || job.chest != null) return false;
            deposits.add(job);
            finalDeposit |= transfer.stock == target.stock && verify.work.needs.contains(job.work.id);
        }
        if (!finalDeposit) return false;
        var production = new HashSet<String>();
        for (var deposit : deposits) {
            for (var stage = find(project, deposit.work.sameWorkerAs); stage != null; stage = find(project, stage.work.sameWorkerAs)) {
                if (stage.state != State.DONE || stage.work.kind != Kind.GATHER && !productionWork(stage.work)) return false;
                production.add(stage.work.id);
            }
        }
        if (project.jobs.stream().anyMatch(job -> !deposits.contains(job) && !production.contains(job.work.id)
                && job.work.needs.stream().anyMatch(production::contains))) return false;
        var jobs = project.jobs.stream().map(job -> {
            if (production.contains(job.work.id)) return freshStockWork(job.work);
            if (job != verify && !deposits.contains(job)) return job;
            var location = JSON.fromJson(job.work.payload, StationTarget.class);
            return freshStockWork(withStorageStand(job.work, location, stand));
        }).toList();
        commit(project.withJobs(jobs));
        return true;
    }

    private static boolean canRepairOwnedStation(Project project, Job job) {
        if (job.state == State.DONE) return true;
        if (job.state != State.FAILED || project.supplyRecoveries.containsKey(stationRepairKey(job))) return false;
        if ((OWNED_STATION_MISSING + " after " + MAX_SUPPLY_RECOVERIES + " supply recoveries").equals(job.evidence)) {
            return true;
        }
        if (job.evidence == null || !job.evidence.startsWith("Missing material ") || stationKey(job) == null) return false;
        var target = JSON.fromJson(job.work.payload, StationTarget.class);
        return ("Missing material " + target.block).equals(job.evidence);
    }

    synchronized List<StalledStation> stalledStations(String world) {
        var result = new ArrayList<StalledStation>();
        for (var project : projects.values()) {
            if (!world.equals(project.world) || cancelled(project)) continue;
            for (var placement : project.jobs) {
                var recipe = stalledStationRecipe(project, placement);
                if (recipe != null) result.add(new StalledStation(project.id, placement.work, recipe.work));
            }
        }
        return result;
    }

    private static Job stalledStationRecipe(Project project, Job placement) {
        if (placement == null || placement.state != State.FAILED || !TARGET_TIMEOUT.equals(placement.evidence)
                || stationKey(placement) == null || project.supplyRecoveries.containsKey(stationHandoffKey(placement))) return null;
        var recipe = find(project, placement.work.sameWorkerAs);
        if (recipe == null || recipe.state != State.DONE || recipe.work.kind != Kind.CRAFT
                || placement.work.needs.stream().anyMatch(id -> find(project, id).state != State.DONE)
                || !privatePreparationReady(project, placement, Set.of(recipe.work.id))) return null;
        var target = JSON.fromJson(placement.work.payload, StationTarget.class);
        var craft = JSON.fromJson(recipe.work.payload, InventoryRecipe.class);
        return craft != null && target.block.equals(craft.recipe) && Integer.valueOf(1).equals(craft.count) ? recipe : null;
    }

    private static String stationHandoffKey(Job placement) { return "station-handoff:" + placement.work.id; }

    synchronized boolean handoffStalledStation(String world, StalledStation request, ProjectBlock.Position stand, String worker,
                                                boolean carriesStation, Set<String> ingredients, long now) throws IOException {
        var project = projects.get(request.project);
        if (project == null || !world.equals(project.world) || cancelled(project) || !availableProjectWorker(project, worker, now)) {
            return false;
        }
        var placement = find(project, request.placement.id);
        var recipe = stalledStationRecipe(project, placement);
        if (recipe == null || !request.placement.equals(placement.work) || !request.recipe.equals(recipe.work)) return false;
        if (project.supplyChest != null && reservedStorage(project) == null
                && projects.values().stream().anyMatch(other -> other != project && world.equals(other.world)
                        && project.supplyChest.equals(reservedStorage(other)))) return false;
        var target = JSON.fromJson(placement.work.payload, StationTarget.class);
        if (!ProjectBlock.validStand(target.target.checked(), stand.checked())) return false;
        var updatedPlacement = stand.equals(target.stand) ? placement.work : withStorageStand(placement.work, target, stand);
        if (!Collections.disjoint(updatedPlacement.locks, leasedKeys(world, now))) return false;
        var supplies = carriesStation ? Set.of(target.block) : ingredients;
        if (supplies.isEmpty() || !Collections.disjoint(supplies, pendingBuildMaterials(world, worker))
                || supplies.stream().anyMatch(item -> hasPendingDepositOf(world, worker, item))) return false;

        var jobs = new ArrayList<>(project.jobs);
        if (carriesStation) {
            jobs.set(jobs.indexOf(recipe), new Job(recipe.work, State.DONE, recipe.attempts, worker, null, 0,
                    "Observed the station block already carried by the local builder", recipe.chest, recipe.resourceSite));
        } else {
            var input = find(project, recipe.work.sameWorkerAs);
            if (input == null || input.state != State.DONE || !privatePreparationReady(project, recipe, Set.of(input.work.id))) {
                return false;
            }
            jobs.set(jobs.indexOf(input), new Job(input.work, State.DONE, input.attempts, worker, null, 0,
                    "Preparation satisfied by observed station ingredients", input.chest, input.resourceSite));
            jobs.set(jobs.indexOf(recipe), freshStockWork(recipe.work));
        }
        jobs.set(jobs.indexOf(placement), freshStockWork(updatedPlacement));
        var recoveries = new HashMap<>(project.supplyRecoveries);
        recoveries.put(stationHandoffKey(placement), 1);
        commit(project.withRecovery(jobs, recoveries));
        return true;
    }

    synchronized boolean restoreOwnedStation(String world, String projectId, String jobId, List<Work> footing) throws IOException {
        var project = projects.get(projectId);
        var station = find(project, jobId);
        String key = station == null ? null : stationKey(station);
        if (project == null || !project.world.equals(world) || cancelled(project)
                || key == null || !canRepairOwnedStation(project, station) || project.jobs.size() + footing.size() > MAX_JOBS) return false;
        var jobs = new HashMap<String, Job>();
        project.jobs.forEach(job -> jobs.put(job.work.id, job));
        var recipe = jobs.get(station.work.sameWorkerAs);
        if (recipe == null || recipe.state != State.DONE) return false;
        var revised = new ArrayList<Job>();
        var recoveries = new HashMap<>(project.supplyRecoveries);
        for (var job : project.jobs) {
            if (key.equals(project.supplyChest) && job.work.id.equals(REPAIRED_STORAGE_INSPECTION)) continue;
            var work = job.work;
            if (job == station && !footing.isEmpty()) {
                for (var step : footing) {
                    if (jobs.containsKey(step.id) || !jobs.keySet().containsAll(step.needs)) return false;
                    var ready = new Job(step, State.WAITING, 0, null, null, 0, null, null);
                    jobs.put(step.id, ready);
                    revised.add(ready);
                }
                var needs = new ArrayList<>(work.needs);
                needs.add(footing.get(footing.size() - 1).id);
                var updated = new Work(work.id, work.kind, work.payload, needs, work.locks, work.sameWorkerAs,
                        work.cleanup, work.constructionMaterial);
                station = new Job(updated, job.state, job.attempts, job.worker, job.lease, job.expiresAt,
                        job.evidence, job.chest, job.resourceSite);
                job = station;
            } else if (job.state == State.FAILED && work.locks.contains(key) && stationFailure(job)) {
                job = new Job(work, State.WAITING, 0, null, null, 0, "Waiting for station repair", job.chest, job.resourceSite);
            }
            if (job != station && job.chest != null && key.equals(job.chest.report.location)) {
                job = new Job(work, job.state, job.attempts, job.worker, job.lease, job.expiresAt,
                        job.evidence, null, job.resourceSite, job.gatheringAfterPickup);
            }
            if (work.locks.contains(key)) recoveries.remove(rebuiltStorageRetryKey(job));
            jobs.put(work.id, job);
            revised.add(job);
        }
        return rewindSupply(project.withRecovery(revised, recoveries), station, recipe, jobs, OWNED_STATION_MISSING, null);
    }

    synchronized boolean reuseCarriedStationWood(String world, String worker, Map<String, Integer> inventory, long now,
                                                  java.util.function.ToIntBiFunction<String, String> held) throws IOException {
        var logs = ResourceCatalog.blocks("any_logs", "both").stream()
                .filter(log -> inventory.getOrDefault(log, 0) > 0).toList();
        if (logs.isEmpty()) return false;
        for (var project : projects.values()) {
            if (!world.equals(project.world) || cancelled(project)) continue;
            for (var station : project.jobs) {
                if (station.state != State.WAITING
                        || !(station.work.id.equals("setup-workbench") || station.work.id.equals("setup-storage"))
                        || !project.supplyRecoveries.containsKey(stationRepairKey(station))
                        || stationKey(station) == null) continue;
                if (reuseCarriedStationWood(project, station, worker, logs, inventory, held, now)) return true;
            }
        }
        return false;
    }

    private boolean reuseCarriedStationWood(Project project, Job station, String worker, List<String> logs,
                                            Map<String, Integer> inventory,
                                            java.util.function.ToIntBiFunction<String, String> held, long now) throws IOException {
        var recipe = find(project, station.work.sameWorkerAs);
        if (recipe == null || recipe.work.kind != Kind.CRAFT || recipe.state != State.WAITING) return false;
        var planks = find(project, recipe.work.sameWorkerAs);
        if (planks == null || planks.work.kind != Kind.CRAFT || planks.state != State.WAITING) return false;
        var gather = find(project, planks.work.sameWorkerAs);
        if (gather == null || gather.work.kind != Kind.GATHER || gather.work.sameWorkerAs != null
                || gather.state != State.WAITING && gather.state != State.LEASED
                || !availableProjectWorker(project, worker, now, gather)) return false;
        var source = gatherSource(gather.work.payload);
        if (source == null || !("block:" + source.item).equals(source.resource)
                || !ResourceCatalog.blocks("any_logs", "both").contains(source.item)) return false;
        if (gather.state == State.LEASED && (gather.expiresAt <= now || handoffWorker(gather) != null
                || routeToolRequests.containsKey(gather.lease) || held.applyAsInt(gather.worker, source.item) != 0)) return false;
        var craft = JSON.fromJson(recipe.work.payload, InventoryRecipe.class);
        var conversion = JSON.fromJson(planks.work.payload, InventoryRecipe.class);
        int required = station.work.id.equals("setup-storage") ? 2 : 1;
        var amount = JSON.fromJson(gather.work.payload, GatherQuantity.class);
        var target = JSON.fromJson(station.work.payload, StationTarget.class);
        if (craft == null || !target.block.equals(craft.recipe) || !Integer.valueOf(1).equals(craft.count)
                || conversion == null || !conversion.inventory || !plankRecipe(source.item).equals(conversion.recipe)
                || !Integer.valueOf(required * 4).equals(conversion.count)
                || amount == null || !Integer.valueOf(required).equals(amount.count)) return false;
        var stages = Set.of(gather.work.id, planks.work.id, recipe.work.id);
        if (!privatePreparationReady(project, station, stages)
                || hasPendingDepositOf(project.world, worker, "any_logs")) return false;
        var reserved = pendingBuildMaterials(project.world, worker);
        reserved.addAll(pinnedRecipeWood(project.world, worker, logs));
        for (String log : logs) {
            if (inventory.getOrDefault(log, 0) < required || reserved.contains(log)
                    || hasPendingDepositOf(project.world, worker, log)) continue;
            var gatherPayload = JSON.fromJson(gather.work.payload, com.google.gson.JsonObject.class);
            gatherPayload.addProperty("resource", "block:" + log);
            gatherPayload.addProperty("item", log);
            var plankPayload = JSON.fromJson(planks.work.payload, com.google.gson.JsonObject.class);
            plankPayload.addProperty("recipe", plankRecipe(log));
            var jobs = project.jobs.stream().map(job -> {
                if (job == gather) {
                    return new Job(job.work.withPayload(gatherPayload.toString()), State.DONE, job.attempts, worker,
                            null, 0, "Observed " + required + " " + log + " already carried by the worker", null);
                }
                if (job == planks) {
                    return new Job(job.work.withPayload(plankPayload.toString()), State.WAITING, job.attempts, null,
                            null, 0, job.evidence, job.chest);
                }
                return job;
            }).toList();
            commit(project.withJobs(jobs));
            return true;
        }
        return false;
    }

    private Set<String> pinnedRecipeWood(String world, String worker, List<String> logs) {
        var reserved = new HashSet<String>();
        for (var project : projects.values()) {
            if (!world.equals(project.world) || cancelled(project)) continue;
            for (var job : project.jobs) {
                if (job.state != State.WAITING || job.work.sameWorkerAs == null
                        || job.work.kind != Kind.CRAFT && job.work.kind != Kind.SMELT) continue;
                var prior = find(project, job.work.sameWorkerAs);
                if (prior == null || prior.state != State.DONE || !worker.equalsIgnoreCase(prior.worker)) continue;
                if (job.work.kind == Kind.SMELT) {
                    var smelt = JSON.fromJson(job.work.payload, SmeltFuel.class);
                    if (smelt != null && logs.contains(smelt.fuel)) reserved.add(smelt.fuel);
                } else {
                    var craft = JSON.fromJson(job.work.payload, InventoryRecipe.class);
                    if (craft != null) {
                        for (String log : logs) if (plankRecipe(log).equals(craft.recipe)) reserved.add(log);
                    }
                }
            }
        }
        return reserved;
    }

    private static String plankRecipe(String log) {
        return log.substring(0, log.length() - "_log".length()) + "_planks";
    }

    private static boolean stationFailure(Job job) {
        return switch (job.work.kind) {
            case CRAFT, SMELT -> "Expected workstation is missing".equals(job.evidence);
            case TRANSFER -> "Storage chest changed size or location".equals(job.evidence);
            default -> false;
        };
    }

    private static String stationKey(Job job) {
        if (job.work.kind != Kind.BUILD || job.work.sameWorkerAs == null) return null;
        String expected = switch (job.work.id) {
            case "setup-workbench" -> "minecraft:crafting_table";
            case "setup-furnace" -> "minecraft:furnace";
            case "setup-storage" -> "minecraft:chest";
            default -> null;
        };
        if (expected == null) return null;
        var location = JSON.fromJson(job.work.payload, StationTarget.class);
        if (location == null || location.target == null || !expected.equals(location.block)) return null;
        var target = location.target;
        String key = "block:" + target.x() + "," + target.y() + "," + target.z();
        return job.work.locks.contains(key) ? key : null;
    }

    private static Set<String> unavailableOwnedStations(Project project) {
        var unavailable = new HashSet<String>();
        for (var job : project.jobs) {
            if (job.state == State.DONE) continue;
            var key = stationKey(job);
            if (key != null) unavailable.add(key);
        }
        return unavailable;
    }

    synchronized void submit(String id, String world, List<Work> work) throws IOException {
        submit(id, world, work, null, null);
    }

    synchronized void submitOutput(String id, String world, List<Work> work, Repeat repeat) throws IOException {
        checkStorage(world, repeat.chest);
        submit(id, world, work, repeat, null);
    }

    synchronized void submitSupplied(String id, String world, List<Work> work, String chest) throws IOException {
        checkStorage(world, chest);
        submit(id, world, work, null, chest);
    }

    private void checkStorage(String world, String chest) {
        if (projects.values().stream().anyMatch(project -> project.world.equals(world)
                && chest.equals(reservedStorage(project)))) {
            throw new IllegalArgumentException("An active project already reserves this chest");
        }
    }

    synchronized Set<String> activeStorageKeys(String world) {
        var keys = new HashSet<String>();
        for (Project project : projects.values()) {
            if (!project.world.equals(world)) continue;
            String storage = reservedStorage(project);
            if (storage != null) keys.add(storage);
        }
        return keys;
    }

    private static String reservedStorage(Project project) {
        if (project.repeat != null && !project.repeat.cancelled) return project.repeat.chest;
        if (project.supplyChest == null) return null;
        var blocked = blockedJobs(project);
        for (Job job : project.jobs) {
            if (!blocked.contains(job.work.id) && (job.state == State.WAITING || job.state == State.LEASED)) {
                return project.supplyChest;
            }
        }
        return null;
    }

    private static Set<String> blockedJobs(Project project) {
        Set<String> blocked = new HashSet<>();
        for (Job job : project.jobs) {
            if (blockedByPrevious(job, blocked)) blocked.add(job.work.id);
        }
        return blocked;
    }

    private static boolean blockedByPrevious(Job job, Set<String> blocked) {
        return job.state == State.FAILED || job.state == State.WAITING
                && job.work.kind != Kind.SETTLEMENT_BARRIER && job.work.needs.stream().anyMatch(blocked::contains);
    }

    synchronized boolean cancelOutput(String world, String chest) throws IOException {
        return cancelOutput(world, chest, null);
    }

    synchronized boolean cancelOutput(String world, String chest, String projectId) throws IOException {
        for (Project project : projects.values()) {
            var repeat = project.repeat;
            if (!project.world.equals(world) || repeat == null || repeat.cancelled || !repeat.chest.equals(chest)
                    || projectId != null && !projectId.equals(project.id)) continue;
            var cancelled = new Repeat(repeat.batch, repeat.item, repeat.chest, repeat.completed, repeat.lastStock, true, repeat.capacity);
            commit(project.withRepeat(project.jobs, cancelled));
            return true;
        }
        return false;
    }

    private void submit(String id, String world, List<Work> work, Repeat repeat, String supplyChest) throws IOException {
        if (!validId(id) || world == null || world.isBlank() || world.length() > 240
                || work == null || work.isEmpty() || work.size() > MAX_JOBS) {
            throw new IllegalArgumentException("Invalid project");
        }
        if (projects.containsKey(id) || readArchived(id) != null) {
            throw new IllegalArgumentException("Project already exists");
        }
        // Submit in topological order. This rejects both missing predecessors and cycles.
        int dependencyCount = 0;
        Set<String> defined = new HashSet<>();
        List<Job> jobs = new ArrayList<>();
        for (Work item : work) {
            if (item == null || !defined.containsAll(item.needs)
                    || item.cleanup != null && (repeat != null
                    || !defined.contains(item.cleanup.afterSettled) || !defined.containsAll(item.cleanup.alsoSettled))
                    || !defined.add(item.id)) {
                throw new IllegalArgumentException("Jobs must be unique and follow their dependencies");
            }
            dependencyCount += item.needs.size() + (item.cleanup == null ? 0 : item.cleanup.alsoSettled.size());
            if (dependencyCount > MAX_DEPENDENCIES) throw new IllegalArgumentException("Project has too many dependencies");
            jobs.add(new Job(item, State.WAITING, 0, null, null, 0, null, null));
        }
        var project = settleBarriers(new Project(id, world, jobs, repeat, supplyChest, Map.of()));
        var next = new LinkedHashMap<>(projects);
        if (next.size() >= MAX_PROJECTS) {
            var finished = next.values().stream().filter(ProjectQueue::terminal).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("All " + MAX_PROJECTS + " project slots are active"));
            // The old active copy remains authoritative until the new journal replaces it.
            writeAtomically(archive.resolve(finished.id + ".json"), finished);
            next.remove(finished.id);
        }
        next.put(id, project);
        persist(next);
    }

    private static boolean terminal(Project project) {
        if (project.jobs.stream().anyMatch(job -> job.state == State.LEASED)) return false;
        if (project.repeat != null) return project.repeat.cancelled;
        var blocked = blockedJobs(project);
        return project.jobs.stream().noneMatch(job -> job.state == State.WAITING && !blocked.contains(job.work.id));
    }

    synchronized List<String> history() throws IOException {
        try (var paths = Files.list(archive)) {
            return paths.map(path -> path.getFileName().toString())
                    .filter(name -> name.endsWith(".json"))
                    .map(name -> name.substring(0, name.length() - 5))
                    .filter(ProjectQueue::validId)
                    .filter(id -> !projects.containsKey(id))
                    .sorted().toList();
        } catch (NoSuchFileException ignored) {
            return List.of();
        }
    }

    synchronized Project archived(String id) throws IOException {
        if (!validId(id)) throw new IllegalArgumentException("Invalid project ID");
        return projects.containsKey(id) ? null : readArchived(id);
    }

    private Project readArchived(String id) throws IOException {
        try {
            var restored = JSON.fromJson(Files.readString(archive.resolve(id + ".json")), Project.class);
            if (restored == null || !id.equals(restored.id) || !terminal(restored)) {
                throw new IOException("Invalid archived project " + id);
            }
            return restored;
        } catch (NoSuchFileException ignored) {
            return null;
        } catch (RuntimeException invalid) {
            throw new IOException("Invalid archived project " + id, invalid);
        }
    }

    synchronized Assignment claim(String world, String worker, Set<Kind> kinds, long now) throws IOException {
        return claim(world, worker, kinds, null, now);
    }

    synchronized Assignment claim(String world, String worker, Set<Kind> kinds, String projectId, long now) throws IOException {
        return claim(world, worker, kinds, projectId, now, null);
    }

    synchronized Assignment claim(String world, String worker, Set<Kind> kinds, String projectId,
                                  long now, ResourceSite position) throws IOException {
        return claim(world, worker, kinds, projectId, now, position, material -> false);
    }

    synchronized Assignment claim(String world, String worker, Set<Kind> kinds, String projectId, long now,
                                  ResourceSite position, java.util.function.Predicate<String> hasExcavationTool) throws IOException {
        return claim(world, worker, kinds, projectId, now, position, hasExcavationTool, null, null);
    }

    synchronized Assignment claim(String world, String worker, Set<Kind> kinds, String projectId, long now,
                                  ResourceSite position, java.util.function.Predicate<String> hasExcavationTool,
                                  java.util.function.ToIntBiFunction<String, String> heldCount,
                                  Map<String, Integer> toolUses) throws IOException {
        return claim(world, worker, kinds, projectId, now, position, hasExcavationTool, heldCount, toolUses, 0);
    }

    synchronized Assignment claim(String world, String worker, Set<Kind> kinds, String projectId, long now,
                                  ResourceSite position, java.util.function.Predicate<String> hasExcavationTool,
                                  java.util.function.ToIntBiFunction<String, String> heldCount,
                                  Map<String, Integer> toolUses, int returnRevision) throws IOException {
        return claim(world, worker, kinds, projectId, now, position, hasExcavationTool, heldCount, toolUses, returnRevision, false);
    }

    synchronized Assignment claim(String world, String worker, Set<Kind> kinds, String projectId, long now,
                                  ResourceSite position, java.util.function.Predicate<String> hasExcavationTool,
                                  java.util.function.ToIntBiFunction<String, String> heldCount,
                                  Map<String, Integer> toolUses, int returnRevision, boolean supportsPickupReserve) throws IOException {
        return claim(world, worker, kinds, projectId, now, position, hasExcavationTool, heldCount, toolUses,
                returnRevision, supportsPickupReserve, null);
    }

    synchronized Assignment claim(String world, String worker, Set<Kind> kinds, String projectId, long now,
                                  ResourceSite position, java.util.function.Predicate<String> hasExcavationTool,
                                  java.util.function.ToIntBiFunction<String, String> heldCount,
                                  Map<String, Integer> toolUses, int returnRevision, boolean supportsPickupReserve,
                                  java.util.function.Function<String, ResourceSite> locate) throws IOException {
        return claim(world, worker, kinds, projectId, now, position, hasExcavationTool, heldCount, toolUses,
                returnRevision, supportsPickupReserve, locate, false);
    }

    synchronized Assignment claim(String world, String worker, Set<Kind> kinds, String projectId, long now,
                                  ResourceSite position, java.util.function.Predicate<String> hasExcavationTool,
                                  java.util.function.ToIntBiFunction<String, String> heldCount,
                                  Map<String, Integer> toolUses, int returnRevision, boolean supportsPickupReserve,
                                  java.util.function.Function<String, ResourceSite> locate,
                                  boolean supportsStagedFurnace) throws IOException {
        if (world == null || !validId(worker) || kinds == null || kinds.isEmpty()
                || projectId != null && !validId(projectId)) {
            throw new IllegalArgumentException("Invalid worker or world");
        }
        markSeen(world, worker, projectId, now);
        var workerKey = workerKey(world, worker, null);
        if (projectId == null) unscopedWorkers.add(workerKey);
        else unscopedWorkers.remove(workerKey);
        expire(now);
        recoverMissingBuildCargo(world);
        recoverMissingSuppliers(world, now);
        Set<String> reserved = new HashSet<>();
        Map<String, String> projectReservations = new HashMap<>();
        Map<String, Work> furnaceReservations = new HashMap<>();
        for (Project project : projects.values()) {
            if (!world.equals(project.world)) continue;
            var storage = reservedStorage(project);
            if (storage != null) projectReservations.putIfAbsent(storage, project.id);
            var blocked = blockedJobs(project);
            for (Job job : project.jobs) {
                if (job.state == State.WAITING && !cancelled(project)
                        && !blocked.contains(job.work.id) && furnaceBatchStaged(job)) {
                    job.work.locks.forEach(key -> furnaceReservations.putIfAbsent(key, job.work));
                } else if (job.state == State.WAITING && !blocked.contains(job.work.id) && resumesLoadedFurnace(job.work)) {
                    var target = JSON.fromJson(job.work.payload, StationTarget.class).target.checked();
                    furnaceReservations.putIfAbsent(ProjectBlock.key(target), job.work);
                }
                if (job.work.cleanup != null && (job.state == State.WAITING || job.state == State.LEASED)
                        && !blocked.contains(job.work.id)) projectReservations.putIfAbsent(job.work.cleanup.site, project.id);
            }
        }
        for (Project project : projects.values()) {
            for (Job job : project.jobs) {
                if (pendingRecipeHandoff(job, now) && worker.equalsIgnoreCase(job.worker)
                        && world.equals(project.world)) return null;
                if (job.state != State.LEASED) continue;
                // A promised handoff reserves the worker across this world's projects.
                if (world.equals(project.world) && worker.equalsIgnoreCase(handoffWorker(job))) return null;
                if (worker.equalsIgnoreCase(job.worker) && !BATCH_RESERVED.equals(job.evidence)) {
                    // A claim response can be lost. Normally a repeated claim returns the same assignment.
                    boolean canResume = handoffWorker(job) == null && world.equals(project.world)
                            && kinds.contains(job.work.kind) && !cancelled(project)
                            && (supportsStagedFurnace || !furnaceBatchStaged(job))
                            && (returnRevision >= STAGED_STOCK_RETURN_REVISION || !travelingContribution(job))
                            && (supportsPickupReserve || !PREPARATION_STOCK_PICKUP.equals(job.evidence))
                            && (projectId == null || projectId.equals(project.id));
                    if (!canResume) return null;
                    if (kinds.contains(Kind.GATHER) && useCarriedGatheringPickaxe(project, job, worker, toolUses)) {
                        return claim(world, worker, kinds, projectId, now, position, hasExcavationTool, heldCount, toolUses,
                                returnRevision, supportsPickupReserve, locate, supportsStagedFurnace);
                    }
                    return assignment(project, job);
                }
                if (world.equals(project.world) && holdsWorkLocks(job)) reserved.addAll(job.work.locks);
            }
        }
        if (kinds.contains(Kind.TRANSFER) && heldCount != null) {
            var readyCargo = offerBlockedManifestDeposit(world, worker, projectId, now, heldCount);
            if (readyCargo != null) return readyCargo;
        }
        // TAKE measures an inventory minimum. The same blocks cannot satisfy two unfinished batches.
        var carried = pendingBuildMaterials(world, worker);
        Project ownedOrder = null;
        String ownedLane = null;
        for (Project project : projects.values()) {
            if (!world.equals(project.world) || cancelled(project) || project.repeat == null
                    || projectId != null && !projectId.equals(project.id)) continue;
            var pinned = project.jobs.stream().filter(job -> job.state == State.WAITING
                    && job.work.sameWorkerAs != null && worker.equalsIgnoreCase(find(project, job.work.sameWorkerAs).worker)
                    && find(project, job.work.sameWorkerAs).state == State.DONE).findFirst();
            if (pinned.isPresent()) {
                ownedOrder = project;
                ownedLane = lane(pinned.get().work.id);
                break;
            }
        }
        Project fallbackProject = null;
        Job fallbackJob = null;
        boolean waitingWithCargo = false;
        for (Project project : projects.values()) {
            if (!world.equals(project.world) || cancelled(project) || (ownedOrder != null && ownedOrder != project)
                    || projectId != null && !projectId.equals(project.id)) continue;
            Set<String> done = new HashSet<>();
            Set<String> cargoAwaitingHandoff = new HashSet<>();
            var byId = new HashMap<String, Job>();
            for (Job job : project.jobs) {
                byId.put(job.work.id, job);
                if (job.state == State.DONE) done.add(job.work.id);
                if (placementHandoffOpen(job, now)) cargoAwaitingHandoff.add(job.work.sameWorkerAs);
            }
            var unavailableStations = unavailableOwnedStations(project);
            var blocked = blockedJobs(project);
            var deferredPickups = deferredConstructionPickups(byId);
            String deposit = project.repeat == null ? null : pendingDeposit(project, done);
            boolean manifest = project.supplyChest != null && project.repeat == null && project.id.startsWith("manifest-");
            for (Job job : project.jobs) {
                if (job.work.constructionMaterial != null && (deferredPickups.contains(job.work.id)
                        || carried.contains(job.work.constructionMaterial)
                        && !recoveryPickupPrecedesReservations(project, job, worker))) continue;
                if (ownedLane != null && !ownedLane.equals(lane(job.work.id))) continue;
                if (deposit != null && job.work.kind == Kind.TRANSFER && !deposit.equals(job.work.id)) continue;
                if (job.work.kind.coordinatorOnly() || cargoAwaitingHandoff.contains(job.work.sameWorkerAs)
                        || CARGO_CHECKPOINT.equals(job.evidence) && checkpointDepositActive(project, job)
                        || retryDelayedFor(job, worker, now)
                        || !kinds.contains(job.work.kind) || !supportsStagedFurnace && furnaceBatchStaged(job)) continue;
                boolean nearbyPickup = canRetryConstructionPickup(job, position);
                boolean nearbyCleanup = canRetryScaffoldCleanup(job, position, hasExcavationTool);
                boolean nearbyVerification = canRetryBlockVerification(job, position);
                var excavationMaterial = excavationToolMaterial(job);
                boolean equippedRetry = excavationMaterial != null && hasExcavationTool.test(excavationMaterial);
                if (excavationMaterial != null && !equippedRetry) continue;
                if (job.state != State.WAITING && !nearbyPickup && !nearbyCleanup && !nearbyVerification
                        && !canResumeExpiredProduction(job, worker)
                        && !(equippedRetry && job.state == State.FAILED && job.attempts == MAX_ATTEMPTS)) continue;
                if (!done.containsAll(job.work.needs)) {
                    if (job.work.kind == Kind.TRANSFER && job.work.needs.size() > 1 && !blocked.contains(job.work.id)
                            && job.work.sameWorkerAs != null && done.contains(job.work.sameWorkerAs)
                            && worker.equalsIgnoreCase(byId.get(job.work.sameWorkerAs).worker)) {
                        waitingWithCargo |= earlierDepositInProgress(job, byId, done);
                    }
                    continue;
                }
                if (job.work.cleanup != null && (!settled(job.work.cleanup.afterSettled, done, blocked)
                        || job.work.cleanup.alsoSettled.stream().anyMatch(id -> !settled(id, done, blocked)))) continue;
                boolean pinned = job.work.sameWorkerAs != null;
                if (CARRIED_SMELT_ASSIGNED.equals(job.evidence)) {
                    if (job.expiresAt <= now || !worker.equalsIgnoreCase(job.worker)) continue;
                } else if (pinned && !worker.equalsIgnoreCase(inventoryOwner(project, job, byId.get(job.work.sameWorkerAs)))) continue;
                var missingRaw = missingRebuiltFurnaceInput(job, byId, worker, heldCount);
                if (missingRaw != null && recoverMissingProduction(project, job, missingRaw)) {
                    return claim(world, worker, kinds, projectId, now, position, hasExcavationTool, heldCount, toolUses,
                            returnRevision, supportsPickupReserve, locate, supportsStagedFurnace);
                }
                if (kinds.contains(Kind.GATHER) && useCarriedGatheringPickaxe(project, job, worker, toolUses)) {
                    return claim(world, worker, kinds, projectId, now, position, hasExcavationTool, heldCount, toolUses,
                            returnRevision, supportsPickupReserve, locate, supportsStagedFurnace);
                }
                boolean usesStation = job.work.kind == Kind.TRANSFER || job.work.kind == Kind.CRAFT || job.work.kind == Kind.SMELT;
                if (usesStation && !Collections.disjoint(unavailableStations, job.work.locks)) continue;
                if (!canGatherLoadedFurnaceFuel(job.work, worker, hasExcavationTool, heldCount)) continue;
                if (!Collections.disjoint(reserved, job.work.locks) || job.work.locks.stream().anyMatch(key ->
                        projectReservations.containsKey(key) && !project.id.equals(projectReservations.get(key))
                                || furnaceReservations.containsKey(key) && furnaceReservations.get(key) != job.work)) {
                    waitingWithCargo |= pinned;
                    continue;
                }
                if (furnaceBatchStaged(job)) return assign(project, job, worker, now, position);
                // Finish using inventory already gathered for a chain before starting unrelated work.
                if (job.work.sameWorkerAs != null || ownedOrder != null || gatherReconnectPending(job, now)
                        || CONSTRUCTION_PICKUP.equals(job.evidence) && job.expiresAt > now) {
                    return assignWithPreparationStock(project, job, worker, now, position, kinds, supportsPickupReserve ? heldCount : null);
                }
                if (fallbackJob == null || (nearbyPickup || nearbyCleanup || nearbyVerification) && fallbackJob.state != State.FAILED
                        || manifest && project == fallbackProject && fallbackJob.state == State.WAITING
                                && earlierManifestBatch(job.work.id, fallbackJob.work.id)) {
                    fallbackProject = project;
                    fallbackJob = job;
                }
            }
        }
        if (waitingWithCargo) return null;
        // Existing leases and ready handoffs were checked above. Prefer rescuing mining work over a new independent job.
        if (heldCount != null && kinds.contains(Kind.TRANSFER)) {
            var deposit = offerInterruptedDeposit(world, worker, projectId, now, position, heldCount, CargoRecovery.TOOL_FAILURE, returnRevision);
            if (deposit == null) {
                deposit = offerInterruptedDeposit(world, worker, projectId, now, position, heldCount, CargoRecovery.CARRIED_GOAL, returnRevision);
            }
            if (deposit != null) return deposit;
        }
        if (kinds.contains(Kind.GATHER)) {
            if (heldCount != null) {
                var recovered = offerGatherWithRecoveredInputs(world, worker, projectId, now, heldCount, carried);
                if (recovered != null) return recovered;
            }
            if (toolUses != null) {
                var mining = offerEquippedMiner(world, worker, projectId, toolUses, now, position, true, false, item -> 0);
                if (mining != null) return mining;
            }
            if (recoverStalledGathering(world, projectId, now, heldCount)
                    || recoverStalledStockGathering(world, projectId, now)
                    || heldCount != null && (recoverExpiredMiningTools(world, projectId, heldCount)
                        || recoverToolsAfterBanking(world, projectId))) {
                return claim(world, worker, kinds, projectId, now, position, hasExcavationTool, heldCount, toolUses,
                        returnRevision, supportsPickupReserve, locate, supportsStagedFurnace);
            }
        }
        // A nearby builder can unlock a stalled structure before leaving on a fresh gathering assignment.
        if (fallbackJob != null && fallbackJob.work.kind == Kind.GATHER && locate != null && heldCount != null
                && kinds.contains(Kind.BUILD) && offerConstructionHandoff(world, worker, projectId, kinds, now, locate, heldCount)) {
            return claim(world, worker, kinds, projectId, now, position, hasExcavationTool, heldCount, toolUses,
                    returnRevision, supportsPickupReserve, null, supportsStagedFurnace);
        }
        return fallbackJob == null ? null
                : assignWithPreparationStock(fallbackProject, fallbackJob, worker, now, position, kinds, supportsPickupReserve ? heldCount : null);
    }

    static Set<String> deferredConstructionPickups(Map<String, Job> jobs) {
        var waiting = new HashSet<String>();
        var ready = new HashSet<String>();
        for (var consumer : jobs.values()) {
            String pickup = consumer.work.sameWorkerAs;
            if (pickup == null || consumer.state == State.DONE) continue;
            // Explicit build barriers separate phases. Ordinary dependencies can still stage cargo in advance.
            boolean blockedByPhase = consumer.work.kind == Kind.BUILD && consumer.work.needs.stream()
                    .map(jobs::get).anyMatch(dep -> dep.state != State.DONE
                            && (dep.work.kind == Kind.BARRIER || dep.work.kind == Kind.SETTLEMENT_BARRIER));
            (blockedByPhase ? waiting : ready).add(pickup);
        }
        waiting.removeAll(ready);
        return waiting;
    }

    private static boolean earlierManifestBatch(String candidate, String current) {
        var first = MANIFEST_PRODUCTION.matcher(candidate);
        var second = MANIFEST_PRODUCTION.matcher(current);
        // Start the first available batch of each material before assigning additional workers to one material.
        return first.matches() && second.matches()
                && Integer.parseInt(first.group(1)) < Integer.parseInt(second.group(1));
    }

    private boolean useCarriedGatheringPickaxe(Project project, Job craft, String worker,
                                               Map<String, Integer> toolUses) throws IOException {
        if (project.supplyChest == null || craft.work.kind != Kind.CRAFT
                || craft.state != State.WAITING && craft.state != State.LEASED
                || craft.work.sameWorkerAs == null || toolUses == null || toolUses.isEmpty()) return false;
        var recipe = JSON.fromJson(craft.work.payload, InventoryRecipe.class);
        if (recipe == null || recipe.recipe == null || recipe.count == null || recipe.count != 1) return false;
        int tier = PICKAXE_TIERS.indexOf(recipe.recipe);
        if (tier < 0) return false;
        var consumers = project.jobs.stream().filter(job -> job.work.needs.contains(craft.work.id)).toList();
        if (consumers.size() != 1) return false;
        var gather = consumers.get(0);
        if (gather.state != State.WAITING || gather.work.kind != Kind.GATHER || gather.work.needs.size() != 1
                || !craft.work.id.equals(gather.work.sameWorkerAs)) return false;
        var carried = carriedMiningPickaxe(project, gather, tier, toolUses);
        if (carried == null) return false;
        replace(project, new Job(craft.work, State.DONE, craft.attempts, worker, null, 0,
                "Gathering tool already carried: " + carried, craft.chest));
        return true;
    }

    synchronized boolean reuseToolDuringGathering(String projectId, String jobId, UUID token,
                                                  Map<String, Integer> toolUses, long now) throws IOException {
        return reuseToolDuringGathering(projectId, jobId, token, toolUses, item -> 0, now);
    }

    synchronized boolean reuseToolDuringGathering(String projectId, String jobId, UUID token,
                                                  Map<String, Integer> toolUses,
                                                  java.util.function.ToIntFunction<String> held, long now) throws IOException {
        if (toolUses == null || toolUses.isEmpty()) return false;
        var project = projects.get(projectId);
        var active = find(project, jobId);
        if (!owns(active, token, now) || active.work.kind != Kind.GATHER || project.supplyChest == null
                || cancelled(project) || active.gatheringAfterPickup != null || handoffWorker(active) != null
                || GATHER_STOCK_CONFIRMED.equals(active.evidence)) return false;
        for (var target : project.jobs) {
            if (target.state != State.WAITING || target.work.kind != Kind.GATHER || target.work.sameWorkerAs == null
                    || !target.work.needs.equals(List.of(target.work.sameWorkerAs))) continue;
            var craft = find(project, target.work.sameWorkerAs);
            if (craft.state != State.WAITING || craft.work.kind != Kind.CRAFT) continue;
            var recipe = JSON.fromJson(craft.work.payload, InventoryRecipe.class);
            if (recipe == null || recipe.recipe == null || recipe.count == null || recipe.count != 1) continue;
            int tier = PICKAXE_TIERS.indexOf(recipe.recipe);
            if (tier < 0) continue;
            var tool = carriedMiningPickaxe(project, target, tier, toolUses);
            if (tool == null) continue;
            var stages = new HashSet<String>();
            var step = craft;
            for (; step != null && step.state == State.WAITING && (step.work.kind == Kind.GATHER || productionWork(step.work));
                 step = step.work.sameWorkerAs == null ? null : find(project, step.work.sameWorkerAs)) {
                stages.add(step.work.id);
            }
            if (step != active) continue;
            stages.add(jobId);
            if (!privatePreparationReady(project, target, stages)
                    || !carriedProspectingKit(project, target, craft, stages, toolUses, held)) continue;
            commit(project.withJobs(project.jobs.stream().map(job -> stages.contains(job.work.id)
                    ? new Job(job.work, State.DONE, job.attempts, active.worker, null, 0,
                            "Tool preparation satisfied by carried " + tool, job.chest, job.resourceSite)
                    : job).toList()));
            restoredLeases.remove(token);
            routeToolRequests.remove(token);
            mealRequests.remove(token);
            routeStickRequests.remove(token);
            return true;
        }
        return false;
    }

    private static String excavationToolMaterial(Job job) {
        if (job.work.kind != Kind.EXCAVATE || job.evidence == null || !job.evidence.startsWith(EXCAVATION_TOOL_NEEDED)) {
            return null;
        }
        String material = job.evidence.substring(EXCAVATION_TOOL_NEEDED.length());
        return material.matches("[a-z0-9_.-]+:[a-z0-9_./-]+") ? material : null;
    }

    private static boolean canRetryConstructionPickup(Job job, ResourceSite position) {
        // Location can change after the normal attempts. Give one local worker a chance to finish the pickup.
        if (position == null || job.state != State.FAILED || job.attempts != MAX_ATTEMPTS
                || job.work.constructionMaterial == null || !TARGET_TIMEOUT.equals(job.evidence)) return false;
        var pickup = transferTarget(job);
        if (pickup == null || !"TAKE".equals(pickup.direction)) return false;
        var target = JSON.fromJson(job.work.payload, StationTarget.class).target;
        return target != null && target.y() - position.y <= CONSTRUCTION_PICKUP_RETRY_CLIMB
                && distance(position, target) <= CONSTRUCTION_PICKUP_RETRY_RADIUS;
    }

    private static boolean canRetryScaffoldCleanup(Job job, ResourceSite position,
                                                   java.util.function.Predicate<String> hasExcavationTool) {
        if (position == null || job.work.cleanup == null || job.state != State.FAILED
                || job.attempts >= MAX_ATTEMPTS + 2 || !TARGET_TIMEOUT.equals(job.evidence)) return false;
        var block = JSON.fromJson(job.work.payload, StationTarget.class);
        return block != null && block.target != null && block.block != null && distance(position, block.target) <= 8
                && Math.abs((long) position.y - block.target.y()) <= 3 && hasExcavationTool.test(block.block);
    }

    private static boolean canRetryBlockVerification(Job job, ResourceSite position) {
        if (position == null || job.work.kind != Kind.VERIFY || job.state != State.FAILED
                || job.attempts != MAX_ATTEMPTS || !TARGET_TIMEOUT.equals(job.evidence)) return false;
        var block = JSON.fromJson(job.work.payload, StationTarget.class);
        // Nearby chunks carry block states through the full build height.
        return block != null && block.target != null
                && Math.abs((long) position.x - block.target.x()) <= 16
                && Math.abs((long) position.z - block.target.z()) <= 16;
    }

    private static boolean earlierDepositInProgress(Job deposit, Map<String, Job> jobs, Set<String> done) {
        for (String id : deposit.work.needs) {
            if (done.contains(id)) continue;
            var earlier = jobs.get(id);
            if (earlier.work.kind != Kind.TRANSFER || earlier.work.sameWorkerAs == null) continue;
            var root = cargoRoot(jobs, earlier);
            if (root != null && (root.state == State.DONE || root.state == State.LEASED)) return true;
        }
        return false;
    }

    synchronized boolean rescueFailedDeposit(String world, StockCarrier carrier, long now) throws IOException {
        for (var project : projects.values()) {
            if (!world.equals(project.world) || project.repeat != null || project.supplyChest == null || cancelled(project)
                    || !availableProjectWorker(project, carrier.worker, now)) continue;
            var stock = new HashMap<String, ChestObservation>();
            collectChestStock(world, project, stock);
            var observation = stock.get(project.supplyChest);
            for (var deposit : project.jobs) {
                if (deposit.state != State.FAILED || deposit.work.kind != Kind.TRANSFER
                        || !TARGET_TIMEOUT.equals(deposit.evidence) || !deposit.work.locks.contains(project.supplyChest)) continue;
                var target = transferTarget(deposit);
                if (target == null || target.item == null || !"DEPOSIT".equals(target.direction)) continue;
                int carried = stockCount(carrier.items, target.item);
                int observed = observation == null ? 0 : stockCount(observation.report, target.item);
                int missing = target.stock - observed;
                if (missing <= 0 || carried < missing) continue;
                var chest = JSON.fromJson(deposit.work.payload, StationTarget.class).target;
                if (chest == null || distance(carrier.position, chest) > STOCK_RECOVERY_RADIUS
                        || chest.y() - carrier.position.y > CONSTRUCTION_PICKUP_RETRY_CLIMB) continue;
                var cargo = privateFinishedDepositCargo(project, deposit);
                if (cargo == null || !(matchesGatheredCargo(cargo, target.item)
                        || target.item.equals(observedProductionItem(cargo)))
                        || ownChestContributionBlocked(project, cargo, deposit)) continue;
                var items = stockReservationKeys(target.item);
                if (!Collections.disjoint(pendingBuildMaterials(world, carrier.worker), items)
                        || items.stream().anyMatch(item -> hasPendingDepositOf(world, carrier.worker, item))) continue;
                String rescue = "failed-deposit-carrier:" + deposit.work.id + ":" + carrier.worker.toLowerCase(Locale.ROOT);
                if (project.supplyRecoveries.containsKey(rescue)) continue;
                var updated = depositContribution(project, deposit, observation, observed, carrier, carried, now);
                var recoveries = new HashMap<>(updated.supplyRecoveries);
                recoveries.put(rescue, 1);
                commit(updated.withRecovery(updated.jobs, recoveries));
                return true;
            }
        }
        return false;
    }

    synchronized boolean rescueTravelingDeposit(String world, StockCarrier carrier, long now,
                                                 java.util.function.Function<String, ResourceSite> locate) throws IOException {
        for (var project : projects.values()) {
            if (!world.equals(project.world) || project.repeat != null || project.supplyChest == null || cancelled(project)
                    || !availableProjectWorker(project, carrier.worker, now)) continue;
            for (var deposit : project.jobs) {
                if (deposit.state != State.LEASED || deposit.expiresAt <= now || !travelingContribution(deposit)
                        || !deposit.work.locks.contains(project.supplyChest)) continue;
                var target = transferTarget(deposit);
                var chest = JSON.fromJson(deposit.work.payload, StationTarget.class).target;
                var origin = locate.apply(deposit.worker);
                if (target == null || target.item == null || chest == null || origin == null
                        || distance(carrier.position, chest) > STOCK_CONTACT_RADIUS
                        || Math.abs((long) carrier.position.y - chest.y()) > 2
                        || distance(origin, chest) <= STOCK_CONTACT_RADIUS) continue;
                var gather = find(project, deposit.work.sameWorkerAs);
                if (gather == null || ownChestContributionBlocked(project, gather, deposit)) continue;
                var observations = new HashMap<String, ChestObservation>();
                collectChestStock(world, project, observations);
                var observation = observations.get(project.supplyChest);
                if (observation == null) continue;
                int stock = stockCount(observation.report, target.item);
                int missing = target.stock - stock;
                int held = stockCount(carrier.items, target.item);
                String cargo = contributionCargo(deposit, carrier.worker);
                if (missing <= 0 || held < missing
                        || held <= project.supplyRecoveries.getOrDefault(cargo, 0)
                        && Objects.equals(project.supplyRecoveries.get(cargo + ":stock"), stock)) continue;
                var items = stockReservationKeys(target.item);
                if (!Collections.disjoint(pendingBuildMaterials(world, carrier.worker), items)
                        || items.stream().anyMatch(item -> hasPendingDepositOf(world, carrier.worker, item))) continue;
                // The traveler has no chest lock. Replacing its token cannot interrupt a chest transaction.
                commit(depositContribution(project, deposit, observation, stock, carrier, held, now));
                return true;
            }
        }
        return false;
    }

    /** Give the first delivery to a local carrier without changing the cumulative chest targets. */
    synchronized boolean rotateStalledDeposits(String world, StockCarrier local, long now,
                                                java.util.function.Function<String, ResourceSite> locate,
                                                java.util.function.ToIntBiFunction<String, String> heldCount) throws IOException {
        for (var project : projects.values()) {
            if (!world.equals(project.world) || project.repeat != null || project.supplyChest == null || cancelled(project)
                    || !availableProjectWorker(project, local.worker, now)) continue;
            if (reservedStorage(project) == null && projects.values().stream().anyMatch(other -> other != project
                    && world.equals(other.world) && project.supplyChest.equals(reservedStorage(other)))) continue;
            for (var later : project.jobs) {
                if (later.state != State.WAITING || later.attempts != 0) continue;
                var target = transferTarget(later);
                if (target == null || !"DEPOSIT".equals(target.direction) || !later.work.locks.contains(project.supplyChest)) continue;
                var localCargo = privateDepositCargo(project, later, target.item);
                if (localCargo == null || !local.worker.equalsIgnoreCase(localCargo.worker)
                        || pendingBuildMaterials(world, local.worker).contains(target.item)) continue;
                var earlier = firstUnbankedDeposit(project, later, target.item);
                if (earlier == null || earlier == later || earlier.state != State.WAITING && earlier.state != State.FAILED
                        || !TARGET_TIMEOUT.equals(earlier.evidence) || earlier.expiresAt > now) continue;
                String recovery = "nearby-deposit-carrier:" + earlier.work.id;
                if (project.supplyRecoveries.containsKey(recovery)) continue;
                var originalCargo = privateDepositCargo(project, earlier, target.item);
                if (originalCargo == null || originalCargo.worker.equalsIgnoreCase(local.worker)
                        || pendingBuildMaterials(world, originalCargo.worker).contains(target.item)
                        || hasPendingDepositOf(world, local.worker, target.item, later)
                        || hasPendingDepositOf(world, originalCargo.worker, target.item, earlier)) continue;
                if (projects.values().stream().flatMap(other -> other.jobs.stream())
                        .anyMatch(job -> workerCommittedToLease(job, originalCargo.worker))) continue;

                var chest = JSON.fromJson(earlier.work.payload, StationTarget.class).target;
                var origin = locate.apply(originalCargo.worker);
                if (chest == null || origin == null) continue;
                double localDistance = distance(local.position, chest);
                if (localDistance > 16 || chest.y() - local.position.y > 4
                        || distance(origin, chest) < localDistance + 12) continue;
                int firstCount = JSON.fromJson(originalCargo.work.payload, GatherQuantity.class).count;
                int nextCount = JSON.fromJson(localCargo.work.payload, GatherQuantity.class).count;
                if (heldCount.applyAsInt(local.worker, target.item) < firstCount
                        || heldCount.applyAsInt(originalCargo.worker, target.item) < nextCount) continue;

                var jobs = new ArrayList<>(project.jobs);
                jobs.set(jobs.indexOf(originalCargo), observedDepositCargo(originalCargo, local.worker, firstCount, target.item));
                jobs.set(jobs.indexOf(localCargo), observedDepositCargo(localCargo, originalCargo.worker, nextCount, target.item));
                jobs.set(jobs.indexOf(earlier), new Job(earlier.work, State.WAITING, 0, null, null, 0,
                        "First delivery reassigned to a nearby carrier", earlier.chest, earlier.resourceSite));
                var recoveries = new HashMap<>(project.supplyRecoveries);
                recoveries.put(recovery, 1);
                commit(project.withRecovery(jobs, recoveries));
                return true;
            }
        }
        return false;
    }

    private Assignment offerBlockedManifestDeposit(String world, String worker, String projectId, long now,
                                                    java.util.function.ToIntBiFunction<String, String> heldCount) throws IOException {
        for (var project : projects.values()) {
            if (!project.id.startsWith("manifest-") || !project.world.equals(world) || project.repeat != null
                    || project.supplyChest == null || cancelled(project) || projectId != null && !project.id.equals(projectId)
                    || !availableProjectWorker(project, worker, now)) continue;
            for (var later : project.jobs) {
                if (later.state != State.WAITING || later.attempts != 0 || !later.work.locks.contains(project.supplyChest)) continue;
                var target = transferTarget(later);
                if (target == null || !"DEPOSIT".equals(target.direction) || target.item == null) continue;
                var cargo = privateDepositCargo(project, later, target.item);
                if (cargo == null || cargo.work.sameWorkerAs != null
                        || !worker.equalsIgnoreCase(cargo.worker)) continue;
                var first = firstUnbankedDeposit(project, later, target.item);
                if (first == null || first == later || first.state != State.WAITING || first.attempts != 0) continue;
                var stalled = find(project, first.work.sameWorkerAs);
                if (stalled == null || stalled.state != State.FAILED || stalled.work.kind != Kind.GATHER
                        || stalled.work.sameWorkerAs != null || !GATHER_STALLED.equals(stalled.evidence)
                        || !privatePreparationReady(project, first, Set.of(stalled.work.id))) continue;
                // The gatherer's cooldown does not hold up cargo already carried by another worker.
                if (now < stalled.expiresAt && worker.equalsIgnoreCase(stalled.worker)) continue;
                var source = gatherSource(stalled.work.payload);
                if (source == null || !target.item.equals(source.item)) continue;
                var keys = stockReservationKeys(target.item);
                if (!Collections.disjoint(pendingBuildMaterials(world, worker), keys)
                        || keys.stream().anyMatch(item -> hasPendingDepositOf(world, worker, item, later))) continue;
                var quantity = JSON.fromJson(stalled.work.payload, GatherQuantity.class);
                if (quantity.count == null || quantity.count <= 0
                        || heldCount.applyAsInt(worker, target.item) < quantity.count || ownChestContributionBlocked(project, stalled, first)) continue;

                // Move the completed cargo to the oldest unfilled batch. Reopen its original quota
                // in the same commit so this inventory can only satisfy one gather.
                var jobs = new ArrayList<>(project.jobs);
                jobs.set(jobs.indexOf(stalled), new Job(stalled.work, State.DONE, stalled.attempts, worker, null, 0,
                        "Observed " + quantity.count + " " + target.item + " from " + cargo.work.id, null, cargo.resourceSite));
                jobs.set(jobs.indexOf(cargo), new Job(cargo.work, State.WAITING, 0, null, null, 0, null, null));
                var assigned = new Job(first.work, State.LEASED, 1, worker, UUID.randomUUID(),
                        now + LEASE_MS, "Delivering cargo from a later stock batch", first.chest);
                jobs.set(jobs.indexOf(first), assigned);
                var updated = project.withJobs(jobs);
                commit(updated);
                return assignment(updated, assigned);
            }
        }
        return null;
    }

    private static Set<String> stockReservationKeys(String item) {
        var keys = new HashSet<>(item.equals("any_logs") ? ResourceCatalog.blocks(item, "both") : List.of(item));
        keys.add(item);
        if (keys.stream().anyMatch(key -> key.endsWith("_log"))) keys.add("any_logs");
        return keys;
    }

    private static Job privateDepositCargo(Project project, Job deposit, String item) {
        var cargo = privateFinishedDepositCargo(project, deposit);
        return cargo != null && matchesGatheredCargo(cargo, item) ? cargo : null;
    }

    private static Job privateFinishedDepositCargo(Project project, Job deposit) {
        var cargo = find(project, deposit.work.sameWorkerAs);
        return cargo != null && cargo.state == State.DONE && cargo.worker != null
                && privatePreparationReady(project, deposit, Set.of(cargo.work.id)) ? cargo : null;
    }

    private static boolean matchesGatheredCargo(Job cargo, String item) {
        if (cargo.work.kind != Kind.GATHER) return false;
        var source = gatherSource(cargo.work.payload);
        var quantity = JSON.fromJson(cargo.work.payload, GatherQuantity.class);
        return source != null && item.equals(source.item) && quantity != null && quantity.count != null && quantity.count > 0;
    }

    private static Job firstUnbankedDeposit(Project project, Job later, String item) {
        var deposit = later;
        while (true) {
            Job previous = null;
            for (String id : deposit.work.needs) {
                var need = find(project, id);
                if (need.state == State.DONE || id.equals(deposit.work.sameWorkerAs) && need.work.kind == Kind.GATHER) continue;
                var target = transferTarget(need);
                if (previous != null || target == null || !"DEPOSIT".equals(target.direction)
                        || !item.equals(target.item) || !need.work.locks.contains(project.supplyChest)) return null;
                previous = need;
            }
            if (previous == null) return deposit;
            deposit = previous;
        }
    }

    private static Job observedDepositCargo(Job cargo, String worker, int count, String item) {
        return new Job(cargo.work, State.DONE, cargo.attempts, worker, null, 0,
                "Observed " + count + " " + item + " for the reassigned delivery. Originally gathered by " + cargo.worker,
                cargo.chest, cargo.resourceSite);
    }

    synchronized boolean offerConstructionHandoff(String world, String worker, String projectId,
                                                  Set<Kind> kinds, long now,
                                                  java.util.function.Function<String, ResourceSite> locate,
                                                  java.util.function.ToIntBiFunction<String, String> heldCount) throws IOException {
        var candidate = locate.apply(worker);
        if (candidate == null) return false;
        var activeProjects = new HashMap<String, Project>();
        for (var project : projects.values()) {
            for (var job : project.jobs) {
                if (job.state == State.LEASED && job.expiresAt > now) {
                    activeProjects.put(job.worker.toLowerCase(Locale.ROOT), project);
                }
            }
        }
        if (activeProjects.containsKey(worker.toLowerCase(Locale.ROOT))) return false;
        var reserved = pendingBuildMaterials(world, worker);
        for (var project : projects.values()) {
            if (project.supplyChest == null || !world.equals(project.world) || cancelled(project)
                    || projectId != null && !project.id.equals(projectId)) continue;
            for (var job : project.jobs) {
                boolean failedApproach = placementHandoffOpen(job, now)
                        || job.state == State.FAILED && placementApproachFailure(job);
                boolean scaffold = SCAFFOLD_PLACEMENT.matcher(job.work.id).matches();
                if (job.state != State.WAITING && !failedApproach || job.work.kind != Kind.BUILD
                        || job.work.sameWorkerAs == null
                        || !scaffold && !SCHEMATIC_PLACEMENT.matcher(job.work.id).matches()) continue;
                var pickup = find(project, job.work.sameWorkerAs);
                String material = pickup.work.constructionMaterial;
                if (pickup.state != State.DONE || pickup.worker == null || material == null
                        || worker.equalsIgnoreCase(pickup.worker) || reserved.contains(material)
                        || hasPendingDepositOf(world, worker, material)
                        || job.work.needs.stream().anyMatch(id -> find(project, id).state != State.DONE)) continue;
                var activeProject = activeProjects.get(pickup.worker.toLowerCase(Locale.ROOT));
                if (!failedApproach && (activeProject == null || activeProject == project)) continue;
                var target = JSON.fromJson(job.work.payload, StationTarget.class).target;
                if (target == null) continue;
                double distance = distance(candidate, target);
                String handoff = "build-handoff:" + pickup.work.id;
                String poseHandoff = (scaffold ? "scaffold-handoff:" : "pose-handoff:") + job.work.id;
                if (project.supplyRecoveries.containsKey(poseHandoff)) continue;
                boolean replannedFailure = job.state == State.FAILED && failedApproach
                        && project.supplyRecoveries.containsKey("pose:" + job.work.id);
                boolean useAlternatePose = !scaffold
                        && project.supplyRecoveries.getOrDefault(handoff, 0) >= MAX_SUPPLY_RECOVERIES;
                if (useAlternatePose) {
                    if (!replannedFailure) continue;
                    var storage = JSON.fromJson(pickup.work.payload, StationTarget.class).target;
                    if (distance > 40 || target.y() - candidate.y > CONSTRUCTION_PICKUP_RETRY_CLIMB
                            || storage == null || distance(candidate, storage) > 32) continue;
                } else if (distance > 24) continue;
                var original = locate.apply(pickup.worker);
                if (failedApproach) {
                    // A close worker can still be stranded on the wrong side of a wall or height change.
                    if (original != null && distance(candidate, new ProjectBlock.Position(original.x, original.y, original.z))
                            < PLACEMENT_HANDOFF_SEPARATION) continue;
                } else if (original == null || distance(original, target) < distance + 16) continue;
                int held = heldCount.applyAsInt(worker, material);
                boolean canCollect = kinds.contains(Kind.TRANSFER);
                // A single scaffold step can unblock the build while the original worker keeps the rest of its cargo.
                boolean reassigned = scaffold || useAlternatePose
                        ? handoffSinglePlacement(project, job, pickup, worker, held, canCollect, poseHandoff, now)
                        : reassignConstructionCargo(project, pickup, worker, held, canCollect, handoff, MAX_SUPPLY_RECOVERIES, now);
                if (reassigned || !scaffold && !useAlternatePose && replannedFailure
                        && handoffSinglePlacement(project, job, pickup, worker, held, canCollect, poseHandoff, now)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static double distance(ResourceSite site, ProjectBlock.Position target) {
        return Math.hypot(Math.hypot((double) site.x - target.x(), (double) site.y - target.y()),
                (double) site.z - target.z());
    }

    private boolean handoffSinglePlacement(Project project, Job placement, Job batchPickup, String worker,
                                              int held, boolean canCollect, String recovery, long now) throws IOException {
        String pickupId = "recovery-" + placement.work.id + "-cargo";
        if (held < 0 || project.jobs.size() >= MAX_JOBS || find(project, pickupId) != null) return false;
        var original = batchPickup.work;
        var payload = JSON.fromJson(original.payload, com.google.gson.JsonObject.class);
        payload.addProperty("stock", 1);
        var pickupWork = new Work(pickupId, Kind.TRANSFER, JSON.toJson(payload), original.needs,
                original.locks, null, null, original.constructionMaterial);
        var pickup = new Job(pickupWork, State.DONE, 0, worker, null, 0,
                "Observed carried material for the delegated placement", batchPickup.chest);
        if (held == 0) {
            if (!canCollect) return false;
            pickup = replacementConstructionPickup(project, pickup, worker, 1, held, now);
            if (pickup == null) return false;
        }
        var work = placement.work;
        var needs = work.needs.stream().map(id -> id.equals(original.id) ? pickupId : id).toList();
        var replanned = new Work(work.id, work.kind, work.payload, needs, work.locks, pickupId);
        var jobs = new ArrayList<>(project.jobs);
        int index = jobs.indexOf(placement);
        jobs.set(index, new Job(replanned, State.WAITING, 0, null, null, 0,
                "Reassigned placement to a nearby builder", placement.chest, placement.resourceSite));
        jobs.add(index, pickup);
        var counts = new HashMap<>(project.supplyRecoveries);
        counts.put(recovery, 1);
        commit(project.withRecovery(jobs, counts));
        return true;
    }

    private boolean reassignConstructionCargo(Project project, Job pickup, String worker, int held,
                                              boolean canCollect, String handoff, int limit, long now) throws IOException {
        var batch = project.jobs.stream().filter(job -> job.state != State.DONE
                && pickup.work.id.equals(job.work.sameWorkerAs)).toList();
        if (pickup.state != State.DONE || batch.stream().anyMatch(job -> job.work.kind != Kind.BUILD
                || job.state == State.LEASED)) return false;
        int handoffs = project.supplyRecoveries.getOrDefault(handoff, 0);
        if (handoffs >= limit || held < 0) return false;
        Job replacement = held >= batch.size()
                ? new Job(pickup.work, State.DONE, pickup.attempts, worker, pickup.lease, 0, pickup.evidence, pickup.chest)
                : canCollect ? replacementConstructionPickup(project, pickup, worker, batch.size(), held, now) : null;
        if (replacement == null) return false;
        var recovery = new HashMap<>(project.supplyRecoveries);
        recovery.put(handoff, handoffs + 1);
        var jobs = project.jobs.stream().map(job -> {
            if (job == pickup) return replacement;
            if (batch.contains(job) && (placementHandoffOpen(job, now)
                    || job.state == State.FAILED && placementApproachFailure(job))) {
                return new Job(job.work, State.WAITING, 0, null, null, 0,
                        "Reassigned to a nearby builder", job.chest, job.resourceSite);
            }
            return job;
        }).toList();
        var reopened = project.withRecovery(jobs, recovery);
        // Reopening this placement can revive a separate batch already supplied by the replacement worker.
        if (pendingBuildMaterials(reopened, worker, pickup.work.id).contains(pickup.work.constructionMaterial)) return false;
        commit(reopened);
        return true;
    }

    private Job replacementConstructionPickup(Project project, Job pickup, String worker, int required, int held,
                                              long now) {
        var target = transferTarget(pickup);
        if (target == null || !"TAKE".equals(target.direction) || !pickup.work.constructionMaterial.equals(target.item)
                || !pickup.work.locks.contains(project.supplyChest)
                || projects.values().stream().anyMatch(other -> !other.id.equals(project.id)
                && project.world.equals(other.world) && project.supplyChest.equals(reservedStorage(other)))) return null;
        var observed = new HashMap<String, ChestObservation>();
        collectChestStock(project.world, project, observed);
        var stock = observed.get(project.supplyChest);
        if (stock == null || stockCount(stock.report, target.item) < required - held) return null;
        var payload = JSON.fromJson(pickup.work.payload, com.google.gson.JsonObject.class);
        payload.addProperty("stock", required);
        var work = new Work(pickup.work.id, pickup.work.kind, JSON.toJson(payload), pickup.work.needs,
                pickup.work.locks, pickup.work.sameWorkerAs, pickup.work.cleanup, pickup.work.constructionMaterial);
        return new Job(work, State.WAITING, 0, worker, null, now + LEASE_MS, CONSTRUCTION_PICKUP, pickup.chest);
    }

    static final String ROUTE_PREPARATION_FAILED = "Could not prepare route resupply: ";
    private static final String ROUTE_BENCH_RECEIVED = "Recipient picked up the emergency workbench";

    synchronized void recordRouteBenchReceipt(String projectId, String jobId, UUID token, long now) throws IOException {
        var project = projects.get(projectId);
        var receiver = find(project, jobId);
        if (!owns(receiver, token, now) || cancelled(project) || !productionWork(receiver.work)
                && (receiver.work.kind != Kind.TRANSFER || !depositTarget(receiver))) return;
        String id = "route-tool-" + token;
        var supply = find(project, id + "-retry");
        if (supply == null) supply = find(project, id);
        if (supply == null || supply.work.kind != Kind.RESUPPLY
                || supply.state != State.LEASED && !(supply.state == State.FAILED && LEASE_EXPIRED.equals(supply.evidence))) return;
        var delivery = JSON.fromJson(supply.work.payload, RouteToolDelivery.class);
        if (!"minecraft:crafting_table".equals(delivery.item) || !receiver.worker.equals(delivery.recipient)) return;
        replace(project, completedRouteBench(supply));
        restoredLeases.remove(supply.lease);
    }

    private static Job completedRouteBench(Job supply) {
        return new Job(supply.work, State.DONE, supply.attempts, supply.worker, supply.lease,
                0, ROUTE_BENCH_RECEIVED, supply.chest, supply.resourceSite);
    }

    synchronized void recordRouteStock(String projectId, String jobId, UUID token, long now, ChestReport stock) throws IOException {
        if (stock == null) return;
        var project = projects.get(projectId);
        var job = find(project, jobId);
        if (!owns(job, token, now) || job.work.kind != Kind.RESUPPLY
                || job.chest != null && job.chest.report.equals(stock)) return;
        var delivery = JSON.fromJson(job.work.payload, RouteToolDelivery.class);
        if (delivery.benchStock == null || !delivery.benchStock.location.equals(stock.location)
                || !job.work.locks.contains(stock.location)) return;
        replace(project, new Job(job.work, job.state, job.attempts, job.worker, job.lease, job.expiresAt,
                job.evidence, new ChestObservation(stock, now), job.resourceSite));
    }

    synchronized RouteToolDelivery routeToolDelivery(String projectId, String jobId, UUID token, long now) {
        var job = find(projects.get(projectId), jobId);
        return owns(job, token, now) && job.work.kind == Kind.RESUPPLY && !ROUTE_BENCH_RECEIVED.equals(job.evidence)
                ? JSON.fromJson(job.work.payload, RouteToolDelivery.class) : null;
    }

    synchronized String routeResupplyRecipient(String world, String projectId, String jobId, UUID token, long now) {
        var project = projects.get(projectId);
        if (project == null || !world.equals(project.world) || cancelled(project)) return null;
        var delivery = routeToolDelivery(projectId, jobId, token, now);
        if (delivery == null) return null;
        // Each resupply ID is scoped to the recipient's work lease, including its retry variants.
        for (var recipient : project.jobs) {
            if (recipient.state != State.LEASED || recipient.expiresAt <= now || recipient.lease == null
                    || !delivery.recipient.equalsIgnoreCase(recipient.worker)) continue;
            if (resupplyForLease(jobId, recipient.lease)) return delivery.recipient;
        }
        return null;
    }

    synchronized boolean resupplySourceCompleted(String projectId, String jobId, UUID token, long now) {
        var project = projects.get(projectId);
        if (project == null || cancelled(project)) return false;
        var delivery = routeToolDelivery(projectId, jobId, token, now);
        if (delivery == null) return false;
        return project.jobs.stream().anyMatch(source -> source.state == State.DONE && source.lease != null
                && delivery.recipient.equalsIgnoreCase(source.worker) && resupplyForLease(jobId, source.lease));
    }

    private static boolean resupplyForLease(String jobId, UUID source) {
        return jobId.equals("stick-resupply-" + source) || jobId.equals("route-tool-" + source)
                || jobId.equals("route-tool-" + source + "-retry") || jobId.equals("food-resupply-" + source)
                || jobId.startsWith("food-resupply-" + source + "-");
    }

    synchronized Assignment offerStickResupply(String world, String worker, String projectId, long now,
                                                java.util.function.Function<String, ResourceSite> position,
                                                java.util.function.ToIntBiFunction<String, String> held) throws IOException {
        return offerStickResupply(world, worker, projectId, now, position, held, Set.of());
    }

    synchronized Assignment offerStickResupply(String world, String worker, String projectId, long now,
                                                java.util.function.Function<String, ResourceSite> position,
                                                java.util.function.ToIntBiFunction<String, String> held,
                                                Set<String> stickCraftInputs) throws IOException {
        String item = "minecraft:stick";
        int carried = held.applyAsInt(worker, item);
        var origin = position.apply(worker);
        var reserved = pendingBuildMaterials(world, worker);
        if (carried < 0 || origin == null || reserved.contains(item)
                || hasPendingDepositOf(world, worker, item)) return null;
        boolean canCraft = stickCraftInputs != null && !stickCraftInputs.isEmpty() && stickCraftInputs.size() <= 16
                && Collections.disjoint(reserved, stickCraftInputs)
                && stickCraftInputs.stream().allMatch(input -> input != null && input.matches("minecraft:[a-z_]+_planks")
                        && !hasPendingDepositOf(world, worker, input))
                && stickCraftInputs.stream().mapToInt(input -> Math.max(0, held.applyAsInt(worker, input))).sum() >= 2;
        if (carried == 0 && !canCraft) return null;
        for (var project : projects.values()) {
            if (!world.equals(project.world) || cancelled(project) || project.jobs.size() >= MAX_JOBS
                    || projectId != null && !projectId.equals(project.id)
                    || !availableProjectWorker(project, worker, now)) continue;
            for (var gather : project.jobs) {
                boolean routeTool = routeStickRequests.contains(gather.lease);
                if (gather.state != State.LEASED || gather.expiresAt <= now || !routeTool && gather.work.kind != Kind.GATHER
                        || worker.equalsIgnoreCase(gather.worker) || handoffWorker(gather) != null) continue;
                String id = "stick-resupply-" + gather.lease;
                if (find(project, id) != null) continue;
                var preparation = routeTool ? null : stickPreparation(project, gather);
                if (!routeTool && preparation == null) continue;
                var destination = position.apply(gather.worker);
                if (destination == null || Math.abs(destination.y - origin.y) > (routeTool ? 24 : 12)
                        || gatheringDistance(origin, destination) > (routeTool ? 48 : 32)) continue;
                int existing = held.applyAsInt(gather.worker, item);
                int missing = (routeTool ? 2 : preparation.count) - existing;
                if (existing < 0 || missing < 1) continue;
                int required = missing + (routeTool ? 0 : 2);
                int craftTarget = required > carried ? required : 0;
                if (craftTarget > 0 && (!canCraft || craftTarget > carried + 4)) continue;
                var payload = new RouteToolDelivery(gather.worker, destination, item, existing, craftTarget, null, missing);
                return assignMealOrSticks(project, id, worker, now, payload);
            }
        }
        return null;
    }

    synchronized void recordRouteStickNeed(String projectId, String jobId, UUID token, boolean needsSticks, long now) {
        var job = find(projects.get(projectId), jobId);
        if (!owns(job, token, now)) return;
        if (needsSticks && (productionWork(job.work) || job.work.kind == Kind.TRANSFER)) routeStickRequests.add(token);
        else routeStickRequests.remove(token);
    }

    synchronized void recordRouteStickReceipt(String projectId, String jobId, UUID token, long now) throws IOException {
        var project = projects.get(projectId);
        var recipient = find(project, jobId);
        if (!owns(recipient, token, now) || !routeStickRequests.contains(token)) return;
        var delivery = find(project, "stick-resupply-" + token);
        if (delivery == null || delivery.state != State.LEASED) return;
        replace(project, new Job(delivery.work, State.DONE, delivery.attempts, delivery.worker, delivery.lease,
                0, "Recipient confirmed the sticks for a route pickaxe", delivery.chest));
    }

    synchronized void recordMealNeed(String projectId, String jobId, UUID token, boolean needsMeal,
                                      boolean carryingMeal, long now) throws IOException {
        recordMealNeed(projectId, jobId, token, needsMeal, carryingMeal, List.of(), now);
    }

    synchronized void recordMealNeed(String projectId, String jobId, UUID token, boolean needsMeal,
                                     boolean carryingMeal, List<ResourceSite> trail, long now) throws IOException {
        var project = projects.get(projectId);
        var job = find(project, jobId);
        if (!owns(job, token, now) || job.work.kind == Kind.RESUPPLY) return;
        if (needsMeal && !carryingMeal) {
            mealRequests.put(token, WorkerReturnTrail.validSupplyTrail(trail) ? List.copyOf(trail) : List.of());
        } else mealRequests.remove(token);
        if (!carryingMeal) return;
        String base = "food-resupply-" + token;
        var delivery = project.jobs.stream().filter(candidate -> candidate.state == State.LEASED && candidate.work.kind == Kind.RESUPPLY
                && (candidate.work.id.equals(base) || candidate.work.id.startsWith(base + "-"))).findFirst().orElse(null);
        if (delivery == null) return;
        replace(project, new Job(delivery.work, State.DONE, delivery.attempts, delivery.worker, delivery.lease, 0,
                "Recipient confirmed receipt of food", null));
    }

    synchronized Assignment offerMealResupply(String world, String worker, String projectId, long now, String item,
                                               java.util.function.Function<String, ResourceSite> position,
                                               java.util.function.ToIntBiFunction<String, String> held,
                                               boolean supportsMealTrail) throws IOException {
        return offerMealResupply(world, worker, projectId, now, item, position, held, supportsMealTrail, 3, null);
    }

    synchronized Assignment offerMealResupply(String world, String worker, String projectId, long now, String item,
                                               java.util.function.Function<String, ResourceSite> position,
                                               java.util.function.ToIntBiFunction<String, String> held,
                                               boolean supportsMealTrail, int minimumCarried,
                                               FieldForage.Source source) throws IOException {
        if (mealRequests.isEmpty() || item == null || source == null && held.applyAsInt(worker, item) < minimumCarried
                || pendingBuildMaterials(world, worker).contains(item) || hasPendingDepositOf(world, worker, item)) return null;
        var origin = position.apply(worker);
        if (origin == null) return null;
        if (source != null && (source.animal() == null || source.site() == null
                || gatheringDistance(origin, source.site()) > FieldForage.SEARCH_RADIUS
                || Math.abs(origin.y - source.site().y) > 20 || animalReserved(world, source.animal(), now))) return null;
        for (var project : projects.values()) {
            if (!world.equals(project.world) || cancelled(project) || project.jobs.size() >= MAX_JOBS
                    || projectId != null && !projectId.equals(project.id)
                    || !availableProjectWorker(project, worker, now)) continue;
            for (var recipient : project.jobs) {
                if (recipient.state != State.LEASED || recipient.expiresAt <= now || !mealRequests.containsKey(recipient.lease)
                        || worker.equalsIgnoreCase(recipient.worker)) continue;
                String id = nextMealDeliveryId(project, recipient.lease);
                if (id == null) continue;
                var destination = position.apply(recipient.worker);
                if (destination == null) continue;
                var waypoints = List.<ResourceSite>of();
                if (Math.abs(destination.y - origin.y) > 12 || gatheringDistance(origin, destination) > 32) {
                    if (!supportsMealTrail) continue;
                    waypoints = WorkerReturnTrail.supplyWaypoints(mealRequests.get(recipient.lease), origin, destination);
                    if (waypoints.isEmpty()) continue;
                }
                int existing = held.applyAsInt(recipient.worker, item);
                if (existing != 0) continue;
                return assignMealOrSticks(project, id, worker, now,
                        new RouteToolDelivery(recipient.worker, destination, item, existing, 0, null, 1, waypoints, source));
            }
        }
        return null;
    }

    private static String nextMealDeliveryId(Project project, UUID token) {
        String base = "food-resupply-" + token;
        String id = base;
        Job previous;
        for (int number = 2; (previous = find(project, id)) != null; number++) {
            if (previous.state != State.DONE) return null;
            id = base + "-" + number;
        }
        return id;
    }

    private boolean animalReserved(String world, UUID animal, long now) {
        String lock = "animal:" + animal;
        return projects.values().stream().filter(project -> world.equals(project.world))
                .flatMap(project -> project.jobs.stream())
                .anyMatch(job -> job.state == State.LEASED && job.expiresAt > now && job.work.locks.contains(lock));
    }

    private Assignment assignMealOrSticks(Project project, String id, String worker, long now,
                                           RouteToolDelivery payload) throws IOException {
        var locks = payload.forage == null ? Set.<String>of() : Set.of("animal:" + payload.forage.animal());
        var work = new Work(id, Kind.RESUPPLY, JSON.toJson(payload), List.of(), locks);
        var loan = new Job(work, State.LEASED, 1, worker, UUID.randomUUID(), now + LEASE_MS, null, null);
        var jobs = new ArrayList<>(project.jobs);
        jobs.add(loan);
        commit(project.withJobs(jobs));
        return assignment(project, loan);
    }

    synchronized Assignment offerRouteTool(String world, String worker, String projectId, long now,
                                           Map<String, Integer> tools, int routeCraftTarget, boolean canSupplyBench,
                                           java.util.function.Function<String, ResourceSite> position,
                                           java.util.function.ToIntBiFunction<String, String> held) throws IOException {
        return offerRouteTool(world, worker, projectId, now, tools, routeCraftTarget, canSupplyBench, position, held, false);
    }

    synchronized Assignment offerRouteTool(String world, String worker, String projectId, long now,
                                           Map<String, Integer> tools, int routeCraftTarget, boolean canSupplyBench,
                                           java.util.function.Function<String, ResourceSite> position,
                                           java.util.function.ToIntBiFunction<String, String> held, boolean fromStock) throws IOException {
        if (routeToolRequests.isEmpty()
                || projects.values().stream().flatMap(project -> project.jobs.stream())
                    .anyMatch(job -> workerCommittedToLease(job, worker))) return null;
        var spare = tools == null ? null : PICKAXE_TIERS.stream().skip(1)
                .filter(tool -> tools.get(tool) != null && tools.get(tool) >= 64 && held.applyAsInt(worker, tool) >= 2)
                .findFirst().orElse(null);
        boolean canCraftPickaxe = routeCraftTarget >= 1 && routeCraftTarget <= 36;
        if (spare == null && !canCraftPickaxe && !canSupplyBench && !fromStock) return null;
        var materials = pendingBuildMaterials(world, worker);
        boolean reservedWood = materials.stream().anyMatch(item ->
                item.endsWith("_planks") || ResourceCatalog.blocks("any_logs", "both").contains(item));
        boolean reservedBench = materials.contains("minecraft:crafting_table")
                || hasPendingDepositOf(world, worker, "minecraft:crafting_table");
        RouteBenchStock benchStock = null;
        boolean checkedStock = false;
        for (var project : projects.values()) {
            if (!world.equals(project.world) || cancelled(project) || project.jobs.size() >= MAX_JOBS
                    || projectId != null && !project.id.equals(projectId)) continue;
            for (var deposit : project.jobs) {
                if (deposit.state != State.LEASED || deposit.expiresAt <= now || !routeToolRequests.containsKey(deposit.lease)
                        || worker.equalsIgnoreCase(deposit.worker)) continue;
                boolean stationBench = productionWork(deposit.work);
                boolean requestBench = !reservedBench && !reservedWood && routeToolRequests.get(deposit.lease)
                        && (stationBench || spare == null && !canCraftPickaxe);
                if (!requestBench && (stationBench || spare == null && !canCraftPickaxe)) continue;
                String id = "route-tool-" + deposit.lease;
                var destination = position.apply(deposit.worker);
                if (destination == null) continue;
                var first = find(project, id);
                boolean retryWithHeldBench = false;
                if (first != null) {
                    if (first.state != State.FAILED || first.evidence == null) continue;
                    if (requestBench && LEASE_EXPIRED.equals(first.evidence)) {
                        var previous = JSON.fromJson(first.work.payload, RouteToolDelivery.class);
                        retryWithHeldBench = "minecraft:crafting_table".equals(previous.item)
                                && held.applyAsInt(worker, previous.item) > 0
                                && held.applyAsInt(deposit.worker, previous.item) == previous.previousCount;
                    }
                    if (!retryWithHeldBench && (!first.evidence.startsWith(ROUTE_PREPARATION_FAILED)
                            || worker.equalsIgnoreCase(first.worker))) continue;
                    id += "-retry";
                    if (find(project, id) != null) continue;
                }
                if (requestBench && !retryWithHeldBench && fromStock && !checkedStock) {
                    checkedStock = true;
                    benchStock = routeBenchStock(world, worker, position.apply(worker), held, now);
                }
                var pickup = requestBench && !retryWithHeldBench ? benchStock : null;
                if (requestBench && pickup == null && !canSupplyBench && !retryWithHeldBench) continue;
                String item = requestBench ? "minecraft:crafting_table" : spare == null ? "minecraft:stone_pickaxe" : spare;
                int craftTarget = requestBench || spare != null ? 0 : routeCraftTarget;
                int previousCount = held.applyAsInt(deposit.worker, item);
                if (previousCount < 0) continue;
                var delivery = new RouteToolDelivery(deposit.worker, destination, item, previousCount, craftTarget, pickup);
                var work = new Work(id, Kind.RESUPPLY, JSON.toJson(delivery), List.of(),
                        pickup == null ? Set.of() : pickup.locks);
                var loan = new Job(work, State.LEASED, 1, worker, UUID.randomUUID(),
                        now + LEASE_MS, null, null);
                var jobs = new ArrayList<>(project.jobs);
                jobs.add(loan);
                commit(project.withJobs(jobs));
                return assignment(project, loan);
            }
        }
        return null;
    }

    private RouteBenchStock routeBenchStock(String world, String worker, ResourceSite candidate,
                                           java.util.function.ToIntBiFunction<String, String> held, long now) throws IOException {
        if (candidate == null || held.applyAsInt(worker, "minecraft:crafting_table") != 0) return null;
        var observations = chestStock(world);
        var claimed = leasedKeys(world, now);
        var logs = Set.copyOf(ResourceCatalog.blocks("any_logs", "both"));
        RouteBenchStock best = null;
        double bestDistance = STOCK_RECOVERY_RADIUS;
        for (var source : projects.values()) {
            if (!world.equals(source.world) || cancelled(source) || source.repeat != null || source.supplyChest == null
                    || projects.values().stream().anyMatch(other -> other != source && world.equals(other.world)
                            && (source.supplyChest.equals(other.supplyChest)
                                || source.supplyChest.equals(reservedStorage(other))))
                    || source.jobs.stream().anyMatch(job -> job.work.locks.contains(source.supplyChest)
                            && usesGroupedStock(job))) continue;
            var observed = observations.get(source.supplyChest);
            if (observed == null) continue;
            var storage = source.jobs.stream().filter(job -> job.state == State.DONE && job.work.constructionMaterial != null
                    && job.work.kind == Kind.TRANSFER && job.work.locks.contains(source.supplyChest)).findFirst().orElse(null);
            if (storage == null || !Collections.disjoint(storage.work.locks, claimed)) continue;
            var location = JSON.fromJson(storage.work.payload, StationTarget.class).target;
            if (location == null || location.y() - candidate.y > CONSTRUCTION_PICKUP_RETRY_CLIMB) continue;
            double distance = distance(candidate, location);
            if (distance >= bestDistance) continue;
            var options = observed.report.items.keySet().stream().sorted(
                    Comparator.comparing((String item) -> !item.equals("minecraft:crafting_table"))
                            .thenComparing(Comparator.naturalOrder())).toList();
            for (var item : options) {
                int target = item.equals("minecraft:crafting_table") || logs.contains(item) ? 1
                        : item.startsWith("minecraft:") && item.endsWith("_planks") ? 4 : 0;
                if (target == 0 || hasPendingDepositOf(world, worker, item)) continue;
                int carried = held.applyAsInt(worker, item);
                if (carried < 0 || carried >= target) continue;
                int reserve = protectedStockReserve(source, item);
                if (observed.report.items.get(item) - reserve < target - carried) continue;
                var payload = JSON.fromJson(storage.work.payload, com.google.gson.JsonObject.class);
                payload.addProperty("direction", "TAKE");
                payload.addProperty("item", item);
                payload.addProperty("stock", target);
                best = new RouteBenchStock(payload.toString(), source.supplyChest, reserve, storage.work.locks);
                bestDistance = distance;
                break;
            }
        }
        return best;
    }

    private Set<String> leasedKeys(String world, long now) {
        var locks = new HashSet<String>();
        for (var project : projects.values()) {
            if (!world.equals(project.world)) continue;
            for (var job : project.jobs) if (holdsWorkLocks(job) && job.expiresAt > now) locks.addAll(job.work.locks);
        }
        return locks;
    }

    private static int constructionStockReserve(Project project, String item) {
        var pickups = new HashSet<String>();
        int otherStock = 0;
        int verifyStock = 0;
        for (var job : project.jobs) {
            if (job.work.kind != Kind.TRANSFER || !job.work.locks.contains(project.supplyChest)) continue;
            if (item.equals(job.work.constructionMaterial)) pickups.add(job.work.id);
            var transfer = transferTarget(job);
            if (transfer == null || !item.equals(transfer.item)) continue;
            if ("VERIFY_STOCK".equals(transfer.direction)) verifyStock = Math.max(verifyStock, transfer.stock);
            if (job.state != State.DONE && job.work.constructionMaterial == null) {
                if ("WITHDRAW".equals(transfer.direction)) return Integer.MAX_VALUE;
                if ("TAKE".equals(transfer.direction)) otherStock += transfer.stock;
            }
        }
        int remaining = (int)project.jobs.stream().filter(job -> job.state != State.DONE && job.work.kind == Kind.BUILD
                && job.work.sameWorkerAs != null && pickups.contains(job.work.sameWorkerAs)).count();
        return verifyStock + otherStock + remaining;
    }

    private static int protectedStockReserve(Project project, String item) {
        int outputFloor = project.jobs.stream().filter(job -> job.work.kind == Kind.TRANSFER
                && job.work.locks.contains(project.supplyChest) && !settledConstructionDeposit(project, job))
                .map(ProjectQueue::transferTarget)
                .filter(target -> target != null && "DEPOSIT".equals(target.direction) && item.equals(target.item))
                .mapToInt(PickupTarget::stock).max().orElse(0);
        return Math.max(outputFloor, constructionStockReserve(project, item));
    }

    synchronized Assignment offerEquippedMiner(String world, String worker, String projectId,
                                                Map<String, Integer> toolUses, long now) throws IOException {
        return offerEquippedMiner(world, worker, projectId, toolUses, now, null);
    }

    synchronized Assignment offerEquippedMiner(String world, String worker, String projectId,
                                                Map<String, Integer> toolUses, long now, ResourceSite position) throws IOException {
        return offerEquippedMiner(world, worker, projectId, toolUses, now, position, false);
    }

    synchronized Assignment offerEquippedMiner(String world, String worker, String projectId,
                                                Map<String, Integer> toolUses, long now, ResourceSite position,
                                                boolean checkpointApproach) throws IOException {
        return offerEquippedMiner(world, worker, projectId, toolUses, now, position, checkpointApproach, item -> 0);
    }

    synchronized Assignment offerEquippedMiner(String world, String worker, String projectId,
                                                Map<String, Integer> toolUses, long now, ResourceSite position,
                                                boolean checkpointApproach,
                                                java.util.function.ToIntFunction<String> held) throws IOException {
        return offerEquippedMiner(world, worker, projectId, toolUses, now, position, false, checkpointApproach, held);
    }

    private Assignment offerEquippedMiner(String world, String worker, String projectId,
                                          Map<String, Integer> toolUses, long now, ResourceSite position,
                                          boolean exhaustedOnly, boolean checkpointApproach,
                                          java.util.function.ToIntFunction<String> held) throws IOException {
        if (toolUses == null || toolUses.isEmpty() || projects.values().stream().flatMap(project -> project.jobs.stream())
                .anyMatch(job -> workerCommittedToLease(job, worker))) return null;
        for (var project : projects.values()) {
            if (project.supplyChest == null || !world.equals(project.world) || cancelled(project)
                    || projectId != null && !project.id.equals(projectId)) continue;
            for (var gather : project.jobs) {
                if (gather.work.kind != Kind.GATHER || gather.work.sameWorkerAs == null
                        || gather.work.needs.size() != 1) continue;
                boolean exhausted = exhaustedPinnedGathering(gather);
                boolean stalled = stalledPinnedGathering(gather);
                // An equipped replacement can keep the completed preparation after the miner's lease expires.
                boolean expired = gather.state == State.FAILED
                        && LEASE_EXPIRED.equals(gather.evidence) && gather.work.locks.isEmpty();
                boolean reassigning = stalled || expired;
                boolean reopening = exhausted || reassigning;
                if ((!reopening && (exhaustedOnly || gather.state != State.WAITING))
                        || checkpointDepositActive(project, gather)) continue;
                var source = gatherSource(gather.work.payload);
                if (source == null || expired && (!ResourceCatalog.isOre(source.resource)
                        || !availableProjectWorker(project, worker, now))) continue;
                var craft = find(project, gather.work.sameWorkerAs);
                int tier = reopening ? completedPickaxeTier(project, craft) : pickaxeRecipeTier(craft);
                if (tier < 0) continue;
                String carriedTool = carriedMiningPickaxe(project, gather, tier, toolUses);
                if (carriedTool == null) continue;
                var key = expired ? expiredEquippedMinerKey(gather)
                        : stalled ? "stalled-equipped-miner:" + gather.work.id : equippedRescueKey(gather);
                String workerRetry = key + ":" + worker.toLowerCase(java.util.Locale.ROOT);
                int recoveriesUsed = project.supplyRecoveries.getOrDefault(key, 0);
                String durabilityKey = key + ":durability";
                int durability = toolUses.get(carriedTool);
                Integer previousDurability = project.supplyRecoveries.get(durabilityKey);
                boolean retryFromHere = exhausted && recoveriesUsed > 0
                        && (previousDurability != null ? durability > previousDurability
                        : checkpointApproach && position != null && cargoCheckpoint(project, gather) > 0
                            && durability < SubsurfaceAccess.miningHarvestReserve(0));
                if (reopening && craft.state != State.DONE
                        || exhausted && recoveriesUsed > 0 && !retryFromHere
                        || reassigning && (recoveriesUsed >= 3 || project.supplyRecoveries.containsKey(workerRetry))) continue;
                if (!reopening && craft.state == State.DONE) continue;
                if (reassigning && (worker.equalsIgnoreCase(craft.worker) || worker.equalsIgnoreCase(gather.worker))) continue;
                if (reopening && gather.work.needs.stream().anyMatch(need -> find(project, need).state != State.DONE)) continue;
                var prep = reopening ? Set.<String>of() : stalledPrivatePreparation(project, gather, craft);
                if (!reopening && (prep.isEmpty()
                        || !carriedProspectingKit(project, gather, craft, prep, toolUses, held))) continue;
                var site = retryFromHere && position != null ? position : gatheringSite(project, gather, position);
                var lease = new Job(gather.work, State.LEASED, gather.attempts + 1, worker, UUID.randomUUID(),
                        now + LEASE_MS, null, gather.chest, site);
                var jobs = project.jobs.stream().map(job -> {
                    if (job == gather) return lease;
                    if (!prep.contains(job.work.id)) return job;
                    return new Job(job.work, State.DONE, job.attempts, worker, null, 0,
                            "Tool preparation satisfied by carried " + carriedTool, job.chest, job.resourceSite);
                }).toList();
                if (reopening) {
                    var recoveries = new HashMap<>(project.supplyRecoveries);
                    recoveries.put(key, recoveriesUsed + 1);
                    if (exhausted) recoveries.put(durabilityKey, durability);
                    if (reassigning) recoveries.put(workerRetry, 1);
                    commit(project.withRecovery(jobs, recoveries));
                } else commit(project.withJobs(jobs));
                return assignment(project, lease);
            }
        }
        return null;
    }

    synchronized Assignment offerObservedOreRecovery(String world, String worker, String projectId,
                                                     ResourceSite position, Map<String, Integer> toolUses,
                                                     List<ReachableOre> observations, long now) throws IOException {
        if (position == null || toolUses == null || observations == null || observations.isEmpty() || observations.size() > 8) return null;
        for (var project : projects.values()) {
            if (project.supplyChest == null || !world.equals(project.world) || cancelled(project)
                    || projectId != null && !projectId.equals(project.id) || !availableProjectWorker(project, worker, now)) continue;
            for (var gather : project.jobs) {
                boolean exhausted = exhaustedPinnedGathering(gather);
                if ((!exhausted && !stalledPinnedGathering(gather)) || now < gather.expiresAt
                        || checkpointDepositActive(project, gather)
                        || gather.work.needs.stream().anyMatch(id -> find(project, id).state != State.DONE)) continue;
                int tier = completedPickaxeTier(project, find(project, gather.work.sameWorkerAs));
                if (tier < 0) continue;
                var source = gatherSource(gather.work.payload);
                if (source == null || !ResourceCatalog.isOre(source.resource)) continue;
                var plan = JSON.fromJson(gather.work.payload, GatherQuantity.class);
                if (plan == null || plan.count == null || plan.count < 1) continue;
                int checkpoint = exhausted ? cargoCheckpoint(project, gather) : 0;
                // The ore report already proves a clear approach. Budget for the harvest rather than opening tunnels.
                int minimumUses = Math.max(3, checkpoint > 0 ? checkpoint : Math.min(16, plan.count));
                if (PICKAXE_TIERS.subList(tier, PICKAXE_TIERS.size()).stream()
                        .noneMatch(tool -> toolUses.getOrDefault(tool, 0) >= minimumUses)) continue;
                String key = "observed-ore:" + gather.work.id;
                int attempts = project.supplyRecoveries.getOrDefault(key, 0);
                if (attempts >= 3) continue;
                var blocks = ResourceCatalog.blocks(source.resource, source.variant);
                for (var observation : observations) {
                    if (observation == null || observation.site == null || observation.block == null || !blocks.contains(observation.block)
                            || !nearObservedOre(position, observation)) continue;
                    var cell = observation.site;
                    String siteKey = key + ":" + cell.x + "," + cell.y + "," + cell.z;
                    if (project.supplyRecoveries.containsKey(siteKey)) continue;
                    if (project.jobs.stream().anyMatch(peer -> peer.state == State.LEASED && peer.expiresAt > now
                            && peer.work.kind == Kind.GATHER && peer.resourceSite != null
                            && source.equals(gatherSource(peer.work.payload))
                            && gatheringDistance(cell, peer.resourceSite) <= 6)) continue;
                    if (plan.exclude != null && plan.exclude.checked().contains(new net.minecraft.util.math.BlockPos(cell.x, cell.y, cell.z))) continue;
                    var approach = observation.stand == null ? position : observation.stand;
                    if (plan.exclude != null && plan.exclude.checked().contains(new net.minecraft.util.math.BlockPos(
                            approach.x, approach.y, approach.z))) continue;
                    var lease = new Job(gather.work, State.LEASED, gather.attempts + 1, worker, UUID.randomUUID(),
                            now + LEASE_MS, null, gather.chest, approach);
                    var recoveries = new HashMap<>(project.supplyRecoveries);
                    recoveries.put(key, attempts + 1);
                    recoveries.put(siteKey, 1);
                    commit(project.withRecovery(project.jobs.stream().map(job -> job == gather ? lease : job).toList(), recoveries));
                    return assignment(project, lease);
                }
            }
        }
        return null;
    }

    private static boolean nearObservedOre(ResourceSite position, ReachableOre observation) {
        if (observation.stand == null) return gatheringDistance(position, observation.site) <= 6;
        return Math.abs((long)position.y - observation.stand.y) <= 1
                && gatheringDistance(position, observation.site) <= 10
                && gatheringDistance(position, observation.stand) <= 8
                && gatheringDistance(observation.stand, observation.site) <= 6;
    }

    synchronized Assignment offerRelocatedMiner(String world, String worker, String projectId,
                                                ResourceSite position, Map<String, Integer> toolUses, long now) throws IOException {
        if (position == null || toolUses == null || toolUses.isEmpty()) return null;
        for (var project : projects.values()) {
            if (project.supplyChest == null || !world.equals(project.world) || cancelled(project)
                    || projectId != null && !projectId.equals(project.id) || !availableProjectWorker(project, worker, now)) continue;
            for (var gather : project.jobs) {
                if (!stalledPinnedGathering(gather) || now < gather.expiresAt || !worker.equalsIgnoreCase(gather.worker)
                        || gather.work.needs.stream().anyMatch(id -> find(project, id).state != State.DONE)) continue;
                var source = gatherSource(gather.work.payload);
                if (source == null || !ResourceCatalog.isOre(source.resource)) continue;
                boolean missingSite = gather.resourceSite == null;
                if (missingSite) {
                    Integer depth = SubsurfaceAccess.prospectingAltitude(source.resource);
                    if (depth == null || Math.abs((long) position.y - depth) > 32) continue;
                } else if (!newMiningGround(gather.resourceSite, position)) continue;
                int tier = completedPickaxeTier(project, find(project, gather.work.sameWorkerAs));
                if (tier < 0 || carriedMiningPickaxe(project, gather, tier, toolUses) == null) continue;

                // Old journals may lack the failed location. Retry once near the ore layer to establish a checkpoint.
                String key = (missingSite ? "legacy-miner:" : "relocated-miner:") + gather.work.id;
                int attempts = project.supplyRecoveries.getOrDefault(key, 0);
                String region = key + ":" + Math.floorDiv(position.x, 48) + ","
                        + Math.floorDiv(position.y, 24) + "," + Math.floorDiv(position.z, 48);
                String workerKey = key + ":worker:" + worker.toLowerCase(java.util.Locale.ROOT);
                int workerAttempts = project.supplyRecoveries.getOrDefault(workerKey, 0);
                if (attempts >= (missingSite ? 1 : 4) || workerAttempts >= 2
                        || project.supplyRecoveries.containsKey(region)) continue;

                // Start from the worker's current footing instead of walking back to the failed route.
                var lease = new Job(gather.work, State.LEASED, gather.attempts + 1, worker, UUID.randomUUID(),
                        now + LEASE_MS, null, gather.chest, position);
                var recoveries = new HashMap<>(project.supplyRecoveries);
                recoveries.put(key, attempts + 1);
                recoveries.put(region, 1);
                recoveries.put(workerKey, workerAttempts + 1);
                commit(project.withRecovery(project.jobs.stream().map(job -> job == gather ? lease : job).toList(), recoveries));
                return assignment(project, lease);
            }
        }
        return null;
    }

    private static boolean newMiningGround(ResourceSite failed, ResourceSite position) {
        return (long)position.y - failed.y >= 12
                || Math.hypot((double)position.x - failed.x, (double)position.z - failed.z) >= 48;
    }

    private static int completedPickaxeTier(Project project, Job preparation) {
        // Defensive gear and other completed preparation may follow the pickaxe recipe.
        for (var step = preparation; step != null && step.state == State.DONE;
             step = find(project, step.work.sameWorkerAs)) {
            int tier = pickaxeRecipeTier(step);
            if (tier >= 0) return tier;
        }
        return -1;
    }

    private static int pickaxeRecipeTier(Job job) {
        if (job == null || job.work.kind != Kind.CRAFT) return -1;
        var recipe = JSON.fromJson(job.work.payload, ToolRecipe.class);
        return recipe == null || recipe.recipe == null ? -1 : PICKAXE_TIERS.indexOf(recipe.recipe);
    }

    static String plannedPickaxe(Job job) {
        int tier = pickaxeRecipeTier(job);
        return tier < 0 ? null : PICKAXE_TIERS.get(tier);
    }

    private static String equippedRescueKey(Job gather) {
        return "equipped-miner:" + gather.work.id;
    }

    private static String expiredEquippedMinerKey(Job gather) {
        return "expired-equipped-miner:" + gather.work.id;
    }

    private static String inventoryOwner(Project project, Job job, Job preparation) {
        if (job.work.kind == Kind.GATHER && job.worker != null
                && project.supplyRecoveries.containsKey(expiredEquippedMinerKey(job) + ":"
                        + job.worker.toLowerCase(java.util.Locale.ROOT))) return job.worker;
        return preparation.worker;
    }

    private static Set<String> stalledPrivatePreparation(Project project, Job consumer, Job preparation) {
        var stages = new HashSet<String>();
        boolean failed = false;
        for (var job = preparation; job != null && job.state != State.DONE;
             job = job.work.sameWorkerAs == null ? null : find(project, job.work.sameWorkerAs)) {
            if (job.state == State.LEASED || (job.work.kind != Kind.GATHER && job.work.kind != Kind.CRAFT
                    && job.work.kind != Kind.SMELT)) return Set.of();
            stages.add(job.work.id);
            failed |= job.state == State.FAILED;
        }
        return failed && privatePreparationReady(project, consumer, stages) ? stages : Set.of();
    }

    private static boolean privatePreparationReady(Project project, Job consumer, Set<String> stages) {
        for (var job : project.jobs) {
            if (stages.contains(job.work.id)) {
                if (job.work.needs.stream().anyMatch(id -> !stages.contains(id) && find(project, id).state != State.DONE)) {
                    return false;
                }
            } else if (job != consumer && job.work.needs.stream().anyMatch(stages::contains)) return false;
        }
        return true;
    }

    /**
     * Split the outstanding stock of a failed, private production chain. Each
     * worker starts with a complete tool recipe. Only deposits are serialized.
     */
    synchronized boolean shareBlockedStock(String world, String worker, String projectId, long now) throws IOException {
        for (var project : projects.values()) {
            if (!project.id.startsWith("manifest-") || !world.equals(project.world) || project.supplyChest == null
                    || project.repeat != null || projectId != null && !projectId.equals(project.id)
                    || !availableProjectWorker(project, worker, now)) continue;
            var byId = new HashMap<String, Job>();
            project.jobs.forEach(job -> byId.put(job.work.id, job));
            for (var deposit : project.jobs) {
                if (deposit.state != State.WAITING || !deposit.work.id.matches("stock-[0-9]+-[0-9]+-deposit")
                        || !deposit.work.locks.contains(project.supplyChest)
                        || project.supplyRecoveries.containsKey("shared:" + deposit.work.id)) continue;
                var target = transferTarget(deposit);
                var gather = byId.get(deposit.work.sameWorkerAs);
                if (target == null || !"DEPOSIT".equals(target.direction) || gather == null
                        || gather.work.kind != Kind.GATHER || gather.state != State.WAITING
                        && !(gather.state == State.FAILED && EXHAUSTED_TOOLS.equals(gather.evidence))) continue;
                var source = gatherSource(gather.work.payload);
                if (source == null || !source.item.equals(target.item)) continue;
                var chain = new ArrayList<Job>();
                for (var stage = gather; stage != null; stage = byId.get(stage.work.sameWorkerAs)) chain.add(stage);
                Collections.reverse(chain);
                var ids = new HashSet<String>();
                for (var stage : chain) ids.add(stage.work.id);
                if (chain.stream().noneMatch(stage -> stage.state == State.FAILED)
                        || chain.stream().anyMatch(stage -> stage.state == State.LEASED || stage.gatheringAfterPickup != null
                                || stage.work.kind != Kind.GATHER && stage.work.kind != Kind.CRAFT && stage.work.kind != Kind.SMELT)
                        || !privatePreparationReady(project, deposit, ids)) continue;
                var quantity = JSON.fromJson(gather.work.payload, com.google.gson.JsonObject.class).get("count");
                if (quantity == null) continue;
                int remaining = quantity.getAsInt();
                if (remaining < 2 || remaining > target.stock || project.jobs.size() + chain.size() + 1 > MAX_JOBS) continue;
                String key = "share-" + deposit.work.id;
                if (byId.keySet().stream().anyMatch(id -> id.startsWith(key + "-"))) continue;
                int portion = remaining / 2;
                var helper = new ArrayList<Job>();
                var replacements = new HashMap<String, Job>();
                String previous = null;
                for (var stage : chain) {
                    var w = stage.work;
                    String id = key + "-" + helper.size();
                    var payload = JSON.fromJson(w.payload, com.google.gson.JsonObject.class);
                    if (w.kind == Kind.SMELT && payload.has("plannedFuel")) {
                        payload.add("fuel", payload.remove("plannedFuel"));
                        payload.remove("fuelChoices");
                    }
                    if (stage == gather) payload.addProperty("count", portion);
                    var deps = new ArrayList<>(w.needs.stream().filter(need -> !ids.contains(need)).toList());
                    if (previous != null) deps.add(previous);
                    helper.add(freshStockWork(new Work(id, w.kind, JSON.toJson(payload), deps, w.locks, previous)));
                    previous = id;
                    if (stage == gather) payload.addProperty("count", remaining - portion);
                    replacements.put(w.id, freshStockWork(new Work(w.id, w.kind, JSON.toJson(payload),
                            w.needs, w.locks, w.sameWorkerAs)));
                }
                var transfer = JSON.fromJson(deposit.work.payload, com.google.gson.JsonObject.class);
                transfer.addProperty("stock", target.stock - remaining + portion);
                var deps = new ArrayList<>(deposit.work.needs);
                deps.remove(gather.work.id);
                deps.add(previous);
                var handoff = new Work(key + "-bank", Kind.TRANSFER, JSON.toJson(transfer), deps, deposit.work.locks, previous);
                helper.add(freshStockWork(handoff));
                replacements.put(deposit.work.id, withNeeds(deposit, List.of(gather.work.id, handoff.id)));
                var jobs = new ArrayList<Job>();
                for (var job : project.jobs) {
                    if (job == deposit) jobs.addAll(helper);
                    jobs.add(replacements.getOrDefault(job.work.id, job));
                }
                var recoveries = new HashMap<>(project.supplyRecoveries);
                recoveries.put("shared:" + deposit.work.id, portion);
                commit(project.withRecovery(jobs, recoveries));
                return true;
            }
        }
        return false;
    }

    private static Job freshStockWork(Work work) {
        return new Job(work, State.WAITING, 0, null, null, 0, null, null);
    }

    synchronized List<FailedWorkstationCraft> failedWorkstationCrafts(String world) {
        var result = new ArrayList<FailedWorkstationCraft>();
        for (var project : projects.values()) {
            if (!world.equals(project.world) || project.supplyChest == null || project.repeat != null || cancelled(project)) {
                continue;
            }
            for (var craft : project.jobs) {
                var supplier = timedOutCraftSupplier(project, craft);
                if (supplier != null) result.add(new FailedWorkstationCraft(project.id, craft.work, supplier.worker));
            }
        }
        return result;
    }

    private static Job timedOutCraftSupplier(Project project, Job craft) {
        if (craft == null || craft.work.kind != Kind.CRAFT || craft.work.locks.isEmpty()
                || craft.state != State.FAILED || !TARGET_TIMEOUT.equals(craft.evidence)
                || project.supplyRecoveries.containsKey("local-craft:" + craft.work.id)) return null;
        var supplier = find(project, craft.work.sameWorkerAs);
        if (supplier == null || supplier.state != State.DONE || supplier.worker == null
                || supplier.work.kind != Kind.GATHER && !productionWork(supplier.work)
                || craft.work.needs.stream().anyMatch(id -> find(project, id).state != State.DONE)
                || !privatePreparationReady(project, craft, Set.of(supplier.work.id))) return null;
        return supplier;
    }

    synchronized boolean reassignTimedOutCraft(String world, FailedWorkstationCraft request, String worker,
                                                Set<String> inputs, boolean portable, long now) throws IOException {
        var project = projects.get(request.project);
        if (project == null || !world.equals(project.world) || project.repeat != null || project.supplyChest == null
                || cancelled(project) || inputs.isEmpty()
                || !portable && worker.equalsIgnoreCase(request.previousWorker)) return false;
        var craft = find(project, request.work.id);
        var supplier = timedOutCraftSupplier(project, craft);
        if (supplier == null || !craft.work.equals(request.work) || !supplier.worker.equals(request.previousWorker)
                || !availableProjectWorker(project, worker, now)
                || !Collections.disjoint(inputs, pendingBuildMaterials(world, worker))
                || inputs.stream().anyMatch(item -> hasPendingDepositOf(world, worker, item))) return false;
        if (reservedStorage(project) == null && projects.values().stream().anyMatch(other -> other != project
                && world.equals(other.world) && project.supplyChest.equals(reservedStorage(other)))) return false;

        var jobs = new ArrayList<>(project.jobs);
        jobs.set(jobs.indexOf(supplier), new Job(supplier.work, State.DONE, supplier.attempts, worker,
                null, 0, "Preparation satisfied by observed crafting ingredients", supplier.chest, supplier.resourceSite));
        jobs.set(jobs.indexOf(craft), freshStockWork(craft.work));
        var recoveries = new HashMap<>(project.supplyRecoveries);
        recoveries.put("local-craft:" + craft.work.id, 1);
        commit(project.withRecovery(jobs, recoveries));
        return true;
    }

    synchronized List<CarriedCraft> carriedCraftCandidates(String world, long now) {
        var result = new ArrayList<CarriedCraft>();
        for (var project : projects.values()) {
            if (!world.equals(project.world) || project.supplyChest == null || cancelled(project)) continue;
            var intermediates = new HashSet<String>();
            for (var job : project.jobs) {
                if (job.work.kind == Kind.CRAFT && job.work.sameWorkerAs != null) intermediates.add(job.work.sameWorkerAs);
            }
            for (var craft : project.jobs) {
                if (craft.work.kind != Kind.CRAFT || craft.state != State.WAITING || craft.work.sameWorkerAs == null
                        || !craft.work.needs.equals(List.of(craft.work.sameWorkerAs)) || intermediates.contains(craft.work.id)) continue;
                var recipe = JSON.fromJson(craft.work.payload, ToolRecipe.class);
                if (recipe == null || recipe.recipe == null) continue;
                var path = privateActiveCraftPreparation(project, craft, now);
                if (path.isEmpty()) continue;
                var gathering = path.get(path.size() - 1);
                result.add(new CarriedCraft(project.id, craft.work, gathering.worker, gathering.lease));
            }
        }
        return result;
    }

    private List<Job> privateActiveCraftPreparation(Project project, Job craft, long now) {
        var path = new ArrayList<Job>();
        for (var stage = find(project, craft.work.sameWorkerAs); stage != null;
             stage = stage.work.sameWorkerAs == null ? null : find(project, stage.work.sameWorkerAs)) {
            if (stage.work.kind != Kind.GATHER && stage.work.kind != Kind.CRAFT) return List.of();
            // Ingredients for a later recipe do not prove the worker has its planned mining tools.
            if (pickaxeRecipeTier(stage) >= 0) return List.of();
            path.add(stage);
            if (!pendingRecipeHandoff(stage, now)) {
                if (stage.state == State.WAITING) continue;
                if (stage.state != State.LEASED || stage.expiresAt <= now || stage.work.kind != Kind.GATHER
                        || handoffWorker(stage) != null || routeToolRequests.containsKey(stage.lease)) return List.of();
            }
            var ids = path.stream().map(job -> job.work.id).collect(java.util.stream.Collectors.toSet());
            return privatePreparationReady(project, craft, ids) ? path : List.of();
        }
        return List.of();
    }

    private static boolean pendingRecipeHandoff(Job job, long now) {
        return job.state == State.WAITING && job.work.sameWorkerAs != null && job.work.kind == Kind.GATHER
                && GATHER_REASSIGNED.equals(job.evidence) && job.expiresAt > now;
    }

    synchronized boolean offerCarriedCraftHandoff(String world, CarriedCraft request, String helper, Set<String> inputs,
                                                 java.util.function.ToIntBiFunction<String, String> heldCount,
                                                 long now) throws IOException {
        if (inputs.isEmpty() || helper.equalsIgnoreCase(request.worker)
                || !carriedCraftCandidates(world, now).contains(request)) return false;
        var project = projects.get(request.project);
        if (!availableProjectWorker(project, helper, now)) return false;
        var craft = find(project, request.work.id);
        var path = privateActiveCraftPreparation(project, craft, now);
        var gather = path.get(path.size() - 1);
        var source = gatherSource(gather.work.payload);
        String key = "carried-handoff:" + craft.work.id;
        if (source == null || gather.state != State.LEASED) return false;
        int held = heldCount.applyAsInt(request.worker, source.item);
        var quantity = JSON.fromJson(gather.work.payload, GatherQuantity.class);
        // Existing cargo stays with the gatherer. A complete or unknown count cannot be preempted.
        if (held < 0 || held > 0 && (quantity.count == null || held >= quantity.count)
                || project.supplyRecoveries.containsKey(key) && !project.supplyRecoveries.containsKey("carried-craft:" + craft.work.id)
                || !Collections.disjoint(inputs, pendingBuildMaterials(world, helper))) return false;
        for (var other : projects.values()) {
            if (!world.equals(other.world) || cancelled(other)) continue;
            for (var job : other.jobs) {
                if (job.state != State.WAITING) continue;
                if (helper.equalsIgnoreCase(job.worker) && job.expiresAt > now) return false;
                if (job.work.sameWorkerAs == null) continue;
                var supplier = find(other, job.work.sameWorkerAs);
                if (supplier.state == State.DONE && helper.equalsIgnoreCase(supplier.worker)) return false;
            }
        }
        var handoff = new Job(gather.work, State.LEASED, gather.attempts, gather.worker, gather.lease, gather.expiresAt,
                GATHER_HANDOFF + helper, gather.chest, gather.resourceSite);
        var counts = new HashMap<>(project.supplyRecoveries);
        counts.remove("carried-craft:" + craft.work.id);
        counts.put(key, 1);
        commit(project.withRecovery(project.jobs.stream().map(job -> job == gather ? handoff : job).toList(), counts));
        return true;
    }

    synchronized boolean useCarriedCraftingIngredients(String world, CarriedCraft request, Set<String> inputs,
                                                         long now) throws IOException {
        if (inputs.isEmpty() || !carriedCraftCandidates(world, now).contains(request)) return false;
        var project = projects.get(request.project);
        var craft = find(project, request.work.id);
        if (!Collections.disjoint(inputs, pendingBuildMaterials(world, request.worker))
                || inputs.stream().anyMatch(item -> hasPendingDepositOf(world, request.worker, item))) return false;
        var path = privateActiveCraftPreparation(project, craft, now);
        var gather = path.get(path.size() - 1);
        if (pendingRecipeHandoff(gather, now) && !availableProjectWorker(project, request.worker, now)) return false;
        var jobs = project.jobs.stream().map(job -> {
            if (!path.contains(job)) return job;
            return new Job(job.work, State.DONE, job.attempts, request.worker, null, 0,
                    "Preparation satisfied by observed crafting ingredients", job.chest, job.resourceSite);
        }).toList();
        var counts = new HashMap<>(project.supplyRecoveries);
        counts.remove("carried-handoff:" + craft.work.id);
        counts.put("carried-craft:" + craft.work.id, 1);
        commit(project.withRecovery(jobs, counts));
        return true;
    }

    synchronized List<CarriedSmelt> resumableSmelting(String world, long now) {
        var result = new ArrayList<CarriedSmelt>();
        for (var project : projects.values()) {
            if (!world.equals(project.world) || project.supplyChest == null || cancelled(project)) continue;
            var unavailableStations = unavailableOwnedStations(project);
            for (var job : project.jobs) {
                if (job.work.kind != Kind.SMELT || job.work.sameWorkerAs == null || job.evidence == null
                        || !Collections.disjoint(unavailableStations, job.work.locks)) continue;
                boolean recoveredInputChain = job.state == State.WAITING && job.work.needs.size() == 1
                        && job.evidence.endsWith("; reacquiring materials")
                        && missingProductionInput(job, job.evidence.substring(0, job.evidence.indexOf(';')))
                        && !project.supplyRecoveries.containsKey("carried-smelt:" + job.work.id)
                        && !stalledPrivatePreparation(project, job, find(project, job.work.sameWorkerAs)).isEmpty();
                if (recoveredInputChain || canReassignSmelting(project, job, now)
                        || !stalledFuelPreparation(project, job, now).isEmpty()) {
                    result.add(new CarriedSmelt(project.id, job.work));
                }
            }
        }
        return result;
    }

    private static Set<String> stalledFuelPreparation(Project project, Job smelt, long now) {
        if (smelt.state != State.WAITING || smelt.work.needs.size() != 1
                || resumesLoadedFurnace(smelt.work)
                || project.supplyRecoveries.containsKey("carried-smelt:" + smelt.work.id)) return Set.of();
        var fuel = find(project, smelt.work.sameWorkerAs);
        if (fuel == null || fuel.work.kind != Kind.GATHER || fuel.state != State.WAITING && fuel.state != State.FAILED
                || fuel.state == State.WAITING && now < fuel.expiresAt
                || !GATHER_STALLED.equals(fuel.evidence)) return Set.of();
        var spec = JSON.fromJson(smelt.work.payload, SmeltFuel.class);
        var source = gatherSource(fuel.work.payload);
        if (spec == null || source == null || !source.item.equals(spec.plannedFuel == null ? spec.fuel : spec.plannedFuel)) {
            return Set.of();
        }
        var stages = new HashSet<String>();
        for (var stage = fuel; stage != null && stage.state != State.DONE; stage = find(project, stage.work.sameWorkerAs)) {
            if (stage.state == State.LEASED || stage.work.kind != Kind.GATHER && !productionWork(stage.work)) return Set.of();
            stages.add(stage.work.id);
        }
        return privatePreparationReady(project, smelt, stages) ? stages : Set.of();
    }

    synchronized boolean reuseRetainedToolMaterials(String world, String worker, ResourceSite position,
                                                    Map<String, Integer> inventory, long now,
                                                    java.util.function.BiFunction<Work, Work, String> material) throws IOException {
        if (position == null || inventory.isEmpty() || hasReadyPinnedWork(world, worker)) return false;
        var reserved = pendingBuildMaterials(world, worker);
        for (var project : projects.values()) {
            if (!world.equals(project.world) || project.supplyChest == null || project.repeat != null
                    || cancelled(project) || !availableProjectWorker(project, worker, now)) continue;
            for (var gather : project.jobs) {
                if (!exhaustedPinnedGathering(gather) || checkpointDepositActive(project, gather)) continue;
                String key = "retained-tool-materials:" + gather.work.id;
                if (project.supplyRecoveries.containsKey(key)) continue;
                var pickaxe = find(project, gather.work.sameWorkerAs);
                var tool = pickaxe.work.kind == Kind.CRAFT ? JSON.fromJson(pickaxe.work.payload, ToolRecipe.class) : null;
                if (tool == null || tool.recipe == null || !PICKAXE_TIERS.contains(tool.recipe)) continue;

                // Keep the furnace receipt and reopen only the private steps that consume its output.
                var suffix = new LinkedHashSet<String>();
                var smelt = pickaxe;
                while (smelt != null && smelt.state == State.DONE
                        && (smelt.work.kind == Kind.CRAFT || smelt.work.kind == Kind.GATHER)) {
                    suffix.add(smelt.work.id);
                    smelt = find(project, smelt.work.sameWorkerAs);
                }
                if (smelt == null || smelt.state != State.DONE || smelt.work.kind != Kind.SMELT) continue;
                var furnace = smelt;
                suffix.add(furnace.work.id);
                if (!privatePreparationReady(project, gather, suffix)
                        || gather.work.needs.stream().anyMatch(id -> find(project, id).state != State.DONE)) continue;
                var spec = JSON.fromJson(furnace.work.payload, SmeltFuel.class);
                if (spec == null || spec.count < 1) continue;
                var item = material.apply(pickaxe.work, furnace.work);
                if (item == null || inventory.getOrDefault(item, 0) < spec.count || reserved.contains(item)
                        || hasPendingDepositOf(world, worker, item)) continue;
                var jobs = project.jobs.stream().map(job -> {
                    if (job == furnace) {
                        return new Job(job.work, State.DONE, job.attempts, worker, null, 0,
                                "Observed " + spec.count + " " + item + " already carried by the worker", job.chest, job.resourceSite);
                    }
                    if (job == gather || suffix.contains(job.work.id)) {
                        var site = job == gather ? job.resourceSite
                                : job.work.kind == Kind.GATHER ? position : null;
                        return new Job(job.work, State.WAITING, 0, null, null, 0, RETAINED_TOOL_MATERIALS, job.chest, site);
                    }
                    return job;
                }).toList();
                var recoveries = new HashMap<>(project.supplyRecoveries);
                recoveries.put(key, 1);
                commit(project.withRecovery(jobs, recoveries));
                return true;
            }
        }
        return false;
    }

    private boolean hasReadyPinnedWork(String world, String worker) {
        for (var project : projects.values()) {
            if (!world.equals(project.world) || cancelled(project)) continue;
            for (var job : project.jobs) {
                if (job.state != State.WAITING || job.work.sameWorkerAs == null) continue;
                var prior = find(project, job.work.sameWorkerAs);
                if (prior.state == State.DONE && worker.equalsIgnoreCase(prior.worker)
                        && job.work.needs.stream().allMatch(id -> find(project, id).state == State.DONE)) return true;
            }
        }
        return false;
    }

    synchronized List<CarriedSmelt> reusableSmeltingOutputs(String world) {
        var result = new ArrayList<CarriedSmelt>();
        for (var project : projects.values()) {
            if (!world.equals(project.world) || project.supplyChest == null || project.repeat != null || cancelled(project)) continue;
            for (var job : project.jobs) {
                if (canUseCarriedSmeltingOutput(project, job)) result.add(new CarriedSmelt(project.id, job.work));
            }
        }
        return result;
    }

    private static boolean canUseCarriedSmeltingOutput(Project project, Job job) {
        if (resumesLoadedFurnace(job.work)) return false;
        if (rebuildingSmeltingOutput(job)) return true;
        return job.work.kind == Kind.SMELT && job.state == State.WAITING && job.evidence == null
                && job.work.sameWorkerAs != null && find(project, job.work.sameWorkerAs).state != State.DONE
                && project.jobs.stream().anyMatch(next -> next.state == State.WAITING
                    && job.work.id.equals(next.work.sameWorkerAs));
    }

    private static boolean rebuildingSmeltingOutput(Job job) {
        return job.work.kind == Kind.SMELT && job.work.sameWorkerAs != null && (timedOutSmelt(job) || job.state == State.WAITING
                && job.evidence != null && job.evidence.endsWith("; reacquiring materials")
                && (job.evidence.startsWith("Missing ingredients for ") || job.evidence.startsWith("Missing furnace ")));
    }

    private static boolean timedOutSmelt(Job job) {
        return job.work.kind == Kind.SMELT && job.state == State.FAILED && TARGET_TIMEOUT.equals(job.evidence);
    }

    private static String timedOutSmeltKey(Job job) {
        return "timed-out-smelting:" + job.work.id;
    }

    synchronized boolean reuseCarriedSmeltingOutput(String world, CarriedSmelt candidate, String worker,
                                                     String item, long now,
                                                     java.util.function.ToIntBiFunction<String, String> held) throws IOException {
        var project = projects.get(candidate.project);
        var smelt = find(project, candidate.work.id);
        if (smelt == null || !world.equals(project.world) || project.supplyChest == null || project.repeat != null
                || cancelled(project) || !smelt.work.equals(candidate.work) || !canUseCarriedSmeltingOutput(project, smelt)
                || !availableProjectWorker(project, worker, now)) return false;
        var spec = JSON.fromJson(smelt.work.payload, SmeltFuel.class);
        if (spec == null || spec.count < 1 || held.applyAsInt(worker, item) < spec.count
                || pendingBuildMaterials(world, worker).contains(item) || hasPendingDepositOf(world, worker, item)) return false;

        var ancestors = new HashSet<String>();
        for (var stage = find(project, smelt.work.sameWorkerAs); stage != null;
             stage = find(project, stage.work.sameWorkerAs)) {
            if (stage.work.kind != Kind.GATHER && stage.work.kind != Kind.CRAFT && stage.work.kind != Kind.SMELT) return false;
            if (stage.state == State.LEASED) {
                var source = stage.work.kind == Kind.GATHER ? gatherSource(stage.work.payload) : null;
                if (source == null || handoffWorker(stage) != null || held.applyAsInt(stage.worker, source.item) != 0) {
                    return false;
                }
            }
            ancestors.add(stage.work.id);
        }
        if (ancestors.isEmpty() || !privatePreparationReady(project, smelt, ancestors)
                || smelt.work.needs.stream().anyMatch(id -> !ancestors.contains(id) && find(project, id).state != State.DONE)) {
            return false;
        }
        for (var other : projects.values()) {
            if (!world.equals(other.world) || cancelled(other)) continue;
            for (var job : other.jobs) {
                if (job.state != State.WAITING || job.work.sameWorkerAs == null) continue;
                var prior = find(other, job.work.sameWorkerAs);
                if (prior != null && prior.state == State.DONE && worker.equalsIgnoreCase(prior.worker)) return false;
            }
        }
        var jobs = project.jobs.stream().map(job -> {
            if (job == smelt) {
                return new Job(job.work, State.DONE, job.attempts, worker, null, 0,
                        "Observed " + spec.count + " " + item + " already carried by the worker", job.chest, job.resourceSite);
            }
            if (!ancestors.contains(job.work.id) || job.state == State.DONE) return job;
            return new Job(job.work, State.DONE, job.attempts, worker, null, 0,
                    "Preparation fulfilled by the carried furnace output", job.chest, job.resourceSite);
        }).toList();
        commit(project.withJobs(jobs));
        return true;
    }

    private static boolean canReassignSmelting(Project project, Job job, long now) {
        if (job.state == State.WAITING && CARRIED_SMELT_ASSIGNED.equals(job.evidence)) return job.expiresAt <= now;
        if (job.state != State.FAILED || job.evidence == null
                || job.work.needs.stream().anyMatch(id -> find(project, id).state != State.DONE)) return false;
        if (timedOutSmelt(job)) return !project.supplyRecoveries.containsKey(timedOutSmeltKey(job));
        int suffix = job.evidence.indexOf(" after ");
        return suffix >= 0 && missingProductionInput(job, job.evidence.substring(0, suffix));
    }

    synchronized boolean resumeCarriedSmelting(String world, CarriedSmelt request, String worker, String fuel,
                                                long now) throws IOException {
        return resumeCarriedSmelting(world, request, worker, fuel, Set.of(), now);
    }

    synchronized Set<String> reservedSmeltingInputs(String world, String worker, Set<String> candidates) {
        var reserved = new HashSet<>(pendingBuildMaterials(world, worker));
        candidates.stream().filter(item -> hasPendingDepositOf(world, worker, item)).forEach(reserved::add);
        return reserved;
    }

    synchronized boolean resumeCarriedSmelting(String world, CarriedSmelt request, String worker, String fuel,
                                                Set<String> choices, long now) throws IOException {
        if (!resumableSmelting(world, now).contains(request) || fuel == null || !fuel.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) return false;
        if (!choices.isEmpty() && (!choices.contains(fuel) || choices.size() > 36
                || choices.stream().anyMatch(item -> !item.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")))) return false;
        var project = projects.get(request.project);
        if (!availableProjectWorker(project, worker, now)) return false;
        var smelt = find(project, request.work.id);
        var spec = JSON.fromJson(smelt.work.payload, SmeltFuel.class);
        var inputs = new HashSet<>(choices);
        inputs.add(fuel);
        inputs.add(spec.input);
        if (!Collections.disjoint(reservedSmeltingInputs(world, worker, inputs), inputs)) return false;
        var stages = stalledPrivatePreparation(project, smelt, find(project, smelt.work.sameWorkerAs));
        if (stages.isEmpty()) stages = stalledFuelPreparation(project, smelt, now);
        var preparedStages = stages;
        var payload = JSON.fromJson(smelt.work.payload, com.google.gson.JsonObject.class);
        if (!payload.has("plannedFuel")) payload.addProperty("plannedFuel", spec.fuel);
        payload.addProperty("fuel", fuel);
        if (!choices.isEmpty()) payload.add("fuelChoices", JSON.toJsonTree(new TreeSet<>(choices)));
        else payload.remove("fuelChoices");
        var work = new Work(smelt.work.id, smelt.work.kind, JSON.toJson(payload), smelt.work.needs,
                smelt.work.locks, smelt.work.sameWorkerAs);
        if (canReassignSmelting(project, smelt, now)) {
            var assigned = new Job(work, State.WAITING, 0, worker, null, now + WORKER_RECONNECT_GRACE_MS,
                    CARRIED_SMELT_ASSIGNED, smelt.chest, smelt.resourceSite);
            if (timedOutSmelt(smelt)) {
                var counts = new HashMap<>(project.supplyRecoveries);
                counts.put(timedOutSmeltKey(smelt), 1);
                commit(project.withRecovery(project.jobs.stream().map(job -> job == smelt ? assigned : job).toList(), counts));
            } else replace(project, assigned);
            return true;
        }
        var jobs = project.jobs.stream().map(job -> {
            if (job == smelt) return new Job(work, State.WAITING, job.attempts, null, null, 0,
                    "Resuming smelting with observed carried supplies", job.chest, job.resourceSite);
            if (!preparedStages.contains(job.work.id)) return job;
            return new Job(job.work, State.DONE, job.attempts, worker, null, 0,
                    "Preparation satisfied by observed carried smelting supplies", job.chest, job.resourceSite);
        }).toList();
        var counts = new HashMap<>(project.supplyRecoveries);
        counts.put("carried-smelt:" + smelt.work.id, 1);
        commit(project.withRecovery(jobs, counts));
        return true;
    }

    synchronized Assignment offerSmeltingRefill(String world, String worker, String projectId,
                                                Map<String, Integer> toolUses, long now) throws IOException {
        if (toolUses == null || toolUses.isEmpty()) return null;
        for (var project : projects.values()) {
            if (project.supplyChest == null || !world.equals(project.world) || cancelled(project)
                    || projectId != null && !projectId.equals(project.id)
                    || !availableProjectWorker(project, worker, now)) continue;
            var unavailableStations = unavailableOwnedStations(project);
            for (var smelt : project.jobs) {
                if (smelt.work.kind != Kind.SMELT || smelt.state != State.FAILED || smelt.work.sameWorkerAs == null
                        || smelt.evidence == null || !Collections.disjoint(unavailableStations, smelt.work.locks)) continue;
                boolean exhaustedInputs = smelt.evidence.startsWith("Missing furnace input ") && canReassignSmelting(project, smelt, now);
                boolean timedOut = timedOutSmelt(smelt)
                        && smelt.work.needs.stream().allMatch(id -> find(project, id).state == State.DONE);
                if (!exhaustedInputs && !timedOut) continue;
                String recoveryKey = "smelting-refill:" + smelt.work.id;
                if (project.supplyRecoveries.containsKey(recoveryKey)) continue;
                var input = JSON.fromJson(smelt.work.payload, SmeltFuel.class).input;
                var path = new LinkedHashSet<String>();
                for (var stage = find(project, smelt.work.sameWorkerAs); stage != null;
                     stage = find(project, stage.work.sameWorkerAs)) {
                    if (stage.state != State.DONE || stage.work.kind != Kind.GATHER) break;
                    var source = gatherSource(stage.work.payload);
                    if (source == null) break;
                    path.add(stage.work.id);
                    if (!input.equals(source.item)) continue;
                    var prerequisite = find(project, stage.work.sameWorkerAs);
                    if (prerequisite == null || prerequisite.state != State.DONE || prerequisite.work.kind != Kind.CRAFT) break;
                    var recipe = JSON.fromJson(prerequisite.work.payload, ToolRecipe.class);
                    int tier = recipe == null || recipe.recipe == null ? -1 : PICKAXE_TIERS.indexOf(recipe.recipe);
                    if (tier < 0 || carriedMiningPickaxe(project, stage, tier, toolUses) == null
                            || !privatePreparationReady(project, smelt, path)) break;
                    var lease = new Job(stage.work, State.LEASED, 1, worker, UUID.randomUUID(),
                            now + LEASE_MS, null, stage.chest, gatheringSite(project, stage));
                    var jobs = project.jobs.stream().map(job -> {
                        if (job.work.id.equals(lease.work.id)) return lease;
                        if (job == smelt || path.contains(job.work.id)) return freshStockWork(job.work);
                        return job;
                    }).toList();
                    var recoveries = new HashMap<>(project.supplyRecoveries);
                    recoveries.put(recoveryKey, 1);
                    commit(project.withRecovery(jobs, recoveries));
                    return assignment(project, lease);
                }
            }
        }
        return null;
    }

    private boolean availableProjectWorker(Project project, String worker, long now) {
        return availableProjectWorker(project, worker, now, null);
    }

    private boolean availableProjectWorker(Project project, String worker, long now, Job replacedGathering) {
        long lastSeen = Math.max(workerSeen.getOrDefault(workerKey(project.world, worker, project.id), 0L),
                workerSeen.getOrDefault(workerKey(project.world, worker, null), 0L));
        return lastSeen > 0 && lastSeen >= lastSafetyWait(project.world, worker, project.id)
                && now - lastSeen <= LEASE_MS && projects.values().stream().noneMatch(p -> p.jobs.stream()
                .anyMatch(job -> job != replacedGathering && workerCommittedToLease(job, worker) || job.state == State.WAITING
                        && CARRIED_SMELT_ASSIGNED.equals(job.evidence) && job.expiresAt > now
                        && worker.equalsIgnoreCase(job.worker)
                        && Collections.disjoint(unavailableOwnedStations(p), job.work.locks)));
    }

    synchronized Assignment offerGatheringHandoff(String world, String worker, String projectId, long now,
                                                  java.util.function.ToIntBiFunction<String, String> heldCount) throws IOException {
        if (projects.values().stream().flatMap(project -> project.jobs.stream()).anyMatch(job -> workerCommittedToLease(job, worker))) return null;
        for (Project project : projects.values()) {
            if (!world.equals(project.world) || cancelled(project)
                    || projectId != null && !projectId.equals(project.id)) continue;
            for (Job job : project.jobs) {
                if (job.state != State.LEASED || job.expiresAt <= now || job.work.kind != Kind.GATHER
                        || job.work.sameWorkerAs != null || handoffWorker(job) != null) continue;
                var source = gatherSource(job.work.payload);
                if (source == null || pendingBuildMaterials(world, worker).contains(source.item)
                        || hasPendingDepositOf(world, worker, source.item)) continue;
                int candidate = heldCount.applyAsInt(worker, source.item);
                if (candidate < 16) continue;
                int current = heldCount.applyAsInt(job.worker, source.item);
                if (current < 0) continue;
                var deposit = contributionDeposit(project, job);
                if (deposit == null) continue;
                if (candidate < current + 16 || candidate <= 2 * current) {
                    var contribution = offerContribution(project, job, deposit, source.item, worker, current + candidate,
                            false, now, null, false, 0);
                    if (contribution != null) return contribution;
                    continue;
                }
                // Keep the current lease valid through its signed deadline. The new worker must wait.
                replace(project, new Job(job.work, State.LEASED, job.attempts, job.worker, job.lease, job.expiresAt,
                        GATHER_HANDOFF + worker, job.chest, job.resourceSite));
                return null;
            }
        }
        return null;
    }

    synchronized Assignment offerInterruptedDeposit(String world, String worker, String projectId, long now,
                                                     java.util.function.ToIntBiFunction<String, String> heldCount) throws IOException {
        return offerInterruptedDeposit(world, worker, projectId, now, null, heldCount);
    }

    synchronized Assignment offerInterruptedDeposit(String world, String worker, String projectId, long now,
                                                     ResourceSite position,
                                                     java.util.function.ToIntBiFunction<String, String> heldCount) throws IOException {
        return offerInterruptedDeposit(world, worker, projectId, now, position, heldCount, 0);
    }

    synchronized Assignment offerInterruptedDeposit(String world, String worker, String projectId, long now,
                                                     ResourceSite position,
                                                     java.util.function.ToIntBiFunction<String, String> heldCount,
                                                     int returnRevision) throws IOException {
        return offerInterruptedDeposit(world, worker, projectId, now, position, heldCount, CargoRecovery.ANY, returnRevision);
    }

    synchronized Assignment offerCheckpointDeposit(String world, String worker, String projectId, long now,
                                                   ResourceSite position,
                                                   java.util.function.ToIntBiFunction<String, String> heldCount) throws IOException {
        return offerCheckpointDeposit(world, worker, projectId, now, position, heldCount, 0);
    }

    synchronized Assignment offerCheckpointDeposit(String world, String worker, String projectId, long now,
                                                     ResourceSite position,
                                                     java.util.function.ToIntBiFunction<String, String> heldCount,
                                                     int returnRevision) throws IOException {
        return offerInterruptedDeposit(world, worker, projectId, now, position, heldCount, CargoRecovery.CHECKPOINT, returnRevision);
    }

    synchronized Assignment offerUrgentMiningDeposit(String world, String worker, String projectId, long now,
                                                      ResourceSite position,
                                                      java.util.function.ToIntBiFunction<String, String> heldCount,
                                                      int returnRevision) throws IOException {
        expire(now);
        if (returnRevision >= STAGED_STOCK_RETURN_REVISION) {
            for (var project : projects.values()) {
                if (!world.equals(project.world) || cancelled(project) || projectId != null && !projectId.equals(project.id)) continue;
                for (var job : project.jobs) {
                    if (job.state == State.LEASED && travelingContribution(job) && worker.equalsIgnoreCase(job.worker)) {
                        return assignment(project, job);
                    }
                }
            }
        }
        var checkpoint = offerCheckpointDeposit(world, worker, projectId, now, position, heldCount, returnRevision);
        return checkpoint != null ? checkpoint : offerInterruptedDeposit(world, worker, projectId, now, position,
                heldCount, CargoRecovery.TOOL_FAILURE, returnRevision);
    }

    synchronized boolean awaitingContributionRetry(String world, String worker, String projectId, long now,
                                                   java.util.function.ToIntBiFunction<String, String> heldCount) {
        for (var project : projects.values()) {
            if (!world.equals(project.world) || project.supplyChest == null || cancelled(project)
                    || projectId != null && !projectId.equals(project.id)) continue;
            for (var deposit : project.jobs) {
                if (deposit.state != State.WAITING || !CONTRIBUTION_RETRY.equals(deposit.evidence)
                        || now >= deposit.expiresAt || !project.supplyRecoveries.containsKey(contributionCargo(deposit, worker))) {
                    continue;
                }
                var target = transferTarget(deposit);
                if (target != null && heldCount.applyAsInt(worker, target.item) > 0) return true;
            }
        }
        return false;
    }

    synchronized boolean awaitingMiningCheckpoint(String world, String worker, String projectId, long now,
                                                  java.util.function.ToIntBiFunction<String, String> heldCount) {
        for (var project : projects.values()) {
            if (!world.equals(project.world) || project.supplyChest == null || cancelled(project)
                    || projectId != null && !projectId.equals(project.id)) continue;
            for (var gather : project.jobs) {
                if (gather.state != State.WAITING || !CARGO_CHECKPOINT.equals(gather.evidence)
                        || now >= gather.expiresAt || !worker.equalsIgnoreCase(gather.worker)
                        || cargoCheckpoint(project, gather) == 0) continue;
                var source = gatherSource(gather.work.payload);
                if (heldCount.applyAsInt(worker, source.item) > 0) return true;
            }
        }
        return false;
    }

    private Assignment offerInterruptedDeposit(String world, String worker, String projectId, long now,
                                               ResourceSite position,
                                               java.util.function.ToIntBiFunction<String, String> heldCount,
                                               CargoRecovery mode, int returnRevision) throws IOException {
        if (projects.values().stream().flatMap(project -> project.jobs.stream())
                .anyMatch(job -> workerCommittedToLease(job, worker))) return null;
        var reserved = pendingBuildMaterials(world, worker);
        for (var project : projects.values()) {
            if (!world.equals(project.world) || project.supplyChest == null || project.repeat != null
                    || projectId != null && !projectId.equals(project.id)) continue;
            for (var gather : project.jobs) {
                if (gather.work.kind != Kind.GATHER) continue;
                var deposit = contributionDeposit(project, gather);
                if (deposit == null) continue;
                boolean replacingMissingCargo = mode == CargoRecovery.ANY && gather.state == State.DONE
                        && gather.worker != null && !worker.equalsIgnoreCase(gather.worker);
                if (gather.state == State.DONE && !replacingMissingCargo) continue;
                boolean checkpoint = CARGO_CHECKPOINT.equals(gather.evidence) && cargoCheckpoint(project, gather) > 0;
                boolean missingTools = RECOVERING_TOOLS.equals(gather.evidence) || EXHAUSTED_TOOLS.equals(gather.evidence);
                if (mode == CargoRecovery.CHECKPOINT && !checkpoint || mode == CargoRecovery.TOOL_FAILURE && !missingTools) continue;
                boolean interrupted = gather.state != State.LEASED && (missingTools
                        || GATHER_STALLED.equals(gather.evidence) || LEASE_EXPIRED.equals(gather.evidence) || checkpoint);
                boolean returningCargo = deposit.chest != null && CONTRIBUTION_SETTLED.equals(deposit.evidence);
                boolean coveringActiveGather = mode == CargoRecovery.CARRIED_GOAL;
                if (coveringActiveGather) {
                    if (gather.state != State.LEASED || now >= gather.expiresAt
                            || GATHER_STOCK_CONFIRMED.equals(gather.evidence) || handoffWorker(gather) != null) continue;
                } else if (!interrupted && !returningCargo && !replacingMissingCargo) continue;
                var source = gatherSource(gather.work.payload);
                if (source == null || reserved.contains(source.item) || hasPendingDepositOf(world, worker, source.item)) continue;
                int held = heldCount.applyAsInt(worker, source.item);
                var cargo = contributionCargo(deposit, worker);
                if (held == 0 && CONTRIBUTION_SETTLED.equals(deposit.evidence) && project.supplyRecoveries.containsKey(cargo)) {
                    commit(project.withContribution(project.jobs, cargo, 0, null, 0, 0));
                    return null;
                }
                if (held <= 0) continue;
                if (replacingMissingCargo && !coversMissingDepositCargo(project, gather, deposit, source.item, held, heldCount)) continue;
                if (coveringActiveGather) {
                    var target = transferTarget(deposit);
                    if (target == null) continue;
                    int missing = target.stock - (deposit.chest == null ? 0 : stockCount(deposit.chest.report, source.item));
                    int originalHeld = heldCount.applyAsInt(gather.worker, source.item);
                    if (missing < 1 || held < missing || originalHeld < 0 || originalHeld >= missing) continue;
                }
                var assignment = offerContribution(project, gather, deposit, source.item, worker,
                        held, true, now, position, coveringActiveGather, returnRevision);
                if (assignment != null) return assignment;
                if (interrupted && (checkpoint || missingTools)) {
                    assignment = offerEarlierContribution(project, deposit, source.item, worker, held,
                            now, position, returnRevision);
                    if (assignment != null) return assignment;
                }
            }
        }
        return null;
    }

    private static boolean coversMissingDepositCargo(Project project, Job gather, Job deposit, String item, int held,
                                                     java.util.function.ToIntBiFunction<String, String> heldCount) {
        var target = transferTarget(deposit);
        if (target == null || !item.equals(target.item) || !deposit.work.locks.contains(project.supplyChest)) return false;
        var stock = new HashMap<String, ChestObservation>();
        collectChestStock(project.world, project, stock);
        var observation = stock.get(project.supplyChest);
        if (observation == null) return false;
        int missing = target.stock - stockCount(observation.report, item);
        if (missing < 1 || held < missing) return false;
        int originalHeld = heldCount.applyAsInt(gather.worker, item);
        return originalHeld >= 0 && originalHeld < missing;
    }

    private Assignment offerEarlierContribution(Project project, Job blockedDeposit, String item, String worker,
                                                int held, long now, ResourceSite position, int returnRevision) throws IOException {
        var pending = new ArrayDeque<>(blockedDeposit.work.needs);
        var visited = new HashSet<String>();
        while (!pending.isEmpty()) {
            String id = pending.removeFirst();
            if (!visited.add(id)) continue;
            var deposit = find(project, id);
            if (deposit.state == State.DONE || deposit.work.kind != Kind.TRANSFER
                    || !deposit.work.locks.contains(project.supplyChest) || !depositTarget(deposit)) continue;
            var target = transferTarget(deposit);
            if (target == null || !item.equals(target.item)) continue;
            var gather = deposit.work.sameWorkerAs == null ? null : find(project, deposit.work.sameWorkerAs);
            boolean activeGather = gather != null && gather.state == State.LEASED && gather.expiresAt > now
                    && handoffWorker(gather) == null && !GATHER_STOCK_CONFIRMED.equals(gather.evidence);
            boolean awaitingGather = deposit.state == State.WAITING && gather != null
                    && (gather.state == State.WAITING || gather.state == State.FAILED || activeGather);
            boolean failedDelivery = deposit.state == State.FAILED && TARGET_TIMEOUT.equals(deposit.evidence)
                    && gather != null && gather.state == State.DONE && deposit.chest != null;
            if ((awaitingGather || failedDelivery) && gather.work.kind == Kind.GATHER) {
                var source = gatherSource(gather.work.payload);
                if (source != null && item.equals(source.item)) {
                    // The earlier miner keeps its lease until new stock is actually observed.
                    var assignment = offerContribution(project, gather, deposit, item, worker, held,
                            true, now, position, activeGather, returnRevision);
                    if (assignment != null) return assignment;
                }
            }
            pending.addAll(deposit.work.needs);
        }
        return null;
    }

    private static Job contributionDeposit(Project project, Job gather) {
        return project.jobs.stream().filter(job -> job.state == State.WAITING && job.work.kind == Kind.TRANSFER
                && gather.work.id.equals(job.work.sameWorkerAs) && depositTarget(job)).findFirst().orElse(null);
    }

    private static boolean checkpointDepositActive(Project project, Job gather) {
        return project.jobs.stream().anyMatch(job -> job.state == State.LEASED && contributionInProgress(job)
                && gather.work.id.equals(job.work.sameWorkerAs));
    }

    private static String carriedMiningPickaxe(Project project, Job gather, int tier, Map<String, Integer> toolUses) {
        int checkpoint = cargoCheckpoint(project, gather);
        int minimumUses = RETAINED_TOOL_MATERIALS.equals(gather.evidence)
                ? SubsurfaceAccess.miningHarvestReserve(0) + 1 : SubsurfaceAccess.miningHarvestReserve(checkpoint);
        return PICKAXE_TIERS.subList(tier, PICKAXE_TIERS.size()).stream()
                .filter(tool -> toolUses.getOrDefault(tool, 0) >= minimumUses).findFirst().orElse(null);
    }

    private static boolean carriedProspectingKit(Project project, Job gather, Job harvestTool, Set<String> skipped,
                                                  Map<String, Integer> toolUses,
                                                  java.util.function.ToIntFunction<String> held) {
        var source = gatherSource(gather.work.payload);
        if (source == null || !SubsurfaceAccess.deepResource(source.resource)) return true;
        boolean suppliesPortableTable = false;
        for (String id : skipped) {
            var stage = find(project, id);
            if (stage.work.kind != Kind.CRAFT) continue;
            var recipe = JSON.fromJson(stage.work.payload, InventoryRecipe.class);
            if (recipe == null || recipe.count == null) continue;
            if ("minecraft:stone_pickaxe".equals(recipe.recipe) && recipe.count > 1
                    && toolUses.getOrDefault(recipe.recipe, 0) < SubsurfaceAccess.PROSPECTING_ROUTE_USES) return false;
            if ("minecraft:crafting_table".equals(recipe.recipe) && recipe.inventory) {
                if (held.applyAsInt(recipe.recipe) < recipe.count) return false;
                suppliesPortableTable = true;
            }
        }
        String predecessor = harvestTool.work.sameWorkerAs;
        if (!suppliesPortableTable || predecessor == null || !skipped.contains(predecessor)) return true;
        var sticks = find(project, predecessor);
        if (sticks.work.kind != Kind.CRAFT) return true;
        var recipe = JSON.fromJson(sticks.work.payload, InventoryRecipe.class);
        // The carried harvest pickaxe replaces the final craft, which would consume two sticks.
        return recipe == null || !"minecraft:stick".equals(recipe.recipe) || recipe.count == null
                || held.applyAsInt(recipe.recipe) >= recipe.count - 2;
    }

    private static int cargoCheckpoint(Project project, Job gather) {
        if (gather.work.kind != Kind.GATHER || project.repeat != null || project.supplyChest == null) return 0;
        var source = gatherSource(gather.work.payload);
        if (source == null) return 0;
        boolean wood = ResourceCatalog.isWood(source.resource);
        Integer depth = SubsurfaceAccess.prospectingAltitude(source.resource);
        if (!wood && (depth == null || depth > 0)) return 0;
        var deposit = contributionDeposit(project, gather);
        if (deposit == null || !deposit.work.locks.contains(project.supplyChest)
                || wood && !depositPrerequisitesReady(project, gather, deposit)
                || project.jobs.stream().anyMatch(job -> job != deposit && job.work.needs.contains(gather.work.id))) return 0;
        var count = JSON.fromJson(gather.work.payload, com.google.gson.JsonObject.class).get("count");
        int limit = wood ? WOOD_CARGO_LIMIT : MINING_CARGO_LIMIT;
        return count != null && count.getAsInt() > limit ? limit : 0;
    }

    synchronized Assignment offerGatheringStock(String world, String worker, String projectId, long now,
                                                ResourceSite position,
                                                java.util.function.ToIntBiFunction<String, String> heldCount) throws IOException {
        if (position == null || projects.values().stream().flatMap(project -> project.jobs.stream())
                .anyMatch(job -> workerCommittedToLease(job, worker))) return null;
        var carried = pendingBuildMaterials(world, worker);
        for (var project : projects.values()) {
            if (!world.equals(project.world) || project.supplyChest == null || project.repeat != null
                    || projectId != null && !projectId.equals(project.id)) continue;
            for (var gather : project.jobs) {
                if (gather.state != State.FAILED || gather.work.kind != Kind.GATHER || gather.work.sameWorkerAs != null
                        || !GATHER_STALLED.equals(gather.evidence)) continue;
                String key = "gather-stock:" + gather.work.id;
                if (project.supplyRecoveries.containsKey(key)) continue;
                var source = gatherSource(gather.work.payload);
                if (source == null || !source.item.contains(":") || carried.contains(source.item)
                        || hasPendingDepositOf(world, worker, source.item)) continue;
                var count = JSON.fromJson(gather.work.payload, com.google.gson.JsonObject.class).get("count");
                if (count == null) continue;
                int required = count.getAsInt();
                int held = heldCount.applyAsInt(worker, source.item);
                if (held <= 0 || held < required - held || held >= required) continue;
                var pickup = gatheringStockPickup(project, gather, source.item, required, required - held, position);
                if (pickup == null) continue;
                var lease = new Job(pickup, State.LEASED, gather.attempts, worker, UUID.randomUUID(), now + LEASE_MS,
                        "Completing gathering from carried cargo and project stock", null, null, gather.work);
                var recoveries = new HashMap<>(project.supplyRecoveries);
                recoveries.put(key, 1);
                var jobs = project.jobs.stream().map(job -> job == gather ? lease : job).toList();
                commit(project.withRecovery(jobs, recoveries));
                return assignment(project, lease);
            }
        }
        return null;
    }

    private Work gatheringStockPickup(Project project, Job gather, String item, int required, int missing,
                                      ResourceSite position) {
        if (gather.work.needs.stream().anyMatch(id -> find(project, id).state != State.DONE)) return null;
        var observed = new HashMap<String, ChestObservation>();
        collectChestStock(project.world, project, observed);
        var stock = observed.get(project.supplyChest);
        if (stock == null || stockCount(stock.report, item) < missing) return null;
        Job station = null;
        for (var job : project.jobs) {
            if (job.work.kind != Kind.TRANSFER || !job.work.locks.contains(project.supplyChest)) continue;
            var transfer = transferTarget(job);
            if (transfer == null) continue;
            if ("VERIFY_STOCK".equals(transfer.direction)
                    && (item.equals(transfer.item) || "any_logs".equals(transfer.item)
                    && ResourceCatalog.blocks("any_logs", "both").contains(item))
                    && stockCount(stock.report, transfer.item) - missing < transfer.stock) return null;
            if (job.state != State.DONE && ("TAKE".equals(transfer.direction) || "WITHDRAW".equals(transfer.direction))
                    && (item.equals(transfer.item) || transfer.item == null || !transfer.item.contains(":"))) return null;
            if (job.state == State.DONE && job.chest != null) station = job;
        }
        if (station == null) return null;
        var payload = JSON.fromJson(station.work.payload, com.google.gson.JsonObject.class);
        var target = JSON.fromJson(payload, StationTarget.class).target;
        if (target == null || distance(position, target) > STOCK_RECOVERY_RADIUS
                || target.y() - position.y > CONSTRUCTION_PICKUP_RETRY_CLIMB) return null;
        var locks = new HashSet<>(gather.work.locks);
        locks.addAll(station.work.locks);
        for (var other : projects.values()) {
            if (!project.world.equals(other.world)) continue;
            if (other != project && project.supplyChest.equals(reservedStorage(other))
                    || other.jobs.stream().anyMatch(job -> holdsWorkLocks(job)
                    && !Collections.disjoint(locks, job.work.locks))) return null;
        }
        payload.addProperty("direction", "TAKE");
        payload.addProperty("item", item);
        payload.addProperty("stock", required);
        return new Work(gather.work.id, Kind.TRANSFER, JSON.toJson(payload), gather.work.needs, locks);
    }

    private Assignment offerContribution(Project project, Job gather, Job deposit, String item, String worker,
                                         int carriedTotal, boolean interrupted, long now, ResourceSite position,
                                         boolean coveringActiveGather, int returnRevision) throws IOException {
        // Older journals used the settled marker even when the worker never reached the chest.
        boolean legacyRetry = deposit.attempts == 0 && CONTRIBUTION_SETTLED.equals(deposit.evidence);
        var storage = find(project, "setup-storage");
        String rebuiltRetryKey = rebuiltStorageRetryKey(deposit);
        // Station repair invalidates the receipt. Its retry history belongs to the lost chest.
        boolean rebuiltStorageRetry = interrupted && deposit.chest == null && CONTRIBUTION_SETTLED.equals(deposit.evidence)
                && storage != null && storage.state == State.DONE && Objects.equals(project.supplyChest, stationKey(storage))
                && project.supplyRecoveries.containsKey(stationRepairKey(storage))
                && !project.supplyRecoveries.containsKey(rebuiltRetryKey);
        boolean retry = legacyRetry || rebuiltStorageRetry
                || (deposit.attempts == 1 && CONTRIBUTION_RETRY.equals(deposit.evidence));
        var target = transferTarget(deposit);
        var payload = JSON.fromJson(gather.work.payload, com.google.gson.JsonObject.class);
        if (target == null || !item.equals(target.item) || payload == null || !payload.has("count")) return null;
        int stock = deposit.chest == null ? 0 : stockCount(deposit.chest.report, item);
        boolean failedDelivery = deposit.state == State.FAILED && TARGET_TIMEOUT.equals(deposit.evidence)
                && returnRevision >= STAGED_STOCK_RETURN_REVISION && carriedTotal >= target.stock - stock;
        boolean additionalCargo = interrupted && deposit.chest != null
                && (CONTRIBUTION_SETTLED.equals(deposit.evidence) || failedDelivery);
        String cargo = contributionCargo(deposit, worker);
        int earlierCount = project.supplyRecoveries.getOrDefault(cargo, 0);
        var origin = project.contributionOrigins.get(cargo);
        var station = JSON.fromJson(deposit.work.payload, StationTarget.class).target;
        // A newer uphill return method gets one chance with retained cargo, even at the same origin.
        boolean upgradedReturn = interrupted && CONTRIBUTION_SETTLED.equals(deposit.evidence)
                && earlierCount > 0 && origin != null && station != null && position != null
                && station.y() - position.y >= 5
                && returnRevision > project.supplyRecoveries.getOrDefault(cargo + ":route", 0);
        if (project.repeat != null || project.supplyChest == null
                || !additionalCargo && !upgradedReturn && (deposit.chest != null
                    || !retry && (deposit.attempts != 0 || CONTRIBUTION_SETTLED.equals(deposit.evidence)))
                || now < deposit.expiresAt || !deposit.work.locks.contains(project.supplyChest)
                || project.jobs.stream().anyMatch(job -> job != deposit && job.work.needs.contains(gather.work.id))) return null;
        if (additionalCargo) {
            if (stock >= target.stock) return null;
            // Older journals recorded the count but lacked a location. Let a live position anchor one new attempt.
            boolean missingOldOrigin = origin == null && position != null;
            // A smaller stack can cover the remainder after the chest advanced since this carrier's attempt.
            Integer earlierStock = project.supplyRecoveries.get(cargo + ":stock");
            boolean newCargoAfterDeposit = coveringActiveGather && carriedTotal < earlierCount
                    && earlierStock != null && stock > earlierStock;
            if (carriedTotal <= earlierCount && !missingOldOrigin && !newCargoAfterDeposit && !upgradedReturn
                    && !differentContributionApproach(deposit, origin, position)) return null;
        }
        int goal = payload.get("count").getAsInt();
        boolean travel = interrupted && returnRevision >= STAGED_STOCK_RETURN_REVISION && station != null;
        if (!interrupted && carriedTotal < goal || ownChestContributionBlocked(project, gather, deposit, travel)) return null;
        int attempts = !rebuiltStorageRetry && (retry || additionalCargo || upgradedReturn) ? 1 : 0;
        var assigned = new Job(deposit.work, State.LEASED, attempts, worker,
                UUID.randomUUID(), now + LEASE_MS, travel ? CONTRIBUTION_TRAVEL : CONTRIBUTION_ACTIVE, deposit.chest);
        if (interrupted) {
            var jobs = project.jobs.stream().map(job -> job == deposit ? assigned : job).toList();
            var updated = project.withContribution(jobs, cargo, carriedTotal, position, stock, returnRevision);
            if (rebuiltStorageRetry) {
                var recoveries = new HashMap<>(updated.supplyRecoveries);
                recoveries.put(rebuiltRetryKey, 1);
                updated = updated.withRecovery(jobs, recoveries);
            }
            commit(updated);
        } else replace(project, assigned);
        return new Assignment(project.id, project.world, assigned);
    }

    private static boolean differentContributionApproach(Job deposit, ResourceSite origin, ResourceSite position) {
        if (origin == null || position == null) return false;
        var target = JSON.fromJson(deposit.work.payload, StationTarget.class).target;
        if (target == null) return false;
        double previousDistance = distance(origin, target);
        double currentDistance = distance(position, target);
        // A carrier that reached the interaction area has a different approach even after a short trip.
        if (previousDistance > 6 && currentDistance <= 4 && Math.abs(position.y - target.y()) <= 2) return true;
        return gatheringDistance(origin, position) >= 12
                && (position.y - origin.y >= 8 && position.y <= target.y() || previousDistance - currentDistance >= 16);
    }

    private static String contributionCargo(Job deposit, String worker) {
        return "contribution:" + deposit.work.id + ":" + worker.toLowerCase(Locale.ROOT);
    }

    private static String rebuiltStorageRetryKey(Job deposit) {
        return "rebuilt-storage-retry:" + deposit.work.id;
    }

    private static boolean depositPrerequisitesReady(Project project, Job gather, Job deposit) {
        var storage = find(project, "setup-storage");
        if (storage != null && storage.state != State.DONE && Objects.equals(project.supplyChest, stationKey(storage))) return false;
        return deposit.work.needs.stream().allMatch(dep -> dep.equals(gather.work.id)
                || find(project, dep).state == State.DONE);
    }

    private boolean ownChestContributionBlocked(Project project, Job gather, Job deposit) {
        return ownChestContributionBlocked(project, gather, deposit, false);
    }

    private boolean ownChestContributionBlocked(Project project, Job gather, Job deposit, boolean traveling) {
        if (!depositPrerequisitesReady(project, gather, deposit) || sharedStorageReserved(project)) return true;
        return !traveling && projects.values().stream().filter(other -> other.world.equals(project.world))
                .flatMap(other -> other.jobs.stream()).anyMatch(job -> holdsWorkLocks(job)
                        && !Collections.disjoint(deposit.work.locks, job.work.locks));
    }

    private boolean sharedStorageReserved(Project project) {
        return projects.values().stream().anyMatch(other -> other != project && other.world.equals(project.world)
                && project.supplyChest.equals(reservedStorage(other)));
    }

    static boolean travelingContribution(Job job) {
        return CONTRIBUTION_TRAVEL.equals(job.evidence);
    }

    private static boolean contributionInProgress(Job job) {
        return travelingContribution(job) || CONTRIBUTION_ACTIVE.equals(job.evidence);
    }

    private static boolean holdsWorkLocks(Job job) {
        return job.state == State.LEASED && !travelingContribution(job);
    }

    private static boolean depositTarget(Job job) {
        var transfer = JSON.fromJson(job.work.payload, PickupTarget.class);
        return transfer != null && "DEPOSIT".equals(transfer.direction);
    }

    private boolean hasPendingDepositOf(String world, String worker, String item) {
        return hasPendingDepositOf(world, worker, item, null);
    }

    private boolean hasPendingDepositOf(String world, String worker, String item, Job allowed) {
        for (Project project : projects.values()) {
            if (!world.equals(project.world) || cancelled(project)) continue;
            for (Job job : project.jobs) {
                if (job == allowed || job.state != State.WAITING || job.work.kind != Kind.TRANSFER
                        || job.work.sameWorkerAs == null) continue;
                var cargo = find(project, job.work.sameWorkerAs);
                if (cargo == null || cargo.state != State.DONE || !worker.equalsIgnoreCase(cargo.worker)) continue;
                var transfer = JSON.fromJson(job.work.payload, PickupTarget.class);
                if (transfer != null && "DEPOSIT".equals(transfer.direction) && item.equals(transfer.item)) return true;
            }
        }
        return false;
    }

    private static boolean workerCommittedToLease(Job job, String worker) {
        return job.state == State.LEASED && (worker.equalsIgnoreCase(job.worker) || worker.equalsIgnoreCase(handoffWorker(job)));
    }

    private static String handoffWorker(Job job) {
        return job.evidence != null && job.evidence.startsWith(GATHER_HANDOFF)
                ? job.evidence.substring(GATHER_HANDOFF.length()) : null;
    }

    private Assignment assignWithPreparationStock(Project project, Job gather, String worker, long now, ResourceSite position,
                                                   Set<Kind> kinds, java.util.function.ToIntBiFunction<String, String> heldCount)
            throws IOException {
        if (heldCount != null && position != null && kinds.contains(Kind.TRANSFER) && gather.state == State.WAITING
                && gather.work.kind == Kind.GATHER && project.repeat == null && project.supplyChest != null
                && project.jobs.stream().anyMatch(job -> productionWork(job.work) && gather.work.id.equals(job.work.sameWorkerAs))) {
            var pickup = offerPreparationStock(project, gather, worker, now, position, heldCount);
            if (pickup != null) return pickup;
        }
        return assign(project, gather, worker, now, position);
    }

    private Assignment offerPreparationStock(Project project, Job gather, String worker, long now, ResourceSite position,
                                              java.util.function.ToIntBiFunction<String, String> heldCount) throws IOException {
        String key = "prep-stock:" + gather.work.id;
        var source = gatherSource(gather.work.payload);
        if (source == null || !source.item.contains(":") || project.supplyRecoveries.containsKey(key)
                || pendingBuildMaterials(project.world, worker).contains(source.item)
                || hasPendingDepositOf(project.world, worker, source.item)) return null;
        var quantity = JSON.fromJson(gather.work.payload, GatherQuantity.class);
        if (quantity.count == null || quantity.count < 1 || quantity.count > 32) return null;
        int held = heldCount.applyAsInt(worker, source.item);
        if (held < 0 || held >= quantity.count) return null;

        var observed = new HashMap<String, ChestObservation>();
        for (var supplier : projects.values()) collectChestStock(project.world, supplier, observed);
        var busy = leasedKeys(project.world, now);
        Work best = null;
        double bestDistance = STOCK_RECOVERY_RADIUS;
        for (var supplier : projects.values()) {
            if (!project.world.equals(supplier.world) || supplier.supplyChest == null || supplier.repeat != null
                    || cancelled(supplier)) continue;
            var stock = observed.get(supplier.supplyChest);
            if (stock == null) continue;
            var station = supplier.jobs.stream().filter(job -> job.state == State.DONE && job.work.kind == Kind.TRANSFER
                    && job.work.locks.contains(supplier.supplyChest) && job.chest != null).findFirst().orElse(null);
            if (station == null || !Collections.disjoint(station.work.locks, busy)
                    || projects.values().stream().anyMatch(other -> other != supplier && project.world.equals(other.world)
                            && supplier.supplyChest.equals(reservedStorage(other)))) continue;
            int reserve = protectedStockReserve(supplier, source.item);
            if (stockCount(stock.report, source.item) - reserve < quantity.count - held
                    || supplier.jobs.stream().anyMatch(job -> job.work.kind == Kind.TRANSFER
                    && job.work.locks.contains(supplier.supplyChest) && usesGroupedStock(job))) continue;
            var payload = JSON.fromJson(station.work.payload, com.google.gson.JsonObject.class);
            var location = JSON.fromJson(payload, StationTarget.class).target;
            if (location == null || location.y() - position.y > CONSTRUCTION_PICKUP_RETRY_CLIMB) continue;
            double distance = distance(position, location);
            if (distance >= bestDistance) continue;
            payload.addProperty("direction", "TAKE");
            payload.addProperty("item", source.item);
            payload.addProperty("stock", quantity.count);
            payload.addProperty("stockReserve", reserve);
            var locks = new HashSet<>(station.work.locks);
            locks.addAll(gather.work.locks);
            best = new Work(gather.work.id, Kind.TRANSFER, payload.toString(), gather.work.needs, locks, gather.work.sameWorkerAs);
            bestDistance = distance;
        }
        if (best == null) return null;
        var lease = new Job(best, State.LEASED, gather.attempts, worker, UUID.randomUUID(), now + LEASE_MS,
                PREPARATION_STOCK_PICKUP, gather.chest, gatheringSite(project, gather), gather.work);
        var recoveries = new HashMap<>(project.supplyRecoveries);
        recoveries.put(key, 1);
        commit(project.withRecovery(project.jobs.stream().map(job -> job == gather ? lease : job).toList(), recoveries));
        return assignment(project, lease);
    }

    private static boolean settledConstructionDeposit(Project project, Job deposit) {
        if (deposit.state != State.DONE) return false;
        var target = transferTarget(deposit);
        if (target == null || !"DEPOSIT".equals(target.direction) || target.item == null) return false;
        var pickups = project.jobs.stream().filter(job -> job.work.kind == Kind.TRANSFER
                && target.item.equals(job.work.constructionMaterial) && job.work.locks.contains(project.supplyChest)
                && job.work.needs.contains(deposit.work.id)).toList();
        if (pickups.isEmpty() || pickups.stream().anyMatch(job -> job.state != State.DONE)) return false;
        var ids = pickups.stream().map(job -> job.work.id).collect(java.util.stream.Collectors.toSet());
        return project.jobs.stream().noneMatch(job -> job.work.kind == Kind.BUILD && job.state != State.DONE
                && ids.contains(job.work.sameWorkerAs));
    }

    private static boolean usesGroupedStock(Job job) {
        var transfer = transferTarget(job);
        return transfer != null && transfer.item != null && !transfer.item.contains(":")
                && ("VERIFY_STOCK".equals(transfer.direction) || "DEPOSIT".equals(transfer.direction) || job.state != State.DONE
                && ("TAKE".equals(transfer.direction) || "WITHDRAW".equals(transfer.direction)));
    }

    private Assignment assign(Project project, Job job, String worker, long now, ResourceSite position) throws IOException {
        var site = gatheringSite(project, job, position);
        var assigned = new Job(job.work, State.LEASED, job.attempts + 1, worker,
                UUID.randomUUID(), now + LEASE_MS, furnaceBatchStaged(job) ? FURNACE_BATCH_STAGED : null, job.chest, site);
        replace(project, assigned);
        return assignment(project, assigned);
    }

    private Assignment assignment(Project project, Job job) {
        var sticks = stickPreparation(project, job);
        int checkpoint = cargoCheckpoint(project, job);
        return new Assignment(project.id, project.world, stockGatheringAssignment(project, job), fuelUse(project, job),
                accessRoute(project, job), checkpoint, checkpoint == 0 ? 0 : previousCheckpointCargo(project, job),
                batchPeerStands(project, job), sticks == null ? 0 : sticks.count);
    }

    private static int previousCheckpointCargo(Project project, Job gather) {
        var deposit = contributionDeposit(project, gather);
        String key = contributionCargo(deposit, gather.worker);
        Integer earlierStock = project.supplyRecoveries.get(key + ":stock");
        var target = transferTarget(deposit);
        if (earlierStock != null && deposit.chest != null && target != null
                && stockCount(deposit.chest.report, target.item) > earlierStock) return 0;
        return project.supplyRecoveries.getOrDefault(key, 0);
    }

    private static Job stockGatheringAssignment(Project project, Job gather) {
        if (gather.work.kind != Kind.GATHER || project.supplyChest == null || project.repeat != null) return gather;
        var deposit = contributionDeposit(project, gather);
        if (deposit == null || deposit.chest == null || !project.supplyChest.equals(deposit.chest.report.location)
                || project.jobs.stream().anyMatch(job -> job != deposit && job.work.needs.contains(gather.work.id))) return gather;
        var target = transferTarget(deposit);
        var source = gatherSource(gather.work.payload);
        if (target == null || source == null || !source.item.equals(target.item)) return gather;
        var payload = JSON.fromJson(gather.work.payload, com.google.gson.JsonObject.class);
        var count = payload.get("count");
        if (count == null || count.isJsonNull()) return gather;
        int missing = target.stock - stockCount(deposit.chest.report, target.item);
        if (missing <= 0 || missing >= count.getAsInt()) return gather;

        // Keep the plan's original batch in the journal in case a later inspection finds a larger shortfall.
        payload.addProperty("count", missing);
        return new Job(gather.work.withPayload(JSON.toJson(payload)), gather.state, gather.attempts, gather.worker,
                gather.lease, gather.expiresAt, gather.evidence, gather.chest, gather.resourceSite);
    }

    private static StickPreparation stickPreparation(Project project, Job gather) {
        if (gather.work.kind != Kind.GATHER) return null;
        var source = gatherSource(gather.work.payload);
        if (source == null || !("block:" + source.item).equals(source.resource)
                || !ResourceCatalog.blocks("any_logs", "both").contains(source.item)) return null;
        var amount = JSON.fromJson(gather.work.payload, GatherQuantity.class);
        if (amount == null || !Integer.valueOf(1).equals(amount.count)) return null;
        var planks = onlyInventoryCraftConsumer(project, gather);
        if (planks == null) return null;
        var plankRecipe = JSON.fromJson(planks.work.payload, InventoryRecipe.class);
        String planksId = plankRecipe(source.item);
        if (plankRecipe == null || !plankRecipe.inventory || !planksId.equals(plankRecipe.recipe)) return null;
        var sticks = onlyInventoryCraftConsumer(project, planks);
        if (sticks == null) return null;
        var stickRecipe = JSON.fromJson(sticks.work.payload, InventoryRecipe.class);
        if (stickRecipe == null || !stickRecipe.inventory || !"minecraft:stick".equals(stickRecipe.recipe)
                || stickRecipe.count == null || stickRecipe.count < 1 || stickRecipe.count > 8) return null;
        int planksForSticks = 2 * ((stickRecipe.count + 3) / 4);
        if (!Integer.valueOf(planksForSticks).equals(plankRecipe.count)) return null;
        return new StickPreparation(planks, sticks, stickRecipe.count);
    }

    private static Job onlyInventoryCraftConsumer(Project project, Job supplier) {
        Job consumer = null;
        for (var job : project.jobs) {
            if (!job.work.needs.contains(supplier.work.id)) continue;
            if (consumer != null || job.state != State.WAITING || job.work.kind != Kind.CRAFT
                    || !job.work.locks.isEmpty() || !supplier.work.id.equals(job.work.sameWorkerAs)
                    || !job.work.needs.equals(List.of(supplier.work.id))) return null;
            consumer = job;
        }
        return consumer;
    }

    static boolean reservedBatchStep(Job job) {
        return BATCH_ACTIVE.equals(job.evidence);
    }

    private List<ResourceSite> batchPeerStands(Project project, Job job) {
        if (!reservedBatchStep(job)) return List.of();
        var stands = new LinkedHashSet<ResourceSite>();
        for (var other : projects.values()) {
            if (!project.world.equals(other.world)) continue;
            for (var peer : other.jobs) {
                if (peer.state != State.LEASED || job.worker.equalsIgnoreCase(peer.worker)
                        || peer.work.kind == Kind.GATHER || peer.work.kind == Kind.RESUPPLY) continue;
                var payload = com.google.gson.JsonParser.parseString(peer.work.payload);
                if (!payload.isJsonObject()) continue;
                var stand = payload.getAsJsonObject().get("stand");
                if (stand != null && stand.isJsonObject()) stands.add(JSON.fromJson(stand, ResourceSite.class));
            }
        }
        return List.copyOf(stands);
    }

    private static List<ResourceSite> accessRoute(Project project, Job job) {
        if (job.work.kind != Kind.BUILD) return List.of();
        String repair = job.work.id;
        boolean replacement = project.supplyRecoveries.containsKey("access:" + repair + "-v2");
        if (replacement) repair += "-v2";
        else if (!project.supplyRecoveries.containsKey("access:" + repair)
                || project.supplyRecoveries.containsKey("pose:" + repair)) return List.of();
        String stage = "access-repair-" + repair + "-";
        var walk = new LinkedHashMap<ResourceSite, ResourceSite>();
        for (var step : project.jobs) {
            if (step.work.id.startsWith("remove-" + stage) && step.state != State.WAITING) return List.of();
            if (!step.work.id.startsWith("place-" + stage)) continue;
            if (step.state != State.DONE) return List.of();
            var location = JSON.fromJson(step.work.payload, StationTarget.class).target;
            if (location == null) return List.of();
            var column = new ResourceSite(location.x(), 0, location.z());
            var feet = new ResourceSite(location.x(), location.y() + 1, location.z());
            walk.merge(column, feet, (lower, upper) -> upper.y > lower.y ? upper : lower);
        }
        if (walk.isEmpty() || walk.size() > 4) return List.of();
        var route = List.copyOf(walk.values());
        var stand = JSON.fromJson(job.work.payload, StationTarget.class).stand;
        var last = route.get(route.size() - 1);
        if (stand == null || stand.x() != last.x || stand.y() != last.y || stand.z() != last.z) return List.of();
        for (int i = 1; i < route.size(); i++) {
            var a = route.get(i - 1);
            var b = route.get(i);
            if (b.y - a.y != 1 || Math.abs(a.x - b.x) + Math.abs(a.z - b.z) != 1) return List.of();
        }
        return route;
    }

    private static FuelUse fuelUse(Project project, Job gather) {
        if (gather.work.kind != Kind.GATHER || project.repeat != null || project.supplyChest == null) return null;
        var source = gatherSource(gather.work.payload);
        if (source == null) return null;
        var consumers = project.jobs.stream().filter(job -> job.work.needs.contains(gather.work.id)).toList();
        if (consumers.size() != 1) return null;
        var smelt = consumers.get(0);
        if (smelt.state != State.WAITING || smelt.work.kind != Kind.SMELT || !gather.work.id.equals(smelt.work.sameWorkerAs)) return null;
        var spec = JSON.fromJson(smelt.work.payload, SmeltFuel.class);
        if (spec == null || spec.recipe == null || spec.input == null || spec.count <= 0) return null;
        String planned = spec.plannedFuel == null ? spec.fuel : spec.plannedFuel;
        return source.item.equals(planned) ? new FuelUse(smelt.work.id, spec.recipe, spec.input, planned, spec.count) : null;
    }

    private static ResourceSite gatheringSite(Project project, Job job) {
        // Recovery callers without a current worker position must start without a site hint after a stall.
        if (job.work.kind == Kind.GATHER && GATHER_STALLED.equals(job.evidence)) return null;
        if (job.resourceSite != null || job.work.kind != Kind.GATHER) return job.resourceSite;
        var source = gatherSource(job.work.payload);
        if (source == null) return null;
        for (int index = project.jobs.size() - 1; index >= 0; index--) {
            var previous = project.jobs.get(index);
            if (previous.state == State.DONE && previous.work.kind == Kind.GATHER && previous.resourceSite != null
                    && source.equals(gatherSource(previous.work.payload))) return previous.resourceSite;
        }
        if (project.repeat != null && ResourceCatalog.isWood(source.resource)) {
            for (var transfer : project.jobs) {
                if (transfer.work.kind != Kind.TRANSFER || !transfer.work.locks.contains(project.repeat.chest)) continue;
                var access = JSON.fromJson(transfer.work.payload, StationTarget.class);
                if (access == null || access.stand == null) continue;
                var stand = access.stand.checked();
                return new ResourceSite(stand.getX(), stand.getY(), stand.getZ());
            }
        }
        return null;
    }

    private static ResourceSite gatheringSite(Project project, Job job, ResourceSite position) {
        if (job.work.kind != Kind.GATHER) return job.resourceSite;
        if (GATHER_STALLED.equals(job.evidence)) {
            var source = gatherSource(job.work.payload);
            var site = job.resourceSite;
            if (position != null && site != null && site.y > position.y && gatheringDistance(site, position) <= 16
                    && source != null && ResourceCatalog.isWood(source.resource)
                    && project.supplyRecoveries.containsKey("stalled-retained-production:" + job.work.id)) return site;
            return nearestRetrySite(project, job, position);
        }
        var known = gatheringSite(project, job);
        var deeper = interruptedDeepSite(project, job, position, known);
        return deeper == null ? known : deeper;
    }

    private static ResourceSite interruptedDeepSite(Project project, Job job, ResourceSite position, ResourceSite known) {
        if (position == null) return null;
        var source = gatherSource(job.work.payload);
        if (source == null) return null;
        Integer depth = SubsurfaceAccess.prospectingAltitude(source.resource);
        if (depth == null || depth > 0) return null;
        int deepEnough = depth + DEEP_SITE_DEPTH_MARGIN;
        if (known != null && known.y <= deepEnough) return null;

        var compatible = project.jobs.stream().filter(peer -> peer != job && peer.work.kind == Kind.GATHER
                && source.equals(gatherSource(peer.work.payload))).toList();
        var active = compatible.stream().filter(peer -> peer.state == State.LEASED).toList();
        return compatible.stream()
                .filter(peer -> (peer.state == State.WAITING && RECOVERING_TOOLS.equals(peer.evidence))
                        || (peer.state == State.FAILED && EXHAUSTED_TOOLS.equals(peer.evidence)))
                .map(Job::resourceSite)
                .filter(site -> site != null && site.y <= deepEnough)
                .filter(site -> gatheringDistance(site, position) <= DEEP_SITE_REUSE_RADIUS)
                .filter(site -> active.stream().noneMatch(peer -> peer.resourceSite == null
                        || gatheringDistance(site, peer.resourceSite) <= DEEP_SITE_WORK_RADIUS))
                .min(java.util.Comparator.comparingDouble(site -> gatheringDistance(site, position)))
                .orElse(null);
    }

    private static ResourceSite nearestRetrySite(Project project, Job job, ResourceSite position) {
        if (position == null) return null;
        var source = gatherSource(job.work.payload);
        if (source == null) return null;
        ResourceSite best = null;
        double nearest = GATHERING_RETRY_RADIUS;
        for (var previous : project.jobs) {
            var site = previous.resourceSite;
            if (previous.state != State.DONE || previous.work.kind != Kind.GATHER || site == null
                    || site.y - position.y > GATHERING_RETRY_CLIMB
                    || job.resourceSite != null && gatheringDistance(site, job.resourceSite) <= FAILED_SITE_RADIUS) continue;
            double distance = gatheringDistance(site, position);
            if (distance < nearest && source.equals(gatherSource(previous.work.payload))) {
                best = site;
                nearest = distance;
            }
        }
        return best;
    }

    private static double gatheringDistance(ResourceSite a, ResourceSite b) {
        return Math.hypot(Math.hypot((double) a.x - b.x, (double) a.y - b.y), (double) a.z - b.z);
    }

    private static GatherSource gatherSource(String payload) {
        try {
            var source = JSON.fromJson(payload, GatherSource.class);
            return source != null && source.resource != null && !source.resource.equals("dropped")
                    && source.variant != null && source.item != null ? source : null;
        } catch (JsonParseException invalid) {
            return null;
        }
    }

    private static boolean settled(String id, Set<String> done, Set<String> blocked) {
        return done.contains(id) || blocked.contains(id);
    }

    private Set<String> pendingBuildMaterials(String world, String worker) {
        var materials = new HashSet<String>();
        for (var project : projects.values()) {
            if (project.supplyChest == null || !project.world.equals(world)) continue;
            materials.addAll(pendingBuildMaterials(project, worker, null));
        }
        return materials;
    }

    private boolean recoveryPickupPrecedesReservations(Project recoveryProject, Job pickup, String worker) {
        String id = pickup.work.id;
        if (!id.startsWith("recovery-") || !id.endsWith("-cargo")) return false;
        String placement = id.substring("recovery-".length(), id.length() - "-cargo".length());
        if (!recoveryProject.supplyRecoveries.containsKey("pose-handoff:" + placement)
                && !recoveryProject.supplyRecoveries.containsKey("scaffold-handoff:" + placement)) return false;
        String material = pickup.work.constructionMaterial;
        for (var project : projects.values()) {
            if (project.supplyChest == null || !project.world.equals(recoveryProject.world)) continue;
            String predecessor = project == recoveryProject ? id : null;
            if (pendingBuildMaterials(project, worker, null, predecessor).contains(material)) return false;
        }
        return true;
    }

    private static Set<String> pendingBuildMaterials(Project project, String worker, String incomingPickup) {
        return pendingBuildMaterials(project, worker, incomingPickup, null);
    }

    private static Set<String> pendingBuildMaterials(Project project, String worker, String incomingPickup, String predecessor) {
        var pickups = new HashMap<String, String>();
        for (var job : project.jobs) {
            if (job.state == State.DONE && job.work.constructionMaterial != null
                    && worker.equalsIgnoreCase(job.worker) && !job.work.id.equals(incomingPickup)) {
                pickups.put(job.work.id, job.work.constructionMaterial);
            }
        }
        if (pickups.isEmpty()) return Set.of();
        var blocked = blockedJobs(project);
        var downstream = new HashSet<String>();
        if (predecessor != null) downstream.add(predecessor);
        var materials = new HashSet<String>();
        for (var job : project.jobs) {
            // Cargo for later placements cannot be used before this recovery pickup and its placement.
            if (predecessor != null && job.work.needs.stream().anyMatch(downstream::contains)) {
                downstream.add(job.work.id);
                continue;
            }
            if (job.work.kind != Kind.BUILD || job.state != State.WAITING || blocked.contains(job.work.id)) continue;
            var material = pickups.get(job.work.sameWorkerAs);
            if (material != null) materials.add(material);
        }
        return materials;
    }

    synchronized Job renew(String projectId, String jobId, UUID token, long now) throws IOException {
        return renew(projectId, jobId, token, null, now);
    }

    synchronized Job renew(String projectId, String jobId, UUID token, ResourceSite site, long now) throws IOException {
        return renew(projectId, jobId, token, site, now, false);
    }

    synchronized Job renew(String projectId, String jobId, UUID token, ResourceSite site, long now,
                           boolean needsRouteTool) throws IOException {
        return renew(projectId, jobId, token, site, now, needsRouteTool, false);
    }

    synchronized Job renew(String projectId, String jobId, UUID token, ResourceSite site, long now,
                           boolean needsRouteTool, boolean needsRouteBench) throws IOException {
        return renew(projectId, jobId, token, site, now, needsRouteTool, needsRouteBench, null);
    }

    synchronized Job renew(String projectId, String jobId, UUID token, ResourceSite site, long now,
                           boolean needsRouteTool, boolean needsRouteBench,
                           java.util.function.Function<String, ResourceSite> locate) throws IOException {
        return renew(projectId, jobId, token, site, now, needsRouteTool, needsRouteBench, locate, null);
    }

    synchronized Job renew(String projectId, String jobId, UUID token, ResourceSite site, long now,
                           boolean needsRouteTool, boolean needsRouteBench,
                           java.util.function.Function<String, ResourceSite> locate,
                           Boolean furnaceStaged) throws IOException {
        Project project = projects.get(projectId);
        Job job = find(project, jobId);
        if (!owns(job, token, now) || cancelled(project) || BATCH_RESERVED.equals(job.evidence) || handoffWorker(job) != null
                || GATHER_STOCK_CONFIRMED.equals(job.evidence)) return null;
        if (needsRouteTool && job.work.kind == Kind.TRANSFER && depositTarget(job)
                || needsRouteBench && productionWork(job.work)) routeToolRequests.put(token, needsRouteBench);
        else routeToolRequests.remove(token);
        String renewedEvidence = job.evidence;
        if (furnaceStaged != null) {
            if (job.work.kind != Kind.SMELT) return null;
            var target = JSON.fromJson(job.work.payload, StationTarget.class).target;
            if (target == null || !job.work.locks.contains(ProjectBlock.key(target.checked()))) return null;
            if (furnaceStaged) renewedEvidence = FURNACE_BATCH_STAGED;
            else if (furnaceBatchStaged(job)) renewedEvidence = null;
        }
        if (travelingContribution(job) && locate != null) {
            var position = locate.apply(job.worker);
            var target = JSON.fromJson(job.work.payload, StationTarget.class).target;
            var gather = find(project, job.work.sameWorkerAs);
            if (position != null && target != null && distance(position, target) <= STOCK_CONTACT_RADIUS
                    && gather != null && depositPrerequisitesReady(project, gather, job)
                    && !sharedStorageReserved(project)
                    && Collections.disjoint(job.work.locks, leasedKeys(project.world, now))) {
                renewedEvidence = CONTRIBUTION_ACTIVE;
            }
        }
        Job renewed = new Job(job.work, State.LEASED, job.attempts, job.worker,
                job.lease, now + LEASE_MS, renewedEvidence, job.chest, gatheringSite(job, site), job.gatheringAfterPickup);
        if (BATCH_ACTIVE.equals(job.evidence)) {
            commit(project.withJobs(project.jobs.stream().map(step -> {
                if (step == job) return renewed;
                if (BATCH_RESERVED.equals(step.evidence) && token.equals(step.lease)) {
                    return new Job(step.work, State.LEASED, step.attempts, step.worker, token,
                            renewed.expiresAt, step.evidence, step.chest);
                }
                return step;
            }).toList()));
        } else replace(project, renewed);
        restoredLeases.remove(token);
        markAssignmentSeen(project, job.worker, now);
        return renewed;
    }

    synchronized boolean finish(String projectId, String jobId, UUID token, boolean success,
                                String evidence, long now) throws IOException {
        return finish(projectId, jobId, token, success, evidence, null, now);
    }

    synchronized boolean finish(String projectId, String jobId, UUID token, boolean success,
                                String evidence, ChestReport chest, long now) throws IOException {
        return finish(projectId, jobId, token, success, evidence, chest, null, now);
    }

    synchronized boolean finish(String projectId, String jobId, UUID token, boolean success,
                                String evidence, ChestReport chest, ResourceSite site, long now) throws IOException {
        return finish(projectId, jobId, token, success, evidence, chest, site, false, now);
    }

    synchronized boolean finish(String projectId, String jobId, UUID token, boolean success,
                                String evidence, ChestReport chest, ResourceSite site, boolean pickupShortfall,
                                long now) throws IOException {
        return finish(projectId, jobId, token, success, evidence, chest, site, pickupShortfall, List.of(), now);
    }

    synchronized boolean finish(String projectId, String jobId, UUID token, boolean success, String evidence,
                                ChestReport chest, ResourceSite site, boolean pickupShortfall,
                                List<StockCarrier> carriers, long now) throws IOException {
        return finish(projectId, jobId, token, success, evidence, chest, site, pickupShortfall, carriers, null, now);
    }

    synchronized boolean finish(String projectId, String jobId, UUID token, boolean success, String evidence,
                                ChestReport chest, ResourceSite site, boolean pickupShortfall,
                                List<StockCarrier> carriers, FurnaceSite loadedFurnace, long now) throws IOException {
        if (evidence == null || evidence.isBlank() || evidence.length() > 2048) {
            throw new IllegalArgumentException("Report an observed outcome or failure reason");
        }
        Project active = projects.get(projectId);
        Project project = active == null && validId(projectId) ? readArchived(projectId) : active;
        Job job = find(project, jobId);
        if (job != null && job.state == State.DONE) {
            boolean sameEvidence = job.evidence.equals(evidence)
                    || job.work.kind == Kind.RESUPPLY && ROUTE_BENCH_RECEIVED.equals(job.evidence)
                    || PREPARED_REQUIRED_STICKS.equals(job.evidence) && PREPARED_COMPATIBLE_STICKS.equals(evidence);
            return success && Objects.equals(job.lease, token) && sameEvidence
                    && (job.work.kind == Kind.RESUPPLY && chest == null
                        || Objects.equals(job.chest == null ? null : job.chest.report, chest))
                    && (site == null || site.equals(job.resourceSite));
        }
        if (!owns(job, token, now) || !success && handoffWorker(job) != null
                || GATHER_STOCK_CONFIRMED.equals(job.evidence)) return false;
        if (BATCH_RESERVED.equals(job.evidence)) return false;
        if (BATCH_ACTIVE.equals(job.evidence)) return finishBatchStep(project, job, success, evidence, now);
        routeToolRequests.remove(token);
        mealRequests.remove(token);
        routeStickRequests.remove(token);
        if (success && PREPARED_COMPATIBLE_STICKS.equals(evidence)) {
            var plan = stickPreparation(project, job);
            if (plan == null || chest != null) return false;
            var resupply = find(project, "stick-resupply-" + token);
            String prepared = resupply == null ? evidence : PREPARED_REQUIRED_STICKS;
            var jobs = project.jobs.stream().map(step -> {
                if (step == job) return new Job(step.work, State.DONE, step.attempts, job.worker, token, 0,
                        prepared, null, gatheringSite(step, site));
                if (step == plan.planks || step == plan.sticks) {
                    return new Job(step.work, State.DONE, step.attempts, job.worker, null, 0, prepared, null);
                }
                if (step == resupply && step.state == State.LEASED) {
                    return new Job(step.work, State.DONE, step.attempts, step.worker, step.lease, 0,
                            "Recipient prepared the required sticks", null);
                }
                return step;
            }).toList();
            commit(project.withJobs(jobs));
            markAssignmentSeen(project, job.worker, now);
            restoredLeases.remove(token);
            return true;
        }
        var fuelPlan = success ? fuelUse(project, job) : null;
        boolean substituted = success && evidence.startsWith(ALTERNATIVE_FUEL);
        if (substituted || fuelPlan != null && !fuelPlan.expectedFuel.equals(currentFuel(project, fuelPlan))) {
            String fuel = substituted ? evidence.substring(ALTERNATIVE_FUEL.length()) : fuelPlan.expectedFuel;
            if (fuelPlan == null || !fuel.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) {
                throw new IllegalArgumentException("Alternative fuel needs a matching smelting job");
            }
            var smelt = find(project, fuelPlan.job);
            var work = smelt.work;
            var payload = JSON.fromJson(work.payload, com.google.gson.JsonObject.class);
            payload.addProperty("plannedFuel", fuelPlan.expectedFuel);
            payload.addProperty("fuel", fuel);
            var modified = new Work(work.id, work.kind, JSON.toJson(payload), work.needs, work.locks, work.sameWorkerAs);
            var jobs = new ArrayList<>(project.jobs);
            jobs.set(jobs.indexOf(smelt), new Job(modified, smelt.state, smelt.attempts, smelt.worker, smelt.lease,
                    smelt.expiresAt, smelt.evidence, smelt.chest, smelt.resourceSite));
            jobs.set(jobs.indexOf(job), new Job(job.work, State.DONE, job.attempts, job.worker, job.lease, 0,
                    evidence, null, gatheringSite(job, site)));
            commit(project.withJobs(jobs));
            markAssignmentSeen(project, job.worker, now);
            restoredLeases.remove(token);
            return true;
        }
        if (chest != null && (job.work.kind != Kind.TRANSFER || !job.work.locks.contains(chest.location)
                || project.repeat != null && !project.repeat.chest.equals(chest.location))) {
            throw new IllegalArgumentException("Chest report does not match the leased transfer");
        }
        if (success && job.work.kind == Kind.TRANSFER && chest == null) {
            throw new IllegalArgumentException("Successful transfer requires a chest observation");
        }
        var observation = chest == null ? job.chest : new ChestObservation(chest, now);
        if (job.gatheringAfterPickup != null) {
            boolean preparationStock = PREPARATION_STOCK_PICKUP.equals(job.evidence);
            State nextState = success ? State.DONE : preparationStock ? State.WAITING : State.FAILED;
            replace(project, new Job(job.gatheringAfterPickup, nextState, job.attempts,
                    success ? job.worker : null, success ? job.lease : null, 0,
                    success || preparationStock ? evidence : GATHER_STALLED, observation, job.resourceSite));
            markAssignmentSeen(project, job.worker, now);
            restoredLeases.remove(token);
            return true;
        }
        var location = gatheringSite(job, site);
        if (travelingContribution(job)) {
            if (success || chest != null) throw new IllegalArgumentException("Deposit requires the chest reservation");
            replace(project, interruptedContribution(job, now));
            markAssignmentSeen(project, job.worker, now);
            restoredLeases.remove(token);
            return true;
        }
        if (CONTRIBUTION_ACTIVE.equals(job.evidence)) {
            settleContribution(project, job, evidence, observation, now);
            markAssignmentSeen(project, job.worker, now);
            restoredLeases.remove(token);
            return true;
        }
        if (!success && GATHER_TOOLS_NEEDED.equals(evidence) && recoverGatheringTools(project, job, location, now)) {
            markAssignmentSeen(project, job.worker, now);
            restoredLeases.remove(token);
            return true;
        }
        if (!success && (loadedFurnace != null
                ? missingSmeltingFuel(job, evidence) && recoverLoadedFurnace(project, job, loadedFurnace)
                : !resumesLoadedFurnace(job.work) && recoverMissingProduction(project, job, evidence))) {
            markAssignmentSeen(project, job.worker, now);
            restoredLeases.remove(token);
            return true;
        }
        if (pickupShortfall) {
            if (success || chest == null || job.work.kind != Kind.TRANSFER) {
                throw new IllegalArgumentException("A stock shortfall requires a failed transfer and chest observation");
            }
            if (recoverShortTransfer(project, job, evidence, observation, carriers, now)) {
                markAssignmentSeen(project, job.worker, now);
                restoredLeases.remove(token);
                return true;
            }
        }
        Job result;
        if (success) {
            result = new Job(job.work, State.DONE, job.attempts, job.worker, job.lease, 0, evidence, observation, location);
        } else if (job.work.kind == Kind.GATHER && job.work.sameWorkerAs == null
                && GATHER_PICKUP_MISSED.equals(evidence) && feedsPrivateInventoryCraft(project, job)) {
            result = new Job(job.work, State.FAILED, job.attempts, job.worker, null, 0, evidence, observation, location);
        } else if (job.work.kind == Kind.RESUPPLY && evidence.startsWith(ROUTE_PREPARATION_FAILED)
                && !ROUTE_BENCH_RECEIVED.equals(job.evidence)) {
            result = new Job(job.work, State.FAILED, job.attempts, job.worker, null, 0, evidence, observation);
        } else if (CARGO_CHECKPOINT.equals(evidence) && cargoCheckpoint(project, job) > 0) {
            result = new Job(job.work, State.WAITING, Math.max(0, job.attempts - 1), job.worker, null,
                    now + STALLED_WORKER_COOLDOWN_MS, evidence, observation, location);
        } else if (job.work.kind == Kind.GATHER && GATHER_STALLED.equals(evidence)
                && (job.attempts >= MAX_ATTEMPTS || job.work.sameWorkerAs == null)) {
            var state = job.attempts < MAX_ATTEMPTS ? State.WAITING : State.FAILED;
            result = new Job(job.work, state, job.attempts, job.worker, null,
                    now + STALLED_WORKER_COOLDOWN_MS, evidence, observation, location);
        } else if (job.attempts < MAX_ATTEMPTS && project.supplyChest != null && job.work.kind == Kind.BUILD
                && job.work.sameWorkerAs != null && SCHEMATIC_PLACEMENT.matcher(job.work.id).matches()
                && find(project, job.work.sameWorkerAs).work.constructionMaterial != null
                && placementApproachFailure(evidence)) {
            result = new Job(job.work, State.WAITING, job.attempts, job.worker, null,
                    now + PLACEMENT_HANDOFF_WINDOW_MS, evidence, observation, location);
        } else result = retry(job, evidence, observation, location);
        if (success && project.repeat != null && !project.repeat.cancelled && job.work.id.equals(lane(job.work.id) + "inspect")) {
            prepareOutputDeposit(project, result);
        } else if (success && project.repeat != null && job.work.id.equals(lane(job.work.id) + "deposit")) {
            var repeat = project.repeat;
            var next = new Repeat(repeat.batch, repeat.item, repeat.chest, repeat.completed + 1, observation, repeat.cancelled, repeat.capacity);
            var reset = repeat.cancelled
                    ? project.jobs.stream().map(entry -> entry == job ? result : entry).toList()
                    : project.jobs.stream().map(entry -> lane(entry.work.id).equals(lane(job.work.id))
                            ? new Job(entry.work, State.WAITING, 0, null, null, 0, null, null, entry.resourceSite) : entry).toList();
            commit(project.withRepeat(reset, next));
        } else replace(project, result);
        markAssignmentSeen(project, job.worker, now);
        restoredLeases.remove(token);
        return true;
    }

    private static String currentFuel(Project project, FuelUse plan) {
        return JSON.fromJson(find(project, plan.job).work.payload, SmeltFuel.class).fuel;
    }

    private static String lane(String id) {
        if (!id.startsWith("lane-")) return "";
        int end = id.indexOf('-', 5);
        return end < 0 ? "" : id.substring(0, end + 1);
    }

    private static String pendingDeposit(Project project, Set<String> done) {
        for (Job job : project.jobs) {
            String prefix = lane(job.work.id);
            if (job.work.id.equals(prefix + "deposit") && done.contains(prefix + "inspect")
                    && (job.state == State.WAITING || job.state == State.LEASED)) return job.work.id;
        }
        return null;
    }

    private void prepareOutputDeposit(Project project, Job inspected) throws IOException {
        var repeat = project.repeat;
        int current = inspected.chest.report.items.getOrDefault(repeat.item, 0);
        Integer free = inspected.chest.report.free;
        if (current + repeat.batch > repeat.limit() || free != null && free < repeat.batch) {
            replace(project, new Job(inspected.work, State.WAITING, 0, null, null,
                    inspected.chest.observedAt + 10_000, "Output chest has no room for this batch", inspected.chest));
            return;
        }
        String deposit = lane(inspected.work.id) + "deposit";
        var jobs = new ArrayList<Job>();
        for (Job entry : project.jobs) {
            if (entry.work.id.equals(inspected.work.id)) jobs.add(inspected);
            else if (entry.work.id.equals(deposit)) {
                Work old = entry.work;
                var payload = com.google.gson.JsonParser.parseString(old.payload).getAsJsonObject();
                payload.addProperty("stock", current + repeat.batch);
                var next = new Work(old.id, old.kind, JSON.toJson(payload), old.needs, old.locks, old.sameWorkerAs);
                jobs.add(new Job(next, State.WAITING, 0, null, null, 0, null, null));
            } else jobs.add(entry);
        }
        commit(project.withJobs(jobs));
    }

    synchronized Map<String, ChestObservation> chestStock(String world) throws IOException {
        Map<String, ChestObservation> latest = new TreeMap<>();
        for (String id : history()) {
            var project = readArchived(id);
            if (project != null) collectChestStock(world, project, latest);
        }
        for (Project project : projects.values()) collectChestStock(world, project, latest);
        return latest;
    }

    private static void collectChestStock(String world, Project project, Map<String, ChestObservation> latest) {
        if (!project.world.equals(world)) return;
        if (project.repeat != null && project.repeat.lastStock != null) mergeStock(latest, project.repeat.lastStock);
        for (Job job : project.jobs) {
            if (job.chest != null) mergeStock(latest, job.chest);
        }
    }

    private static void mergeStock(Map<String, ChestObservation> latest, ChestObservation observation) {
        latest.merge(observation.report.location, observation, (a, b) -> a.observedAt > b.observedAt ? a : b);
    }

    private static String workerKey(String world, String worker, String project) {
        return world + "\n" + worker.toLowerCase(Locale.ROOT) + "\n" + (project == null ? "" : project);
    }

    synchronized void reportSafetyWait(String world, String worker, String project, long now) {
        if (world == null || !validId(worker) || project != null && !validId(project))
            throw new IllegalArgumentException("Invalid worker or project");
        safetyWaits.put(workerKey(world, worker, project), now);
    }

    private long lastSafetyWait(String world, String worker, String project) {
        return Math.max(safetyWaits.getOrDefault(workerKey(world, worker, project), 0L),
                safetyWaits.getOrDefault(workerKey(world, worker, null), 0L));
    }

    private void markSeen(String world, String worker, String project, long now) {
        workerSeen.put(workerKey(world, worker, project), now);
    }

    private void markAssignmentSeen(Project project, String worker, long now) {
        markSeen(project.world, worker, project.id, now);
        if (unscopedWorkers.contains(workerKey(project.world, worker, null))) {
            markSeen(project.world, worker, null, now);
        }
    }

    private boolean recoverShortTransfer(Project project, Job transfer, String evidence, ChestObservation observation,
                                         List<StockCarrier> carriers, long now) throws IOException {
        var chest = observation.report;
        if (!chest.location.equals(project.supplyChest)) return false;
        var target = transferTarget(transfer);
        if (target == null || target.item == null) return false;
        boolean deposit = "DEPOSIT".equals(target.direction);
        String production = deposit ? transfer.work.sameWorkerAs
                : "TAKE".equals(target.direction) && transfer.work.needs.size() == 1 ? transfer.work.needs.get(0) : null;
        if (production == null) return false;
        int stock = stockCount(chest, target.item);
        if (stock >= target.stock) return false;

        var jobs = new HashMap<String, Job>();
        project.jobs.forEach(job -> jobs.put(job.work.id, job));
        var prerequisite = jobs.get(production);
        if (deposit && recoverReportedDepositWithCarrier(project, transfer, prerequisite, target,
                observation, stock, carriers, now)) return true;
        return rewindSupply(project, transfer, prerequisite, jobs, evidence, observation);
    }

    private boolean recoverReportedDepositWithCarrier(Project project, Job deposit, Job gather, PickupTarget target,
                                                        ChestObservation observation, int stock,
                                                        List<StockCarrier> carriers, long now) throws IOException {
        if (carriers.isEmpty() || project.repeat != null || gather.state != State.DONE || gather.work.kind != Kind.GATHER
                || project.jobs.stream().anyMatch(job -> job != deposit && job.work.needs.contains(gather.work.id))) return false;
        var source = gatherSource(gather.work.payload);
        if (source == null || !target.item.equals(source.item)) return false;
        for (var carrier : carriers) {
            String worker = carrier.worker;
            int held = stockCount(carrier.items, target.item);
            String key = contributionCargo(deposit, worker);
            if (held < target.stock - stock || worker.equalsIgnoreCase(deposit.worker)
                    || held <= project.supplyRecoveries.getOrDefault(key, 0)
                        && Objects.equals(project.supplyRecoveries.get(key + ":stock"), stock)
                    || !availableProjectWorker(project, worker, now)
                    || pendingBuildMaterials(project.world, worker).contains(target.item)
                    || hasPendingDepositOf(project.world, worker, target.item)) continue;
            commit(depositContribution(project, deposit, observation, stock, carrier, held, now));
            return true;
        }
        return false;
    }

    private static Project depositContribution(Project project, Job deposit,
                                               ChestObservation observation, int stock,
                                               StockCarrier carrier, int held, long now) {
        var replacement = new Job(deposit.work, State.LEASED, 1, carrier.worker, UUID.randomUUID(),
                now + LEASE_MS, CONTRIBUTION_ACTIVE, observation);
        var jobs = project.jobs.stream().map(job -> job == deposit ? replacement : job).toList();
        return project.withContribution(jobs, contributionCargo(deposit, carrier.worker), held, carrier.position, stock, 0);
    }

    private static int stockCount(ChestReport chest, String item) {
        return stockCount(chest.items, item);
    }

    private static int stockCount(Map<String, Integer> items, String item) {
        return "any_logs".equals(item)
                ? ResourceCatalog.blocks(item, "both").stream().mapToInt(id -> items.getOrDefault(id, 0)).sum()
                : items.getOrDefault(item, 0);
    }

    private void settleContribution(Project project, Job deposit, String evidence, ChestObservation observation,
                                    long now) throws IOException {
        if (observation == null) {
            BotEvents.add("warn", "projects", deposit.worker + " could not bank " + deposit.work.id + ". " + evidence);
            replace(project, interruptedContribution(deposit, now));
            return;
        }
        var target = transferTarget(deposit);
        var gather = find(project, deposit.work.sameWorkerAs);
        int remaining = target.stock - stockCount(observation.report, target.item);
        var result = new Job(deposit.work, remaining <= 0 ? State.DONE : State.WAITING, deposit.attempts,
                remaining <= 0 ? deposit.worker : null, remaining <= 0 ? deposit.lease : null, 0,
                remaining <= 0 ? evidence : CONTRIBUTION_SETTLED, observation);
        var jobs = new ArrayList<>(project.jobs);
        jobs.set(jobs.indexOf(deposit), result);
        var recoveries = new HashMap<>(project.supplyRecoveries);
        if (remaining <= 0 && gather.state != State.DONE) {
            // Keep the signed lease until its expiry so the miner has time to stop acting.
            var confirmed = gather.state == State.LEASED && gather.expiresAt > now
                    ? new Job(gather.work, State.LEASED, gather.attempts, gather.worker, gather.lease,
                            gather.expiresAt, GATHER_STOCK_CONFIRMED, gather.chest, gather.resourceSite)
                    : completedGatherFromChest(gather, deposit.worker);
            jobs.set(jobs.indexOf(gather), confirmed);
        } else if (gather.state == State.WAITING || gather.state == State.LEASED || gather.state == State.FAILED) {
            var work = gather.work;
            var payload = JSON.fromJson(work.payload, com.google.gson.JsonObject.class);
            int outstanding = Math.max(1, remaining);
            int previousCount = payload.get("count").getAsInt();
            boolean firstStockAfterRebuild = deposit.chest == null
                    && project.supplyRecoveries.containsKey(rebuiltStorageRetryKey(deposit));
            if (outstanding < previousCount || firstStockAfterRebuild && outstanding != previousCount) {
                payload.addProperty("count", outstanding);
                var adjusted = new Work(work.id, work.kind, JSON.toJson(payload), work.needs, work.locks, work.sameWorkerAs);
                String retry = gather.state == State.LEASED && gather.expiresAt > now
                        ? GATHER_HANDOFF + gather.worker : gather.evidence;
                boolean toolFailure = gather.state == State.FAILED && EXHAUSTED_TOOLS.equals(gather.evidence);
                boolean afterRescue = recoveries.remove(equippedRescueKey(gather)) != null;
                if (toolFailure || afterRescue) recoveries.putIfAbsent("tool-stock:" + work.id, previousCount);
                var reduced = gather.state == State.FAILED && !toolFailure
                        ? new Job(adjusted, State.WAITING, 0, null, null, 0, null, gather.chest, gather.resourceSite)
                        : new Job(adjusted, gather.state, gather.attempts, gather.worker,
                                gather.lease, CARGO_CHECKPOINT.equals(gather.evidence) ? 0 : gather.expiresAt,
                                CARGO_CHECKPOINT.equals(gather.evidence) ? null : retry, gather.chest, gather.resourceSite);
                jobs.set(jobs.indexOf(gather), reduced);
            }
        }
        commit(project.withRecovery(jobs, recoveries));
    }

    private static Job completedGatherFromChest(Job gather, String worker) {
        return new Job(gather.work, State.DONE, gather.attempts, worker, null, 0,
                GATHER_STOCK_CONFIRMED, null, gather.resourceSite);
    }

    private static Job interruptedContribution(Job deposit, long now) {
        if (deposit.attempts == 0 && deposit.chest == null) {
            return new Job(deposit.work, State.WAITING, 1, null, null, now + STALLED_WORKER_COOLDOWN_MS,
                    CONTRIBUTION_RETRY, null);
        }
        return new Job(deposit.work, State.WAITING, deposit.attempts, null, null, 0, CONTRIBUTION_SETTLED, deposit.chest);
    }

    private void recoverMissingBuildCargo(String world) throws IOException {
        for (var project : List.copyOf(projects.values())) {
            if (!world.equals(project.world) || project.supplyChest == null || cancelled(project)
                    || project.jobs.stream().noneMatch(job -> job.work.kind == Kind.BUILD && job.work.sameWorkerAs != null
                    && job.evidence != null && job.evidence.startsWith("Missing ")
                    && (job.state == State.WAITING || job.state == State.FAILED))) continue;
            var consumers = new HashMap<String, List<Job>>();
            for (var job : project.jobs) {
                if (job.work.kind == Kind.BUILD && job.work.sameWorkerAs != null && job.state != State.DONE) {
                    consumers.computeIfAbsent(job.work.sameWorkerAs, ignored -> new ArrayList<>()).add(job);
                }
            }
            var recovery = new HashMap<>(project.supplyRecoveries);
            var changes = new HashMap<String, Job>();
            for (var pickup : project.jobs) {
                var builds = consumers.get(pickup.work.id);
                String material = pickup.work.constructionMaterial;
                if (builds == null || pickup.state != State.DONE || material == null
                        || !pickup.work.locks.contains(project.supplyChest)
                        || builds.stream().anyMatch(job -> job.state == State.LEASED)) continue;
                var missing = builds.stream().filter(job -> missingBuildMaterial(job, material)).toList();
                if (missing.isEmpty()) continue;
                var target = JSON.fromJson(pickup.work.payload, PickupTarget.class);
                if (target == null || !"TAKE".equals(target.direction) || !material.equals(target.item)) continue;
                String key = "pickup:" + pickup.work.id;
                String pendingKey = "pickup-pending:" + pickup.work.id;
                int previouslyPending = recovery.getOrDefault(pendingKey, target.stock);
                int attempts = previouslyPending == builds.size() ? recovery.getOrDefault(key, 0) : 0;
                if (attempts >= MAX_SUPPLY_RECOVERIES) continue;
                if (reservedStorage(project) == null && projects.values().stream().anyMatch(other ->
                        !other.id.equals(project.id) && other.world.equals(world)
                                && project.supplyChest.equals(reservedStorage(other)))) break;
                long outstanding = builds.stream().filter(job -> job.state == State.WAITING
                        || missingBuildMaterial(job, material)).count();
                var payload = JSON.fromJson(pickup.work.payload, com.google.gson.JsonObject.class);
                // A repaired placement can increase demand after a previous retry shrank the pickup.
                payload.addProperty("stock", Math.min(outstanding, payload.has("partner") ? 3456 : 1728));
                var work = new Work(pickup.work.id, pickup.work.kind, JSON.toJson(payload), pickup.work.needs,
                        pickup.work.locks, pickup.work.sameWorkerAs, pickup.work.cleanup, material);
                changes.put(work.id, new Job(work, State.WAITING, 0, null, null, 0,
                        "Build inventory is short; requesting remaining materials", pickup.chest, pickup.resourceSite));
                for (var job : missing) {
                    changes.put(job.work.id, new Job(job.work, State.WAITING, 0, null, null, 0,
                            "Waiting for replacement build materials", job.chest, job.resourceSite));
                }
                recovery.put(key, attempts + 1);
                recovery.put(pendingKey, builds.size());
            }
            if (!changes.isEmpty()) {
                var jobs = project.jobs.stream().map(job -> changes.getOrDefault(job.work.id, job)).toList();
                commit(project.withRecovery(jobs, recovery));
            }
        }
    }

    private static boolean missingBuildMaterial(Job job, String material) {
        return (job.state == State.WAITING || job.state == State.FAILED)
                && (("Missing material " + material).equals(job.evidence)
                || ("Missing unmodified material " + material).equals(job.evidence));
    }

    private static boolean stalledPinnedGathering(Job job) {
        return job.state == State.FAILED && job.work.kind == Kind.GATHER && job.work.sameWorkerAs != null
                && GATHER_STALLED.equals(job.evidence);
    }

    private static boolean exhaustedPinnedGathering(Job job) {
        return job.state == State.FAILED && job.work.kind == Kind.GATHER && job.work.sameWorkerAs != null
                && EXHAUSTED_TOOLS.equals(job.evidence);
    }

    private boolean recoverStalledGathering(String world, String projectId, long now,
                                            java.util.function.ToIntBiFunction<String, String> heldCount) throws IOException {
        for (var project : projects.values()) {
            if (!world.equals(project.world) || project.supplyChest == null && project.repeat == null
                    || cancelled(project) || projectId != null && !projectId.equals(project.id)) continue;
            for (var gather : project.jobs) {
                if (!stalledPinnedGathering(gather)
                        || project.supplyRecoveries.getOrDefault(stalledSupplyKey(gather), 0) >= MAX_SUPPLY_RECOVERIES) continue;
                if (gather.expiresAt == 0) {
                    // Old journals did not store the reassignment window. Give their fleet time to respond too.
                    replace(project, new Job(gather.work, gather.state, gather.attempts, gather.worker, null,
                            now + STALLED_WORKER_COOLDOWN_MS, gather.evidence, gather.chest, gather.resourceSite));
                    break;
                }
                if (now < gather.expiresAt) continue;
                var jobs = new HashMap<String, Job>();
                project.jobs.forEach(job -> jobs.put(job.work.id, job));
                var supplier = jobs.get(gather.work.sameWorkerAs);
                if (retryWithRetainedProduction(project, gather, supplier, heldCount, now)) return true;
                if (rewindSupply(project, gather, supplier, jobs, GATHER_STALLED, gather.chest)) return true;
            }
        }
        return false;
    }

    private boolean retryWithRetainedProduction(Project project, Job gather, Job supplier,
                                                 java.util.function.ToIntBiFunction<String, String> heldCount,
                                                 long now) throws IOException {
        String key = "stalled-retained-production:" + gather.work.id;
        if (heldCount == null || project.supplyRecoveries.containsKey(key) || supplier.worker == null
                || !supplier.worker.equalsIgnoreCase(gather.worker) || !availableProjectWorker(project, supplier.worker, now)
                || !holdsProductionOutput(supplier, heldCount)) return false;
        var retry = new Job(gather.work, State.WAITING, MAX_ATTEMPTS - 1, supplier.worker, null, 0,
                GATHER_STALLED, gather.chest, gather.resourceSite);
        var jobs = project.jobs.stream().map(job -> job == gather ? retry : job).toList();
        var recoveries = new HashMap<>(project.supplyRecoveries);
        recoveries.put(key, 1);
        commit(project.withRecovery(jobs, recoveries));
        return true;
    }

    private static boolean holdsProductionOutput(Job supplier, java.util.function.ToIntBiFunction<String, String> heldCount) {
        if (supplier == null || supplier.worker == null) return false;
        String item = observedProductionItem(supplier);
        if (item == null) return false;
        var required = JSON.fromJson(supplier.work.payload, GatherQuantity.class);
        if (required == null || required.count == null || required.count < 1) return false;
        try {
            return heldCount.applyAsInt(supplier.worker, item) >= required.count;
        } catch (IllegalArgumentException invalidItem) {
            return false;
        }
    }

    private static String observedProductionItem(Job job) {
        if (job.state != State.DONE || !productionWork(job.work) || job.evidence == null) return null;
        var output = PRODUCED_INVENTORY.matcher(job.evidence);
        return output.matches() ? output.group(1) : null;
    }

    private static String stalledSupplyKey(Job job) {
        return "stalled-supply:" + job.work.id;
    }

    private boolean recoverStalledStockGathering(String world, String projectId, long now) throws IOException {
        for (var project : projects.values()) {
            if (!world.equals(project.world) || project.supplyChest == null || project.repeat != null
                    || cancelled(project) || projectId != null && !projectId.equals(project.id)) continue;
            for (var gather : project.jobs) {
                String key = "stalled-stock-gather:" + gather.work.id;
                if (gather.work.kind != Kind.GATHER || gather.state != State.FAILED || gather.work.sameWorkerAs != null
                        || !GATHER_STALLED.equals(gather.evidence) || now < gather.expiresAt
                        || project.supplyRecoveries.containsKey(key)) continue;
                var deposit = contributionDeposit(project, gather);
                if (deposit == null || !deposit.work.locks.contains(project.supplyChest)
                        || !depositPrerequisitesReady(project, gather, deposit)
                        || gather.work.needs.stream().anyMatch(id -> find(project, id).state != State.DONE)) continue;
                // Keep the failed site so route selection can pick a different area or search from the worker.
                var retry = new Job(gather.work, State.WAITING, MAX_ATTEMPTS - 1, null, null, 0,
                        GATHER_STALLED, gather.chest, gather.resourceSite);
                var recoveries = new HashMap<>(project.supplyRecoveries);
                recoveries.put(key, 1);
                var jobs = project.jobs.stream().map(job -> job == gather ? retry : job).toList();
                commit(project.withRecovery(jobs, recoveries));
                return true;
            }
        }
        return false;
    }

    synchronized List<SurfaceGatherRecovery> exhaustedSurfaceGatherings(String world, long now) {
        var candidates = new ArrayList<SurfaceGatherRecovery>();
        for (var project : projects.values()) {
            if (!world.equals(project.world) || project.supplyChest == null || project.repeat != null || cancelled(project)) continue;
            for (var gather : project.jobs) {
                if (canRecoverObservedGather(project, gather, now)) {
                    candidates.add(new SurfaceGatherRecovery(project.id, gather.work, null));
                    continue;
                }
                var supplier = stalledSurfacePreparationSupplier(project, gather, now);
                if (supplier != null) {
                    candidates.add(new SurfaceGatherRecovery(project.id, gather.work, supplier.worker));
                }
            }
        }
        return candidates;
    }

    private static boolean canRecoverObservedGather(Project project, Job gather, long now) {
        if (gather == null || gather.work.kind != Kind.GATHER || gather.state != State.FAILED || gather.work.sameWorkerAs != null
                || now < gather.expiresAt || project.supplyRecoveries.containsKey(observedGatherKey(gather))) return false;
        boolean exhaustedRoute = GATHER_STALLED.equals(gather.evidence)
                && project.supplyRecoveries.containsKey("stalled-stock-gather:" + gather.work.id);
        if (gather.work.needs.stream().anyMatch(id -> find(project, id).state != State.DONE)) return false;
        boolean expiredLease = LEASE_EXPIRED.equals(gather.evidence);
        if ((GATHER_STALLED.equals(gather.evidence) || expiredLease) && feedsPrivateInventoryCraft(project, gather)) return true;
        if (!exhaustedRoute && !expiredLease) return false;
        var deposit = contributionDeposit(project, gather);
        return deposit != null && deposit.work.locks.contains(project.supplyChest)
                && depositPrerequisitesReady(project, gather, deposit);
    }

    private static boolean feedsPrivateInventoryCraft(Project project, Job gather) {
        if (!gather.work.locks.isEmpty()) return false;
        var consumer = onlyInventoryCraftConsumer(project, gather);
        var recipe = consumer == null ? null : JSON.fromJson(consumer.work.payload, InventoryRecipe.class);
        // The craft follows the gatherer, so reassigning the inputs does not undo completed work.
        return recipe != null && recipe.inventory;
    }

    private Assignment offerGatherWithRecoveredInputs(String world, String worker, String projectId, long now,
                                                      java.util.function.ToIntBiFunction<String, String> heldCount,
                                                      Set<String> reservedMaterials) throws IOException {
        for (var project : projects.values()) {
            if (!world.equals(project.world) || project.repeat != null
                    || projectId != null && !projectId.equals(project.id)) continue;
            for (var gather : project.jobs) {
                boolean missedPickup = GATHER_PICKUP_MISSED.equals(gather.evidence);
                if (gather.state != State.FAILED || gather.work.kind != Kind.GATHER || gather.work.sameWorkerAs != null
                        || !missedPickup && (project.supplyChest == null || !LEASE_EXPIRED.equals(gather.evidence))
                        || !feedsPrivateInventoryCraft(project, gather)
                        || gather.work.needs.stream().anyMatch(id -> find(project, id).state != State.DONE)) continue;
                var source = gatherSource(gather.work.payload);
                var inputs = JSON.fromJson(gather.work.payload, GatherQuantity.class);
                if (source == null || inputs.count == null || inputs.count < 1 || reservedMaterials.contains(source.item)
                        || hasPendingDepositOf(world, worker, source.item)) continue;
                int held = Math.min(inputs.count, heldCount.applyAsInt(worker, source.item));
                String key = "carried-gather-recovery:" + gather.work.id;
                int minimum = missedPickup ? inputs.count : inputs.count - inputs.count / 4;
                if (held < minimum || held <= project.supplyRecoveries.getOrDefault(key, 0)) continue;
                if (missedPickup && carriedForPendingCraft(world, worker, source.item)) continue;
                int attempts = missedPickup ? gather.attempts + 1 : MAX_ATTEMPTS;
                var lease = new Job(gather.work, State.LEASED, attempts, worker, UUID.randomUUID(), now + LEASE_MS,
                        null, gather.chest);
                var counts = new HashMap<>(project.supplyRecoveries);
                counts.put(key, held);
                commit(project.withRecovery(project.jobs.stream().map(job -> job == gather ? lease : job).toList(), counts));
                markAssignmentSeen(project, worker, now);
                return assignment(project, lease);
            }
        }
        return null;
    }

    private boolean carriedForPendingCraft(String world, String worker, String item) {
        for (var project : projects.values()) {
            if (!world.equals(project.world) || cancelled(project)) continue;
            for (var craft : project.jobs) {
                if (craft.state != State.WAITING || craft.work.kind != Kind.CRAFT || craft.work.sameWorkerAs == null) continue;
                var prior = find(project, craft.work.sameWorkerAs);
                if (prior == null || prior.state != State.DONE || prior.work.kind != Kind.GATHER
                        || !worker.equalsIgnoreCase(prior.worker)) continue;
                var source = gatherSource(prior.work.payload);
                if (source != null && item.equals(source.item)) return true;
            }
        }
        return false;
    }

    private static Job stalledSurfacePreparationSupplier(Project project, Job gather, long now) {
        if (gather == null || gather.state != State.FAILED || gather.work.kind != Kind.GATHER
                || gather.work.sameWorkerAs == null || !GATHER_STALLED.equals(gather.evidence) && !LEASE_EXPIRED.equals(gather.evidence)
                || now < gather.expiresAt || project.supplyRecoveries.containsKey(observedGatherKey(gather))
                || stickPreparation(project, gather) == null
                || gather.work.needs.stream().anyMatch(id -> find(project, id).state != State.DONE)) return null;
        var supplier = find(project, gather.work.sameWorkerAs);
        return supplier.state == State.DONE && productionWork(supplier.work) && supplier.worker != null ? supplier : null;
    }

    private static String observedGatherKey(Job gather) { return "observed-stock-gather:" + gather.work.id; }

    synchronized boolean recoverObservedGather(String world, SurfaceGatherRecovery request, String worker,
                                               ResourceSite position, long now,
                                               java.util.function.ToIntBiFunction<String, String> heldCount) throws IOException {
        var project = projects.get(request.project);
        var gather = find(project, request.work.id);
        if (project == null || !world.equals(project.world) || project.supplyChest == null || project.repeat != null || cancelled(project)
                || gather == null || !gather.work.equals(request.work)
                || !availableProjectWorker(project, worker, now)) return false;
        if (request.pinnedWorker == null) {
            if (!canRecoverObservedGather(project, gather, now)) return false;
        } else {
            var supplier = stalledSurfacePreparationSupplier(project, gather, now);
            if (supplier == null || !worker.equalsIgnoreCase(request.pinnedWorker)
                    || !worker.equalsIgnoreCase(supplier.worker) || !holdsProductionOutput(supplier, heldCount)) return false;
        }
        var lease = new Job(gather.work, State.LEASED, MAX_ATTEMPTS, worker, UUID.randomUUID(), now + LEASE_MS,
                null, gather.chest, position);
        var recoveries = new HashMap<>(project.supplyRecoveries);
        recoveries.put(observedGatherKey(gather), 1);
        var jobs = project.jobs.stream().map(job -> job == gather ? lease : job).toList();
        commit(project.withRecovery(jobs, recoveries));
        return true;
    }

    private boolean recoverExpiredMiningTools(String world, String projectId,
                                               java.util.function.ToIntBiFunction<String, String> heldCount) throws IOException {
        for (var project : projects.values()) {
            if (!world.equals(project.world) || project.supplyChest == null || project.repeat != null || cancelled(project)
                    || projectId != null && !projectId.equals(project.id)) continue;
            for (var gather : project.jobs) {
                if (gather.state != State.FAILED || gather.work.kind != Kind.GATHER || gather.work.sameWorkerAs == null
                        || !LEASE_EXPIRED.equals(gather.evidence) || project.supplyRecoveries.containsKey(expiredToolsKey(gather))) continue;
                var deposit = contributionDeposit(project, gather);
                var craft = find(project, gather.work.sameWorkerAs);
                if (deposit == null || !deposit.work.locks.contains(project.supplyChest)
                        || craft.state != State.DONE || craft.worker == null) continue;
                int tier = completedPickaxeTier(project, craft);
                if (tier < 0 || PICKAXE_TIERS.subList(tier, PICKAXE_TIERS.size()).stream()
                        .anyMatch(tool -> heldCount.applyAsInt(craft.worker, tool) != 0)) continue;
                var source = gatherSource(gather.work.payload);
                if (source == null || heldCount.applyAsInt(craft.worker, source.item) != 0) continue;

                var jobs = new HashMap<String, Job>();
                project.jobs.forEach(job -> jobs.put(job.work.id, job));
                if (rewindSupply(project, gather, craft, jobs, LEASE_EXPIRED, gather.chest)) return true;
            }
        }
        return false;
    }

    private static String expiredToolsKey(Job gather) { return "expired-miner-tools:" + gather.work.id; }

    private boolean recoverToolsAfterBanking(String world, String projectId) throws IOException {
        for (var project : projects.values()) {
            if (!world.equals(project.world) || project.supplyChest == null || cancelled(project)
                    || projectId != null && !project.id.equals(projectId)
                    || projects.values().stream().anyMatch(other -> other != project && world.equals(other.world)
                        && project.supplyChest.equals(reservedStorage(other)))) continue;
            for (var gathering : project.jobs) {
                if (gathering.work.kind != Kind.GATHER || gathering.state != State.FAILED
                        || !EXHAUSTED_TOOLS.equals(gathering.evidence)) continue;
                Integer previous = project.supplyRecoveries.get("tool-stock:" + gathering.work.id);
                if (previous == null) continue;
                var payload = JSON.fromJson(gathering.work.payload, com.google.gson.JsonObject.class);
                var count = payload == null ? null : payload.get("count");
                if (count != null && count.getAsInt() < previous
                        && recoverGatheringTools(project, gathering, gathering.resourceSite, 0)) return true;
            }
        }
        return false;
    }

    private boolean recoverGatheringTools(Project project, Job gathering, ResourceSite site, long now) throws IOException {
        if (project.supplyChest == null && project.repeat == null
                || gathering.work.kind != Kind.GATHER || gathering.work.sameWorkerAs == null) return false;
        var jobs = new HashMap<String, Job>();
        project.jobs.forEach(job -> jobs.put(job.work.id, job));
        var supplier = jobs.get(gathering.work.sameWorkerAs);
        return completedPickaxeTier(project, supplier) >= 0
                && rewindSupply(project, gathering, supplier, jobs, GATHER_TOOLS_NEEDED, gathering.chest, site, now);
    }

    private static boolean missingProductionInput(Job job, String evidence) {
        if (job.work.kind == Kind.CRAFT) {
            var recipe = JSON.fromJson(job.work.payload, ToolRecipe.class);
            return recipe != null && recipe.recipe != null && ("Missing ingredients for " + recipe.recipe).equals(evidence);
        }
        if (job.work.kind != Kind.SMELT) return false;
        var spec = JSON.fromJson(job.work.payload, SmeltFuel.class);
        return spec != null && ((spec.input != null && ("Missing furnace input " + spec.input).equals(evidence))
                || (spec.fuel != null && ("Missing furnace fuel " + spec.fuel).equals(evidence)));
    }

    private static boolean resumesLoadedFurnace(Work work) {
        return work.kind == Kind.SMELT && ProjectProduction.resumesLoadedFurnace(work.payload);
    }

    private static boolean canGatherLoadedFurnaceFuel(Work work, String worker,
            java.util.function.Predicate<String> hasTool,
            java.util.function.ToIntBiFunction<String, String> heldCount) {
        if (work.kind != Kind.GATHER || !work.payload.contains("\"fuelForLoadedFurnace\"")) return true;
        var payload = JSON.fromJson(work.payload, com.google.gson.JsonObject.class);
        if (payload == null || !payload.has("fuelForLoadedFurnace")) return true;
        var source = gatherSource(work.payload);
        if (source == null || !ResourceCatalog.isOre(source.resource)) return true;
        return heldCount != null && heldCount.applyAsInt(worker, source.item) >= payload.get("count").getAsInt()
                || ResourceCatalog.blocks(source.resource, source.variant).stream().anyMatch(hasTool);
    }

    private static Work repinnedFurnaceFuel(Work smelt, Map<String, Job> jobs) {
        if (smelt.kind != Kind.SMELT || smelt.sameWorkerAs == null) return null;
        var fuel = jobs.get(smelt.sameWorkerAs);
        if (fuel == null || fuel.work.kind != Kind.GATHER || fuel.work.sameWorkerAs != null
                || !fuel.work.payload.contains("\"fuelForLoadedFurnace\"")) return null;
        var payload = JSON.fromJson(fuel.work.payload, com.google.gson.JsonObject.class);
        if (!payload.has("fuelForLoadedFurnace") || fuel.work.needs.size() != 1) return null;
        var raw = jobs.get(fuel.work.needs.get(0));
        var input = raw == null || raw.work.kind != Kind.GATHER ? null : gatherSource(raw.work.payload);
        var recipe = JSON.fromJson(smelt.payload, SmeltFuel.class);
        if (input == null || recipe == null || !input.item.equals(recipe.input)) return null;
        payload.remove("fuelForLoadedFurnace");
        return new Work(fuel.work.id, Kind.GATHER, payload.toString(), fuel.work.needs, fuel.work.locks, raw.work.id);
    }

    private static String missingRebuiltFurnaceInput(Job smelt, Map<String, Job> jobs, String worker,
                                                      java.util.function.ToIntBiFunction<String, String> held) {
        if (held == null || smelt.work.kind != Kind.SMELT || resumesLoadedFurnace(smelt.work)
                || repinnedFurnaceFuel(smelt.work, jobs) == null) return null;
        var recipe = JSON.fromJson(smelt.work.payload, SmeltFuel.class);
        // Only act on a confirmed empty input inventory. A partial batch may be usable.
        return held.applyAsInt(worker, recipe.input) == 0 ? "Missing furnace input " + recipe.input : null;
    }

    private static boolean missingSmeltingFuel(Job job, String evidence) {
        if (job.work.kind != Kind.SMELT) return false;
        var spec = JSON.fromJson(job.work.payload, SmeltFuel.class);
        return spec != null && spec.fuel != null && ("Missing furnace fuel " + spec.fuel).equals(evidence);
    }

    synchronized boolean recoverLegacyFurnace(String world, String projectId, String jobId, FurnaceSite site)
            throws IOException {
        var project = projects.get(projectId);
        var job = find(project, jobId);
        if (job == null || !project.world.equals(world) || job.state != State.FAILED || job.evidence == null) return false;
        String reason = job.evidence.split(" after ", 2)[0];
        return missingSmeltingFuel(job, reason) && recoverLoadedFurnace(project, job, site);
    }

    private boolean recoverLoadedFurnace(Project project, Job job, FurnaceSite site) throws IOException {
        if (site == null || site.target == null || site.stand == null || project.supplyChest == null
                || project.repeat != null || cancelled(project) || resumesLoadedFurnace(job.work)) return false;
        var fuelStep = find(project, job.work.sameWorkerAs);
        var spec = JSON.fromJson(job.work.payload, SmeltFuel.class);
        String planned = spec.plannedFuel == null ? spec.fuel : spec.plannedFuel;
        if (fuelStep == null || fuelStep.state != State.DONE || fuelStep.work.kind != Kind.GATHER
                || fuelStep.work.sameWorkerAs == null
                || !privatePreparationReady(project, job, Set.of(fuelStep.work.id))
                || job.work.needs.stream().anyMatch(id -> find(project, id).state != State.DONE)) return false;
        var origin = find(project, fuelStep.work.sameWorkerAs);
        var fuelSource = gatherSource(fuelStep.work.payload);
        var rawSource = origin.work.kind == Kind.GATHER ? gatherSource(origin.work.payload) : null;
        if (rawSource == null || !rawSource.item.equals(spec.input) || fuelSource == null
                || !fuelSource.item.equals(planned)) return false;

        var target = new ProjectBlock.Position(site.target.x, site.target.y, site.target.z).checked();
        var stand = new ProjectBlock.Position(site.stand.x, site.stand.y, site.stand.z).checked();
        if (!ProjectBlock.validStand(target, stand)) return false;
        var locks = Set.copyOf(ProjectBlock.stationCells(target, stand));
        if (projects.values().stream().filter(other -> other.world.equals(project.world))
                .flatMap(other -> other.jobs.stream()).anyMatch(other -> other != job
                        && (holdsWorkLocks(other) || other.state == State.WAITING && resumesLoadedFurnace(other.work))
                        && !Collections.disjoint(other.work.locks, locks))) return false;

        var payload = JSON.fromJson(job.work.payload, com.google.gson.JsonObject.class);
        payload.add("target", JSON.toJsonTree(site.target));
        payload.add("stand", JSON.toJsonTree(site.stand));
        payload.addProperty("fuel", planned);
        payload.remove("plannedFuel");
        payload.remove("fuelChoices");
        payload.remove("properties");
        payload.remove("face");
        payload.addProperty("resumeLoadedFurnace", true);
        var smelt = new Work(job.work.id, Kind.SMELT, JSON.toJson(payload), job.work.needs, locks, fuelStep.work.id);
        // The raw material is in the furnace, so the next fuel gatherer can take over.
        var fuelPayload = JSON.fromJson(fuelStep.work.payload, com.google.gson.JsonObject.class);
        fuelPayload.addProperty("fuelForLoadedFurnace", true);
        var gather = new Work(fuelStep.work.id, Kind.GATHER, JSON.toJson(fuelPayload), fuelStep.work.needs, fuelStep.work.locks);
        var jobs = new ArrayList<>(project.jobs);
        jobs.set(jobs.indexOf(fuelStep), freshStockWork(gather));
        jobs.set(jobs.indexOf(job), freshStockWork(smelt));
        commit(project.withJobs(jobs));
        return true;
    }

    private boolean recoverMissingProduction(Project project, Job job, String evidence) throws IOException {
        if (project.supplyChest == null || job.work.sameWorkerAs == null || !missingProductionInput(job, evidence)
                || resumesLoadedFurnace(job.work)) return false;
        var jobs = new HashMap<String, Job>();
        project.jobs.forEach(stage -> jobs.put(stage.work.id, stage));
        var supplier = jobs.get(job.work.sameWorkerAs);
        for (var stage = supplier; stage != null; stage = jobs.get(stage.work.sameWorkerAs)) {
            if (stage.state != State.DONE) return false;
            if (stage.work.kind == Kind.GATHER && stage.work.sameWorkerAs == null) {
                return rewindSupply(project, job, supplier, jobs, evidence, job.chest);
            }
            if (stage.work.kind != Kind.CRAFT && stage.work.kind != Kind.SMELT && stage.work.kind != Kind.GATHER) return false;
        }
        return false;
    }

    private void recoverMissingSuppliers(String world, long now) throws IOException {
        for (Project project : List.copyOf(projects.values())) {
            if (project.supplyChest == null || !world.equals(project.world)) continue;
            var jobs = new HashMap<String, Job>();
            project.jobs.forEach(job -> jobs.put(job.work.id, job));
            for (Job job : project.jobs) {
                if (job.state != State.WAITING || job.work.sameWorkerAs == null || resumesLoadedFurnace(job.work)
                        || !job.work.needs.stream().allMatch(id -> jobs.get(id).state == State.DONE)) continue;
                var supplier = jobs.get(job.work.sameWorkerAs);
                String owner = inventoryOwner(project, job, supplier);
                var key = workerKey(world, owner, project.id);
                // After a coordinator restart, give workers the full window to reconnect.
                long seen = Math.max(workerSeen.computeIfAbsent(key, ignored -> now),
                        workerSeen.getOrDefault(workerKey(world, owner, null), 0L));
                if (now - Math.max(seen, lastSafetyWait(world, owner, project.id)) < SUPPLIER_OFFLINE_MS) continue;
                if (rewindSupply(project, job, supplier, jobs, "Supplier " + owner + " went offline",
                        job.chest)) break;
            }
        }
    }

    private record StarterMiner(String worker, ResourceSite position, List<String> logs, long now) {}

    synchronized Assignment offerStarterMiner(String world, String worker, String projectId, ResourceSite position,
                                               List<String> logs, java.util.function.Predicate<Work> nearbyWorkstation,
                                               long now) throws IOException {
        if (position == null || logs == null || logs.isEmpty() || logs.size() > 8) return null;
        for (var project : projects.values()) {
            if (!world.equals(project.world) || project.supplyChest == null || cancelled(project)
                    || projectId != null && !projectId.equals(project.id) || !availableProjectWorker(project, worker, now)
                    || project.jobs.stream().anyMatch(job -> job.state == State.LEASED)) continue;
            var blocked = blockedJobs(project);
            if (project.jobs.stream().anyMatch(job -> job.state == State.WAITING && !blocked.contains(job.work.id)
                    && project.supplyRecoveries.containsKey("starter-miner:" + job.work.id))) continue;
            var jobs = new HashMap<String, Job>();
            project.jobs.forEach(job -> jobs.put(job.work.id, job));
            for (var blockedJob : project.jobs) {
                var supplier = starterSupplier(project, blockedJob, jobs, worker, nearbyWorkstation, now);
                if (supplier == null) continue;
                if (rewindSupply(project, blockedJob, supplier, jobs, blockedJob.evidence, blockedJob.chest, null,
                        0, new StarterMiner(worker, position, logs, now))) {
                    var updated = projects.get(project.id);
                    var leased = updated.jobs.stream().filter(job -> job.state == State.LEASED && worker.equals(job.worker))
                            .findFirst().orElseThrow();
                    return assignment(updated, leased);
                }
            }
        }
        return null;
    }

    private static Job starterSupplier(Project project, Job job, Map<String, Job> jobs, String worker,
                                       java.util.function.Predicate<Work> nearbyWorkstation, long now) {
        if (project.supplyRecoveries.containsKey("carried-craft:" + job.work.id)) {
            var supplier = timedOutCraftSupplier(project, job);
            if (supplier != null && !worker.equalsIgnoreCase(supplier.worker) && nearbyWorkstation.test(job.work)) {
                return supplier;
            }
        }
        if (!stalledPinnedGathering(job) || now < job.expiresAt) return null;
        var source = gatherSource(job.work.payload);
        if (source == null || !ResourceCatalog.isOre(source.resource)) return null;
        var supplier = jobs.get(job.work.sameWorkerAs);
        var recipe = supplier.work.kind == Kind.CRAFT ? JSON.fromJson(supplier.work.payload, ToolRecipe.class) : null;
        return recipe != null && "minecraft:stone_pickaxe".equals(recipe.recipe) ? supplier : null;
    }

    private boolean rewindSupply(Project project, Job waiting, Job supplier, Map<String, Job> jobs,
                                 String evidence, ChestObservation observation) throws IOException {
        return rewindSupply(project, waiting, supplier, jobs, evidence, observation, waiting.resourceSite, 0);
    }

    private boolean rewindSupply(Project project, Job waiting, Job supplier, Map<String, Job> jobs,
                                 String evidence, ChestObservation observation, ResourceSite site,
                                 long preferOriginalAt) throws IOException {
        return rewindSupply(project, waiting, supplier, jobs, evidence, observation, site, preferOriginalAt, null);
    }

    private boolean rewindSupply(Project project, Job waiting, Job supplier, Map<String, Job> jobs,
                                 String evidence, ChestObservation observation, ResourceSite site,
                                 long preferOriginalAt, StarterMiner starter) throws IOException {
        Set<String> rewind = new HashSet<>();
        var restoredFuel = new HashMap<String, Work>();
        var fuel = resumesLoadedFurnace(waiting.work) ? null : repinnedFurnaceFuel(waiting.work, jobs);
        if (fuel != null) restoredFuel.put(fuel.id, fuel);
        Job stage = supplier;
        // Earlier batches can gate gathering, but their completed work must survive recovery.
        while (true) {
            var work = restoredFuel.getOrDefault(stage.work.id, stage.work);
            if (work.kind == Kind.GATHER && work.sameWorkerAs == null) break;
            if (stage.state == State.DONE || !resumesLoadedFurnace(work)) {
                var ordinaryFuel = repinnedFurnaceFuel(work, jobs);
                if (ordinaryFuel != null) restoredFuel.put(ordinaryFuel.id, ordinaryFuel);
            }
            String previous = work.sameWorkerAs;
            if (previous == null) {
                if (work.needs.size() != 1) return false;
                previous = work.needs.get(0);
            }
            rewind.add(work.id);
            stage = jobs.get(previous);
        }
        String root = stage.work.id;
        rewind.add(root);
        if (starter != null) {
            var timber = gatherSource(stage.work.payload);
            if (timber == null || !ResourceCatalog.isWood(timber.resource)
                    || Collections.disjoint(ResourceCatalog.blocks(timber.resource, timber.variant), starter.logs)
                    || !stage.work.locks.isEmpty()
                    || stage.work.needs.stream().anyMatch(id -> jobs.get(id).state != State.DONE)) return false;
        }
        // A second pickup may still be drawing from the same deposit.
        if (jobs.values().stream().anyMatch(job -> job != waiting && job.state == State.LEASED
                && (rewind.contains(job.work.id) || job.work.kind == Kind.TRANSFER
                && job.work.needs.stream().anyMatch(rewind::contains)))) return false;
        var recoveries = new HashMap<>(project.supplyRecoveries);
        boolean stalled = GATHER_STALLED.equals(evidence);
        boolean expiredTools = LEASE_EXPIRED.equals(evidence);
        if ((stalled || expiredTools || starter != null) && !privatePreparationReady(project, waiting, rewind)) return false;
        boolean stationLoss = OWNED_STATION_MISSING.equals(evidence);
        String recoveryKey = starter != null ? "starter-miner:" + waiting.work.id
                : stationLoss ? stationRepairKey(waiting) : stalled ? stalledSupplyKey(waiting)
                : expiredTools ? expiredToolsKey(waiting)
                : missingProductionInput(waiting, evidence) ? "production-inputs:" + waiting.work.id : root;
        // This path runs only after observing that a completed station has disappeared, or when migrating an old failure.
        int attempts = stationLoss ? 0 : recoveries.getOrDefault(recoveryKey, 0);
        if (GATHER_TOOLS_NEEDED.equals(evidence)) {
            var source = gatherSource(waiting.work.payload);
            String checkpoint = "tool-depth:" + waiting.work.id;
            if (site != null && source != null && SubsurfaceAccess.prospectingAltitude(source.resource) != null
                    && recoveries.getOrDefault(checkpoint, Integer.MAX_VALUE) - (long) site.y >= 8) {
                // Renew while a miner opens deeper ground, with a fixed limit at each checkpoint.
                recoveries.put(checkpoint, site.y);
                attempts = 0;
                recoveries.remove(equippedRescueKey(waiting));
            }
            var payload = JSON.fromJson(waiting.work.payload, com.google.gson.JsonObject.class);
            var count = payload == null ? null : payload.get("count");
            if (count != null) {
                int outstanding = count.getAsInt();
                String stockCheckpoint = "tool-stock:" + waiting.work.id;
                Integer previous = recoveries.put(stockCheckpoint, outstanding);
                if (previous != null && outstanding < previous) {
                    attempts = 0;
                    recoveries.remove(equippedRescueKey(waiting));
                }
            }
            if (waiting.state == State.FAILED) attempts = 0;
        }
        if (starter != null && attempts > 0) return false;
        if (attempts >= MAX_SUPPLY_RECOVERIES) {
            String lastWorker = GATHER_TOOLS_NEEDED.equals(evidence) ? waiting.worker : null;
            replace(project, new Job(waiting.work, State.FAILED, waiting.attempts, lastWorker, null, 0,
                    evidence + " after " + attempts + " supply recoveries", observation, site));
            return true;
        }
        recoveries.put(recoveryKey, attempts + 1);
        rewind.add(waiting.work.id);
        var updated = project.jobs.stream().map(job -> {
            if (!rewind.contains(job.work.id)) return job;
            if (starter != null && job.work.id.equals(root)) {
                return new Job(job.work, State.LEASED, 1, starter.worker, UUID.randomUUID(),
                        starter.now + LEASE_MS, null, job.chest, starter.position);
            }
            boolean preferred = preferOriginalAt > 0 && job.work.id.equals(root);
            var work = job.state == State.DONE && resumesLoadedFurnace(job.work)
                    ? rebuildSmeltingWork(job.work) : restoredFuel.getOrDefault(job.work.id, job.work);
            return new Job(resetCarriedFuel(work), State.WAITING, 0, preferred ? waiting.worker : null, null,
                    preferred ? preferOriginalAt + STALLED_WORKER_COOLDOWN_MS : 0,
                    stalled && job == waiting ? evidence : evidence + "; reacquiring materials",
                    job == waiting ? observation : job.chest,
                    job == waiting ? site : job.resourceSite);
        }).toList();
        commit(project.withRecovery(updated, recoveries));
        return true;
    }

    private void expire(long now) throws IOException {
        var next = new LinkedHashMap<>(projects);
        var interrupted = new HashSet<UUID>();
        boolean changed = false;
        for (Project project : projects.values()) {
            List<Job> jobs = null;
            for (int i = 0; i < project.jobs.size(); i++) {
                Job job = project.jobs.get(i);
                if (job.state == State.LEASED && job.expiresAt <= now) {
                    if (jobs == null) jobs = new ArrayList<>(project.jobs);
                    if (BATCH_RESERVED.equals(job.evidence) || BATCH_ACTIVE.equals(job.evidence)) {
                        jobs.set(i, releasedBatchStep(job));
                        interrupted.add(job.lease);
                        continue;
                    }
                    String handoff = handoffWorker(job);
                    Job waiting;
                    boolean restored = restoredLeases.contains(job.lease);
                    if (restored) interrupted.add(job.lease);
                    routeToolRequests.remove(job.lease);
                    mealRequests.remove(job.lease);
                    routeStickRequests.remove(job.lease);
                    if (furnaceBatchStaged(job) && job.attempts < MAX_ATTEMPTS) {
                        // All inputs and output are still in the leased station. Only the
                        // inventory affinity is obsolete; the dependencies and locks remain.
                        var work = job.work;
                        var staged = new Work(work.id, work.kind, work.payload, work.needs, work.locks);
                        jobs.set(i, new Job(staged, State.WAITING, job.attempts, null, null, 0,
                                FURNACE_BATCH_STAGED, job.chest, job.resourceSite));
                        continue;
                    }
                    if (job.work.kind == Kind.RESUPPLY) {
                        jobs.set(i, ROUTE_BENCH_RECEIVED.equals(job.evidence) ? completedRouteBench(job)
                                : new Job(job.work, State.FAILED, job.attempts, job.worker, job.lease, 0,
                                        LEASE_EXPIRED, job.chest, job.resourceSite));
                        continue;
                    }
                    if (contributionInProgress(job)) {
                        jobs.set(i, interruptedContribution(job, now));
                        continue;
                    }
                    if (job.work.kind == Kind.GATHER && GATHER_STOCK_CONFIRMED.equals(job.evidence)) {
                        var depositor = project.jobs.stream().filter(candidate -> candidate.state == State.DONE
                                && job.work.id.equals(candidate.work.sameWorkerAs) && depositTarget(candidate))
                                .findFirst().map(Job::worker).orElse(job.worker);
                        jobs.set(i, completedGatherFromChest(job, depositor));
                        continue;
                    }
                    if (handoff != null) {
                        jobs.set(i, new Job(job.work, State.WAITING, Math.max(0, job.attempts - 1), handoff, null,
                                job.expiresAt + WORKER_RECONNECT_GRACE_MS, GATHER_REASSIGNED, job.chest, job.resourceSite));
                        continue;
                    }
                    if (job.gatheringAfterPickup != null) {
                        waiting = PREPARATION_STOCK_PICKUP.equals(job.evidence)
                                ? new Job(job.gatheringAfterPickup, State.WAITING, job.attempts, null, null, 0,
                                        LEASE_EXPIRED, job.chest, job.resourceSite)
                                : new Job(job.gatheringAfterPickup, State.FAILED, job.attempts, null, null, 0,
                                        GATHER_STALLED, job.chest);
                    } else if (productionWork(job.work) && job.attempts > MAX_ATTEMPTS) {
                        waiting = retry(job, LEASE_EXPIRED, job.chest, job.resourceSite);
                    } else if (restored && job.attempts == MAX_ATTEMPTS + 1 && job.work.constructionMaterial != null) {
                        waiting = new Job(job.work, State.FAILED, MAX_ATTEMPTS, null, null, 0,
                                TARGET_TIMEOUT, job.chest, job.resourceSite);
                    } else if (restored) {
                        waiting = new Job(job.work, State.WAITING, Math.max(0, job.attempts - 1), null, null, 0,
                                COORDINATOR_RESTARTED, job.chest, job.resourceSite);
                    } else {
                        waiting = retry(job, LEASE_EXPIRED, job.chest, job.resourceSite);
                    }
                    if (waiting.state == State.WAITING && job.work.kind == Kind.GATHER && job.work.sameWorkerAs == null
                            && job.resourceSite != null && gatherSource(job.work.payload) != null) {
                        // The original gatherer may reconnect with partial cargo still in inventory.
                        waiting = new Job(job.work, State.WAITING, waiting.attempts, job.worker, null,
                                job.expiresAt + WORKER_RECONNECT_GRACE_MS, waiting.evidence, job.chest, job.resourceSite);
                    }
                    if (productionWork(job.work)) {
                        // The former owner can still hold the output of an unacknowledged action.
                        long grace = waiting.state == State.WAITING ? job.expiresAt + WORKER_RECONNECT_GRACE_MS : 0;
                        waiting = new Job(job.work, waiting.state, waiting.attempts, job.worker, null, grace,
                                waiting.evidence, waiting.chest, waiting.resourceSite);
                    }
                    jobs.set(i, waiting);
                }
            }
            if (jobs != null) {
                next.put(project.id, settleBarriers(project.withJobs(jobs)));
                changed = true;
            }
        }
        if (changed) {
            persist(next);
            restoredLeases.removeAll(interrupted);
        }
    }

    private static ResourceSite gatheringSite(Job job, ResourceSite site) {
        if (site != null && job.work.kind != Kind.GATHER) throw new IllegalArgumentException("Only gathering reports a resource site");
        return site == null ? job.resourceSite : site;
    }

    synchronized int retryExcavation(String world, String id) throws IOException {
        return retryFailures(world, id, job -> job.work.kind == Kind.EXCAVATE && job.work.cleanup == null);
    }

    synchronized int retryDeliveries(String world, String id) throws IOException {
        return retryFailures(world, id, job -> job.work.kind == Kind.TRANSFER && depositTarget(job));
    }

    synchronized int retryInterruptedGathering(String world, String id) throws IOException {
        int reopened = retryFailures(world, id, job -> job.work.kind == Kind.GATHER
                && (LEASE_EXPIRED.equals(job.evidence) || GATHER_STALLED.equals(job.evidence)));
        var project = projects.get(id);
        for (var job : project.jobs) {
            if (job.state != State.FAILED || !EXHAUSTED_TOOLS.equals(job.evidence)) continue;
            project = projects.get(id);
            var current = find(project, job.work.id);
            if (current.state != State.FAILED) continue;
            if (project.supplyChest != null && reservedStorage(project) == null) checkStorage(world, project.supplyChest);
            if (recoverGatheringTools(project, current, current.resourceSite, 0)) reopened++;
        }
        return reopened;
    }

    synchronized int retryPlacementApproaches(String world, String id) throws IOException {
        return retryFailures(world, id, job -> job.work.kind == Kind.BUILD
                && (LEASE_EXPIRED.equals(job.evidence) || placementApproachFailure(job)));
    }

    synchronized int retryInterruptedProduction(String world, String id) throws IOException {
        int reopened = retryFailures(world, id, job -> (job.work.kind == Kind.CRAFT || job.work.kind == Kind.SMELT)
                && (LEASE_EXPIRED.equals(job.evidence) || TARGET_TIMEOUT.equals(job.evidence)));
        var project = projects.get(id);
        for (var job : project.jobs) {
            if (job.state != State.FAILED || !missingProductionInput(job, job.evidence)) continue;
            var current = projects.get(id);
            var failed = find(current, job.work.id);
            if (failed.state != State.FAILED) continue;
            if (current.supplyChest != null && reservedStorage(current) == null) checkStorage(world, current.supplyChest);
            if (recoverMissingProduction(current, failed, failed.evidence)) reopened++;
        }
        return reopened;
    }

    private static boolean placementApproachFailure(Job job) {
        return placementApproachFailure(job.evidence);
    }

    private static boolean placementApproachFailure(String evidence) {
        return evidence != null && (TARGET_TIMEOUT.equals(evidence)
                || evidence.startsWith(PLACEMENT_REJECTED)
                || evidence.startsWith("No reachable solid support face for "));
    }

    private static boolean placementHandoffOpen(Job job, long now) {
        return job.state == State.WAITING && job.work.kind == Kind.BUILD && job.work.sameWorkerAs != null
                && job.worker != null && job.expiresAt > now && placementApproachFailure(job);
    }

    private int retryFailures(String world, String id, java.util.function.Predicate<Job> applicable) throws IOException {
        var project = projects.get(id);
        if (project == null || !project.world.equals(world) || cancelled(project)) {
            throw new IllegalArgumentException("Unknown active project in this world");
        }
        var jobs = new ArrayList<>(project.jobs);
        int reopened = 0;
        for (int index = 0; index < jobs.size(); index++) {
            var job = jobs.get(index);
            if (job.state == State.FAILED && applicable.test(job)) {
                jobs.set(index, new Job(job.work, State.WAITING, 0, null, null, 0, job.evidence, job.chest, job.resourceSite));
                reopened++;
            }
        }
        if (reopened != 0) {
            if (project.supplyChest != null && reservedStorage(project) == null) {
                checkStorage(world, project.supplyChest);
            }
            commit(project.withJobs(jobs));
        }
        return reopened;
    }

    private static Job retry(Job job, String reason, ChestObservation chest, ResourceSite site) {
        State state = job.work.kind != Kind.RESUPPLY && job.attempts < MAX_ATTEMPTS ? State.WAITING : State.FAILED;
        return new Job(job.work, state, job.attempts, null, null, 0, reason, chest, site);
    }

    private static boolean furnaceBatchStaged(Job job) {
        return job.work.kind == Kind.SMELT && FURNACE_BATCH_STAGED.equals(job.evidence);
    }

    private static boolean productionWork(Work work) {
        return work.kind == Kind.CRAFT || work.kind == Kind.SMELT;
    }

    private static boolean canResumeExpiredProduction(Job job, String worker) {
        if (!productionWork(job.work) || job.state != State.FAILED || job.attempts != MAX_ATTEMPTS
                || !LEASE_EXPIRED.equals(job.evidence)) return false;
        // Older journals retained the owner only in the prerequisite. Claim also checks that pin.
        return job.worker == null ? job.work.sameWorkerAs != null : worker.equalsIgnoreCase(job.worker);
    }

    private static boolean retryDelayedFor(Job job, String worker, long now) {
        if (job.expiresAt <= now) return false;
        if (RECOVERING_TOOLS.equals(job.evidence) || CONSTRUCTION_PICKUP.equals(job.evidence)
                || CARRIED_SMELT_ASSIGNED.equals(job.evidence)
                || gatherReconnectPending(job, now)
                || productionWork(job.work) && job.worker != null
                    && (LEASE_EXPIRED.equals(job.evidence) || COORDINATOR_RESTARTED.equals(job.evidence))) {
            return !worker.equalsIgnoreCase(job.worker);
        }
        return !GATHER_STALLED.equals(job.evidence) || worker.equalsIgnoreCase(job.worker);
    }

    private static boolean gatherReconnectPending(Job job, long now) {
        return job.work.kind == Kind.GATHER && job.worker != null && job.expiresAt > now
                && (LEASE_EXPIRED.equals(job.evidence) || COORDINATOR_RESTARTED.equals(job.evidence)
                        || GATHER_REASSIGNED.equals(job.evidence));
    }

    private static boolean cancelled(Project project) {
        return project.repeat != null && project.repeat.cancelled;
    }

    private static boolean owns(Job job, UUID token, long now) {
        return job != null && job.state == State.LEASED && token != null
                && token.equals(job.lease) && job.expiresAt > now;
    }

    private static Job find(Project project, String id) {
        if (project == null) return null;
        return project.jobs.stream().filter(job -> job.work.id.equals(id)).findFirst().orElse(null);
    }

    private void replace(Project project, Job changed) throws IOException {
        var jobs = project.jobs.stream().map(job -> job.work.id.equals(changed.work.id) ? changed : job).toList();
        commit(project.withJobs(jobs));
    }

    private void commit(Project project) throws IOException {
        var next = new LinkedHashMap<>(projects);
        next.put(project.id, settleBarriers(project));
        persist(next);
    }

    private static Project settleBarriers(Project project) {
        if (project.jobs.stream().noneMatch(job -> job.work.kind.coordinatorOnly() && job.state == State.WAITING)) {
            return project;
        }
        Set<String> done = new HashSet<>();
        Set<String> blocked = new HashSet<>();
        List<Job> updated = new ArrayList<>(project.jobs.size());
        for (Job job : project.jobs) {
            var kind = job.work.kind;
            if (job.state == State.WAITING && kind.coordinatorOnly()) {
                boolean ready = kind == Kind.SETTLEMENT_BARRIER
                        ? job.work.needs.stream().allMatch(id -> settled(id, done, blocked))
                        : done.containsAll(job.work.needs);
                if (ready) {
                    String evidence = kind == Kind.SETTLEMENT_BARRIER ? "Prerequisites settled" : "Prerequisites complete";
                    job = new Job(job.work, State.DONE, 0, null, null, 0, evidence, null);
                }
            }
            if (job.state == State.DONE) done.add(job.work.id);
            if (blockedByPrevious(job, blocked)) blocked.add(job.work.id);
            updated.add(job);
        }
        return project.withJobs(updated);
    }

    private void persist(Map<String, Project> next) throws IOException {
        writeAtomically(journal, new Board(1, next));
        projects = next;
    }

    private static void writeAtomically(Path destination, Object contents) throws IOException {
        Path parent = destination.getParent();
        Files.createDirectories(parent);
        Path temp = Files.createTempFile(parent, "botfury-projects-", ".tmp");
        try {
            byte[] bytes = JSON.toJson(contents).getBytes(StandardCharsets.UTF_8);
            try (var output = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) output.write(buffer);
                output.force(true);
            }
            Files.move(temp, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static boolean validId(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{1,64}");
    }
}
