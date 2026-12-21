package dev.resonic.world;

import core.rivers.ColumnPatch;

/**
 * The chunk vanilla's surface pass is working on, in Resonic worlds (dev.resonic.mixin.SurfaceSystemMixin):
 * its column patch, which of its columns lie on a young volcano (null: none), and the world seed.
 */
public record PillarContext(ColumnPatch patch, boolean[] young, long seed) {}
