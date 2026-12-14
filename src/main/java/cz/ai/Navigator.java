package cz.ai;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Mannequin;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Finds a bot's way around walls, through caves and over steps: a bounded A* over blocks, using each block's real
 * collision shape (so slabs, carpets, fences, walls, doors, gates and trapdoors are what they are), then steers the
 * body along the path by setting its velocity, like the rest of the bot's movement.
 * <p>
 * A place to stand is a floor under the middle of the body with room for the body (1.8 high) above it. From there a
 * bot walks to the next block (diagonally only on the level and only when both sides are free), steps or jumps up
 * at most 1.2, drops at most 3 (no fall damage), and swims in water. Lava, fire, magma, powder snow, cobwebs, berry
 * bushes, wither roses, cactus, bubble columns, portals and unloaded chunks are never part of a path.
 * <p>
 * Searches are cheap enough for every tick of every bot, but they don't run that often: a bot plans again at most
 * every 10 ticks (40 after a search that found no way), only when its goal moved, it got stuck, knocked off its path
 * or came to the path's end, a search stops after 2000 blocks (then the bot walks to the block nearest the goal), and
 * all bots together search at most 4000 blocks a tick - the rest wait for the next tick.
 */
final class Navigator {

    private static final int MAX_NODES = 2000, TICK_BUDGET = 4000;
    private static final int REPLAN = 10, RETRY = 40, STUCK = 40;
    private static final double BODY = 1.8, HALF = 0.3, STEP_UP = 1.2, MAX_DROP = 3.0, EPS = 1e-3;
    private static final Set<Material> DANGER = EnumSet.of(Material.LAVA, Material.FIRE, Material.SOUL_FIRE,
            Material.CAMPFIRE, Material.SOUL_CAMPFIRE, Material.MAGMA_BLOCK, Material.POWDER_SNOW, Material.COBWEB,
            Material.SWEET_BERRY_BUSH, Material.WITHER_ROSE, Material.CACTUS, Material.BUBBLE_COLUMN,
            Material.NETHER_PORTAL, Material.END_PORTAL, Material.END_GATEWAY);
    private static final Set<Material> SWIMMABLE = EnumSet.of(Material.WATER, Material.KELP, Material.KELP_PLANT,
            Material.SEAGRASS, Material.TALL_SEAGRASS);
    private static final int[][] DIRS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};

    /** the server tick the shared search budget is for, and how much of it is used */
    private static int budgetTick, budgetUsed;

    private final Mannequin body;
    /** the waypoints still ahead; next is the one it walks to */
    private List<Step> path = List.of();
    private int next;
    /** where the stretch to the next waypoint starts (the last waypoint reached, or where the plan was made) */
    private Vector from;
    /** where the goal was when the path was planned (null: no plan yet) */
    private Vector planned;
    private int retryAt, progressAt;
    private double bestDistance = Double.MAX_VALUE;

    Navigator(Mannequin body) {
        this.body = body;
    }

    /** A waypoint on the way: the middle of a block, at the height of its floor; in water, a block to swim to. */
    private record Step(double x, double y, double z, boolean swim) {
        Vector vector() {
            return new Vector(x, y, z);
        }
    }

    // ------------------------------------------------------------------ following

    /**
     * The next point to walk to on the way to the goal, planning (again) when needed; null when there is no way
     * (or none yet): the bot then moves on its own.
     */
    Vector waypoint(Location goal) {
        int now = Bukkit.getCurrentTick();
        Location at = body.getLocation();
        advance(at, now);
        Vector g = goal.toVector();
        boolean done = next >= path.size();
        double far = Math.max(1.5, 0.2 * at.toVector().distance(g));
        boolean moved = planned == null || planned.distanceSquared(g) > far * far;
        boolean stuck = !done && now - progressAt > STUCK;
        boolean lost = !done && offPath(at, path.get(next)) > 2.5;
        if ((done || moved || stuck || lost) && now >= retryAt && budget(now)) {
            plan(at, goal, now);
        }
        return next < path.size() ? path.get(next).vector() : null;
    }

    /** Moves on to the furthest of the next few waypoints the body has reached, and notes whether it gets closer. */
    private void advance(Location at, int now) {
        for (int i = Math.min(path.size() - 1, next + 2); i >= next; i--) {
            Step s = path.get(i);
            boolean reached = s.swim
                    ? horizontal(at, s) < 0.6 && Math.abs(at.getY() - s.y) < 1.0
                    : horizontal(at, s) < 0.45 && at.getY() > s.y - 0.5 && at.getY() < s.y + 1.5;
            if (reached) {
                from = s.vector();
                next = i + 1;
                progressAt = now;
                bestDistance = Double.MAX_VALUE;
                return;
            }
        }
        if (next < path.size()) {
            double d = horizontal(at, path.get(next)) + Math.abs(at.getY() - path.get(next).y);
            if (d < bestDistance - 0.25) {
                bestDistance = d;
                progressAt = now;
            }
        }
    }

    /**
     * Sets the body's velocity towards the waypoint: walking (a jump for a step higher than the body steps by
     * itself, or when it hasn't got closer for a while), in the air keeping most of its momentum, in water swimming
     * up or down to the waypoint's height and hopping out onto the bank.
     */
    void steer(Vector wp, double speed) {
        Location at = body.getLocation();
        Vector v = body.getVelocity();
        double dx = wp.getX() - at.getX(), dz = wp.getZ() - at.getZ(), dy = wp.getY() - at.getY();
        double h = Math.hypot(dx, dz);
        double hx = h < 1e-4 ? 0 : dx / h * speed, hz = h < 1e-4 ? 0 : dz / h * speed;
        boolean stalled = Bukkit.getCurrentTick() - progressAt > 12;
        if (body.isInWater()) {
            v.setX(hx).setZ(hz);
            if (dy > 0.6 && h < 1.4) {
                v.setY(0.3);  // up onto the bank
            } else if (dy > 0.2) {
                v.setY(Math.max(v.getY(), 0.12));
            } else if (dy < -0.6) {
                v.setY(Math.min(v.getY(), -0.1));
            } else {
                v.setY(Math.max(v.getY(), 0.03));
            }
        } else if (body.isOnGround()) {
            v.setX(hx).setZ(hz);
            if ((dy > 0.6 && h < 1.3) || stalled) {
                v.setY(0.42);
            }
        } else if (dy > 0.3) {
            v.setX(hx).setZ(hz);  // over the edge of a step
        } else {
            v.setX(v.getX() + (hx - v.getX()) * 0.2).setZ(v.getZ() + (hz - v.getZ()) * 0.2);
        }
        body.setVelocity(v);
    }

    /** How far (sideways) the body is from the stretch it should walk now - knocked off it, for one. */
    private double offPath(Location at, Step to) {
        double ax = from.getX(), az = from.getZ(), bx = to.x - ax, bz = to.z - az, px = at.getX() - ax, pz = at.getZ() - az;
        double len = bx * bx + bz * bz;
        double t = len < 1e-6 ? 0 : Math.max(0, Math.min(1, (px * bx + pz * bz) / len));
        return Math.hypot(px - t * bx, pz - t * bz);
    }

    private static double horizontal(Location at, Step s) {
        return Math.hypot(at.getX() - s.x, at.getZ() - s.z);
    }

    private static boolean budget(int now) {
        if (budgetTick != now) {
            budgetTick = now;
            budgetUsed = 0;
        }
        return budgetUsed + MAX_NODES <= TICK_BUDGET;
    }

    // ------------------------------------------------------------------ planning

    private void plan(Location at, Location goal, int now) {
        Search s = new Search(at.getWorld());
        List<Node> raw = s.run(at, goal);
        budgetUsed += s.expanded;
        planned = goal.toVector();
        path = raw.size() < 2 ? List.of() : s.smooth(raw);
        next = 0;
        from = at.toVector();
        progressAt = now;
        bestDistance = Double.MAX_VALUE;
        retryAt = now + (path.isEmpty() ? RETRY : REPLAN);
    }

    /** A block the body can be in: standing on its floor (at height s) or swimming. */
    private static final class Node {
        final int x, y, z;
        final double s;
        final boolean swim;
        double g = Double.MAX_VALUE, f;
        Node parent;
        boolean closed;

        Node(int x, int y, int z, double s, boolean swim) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.s = s;
            this.swim = swim;
        }
    }

    /** What is in a block: nothing in the way, water, danger (never entered), or collision boxes (block-relative). */
    private record Cell(int kind, double[] boxes) {
        static final int OPEN = 0, WATER = 1, DANGER = 2, SHAPE = 3;
    }

    private static final Cell OPEN_CELL = new Cell(Cell.OPEN, new double[0]);
    private static final Cell WATER_CELL = new Cell(Cell.WATER, new double[0]);
    private static final Cell DANGER_CELL = new Cell(Cell.DANGER, new double[0]);
    /** a node that isn't one */
    private static final Node NONE = new Node(0, 0, 0, 0, false);

    /** One search, with what it learnt about the blocks (each block is looked at once). */
    private static final class Search {
        final World world;
        final int minY, maxY;
        final Map<Long, Cell> cells = new HashMap<>();
        final Map<Long, Node> nodes = new HashMap<>();
        int expanded;

        Search(World world) {
            this.world = world;
            this.minY = world.getMinHeight();
            this.maxY = world.getMaxHeight();
        }

        /** The nodes from the body to the goal, or to the node nearest the goal when the search ran out. */
        List<Node> run(Location from, Location goal) {
            Node start = locate(from);
            if (start == null) {
                return List.of();
            }
            double gx = goal.getX(), gy = goal.getY(), gz = goal.getZ();
            PriorityQueue<Node> open = new PriorityQueue<>((a, b) -> Double.compare(a.f, b.f));
            start.g = 0;
            start.f = heuristic(start, gx, gy, gz);
            open.add(start);
            Node best = start;
            double bestH = start.f;
            while (!open.isEmpty() && expanded < MAX_NODES) {
                Node cur = open.poll();
                if (cur.closed) {
                    continue;
                }
                cur.closed = true;
                expanded++;
                double h = heuristic(cur, gx, gy, gz);
                if (h < bestH) {
                    best = cur;
                    bestH = h;
                }
                double ddx = cur.x + 0.5 - gx, ddz = cur.z + 0.5 - gz;
                if (ddx * ddx + ddz * ddz <= 2.25 && Math.abs(cur.s - gy) <= 2) {
                    best = cur;
                    break;
                }
                for (int[] d : DIRS) {
                    Node n = horizontalMove(cur, d[0], d[1]);
                    if (n != null) {
                        double cost = (d[0] != 0 && d[1] != 0 ? 1.414 : 1) * (cur.swim || n.swim ? 2 : 1)
                                + (n.s - cur.s > 0.6 ? 0.5 : 0) + (cur.s - n.s > 1 ? 0.3 * (cur.s - n.s) : 0);
                        relax(open, cur, n, cost, gx, gy, gz);
                    }
                }
                if (cur.swim) {
                    for (int dy : new int[]{1, -1}) {
                        Node n = node(cur.x, cur.y + dy, cur.z);
                        if (n != NONE && (dy < 0 ? n.swim : n.s - cur.s <= STEP_UP)
                                && clear(cur.x + 0.5 - HALF, cur.z + 0.5 - HALF, cur.x + 0.5 + HALF, cur.z + 0.5 + HALF,
                                Math.min(cur.s, n.s), Math.max(cur.s, n.s) + BODY)) {
                            relax(open, cur, n, 1.5, gx, gy, gz);
                        }
                    }
                }
            }
            List<Node> out = new ArrayList<>();
            for (Node n = best; n != null; n = n.parent) {
                out.addFirst(n);
            }
            return out;
        }

        private static void relax(PriorityQueue<Node> open, Node cur, Node n, double cost, double gx, double gy, double gz) {
            double g = cur.g + cost;
            if (!n.closed && g < n.g) {
                n.g = g;
                n.parent = cur;
                n.f = g + heuristic(n, gx, gy, gz);
                open.add(n);
            }
        }

        /** Octile distance plus the climb, a little overweighted: a quick, good path rather than the shortest. */
        private static double heuristic(Node n, double gx, double gy, double gz) {
            double dx = Math.abs(n.x + 0.5 - gx), dz = Math.abs(n.z + 0.5 - gz);
            return 1.2 * (Math.max(dx, dz) + 0.414 * Math.min(dx, dz) + 0.5 * Math.abs(n.s - gy));
        }

        /**
         * The node the body is at: its own block, else - its middle sticking out over an edge - the nearest block
         * around at its height, else a block lower down (mid-jump or falling).
         */
        private Node locate(Location at) {
            int x = at.getBlockX(), z = at.getBlockZ(), y = (int) Math.floor(at.getY() + 0.05);
            Node own = node(x, y, z);
            if (own != NONE) {
                return own;
            }
            Node near = null;
            double nearest = Double.MAX_VALUE;
            for (int[] d : DIRS) {
                Node n = node(x + d[0], y, z + d[1]);
                double dist = Math.hypot(x + d[0] + 0.5 - at.getX(), z + d[1] + 0.5 - at.getZ());
                if (n != NONE && !n.swim && Math.abs(n.s - at.getY()) < 0.6 && dist < nearest) {
                    near = n;
                    nearest = dist;
                }
            }
            if (near != null) {
                return near;
            }
            for (int k = 1; k <= 3; k++) {
                Node n = node(x, y - k, z);
                if (n != NONE) {
                    return n;
                }
            }
            return null;
        }

        /**
         * Where the body gets to by going one block sideways: the highest place in that column it can step or jump
         * up to, walk to or drop down to, with room for the body all the way.
         */
        private Node horizontalMove(Node cur, int dx, int dz) {
            int nx = cur.x + dx, nz = cur.z + dz;
            Node n = null;
            for (int ny = (int) Math.floor(cur.s + STEP_UP); ny >= (int) Math.floor(cur.s - MAX_DROP); ny--) {
                Node c = node(nx, ny, nz);
                if (c != NONE && c.s <= cur.s + STEP_UP + EPS && c.s >= cur.s - MAX_DROP - EPS) {
                    n = c;
                    break;
                }
            }
            if (n == null) {
                return null;
            }
            boolean diagonal = dx != 0 && dz != 0;
            if (diagonal && (cur.swim || n.swim || Math.abs(n.s - cur.s) > EPS
                    || !level(cur.x + dx, cur.z, cur.s) || !level(cur.x, cur.z + dz, cur.s))) {
                return null;
            }
            double top = Math.max(cur.s, n.s);
            double x1 = Math.min(cur.x, nx) + 0.5 - HALF, x2 = Math.max(cur.x, nx) + 0.5 + HALF;
            double z1 = Math.min(cur.z, nz) + 0.5 - HALF, z2 = Math.max(cur.z, nz) + 0.5 + HALF;
            boolean ok = clear(x1, z1, x2, z2, top, top + BODY)
                    && clear(cur.x + 0.5 - HALF, cur.z + 0.5 - HALF, cur.x + 0.5 + HALF, cur.z + 0.5 + HALF, cur.s, top + BODY)
                    && clear(nx + 0.5 - HALF, nz + 0.5 - HALF, nx + 0.5 + HALF, nz + 0.5 + HALF, n.s, top + BODY);
            return ok ? n : null;
        }

        /** Is there a walkable place at exactly this height in that column? */
        private boolean level(int x, int z, double s) {
            Node n = node(x, (int) Math.floor(s + EPS), z);
            return n != NONE && !n.swim && Math.abs(n.s - s) < EPS;
        }

        /** The node in that block, or NONE when the body can neither stand nor swim there. */
        private Node node(int x, int y, int z) {
            long key = key(x, y, z);
            Node known = nodes.get(key);
            if (known != null) {
                return known;
            }
            Node n = evaluate(x, y, z);
            nodes.put(key, n);
            return n;
        }

        private Node evaluate(int x, int y, int z) {
            Cell feet = cell(x, y, z), below = cell(x, y - 1, z), head = cell(x, y + 1, z);
            if (feet.kind == Cell.DANGER || below.kind == Cell.DANGER || head.kind == Cell.DANGER) {
                return NONE;
            }
            double x1 = x + 0.5 - HALF, z1 = z + 0.5 - HALF, x2 = x + 0.5 + HALF, z2 = z + 0.5 + HALF;
            if (feet.kind == Cell.WATER) {
                return clear(x1, z1, x2, z2, y, y + BODY) ? new Node(x, y, z, y, true) : NONE;
            }
            double s = Math.max(top(below, y - 1), top(feet, y));
            if (s < y - EPS || s >= y + 1 - EPS || !clear(x1, z1, x2, z2, s, s + BODY)) {
                return NONE;
            }
            return new Node(x, y, z, s, false);
        }

        /** The top of the boxes in the block under the middle of the body (absolute), or -infinity. */
        private static double top(Cell c, int y) {
            double t = Double.NEGATIVE_INFINITY;
            double[] b = c.boxes;
            for (int i = 0; i < b.length; i += 6) {
                if (b[i] < 0.5 + HALF && b[i + 3] > 0.5 - HALF && b[i + 2] < 0.5 + HALF && b[i + 5] > 0.5 - HALF) {
                    t = Math.max(t, y + b[i + 4]);
                }
            }
            return t;
        }

        /**
         * Is the space between x1..x2, z1..z2 and y1..y2 free of collision boxes and of danger? (A box may reach up
         * to half a block into the block above its own, like a fence's.)
         */
        private boolean clear(double x1, double z1, double x2, double z2, double y1, double y2) {
            for (int cx = (int) Math.floor(x1); cx <= (int) Math.floor(x2 - EPS); cx++) {
                for (int cz = (int) Math.floor(z1); cz <= (int) Math.floor(z2 - EPS); cz++) {
                    for (int cy = (int) Math.floor(y1) - 1; cy <= (int) Math.floor(y2 - EPS); cy++) {
                        Cell c = cell(cx, cy, cz);
                        if (c.kind == Cell.DANGER && cy + 1 > y1 + EPS) {
                            return false;
                        }
                        double[] b = c.boxes;
                        for (int i = 0; i < b.length; i += 6) {
                            if (cx + b[i] < x2 - EPS && cx + b[i + 3] > x1 + EPS
                                    && cz + b[i + 2] < z2 - EPS && cz + b[i + 5] > z1 + EPS
                                    && cy + b[i + 1] < y2 - EPS && cy + b[i + 4] > y1 + EPS) {
                                return false;
                            }
                        }
                    }
                }
            }
            return true;
        }

        private Cell cell(int x, int y, int z) {
            long key = key(x, y, z);
            Cell c = cells.get(key);
            if (c == null) {
                c = read(x, y, z);
                cells.put(key, c);
            }
            return c;
        }

        /** Looks at a block once; an unloaded chunk counts as danger, so a search never loads one. */
        private Cell read(int x, int y, int z) {
            if (y < minY || y >= maxY) {
                return OPEN_CELL;
            }
            if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                return DANGER_CELL;
            }
            Block b = world.getBlockAt(x, y, z);
            Material m = b.getType();
            if (m.isAir()) {
                return OPEN_CELL;
            }
            if (DANGER.contains(m)) {
                return DANGER_CELL;
            }
            if (SWIMMABLE.contains(m)) {
                return WATER_CELL;
            }
            Collection<BoundingBox> shape = b.getCollisionShape().getBoundingBoxes();
            if (shape.isEmpty()) {
                return OPEN_CELL;
            }
            double[] boxes = new double[shape.size() * 6];
            int i = 0;
            for (BoundingBox bb : shape) {
                boxes[i++] = bb.getMinX();
                boxes[i++] = bb.getMinY();
                boxes[i++] = bb.getMinZ();
                boxes[i++] = bb.getMaxX();
                boxes[i++] = bb.getMaxY();
                boxes[i++] = bb.getMaxZ();
            }
            return new Cell(Cell.SHAPE, boxes);
        }

        private static long key(int x, int y, int z) {
            return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
        }

        // -------------------------------------------------------------- smoothing

        /**
         * The waypoints for the path: on level ground a straight line as far as the body has floor and room all the
         * way (at most 16 blocks), every step up or down and every swim stroke on its own.
         */
        List<Step> smooth(List<Node> raw) {
            List<Step> out = new ArrayList<>();
            int i = 0;
            while (i < raw.size() - 1) {
                int j = i + 1;
                while (j + 1 < raw.size() && j + 1 - i <= 16 && straight(raw.get(i), raw.get(j + 1))) {
                    j++;
                }
                Node n = raw.get(j);
                out.add(new Step(n.x + 0.5, n.s, n.z + 0.5, n.swim));
                i = j;
            }
            return out;
        }

        /** Can the body walk straight from a to b on the level: floor at that height and room all along the line? */
        private boolean straight(Node a, Node b) {
            if (a.swim || b.swim || Math.abs(a.s - b.s) > EPS) {
                return false;
            }
            double ax = a.x + 0.5, az = a.z + 0.5, bx = b.x + 0.5, bz = b.z + 0.5;
            int samples = (int) Math.ceil(Math.hypot(bx - ax, bz - az) / 0.25);
            for (int k = 1; k < samples; k++) {
                double px = ax + (bx - ax) * k / samples, pz = az + (bz - az) * k / samples;
                if (!level((int) Math.floor(px), (int) Math.floor(pz), a.s)
                        || !clear(px - HALF, pz - HALF, px + HALF, pz + HALF, a.s, a.s + BODY)) {
                    return false;
                }
            }
            return true;
        }
    }
}
