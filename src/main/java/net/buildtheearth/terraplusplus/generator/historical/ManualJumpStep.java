// ============================================================
// FILE: ManualJumpStep.java
//
// A microscope for the time-jump refresh, driven one command at a
// time. Nothing runs on its own while it is engaged.
//
// Why: every jump so far was automatic - one command, hundreds of
// chunks, and then a world file to reverse-engineer. Empty lots,
// missing records and stamping-without-rebuilding all had to be
// inferred afterwards. This class exists so the same three stages
// can be run on ONE chunk, with the facts printed after each one.
//
//   /terra jumpstep on            suspend every automatic refresh/placement
//   /terra jumpstep year 1900     move the clock only (no queueing)
//   /terra jumpstep pick          choose the nearest stale chunk
//   /terra jumpstep inspect       print its state
//   /terra jumpstep clear         stage 1: clear owned blocks + surface pass
//   /terra jumpstep place         stage 2: place structures for the new year
//   /terra jumpstep done          stage 3: stamp the chunk as current
//   /terra jumpstep status        what has been done so far
//   /terra jumpstep off           resume normal behaviour
//
// Each stage is idempotent enough to be repeated, and each prints
// counts before/after so a failure is visible in the chat window
// instead of being guessed from the save.
// ============================================================
package net.buildtheearth.terraplusplus.generator.historical;

import net.minecraft.world.level.ChunkPos;

public final class ManualJumpStep {

    /** When true, every automatic refresh/placement entry point returns early. */
    private static volatile boolean suspended = false;

    private static volatile ChunkPos target = null;
    private static volatile String stage = "idle";
    private static volatile String lastResult = "nothing run yet";

    private ManualJumpStep() {}

    public static boolean isSuspended() {
        return suspended;
    }

    public static void setSuspended(boolean value) {
        suspended = value;
    }

    public static ChunkPos getTarget() {
        return target;
    }

    public static void setTarget(ChunkPos pos) {
        target = pos;
        stage = pos == null ? "idle" : "picked";
        lastResult = pos == null ? "cleared" : "target set";
    }

    public static String getStage() {
        return stage;
    }

    public static void setStage(String value) {
        stage = value;
    }

    public static String getLastResult() {
        return lastResult;
    }

    public static void setLastResult(String value) {
        lastResult = value;
    }

    public static String describe() {
        return "suspended=" + suspended
            + " target=" + (target == null ? "none" : target.x + "," + target.z)
            + " stage=" + stage;
    }
}
