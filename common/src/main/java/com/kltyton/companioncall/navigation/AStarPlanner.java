package com.kltyton.companioncall.navigation;

import com.kltyton.companioncall.api.TravelMode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import net.minecraft.world.phys.Vec3;

/**
 * Incremental A* over genuine land, water and air movement primitives. The open queue survives
 * between server ticks, so a request can be planned with a small per-tick expansion budget.
 */
final class AStarPlanner {
    static final int NODE_LIMIT = 8192;

    enum Progress { EXPANDED, FOUND, LIMITED, WAITING_REGION, NO_ROUTE }

    static final class Result {
        final Progress progress;
        final NavigationPath path;
        final int used;

        Result(Progress progress, NavigationPath path, int used) {
            this.progress = progress;
            this.path = path;
            this.used = used;
        }
    }

    private static final double EPS = 1.0E-7;
    private static final double FLIGHT_GOAL_CONNECTOR_RANGE_SQR = 324.0;
    private static final int COARSE_AIR_STEP = 3;
    private static final double COARSE_AIR_THRESHOLD_SQR = 81.0;
    private static final double AIR_VERTICAL_PENALTY = 0.12;
    private static final double AIR_HEURISTIC_WEIGHT = 1.15;
    private static final double LONG_GROUND_HEURISTIC_WEIGHT = 1.05;
    private static final int[][] HORIZONTAL = {
            { 1, 0 }, { -1, 0 }, { 0, 1 }, { 0, -1 },
            { 1, 1 }, { 1, -1 }, { -1, 1 }, { -1, -1 }
    };

    record StepKey(int fromX, int fromY, int fromZ, int toX, int toY, int toZ) {}

    static StepKey stepKey(Vec3 from, Vec3 to) {
        return new StepKey(floor(from.x), floor(from.y), floor(from.z),
                floor(to.x), floor(to.y), floor(to.z));
    }

    private static final class Key {
        final long x;
        final long y;
        final long z;
        final TravelMode mode;

        Key(Vec3 feet, TravelMode mode) {
            this.x = Math.round(feet.x * 4096.0);
            this.y = Math.round(feet.y * 4096.0);
            this.z = Math.round(feet.z * 4096.0);
            this.mode = mode;
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof Key key)) return false;
            return x == key.x && y == key.y && z == key.z && mode == key.mode;
        }

        @Override public int hashCode() {
            int result = Long.hashCode(x);
            result = 31 * result + Long.hashCode(y);
            result = 31 * result + Long.hashCode(z);
            result = 31 * result + Objects.hashCode(mode);
            return result;
        }
    }

    private static final class Node {
        final Vec3 feet;
        final Node parent;
        final NavigationPath.Kind kind;
        final TravelMode mode;
        final double g;
        final double h;
        final double f;
        final long sequence;

        Node(Vec3 feet, Node parent, NavigationPath.Kind kind, TravelMode mode,
             double g, double h, double heuristicWeight, long sequence) {
            this.feet = feet;
            this.parent = parent;
            this.kind = kind;
            this.mode = mode;
            this.g = g;
            this.h = h;
            this.f = g + h * heuristicWeight;
            this.sequence = sequence;
        }
    }

    private final CollisionWorld world;
    private final NavigationProfile profile;
    private final Vec3 goal;
    private final TravelMode goalMode;
    private final int nodeLimit;
    private final Set<StepKey> blockedSteps;
    private final double startDistance;
    private final double heuristicWeight;
    private final PriorityQueue<Node> open = new PriorityQueue<>(
            Comparator.comparingDouble((Node node) -> node.f)
                    .thenComparingDouble(node -> node.h)
                    .thenComparingLong(node -> node.sequence));
    private final Map<Key, Double> bestG = new HashMap<>();
    private final Set<Key> closed = new HashSet<>();
    private boolean unknownSeen;
    private boolean limitHit;
    private long sequence;
    private int stepTurns;
    private Node closest;

    AStarPlanner(CollisionWorld world, NavigationProfile profile, Vec3 start,
                 TravelMode startMode, Vec3 goal, TravelMode goalMode) {
        this(world, profile, start, startMode, goal, goalMode, NODE_LIMIT, Collections.emptySet());
    }

    AStarPlanner(CollisionWorld world, NavigationProfile profile, Vec3 start,
                 TravelMode startMode, Vec3 goal, TravelMode goalMode,
                 Set<StepKey> blockedSteps) {
        this(world, profile, start, startMode, goal, goalMode, NODE_LIMIT, blockedSteps);
    }

    AStarPlanner(CollisionWorld world, NavigationProfile profile, Vec3 start,
                 TravelMode startMode, Vec3 goal, TravelMode goalMode, int nodeLimit) {
        this(world, profile, start, startMode, goal, goalMode, nodeLimit, Collections.emptySet());
    }

    AStarPlanner(CollisionWorld world, NavigationProfile profile, Vec3 start,
                 TravelMode startMode, Vec3 goal, TravelMode goalMode, int nodeLimit,
                 Set<StepKey> blockedSteps) {
        this.world = world;
        this.profile = profile;
        this.goal = goal;
        TravelMode resolvedStartMode = startMode == null ? profile.primaryMode() : startMode;
        this.goalMode = goalMode == null ? profile.primaryMode() : goalMode;
        this.nodeLimit = Math.max(1, nodeLimit);
        this.blockedSteps = blockedSteps == null || blockedSteps.isEmpty()
                ? Collections.emptySet() : Set.copyOf(blockedSteps);
        this.startDistance = start.distanceTo(goal);
        this.heuristicWeight = this.goalMode == TravelMode.AIR
                ? AIR_HEURISTIC_WEIGHT
                : (this.startDistance > 16.0 ? LONG_GROUND_HEURISTIC_WEIGHT : 1.0);
        Node startNode = new Node(start, null, NavigationPath.Kind.START, resolvedStartMode, 0.0,
                heuristic(start), heuristicWeight, sequence++);
        closest = startNode;
        bestG.put(new Key(start, resolvedStartMode), 0.0);
        open.add(startNode);
    }

    Result step(int maxExpansions) {
        world.beginStep();
        if (maxExpansions <= 0) {
            return new Result(Progress.EXPANDED, null, 0);
        }
        stepTurns++;
        int used = 0;
        while (used < maxExpansions) {
            Node current = open.poll();
            if (current == null) {
                return new Result(unknownSeen ? Progress.WAITING_REGION : Progress.NO_ROUTE,
                        null, used);
            }
            Key key = new Key(current.feet, current.mode);
            Double best = bestG.get(key);
            if (best != null && current.g > best + EPS) continue;
            if (!closed.add(key)) continue;
            used++;
            if (current.h < closest.h) closest = current;
            if (atGoal(current)) {
                return new Result(Progress.FOUND, buildPath(current, goalMode == TravelMode.AIR), used);
            }
            expand(current);
            if (limitHit) {
                return new Result(Progress.LIMITED, null, used);
            }
        }
        return new Result(Progress.EXPANDED, null, used);
    }

    NavigationPath closestPath() {
        return closest.parent == null ? NavigationPath.empty() : buildPath(closest, false);
    }

    int stepTurns() { return stepTurns; }
    double startDistance() { return startDistance; }
    double closestDistance() { return closest.h; }
    boolean usedBlockedSteps() { return !blockedSteps.isEmpty(); }

    private void expand(Node current) {
        if (current.mode == TravelMode.LAND) {
            expandLand(current);
        } else if (current.mode == TravelMode.WATER) {
            expandWater(current);
        } else {
            expandAir(current);
        }
    }

    private void expandLand(Node current) {
        int blockX = floor(current.feet.x);
        int blockZ = floor(current.feet.z);
        for (int[] direction : HORIZONTAL) {
            int nextX = blockX + direction[0];
            int nextZ = blockZ + direction[1];
            Vec3 probePoint = new Vec3(nextX + 0.5, current.feet.y, nextZ + 0.5);
            CollisionWorld.CenterResult centers = world.horizontalCandidates(
                    nextX, nextZ, current.feet.y, profile);
            if (centers.status == CollisionWorld.Tri.UNKNOWN) {
                noteUnknown(current, probePoint);
                continue;
            }
            if (centers.status != CollisionWorld.Tri.CLEAR) continue;
            for (int centerIndex = 0; centerIndex < centers.centers.size(); centerIndex++) {
                Vec3 center = centers.centers.get(centerIndex);
                CollisionWorld.StandResult stands = world.standHeights(
                        center.x, center.z, current.feet.y, profile);
                if (stands.status == CollisionWorld.Tri.UNKNOWN) {
                    noteUnknown(current, center);
                    continue;
                }
                if (stands.status != CollisionWorld.Tri.CLEAR) continue;
                boolean added = false;
                for (double height : stands.heights) {
                    Vec3 target = new Vec3(center.x, height, center.z);
                    if (target.distanceToSqr(current.feet) < 1.0E-8) continue;
                    if (repeatsBlockedStep(current.feet, target)) continue;
                    double dy = target.y - current.feet.y;
                    NavigationPath.Kind kind = kindFor(dy);
                    if (kind == null) continue;
                    // A dominated edge cannot improve this route, even if the sweep is clear.
                    Key key = new Key(target, TravelMode.LAND);
                    double score = current.g + cost(current.feet, target, kind);
                    Double previous = bestG.get(key);
                    if (previous != null && previous <= score + EPS) continue;
                    CollisionWorld.Tri clear = edgeClear(current.feet, target, kind);
                    if (clear == CollisionWorld.Tri.UNKNOWN) {
                        noteUnknown(current, target);
                        continue;
                    }
                    if (clear != CollisionWorld.Tri.CLEAR) continue;
                    if (enqueue(current, target, kind, TravelMode.LAND, key, score, previous)) {
                        added = true;
                    }
                }
                // The centre candidate is preferred; gap midpoints are the genuine narrow-passage
                // fallback only when the voxel centre produced no supported, clear step.
                if (centerIndex == 0 && added) break;
            }
        }
        if (profile.allows(TravelMode.WATER)) expandLandToWater(current);
    }

    private void expandLandToWater(Node current) {
        int blockX = floor(current.feet.x);
        int blockZ = floor(current.feet.z);
        for (int[] direction : HORIZONTAL) {
            int nextX = blockX + direction[0];
            int nextZ = blockZ + direction[1];
            Vec3 probePoint = new Vec3(nextX + 0.5, current.feet.y, nextZ + 0.5);
            CollisionWorld.CenterResult water = world.waterCandidates(
                    nextX, nextZ, current.feet.y, profile);
            if (water.status == CollisionWorld.Tri.UNKNOWN) {
                noteUnknown(current, probePoint);
                continue;
            }
            if (water.status != CollisionWorld.Tri.CLEAR) continue;
            for (Vec3 target : water.centers) {
                if (repeatsBlockedStep(current.feet, target)) continue;
                CollisionWorld.Tri clear = entryClear(current.feet, target);
                if (clear == CollisionWorld.Tri.UNKNOWN) {
                    noteUnknown(current, target);
                    continue;
                }
                if (clear != CollisionWorld.Tri.CLEAR) continue;
                add(current, target, NavigationPath.Kind.SWIM, TravelMode.WATER,
                        current.feet.distanceTo(target) + 0.5);
            }
        }
    }

    private void expandWater(Node current) {
        expandVolume(current, TravelMode.WATER, 1);
        if (profile.allows(TravelMode.LAND)) expandToLand(current);
    }

    private void expandAir(Node current) {
        boolean farFromGoal = current.feet.distanceToSqr(goal) > COARSE_AIR_THRESHOLD_SQR;
        if (farFromGoal) {
            expandVolume(current, TravelMode.AIR, COARSE_AIR_STEP);
        } else {
            expandVolume(current, TravelMode.AIR, 1);
        }
    }

    private void expandVolume(Node current, TravelMode mode, int stride) {
        NavigationPath.Kind kind = mode == TravelMode.WATER
                ? NavigationPath.Kind.SWIM : NavigationPath.Kind.FLY;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dy == 0 && dz == 0) continue;
                    Vec3 target = current.feet.add(dx * stride, dy * stride, dz * stride);
                    if (repeatsBlockedStep(current.feet, target)) continue;
                    CollisionWorld.Tri clear = world.segmentClear(current.feet, target, profile);
                    if (clear == CollisionWorld.Tri.UNKNOWN) {
                        noteUnknown(current, target);
                        if (stride > 1) expandFineVolumeStep(current, mode, kind, dx, dy, dz);
                        continue;
                    }
                    if (clear != CollisionWorld.Tri.CLEAR) {
                        if (stride > 1) expandFineVolumeStep(current, mode, kind, dx, dy, dz);
                        continue;
                    }
                    if (mode == TravelMode.WATER) {
                        CollisionWorld.Tri immersion = world.waterImmersion(target, profile);
                        if (immersion == CollisionWorld.Tri.UNKNOWN) {
                            noteUnknown(current, target);
                            continue;
                        }
                        if (immersion != CollisionWorld.Tri.CLEAR) continue;
                    }
                    double stepCost = current.feet.distanceTo(target);
                    if (mode == TravelMode.AIR) stepCost += Math.abs(dy * stride) * AIR_VERTICAL_PENALTY;
                    add(current, target, kind, mode, stepCost);
                }
            }
        }
    }

    private void expandFineVolumeStep(Node current, TravelMode mode, NavigationPath.Kind kind,
                                      int dx, int dy, int dz) {
        Vec3 fine = current.feet.add(dx, dy, dz);
        if (repeatsBlockedStep(current.feet, fine)) return;
        CollisionWorld.Tri clear = world.segmentClear(current.feet, fine, profile);
        if (clear == CollisionWorld.Tri.UNKNOWN) {
            noteUnknown(current, fine);
            return;
        }
        if (clear != CollisionWorld.Tri.CLEAR) return;
        double stepCost = current.feet.distanceTo(fine);
        if (mode == TravelMode.AIR) stepCost += Math.abs(dy) * AIR_VERTICAL_PENALTY;
        add(current, fine, kind, mode, stepCost);
    }

    private void expandToLand(Node current) {
        int blockX = floor(current.feet.x);
        int blockZ = floor(current.feet.z);
        CollisionWorld.FluidResult surface = world.waterSurfaceAt(current.feet);
        if (surface.status == CollisionWorld.Tri.UNKNOWN) {
            noteUnknown(current, current.feet);
            return;
        }
        double fluidJumpThreshold = (profile.localMaxY() - profile.localMinY()) < 0.4 ? 0.0 : 0.4;
        boolean floatingExit = surface.water && world.waterDepthAt(current.feet, surface.top, profile) > fluidJumpThreshold;
        double maxWaterExitY = floatingExit ? surface.top + 0.65 : Double.POSITIVE_INFINITY;
        for (int[] direction : HORIZONTAL) {
            int nextX = blockX + direction[0];
            int nextZ = blockZ + direction[1];
            Vec3 probePoint = new Vec3(nextX + 0.5, current.feet.y, nextZ + 0.5);
            CollisionWorld.CenterResult centers = world.horizontalCandidates(
                    nextX, nextZ, current.feet.y, profile);
            if (centers.status == CollisionWorld.Tri.UNKNOWN) {
                noteUnknown(current, probePoint);
                continue;
            }
            if (centers.status != CollisionWorld.Tri.CLEAR) continue;
            for (int centerIndex = 0; centerIndex < centers.centers.size(); centerIndex++) {
                Vec3 center = centers.centers.get(centerIndex);
                CollisionWorld.StandResult stands = world.standHeights(
                        center.x, center.z, current.feet.y, profile);
                if (stands.status == CollisionWorld.Tri.UNKNOWN) {
                    noteUnknown(current, center);
                    continue;
                }
                if (stands.status != CollisionWorld.Tri.CLEAR) continue;
                boolean added = false;
                for (double height : stands.heights) {
                    if (height > maxWaterExitY) continue;
                    Vec3 target = new Vec3(center.x, height, center.z);
                    if (target.distanceToSqr(current.feet) < 1.0E-8) continue;
                    if (repeatsBlockedStep(current.feet, target)) continue;
                    double dy = target.y - current.feet.y;
                    NavigationPath.Kind kind = kindFor(dy);
                    if (kind == null) continue;
                    CollisionWorld.Tri clear = transitionLandClear(current.feet, target, kind);
                    if (clear == CollisionWorld.Tri.UNKNOWN) {
                        noteUnknown(current, target);
                        continue;
                    }
                    if (clear != CollisionWorld.Tri.CLEAR) continue;
                    if (add(current, target, kind, TravelMode.LAND,
                            current.feet.distanceTo(target) + 0.5)) {
                        added = true;
                    }
                }
                if (centerIndex == 0 && added) break;
            }
        }
    }

    private boolean repeatsBlockedStep(Vec3 from, Vec3 to) {
        return !blockedSteps.isEmpty() && blockedSteps.contains(stepKey(from, to));
    }

    private void noteUnknown(Node current, Vec3 toward) {
        if (current.parent == null || toward == null
                || toward.distanceToSqr(goal) < current.feet.distanceToSqr(goal) - 0.25) {
            unknownSeen = true;
        }
    }

    private CollisionWorld.Tri entryClear(Vec3 from, Vec3 to) {
        double dy = to.y - from.y;
        CollisionWorld.Tri clear;
        if (dy < -1.0E-4) {
            if (!profile.canDrop() || -dy > profile.maxDropHeight() + 1.0E-4) {
                return CollisionWorld.Tri.BLOCKED;
            }
            clear = world.dropClear(from, to, profile);
        } else if (dy > 1.0E-4) {
            clear = world.stepClear(from, to, profile);
        } else {
            clear = world.segmentClear(from, to, profile);
        }
        if (clear != CollisionWorld.Tri.CLEAR) return clear;
        return world.waterImmersion(to, profile);
    }

    private CollisionWorld.Tri transitionLandClear(Vec3 from, Vec3 to, NavigationPath.Kind kind) {
        if (kind == NavigationPath.Kind.WALK) return world.segmentClear(from, to, profile);
        if (kind == NavigationPath.Kind.STEP_UP) return world.stepClear(from, to, profile);
        if (kind == NavigationPath.Kind.JUMP) return world.jumpClear(from, to, profile);
        return world.dropClear(from, to, profile);
    }

    private CollisionWorld.Tri edgeClear(Vec3 from, Vec3 to, NavigationPath.Kind kind) {
        if (kind == NavigationPath.Kind.WALK) {
            CollisionWorld.Tri clear = world.segmentClear(from, to, profile);
            if (clear != CollisionWorld.Tri.CLEAR) return clear;
            return world.groundedSegmentResult(from, to, profile);
        }
        if (kind == NavigationPath.Kind.STEP_UP) return world.stepClear(from, to, profile);
        if (kind == NavigationPath.Kind.JUMP) return world.jumpClear(from, to, profile);
        if (kind == NavigationPath.Kind.DROP) return world.dropClear(from, to, profile);
        return world.segmentClear(from, to, profile);
    }

    private NavigationPath.Kind kindFor(double dy) {
        if (Math.abs(dy) <= 1.0E-4) return NavigationPath.Kind.WALK;
        if (dy > 0.0) {
            if (dy <= profile.maxUpStep() + 1.0E-4) return NavigationPath.Kind.STEP_UP;
            if (profile.canJump() && dy <= profile.maxJumpHeight() + 1.0E-4) {
                return NavigationPath.Kind.JUMP;
            }
            return null;
        }
        if (!profile.canDrop() || -dy > profile.maxDropHeight() + 1.0E-4) return null;
        return NavigationPath.Kind.DROP;
    }

    private boolean add(Node parent, Vec3 feet, NavigationPath.Kind kind, TravelMode mode,
                        double cost) {
        Key key = new Key(feet, mode);
        double score = parent.g + cost;
        Double existing = bestG.get(key);
        if (existing != null && existing <= score + EPS) return false;
        return enqueue(parent, feet, kind, mode, key, score, existing);
    }

    private boolean enqueue(Node parent, Vec3 feet, NavigationPath.Kind kind, TravelMode mode,
                            Key key, double score, Double existing) {
        if (existing == null && bestG.size() >= nodeLimit) {
            limitHit = true;
            return false;
        }
        bestG.put(key, score);
        closed.remove(key);
        open.add(new Node(feet, parent, kind, mode, score, heuristic(feet), heuristicWeight, sequence++));
        return true;
    }

    private double heuristic(Vec3 feet) {
        return feet.distanceTo(goal);
    }

    private double cost(Vec3 from, Vec3 to, NavigationPath.Kind kind) {
        double cost = from.distanceTo(to);
        if (kind == NavigationPath.Kind.JUMP) cost += 0.5;
        else if (kind == NavigationPath.Kind.DROP) cost += 0.1;
        return cost;
    }

    private boolean atGoal(Node node) {
        if (node.mode != goalMode) return false;
        if (goalMode == TravelMode.AIR) {
            return node.feet.distanceToSqr(goal) <= FLIGHT_GOAL_CONNECTOR_RANGE_SQR && goalClear(node);
        }
        double dx = node.feet.x - goal.x;
        double dz = node.feet.z - goal.z;
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        double verticalTolerance = goalMode == TravelMode.LAND ? 0.4 : 0.7;
        if (horizontal > 0.75 || Math.abs(node.feet.y - goal.y) > verticalTolerance) {
            return false;
        }
        return goalClear(node);
    }

    private boolean goalClear(Node node) {
        if (node.mode == TravelMode.LAND) {
            NavigationPath.Kind kind = kindFor(goal.y - node.feet.y);
            if (kind == null) return false;
            if (kind == NavigationPath.Kind.WALK) {
                CollisionWorld.Tri clear = world.segmentClear(node.feet, goal, profile);
                if (clear != CollisionWorld.Tri.CLEAR) return false;
                return world.groundedSegmentResult(node.feet, goal, profile)
                        == CollisionWorld.Tri.CLEAR;
            }
            return edgeClear(node.feet, goal, kind) == CollisionWorld.Tri.CLEAR;
        }
        CollisionWorld.Tri clear = world.segmentClear(node.feet, goal, profile);
        if (clear == CollisionWorld.Tri.UNKNOWN) unknownSeen = true;
        if (clear != CollisionWorld.Tri.CLEAR) return false;
        if (node.mode == TravelMode.WATER) {
            return world.waterImmersion(goal, profile) == CollisionWorld.Tri.CLEAR;
        }
        return true;
    }

    private NavigationPath buildPath(Node end, boolean includeFlightDestination) {
        Deque<Node> chain = new ArrayDeque<>();
        for (Node node = end; node != null; node = node.parent) chain.addFirst(node);
        List<NavigationPath.Point> points = new ArrayList<>(chain.size());
        for (Node node : chain) {
            points.add(new NavigationPath.Point(node.feet, node.kind));
        }
        if (includeFlightDestination && end.feet.distanceToSqr(goal) > 1.0E-12) {
            points.add(new NavigationPath.Point(goal, NavigationPath.Kind.FLY));
        }
        return NavigationPath.fromPoints(points);
    }

    private static int floor(double value) {
        return (int) Math.floor(value);
    }
}
