package dev.ghostwright;

/** Meshes are baked relative to a coarse grid corner so vertex coordinates stay small enough for float precision. */
public final class AnchorGrid {
    static final int SIZE = 1024;

    private AnchorGrid() {}

    /** The grid corner coordinate at or below {@code blockCoordinate}. */
    public static int snap(int blockCoordinate) {
        return Math.floorDiv(blockCoordinate, SIZE) * SIZE;
    }
}
