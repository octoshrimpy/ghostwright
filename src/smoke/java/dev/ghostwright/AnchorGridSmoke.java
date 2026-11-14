package dev.ghostwright;

import static dev.ghostwright.SmokeSupport.require;

/** Grid snapping rounds toward negative infinity, including below zero. */
public final class AnchorGridSmoke {
    public static void main(String[] args) {
        require(AnchorGrid.snap(0) == 0 && AnchorGrid.snap(1023) == 0, "first cell");
        require(AnchorGrid.snap(1024) == 1024 && AnchorGrid.snap(2047) == 1024, "second cell");
        require(AnchorGrid.snap(-1) == -1024 && AnchorGrid.snap(-1024) == -1024 && AnchorGrid.snap(-1025) == -2048, "negative cells floor");
        System.out.println("PASS: anchor grid");
    }
}
