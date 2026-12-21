package core.rivers;

/**
 * Result of flow routing on a coarse node grid. Immutable after construction
 * except for {@link #discharge}, which {@link FlowRouter#accumulate} fills.
 *
 * Index convention everywhere in core.rivers: node (i, j) has index j * w + i,
 * i along x, j along z.
 */
public final class FlowField {
    public final int w, h;

    /**
     * Depression-filled surface: the elevation the WATER surface has at each
     * node (blocks relative to sea level). Equals the terrain height where
     * there is no depression, is higher inside filled depressions (lakes), and
     * is 0 for ocean nodes. Non-increasing along {@link #receiver} links.
     */
    public final float[] filled;

    /** Downstream neighbour of each node, or -1 for ocean nodes and off-grid outlets. */
    public final int[] receiver;

    /**
     * Land nodes sorted downstream-first: a node always appears AFTER its
     * receiver. Iterate forwards to push values upstream (water levels,
     * erosion), backwards to push values downstream (discharge).
     */
    public final int[] order;

    /** Position of each node in {@link #order}, or -1 for ocean. Used as a deterministic tie-break. */
    public final int[] rank;

    /** Precipitation-weighted upstream area in cells, including the node itself. 0 for ocean. */
    public float[] discharge;

    /**
     * For a window of a larger routing (FlowRouter.crop): 0 or 1 alternating
     * along each river, counted up from its mouth in the larger routing; null
     * otherwise (RiverNetwork counts it itself).
     */
    public byte[] parity;

    FlowField(int w, int h, float[] filled, int[] receiver, int[] order, int[] rank) {
        this.w = w;
        this.h = h;
        this.filled = filled;
        this.receiver = receiver;
        this.order = order;
        this.rank = rank;
    }

    public boolean isOcean(int idx) {
        return rank[idx] < 0;
    }
}
