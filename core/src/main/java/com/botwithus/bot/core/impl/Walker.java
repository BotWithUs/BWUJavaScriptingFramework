package com.botwithus.bot.core.impl;

import com.botwithus.bot.api.GameAPI;
import com.botwithus.bot.api.Navigation;
import com.botwithus.bot.api.model.PathResult;
import com.botwithus.bot.api.model.WalkResult;
import com.botwithus.bot.api.model.WalkStatus;
import com.botwithus.bot.api.model.WorldPathConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Provides the {@link com.botwithus.bot.api.Navigation} contract:
 * blocking walks with timeout, walk control, and path queries.
 *
 * <p>{@link #cleanup()} cancels any active walk; called automatically
 * by the script runtime when a script stops.</p>
 */
public class Walker implements Navigation {

    private static final Logger log = LoggerFactory.getLogger(Walker.class);
    private static final long DEFAULT_TIMEOUT_MS = 300_000; // 5 minutes

    /**
     * Bound around the start of a blocking walk: {@code GameAPIImpl.acquireWalkLease} puts the
     * lease it grants here, on the caller's own thread. The start methods are published and
     * return nothing, so this is how the caller learns which walk is its own. Left empty when
     * the request was refused.
     */
    static final ScopedValue<AtomicReference<WalkLease>> GRANTED_LEASE = ScopedValue.newInstance();

    private final GameAPI api;

    public Walker(GameAPI api) {
        this.api = api;
    }

    // ============================== Blocking Walks ==============================

    @Override
    public WalkResult walkTo(int x, int y) {
        return walkTo(x, y, DEFAULT_TIMEOUT_MS);
    }

    @Override
    public WalkResult walkTo(int x, int y, long timeoutMs) {
        return doBlockingWalk(() -> api.walkToAsync(x, y), timeoutMs);
    }

    @Override
    public WalkResult walkWorldPath(int x, int y, int plane) {
        return walkWorldPath(x, y, plane, DEFAULT_TIMEOUT_MS);
    }

    @Override
    public WalkResult walkWorldPath(int x, int y, int plane, long timeoutMs) {
        return doBlockingWalk(() -> api.walkWorldPathAsync(x, y, plane), timeoutMs);
    }

    @Override
    public WalkResult walkWorldPath(int x, int y, int plane, boolean exactDestTile, WorldPathConfig config) {
        return walkWorldPath(x, y, plane, exactDestTile, config, DEFAULT_TIMEOUT_MS);
    }

    @Override
    public WalkResult walkWorldPath(int x, int y, int plane, boolean exactDestTile, WorldPathConfig config, long timeoutMs) {
        return doBlockingWalk(() -> api.walkWorldPathAsync(x, y, plane, exactDestTile, config), timeoutMs);
    }

    // ============================== Walk Control ==============================

    @Override
    public void cancelWalk() {
        api.walkCancel();
    }

    @Override
    public WalkStatus getWalkStatus() {
        return api.getWalkStatus();
    }

    // ============================== Path Queries ==============================

    @Override
    public boolean isReachable(int x, int y) {
        return api.isReachable(x, y);
    }

    @Override
    public boolean isReachable(int x, int y, int maxIterations) {
        return api.isReachable(x, y, maxIterations);
    }

    @Override
    public PathResult findPath(int toX, int toY) {
        return api.findPath(toX, toY);
    }

    @Override
    public PathResult findPath(int fromX, int fromY, int toX, int toY) {
        return api.findPath(fromX, fromY, toX, toY);
    }

    @Override
    public PathResult findWorldPath(int toX, int toY) {
        return api.findWorldPath(toX, toY);
    }

    @Override
    public PathResult findWorldPath(int fromX, int fromY, int toX, int toY) {
        return api.findWorldPath(fromX, fromY, toX, toY);
    }

    // ============================== Region Cache ==============================

    @Override
    public int getRegionCacheSize() {
        return api.getRegionCacheSize();
    }

    @Override
    public void clearRegionCache() {
        api.clearRegionCache();
    }

    // ============================== Cleanup ==============================

    @Override
    public void cleanup() {
        try {
            api.walkCancel();
        } catch (Exception e) {
            log.debug("Walk cancel during cleanup: {}", e.getMessage());
        }
    }

    // ============================== Internal ==============================

    private WalkResult doBlockingWalk(Runnable startWalk, long timeoutMs) {
        AtomicReference<WalkLease> granted = new AtomicReference<>();
        try {
            ScopedValue.where(GRANTED_LEASE, granted).run(startWalk);
            WalkLease walk = granted.get();
            if (walk == null) {
                // Another script holds the character. Nothing was started, so
                // there is no ending to wait for: fail fast.
                log.warn("Walk refused: another script is already walking this character");
                return WalkResult.FAILED;
            }
            return walk.ended().get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            log.warn("Walk timed out after {}ms", timeoutMs);
            api.walkCancel();
            return WalkResult.TIMEOUT;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Walk interrupted");
            api.walkCancel();
            return WalkResult.TIMEOUT;
        } catch (ExecutionException e) {
            throw new IllegalStateException("a walk's ending is never completed with an exception", e);
        }
    }
}
