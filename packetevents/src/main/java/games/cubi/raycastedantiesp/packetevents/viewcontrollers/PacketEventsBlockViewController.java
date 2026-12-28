/*
 * SPDX-License-Identifier: AGPL-3.0-only
 * Copyright © 2026 Cubicake.
 * Modified by ZentrixMC on 2026-12-28: hidden blocks use a disguise that exists in the dimension.
 * Modified by ZentrixMC on 2026-12-28: hidden tile entities no longer send updates, block events, level events or break stages.
 * This file is part of RaycastedAntiESP.
 * RaycastedAntiESP is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General Public License v3.0 only, which can be accessed at https://www.gnu.org/licenses/agpl-3.0.html.
 * See README.md for warranty disclaimer and further information.
 */

package games.cubi.raycastedantiesp.packetevents.viewcontrollers;

import com.github.retrooper.packetevents.event.PacketListener;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.world.chunk.Column;
import com.github.retrooper.packetevents.protocol.world.dimension.DimensionType;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.play.server.*;
import games.cubi.locatables.api.BlockSpatial;
import games.cubi.locatables.api.Locatable;
import games.cubi.locatables.implementations.ImmutableBlockSpatialImpl;
import games.cubi.locatables.implementations.MutableBlockSpatialImpl;
import games.cubi.logs.Logger;
import games.cubi.raycastedantiesp.core.chunks.BlockInfoResolver;
import games.cubi.raycastedantiesp.core.config.ConfigManager;
import games.cubi.raycastedantiesp.core.config.raycast.TileEntityConfig;
import games.cubi.raycastedantiesp.core.tracked.NettyTileEntity;
import games.cubi.raycastedantiesp.core.tracked.TrackedTileEntity;
import games.cubi.raycastedantiesp.core.players.PlayerData;
import games.cubi.raycastedantiesp.core.players.PlayerRegistry;
import games.cubi.raycastedantiesp.core.view.BlockView;
import games.cubi.raycastedantiesp.core.view.BlockViewTransition;
import games.cubi.raycastedantiesp.packetevents.replaydata.PacketEventsTileEntityReplayData;
import games.cubi.raycastedantiesp.packetevents.viewcontrollers.chunkparser.BlockChunkParser;
import games.cubi.raycastedantiesp.packetevents.viewcontrollers.chunkparser.ChunkParser;
import games.cubi.raycastedantiesp.packetevents.viewcontrollers.chunkparser.NonMutatingBlockChunkParser;
import games.cubi.raycastedantiesp.packetevents.viewcontrollers.chunkparser.NonMutatingOcclusionChunkParser;
import games.cubi.raycastedantiesp.packetevents.viewcontrollers.chunkparser.OcclusionChunkParser;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.IntSupplier;
import java.util.function.IntUnaryOperator;

public abstract class PacketEventsBlockViewController implements PacketListener {
    private final BlockInfoResolver blockInfoResolver;
    protected static final int OVERWORLD = 0;
    protected static final int NETHER = 1;
    protected static final int END = 2;

    // One parser per dimension, because each parser holds the disguise it writes into chunks.
    private final ChunkParser[] mutatingChunkParsers = new ChunkParser[3];
    private final ChunkParser[] nonMutatingChunkParsers = new ChunkParser[3];
    private final IntSupplier currentTickSupplier;
    private final PacketEventsCommonViewController common;
    private TileEntityConfig tileEntityConfig = null;

    protected PacketEventsBlockViewController(BlockInfoResolver blockInfoResolver, boolean trackAllBlocks, IntSupplier currentTickSupplier) {
        this.blockInfoResolver = blockInfoResolver;
        this.currentTickSupplier = currentTickSupplier;
        common = PacketEventsCommonViewController.get(currentTickSupplier);
        for (int i = OVERWORLD; i <= END; i++) {
            final int dimension = i;
            IntUnaryOperator hiddenBlockId = blockY -> getHiddenBlockId(dimension, blockY);
            if (trackAllBlocks) {
                mutatingChunkParsers[i] = new BlockChunkParser(blockInfoResolver, hiddenBlockId);
                nonMutatingChunkParsers[i] = new NonMutatingBlockChunkParser(blockInfoResolver, hiddenBlockId);
            } else {
                mutatingChunkParsers[i] = new OcclusionChunkParser(blockInfoResolver, hiddenBlockId);
                nonMutatingChunkParsers[i] = new NonMutatingOcclusionChunkParser(blockInfoResolver, hiddenBlockId);
            }
        }
    }

    /**
     * @param dimension {@link #OVERWORLD}, {@link #NETHER} or {@link #END}
     */
    protected abstract int getHiddenBlockId(int dimension, int blockY);

    /** Unknown or custom dimensions use the overworld disguise. */
    static int dimensionOf(User viewer) {
        DimensionType type = viewer.getDimensionType();
        if (type == null || type.getName() == null) {
            return OVERWORLD;
        }
        return switch (type.getName().toString()) {
            case "minecraft:the_nether" -> NETHER;
            case "minecraft:the_end" -> END;
            default -> OVERWORLD;
        };
    }

    public void removeViewer(UUID viewerUUID) {
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        UUID viewerUUID = event.getUser().getUUID();
        if (viewerUUID == null) {
            return;
        }

        if (!(ConfigManager.get().getTileEntityConfig() == tileEntityConfig)) {
            tileEntityConfig = ConfigManager.get().getTileEntityConfig();
        }

        PlayerData playerData = PlayerRegistry.getInstance().getPlayerData(viewerUUID);
        if (playerData == null) {
            return;
        }

        UUID world = common.resolvePacketWorld(playerData, event.getUser());
        int currentTick = currentTickSupplier.getAsInt();
        boolean tileChecksEnabled = tileEntityConfig.enabled();
        BlockView blockView = playerData.blockView();
        blockView.applyTileEntityCheckMode(tileChecksEnabled, currentTick,
                tileEntity -> sendTileEntityVisibilityRepair(event.getUser(), tileEntity));

        handleBlockPackets(event, event.getUser(), playerData, world, tileChecksEnabled);

        // The entity controller is guaranteed to have run first, so it is safe to assume this var is accurate.
        if (blockView.hasPendingTransitions() && !playerData.nettyData().packetsAreWithinBundle) {
            User viewer = event.getUser();
            event.getTasksAfterSend().add(() -> processTileEntityTransitions(viewer, playerData));
        }
    }

    private void handleBlockPackets(PacketSendEvent event, User viewer, PlayerData playerData, UUID world, boolean tileChecksEnabled) {
        if (world == null) {
            return;
        }

        BlockView blockView = playerData.blockView();

        if (event.getPacketType() == PacketType.Play.Server.UNLOAD_CHUNK) {
            WrapperPlayServerUnloadChunk packet = new WrapperPlayServerUnloadChunk(event);
            removeChunk(packet, blockView, world);
        } else if (event.getPacketType() == PacketType.Play.Server.BLOCK_CHANGE) {
            WrapperPlayServerBlockChange packet = new WrapperPlayServerBlockChange(event);
            handleSingleBlockChange(event, viewer, playerData, world, packet, tileChecksEnabled);
        } else if (event.getPacketType() == PacketType.Play.Server.MULTI_BLOCK_CHANGE) {
            WrapperPlayServerMultiBlockChange packet = new WrapperPlayServerMultiBlockChange(event);
            handleMultiBlockChange(event, viewer, blockView, world, packet, playerData.ownLocation(), tileChecksEnabled);
        } else if (event.getPacketType() == PacketType.Play.Server.BLOCK_ENTITY_DATA) {
            WrapperPlayServerBlockEntityData packet = new WrapperPlayServerBlockEntityData(event);
            ImmutableBlockSpatialImpl position = new ImmutableBlockSpatialImpl(packet.getPosition().getX(), packet.getPosition().getY(), packet.getPosition().getZ());
            TrackedTileEntity<PacketEventsTileEntityReplayData> tileEntity = getTrackedTileEntity(blockView, world, position);
            if (tileEntity == null) {
                // This can be triggered by things such as virtual signs
                Logger.warning("Received standalone block entity data for an uncached tile entity. Location: " + world + " " + position.blockX() + "," + position.blockY() + "," + position.blockZ() + ". Data:" + packet.getBlockEntityType().getName() + packet.getNBT(), 7, PacketEventsBlockViewController.class);
                return;
            }
            ensureTileReplayData(tileEntity).setBlockEntityData(packet.getBlockEntityType(), packet.getNBT());
            boolean visible = tileEntity.visible();
            boolean clientVisible = tileEntity.clientVisible();
            if (!visible || !clientVisible) {
                event.setCancelled(true);
                if (!visible && clientVisible) {
                    sendHiddenBlock(viewer, position);
                    tileEntity.setClientVisible(false);
                }
            }
        } else if (tileChecksEnabled && event.getPacketType() == PacketType.Play.Server.BLOCK_ACTION) {
            cancelIfHidden(event, blockView, world, new WrapperPlayServerBlockAction(event).getBlockPosition());
        } else if (tileChecksEnabled && event.getPacketType() == PacketType.Play.Server.BLOCK_BREAK_ANIMATION) {
            cancelIfHidden(event, blockView, world, new WrapperPlayServerBlockBreakAnimation(event).getBlockPosition());
        } else if (tileChecksEnabled && event.getPacketType() == PacketType.Play.Server.EFFECT) {
            WrapperPlayServerEffect packet = new WrapperPlayServerEffect(event);
            if (!packet.isGlobalEvent()) {
                cancelIfHidden(event, blockView, world, packet.getPosition());
            }
        } else if (event.getPacketType() == PacketType.Play.Server.CHUNK_DATA) {
            WrapperPlayServerChunkData packet = new WrapperPlayServerChunkData(event);
            ChunkParser parser = (tileChecksEnabled ? mutatingChunkParsers : nonMutatingChunkParsers)[dimensionOf(viewer)];
            @Nullable Column result = parser.parse(blockView, world, packet.getColumn(), playerData.nettyData().getCurrentWorldMinHeight() >> 4);
            if (result != null) {
                packet.setColumn(result);
                event.markForReEncode(true);
            }

        } else if (event.getPacketType() == PacketType.Play.Server.MAP_CHUNK_BULK) {
            WrapperPlayServerChunkDataBulk packet = new WrapperPlayServerChunkDataBulk(event);
            throw new RuntimeException("I didn't think this packet existed. Please report this to the developer with details on how to reproduce it so it can be implemented");
        }
    }

    /** The client only has the disguise here, so anything positioned on it would reveal the hidden tile entity. */
    private static void cancelIfHidden(PacketSendEvent event, BlockView blockView, UUID world, Vector3i position) {
        TrackedTileEntity<?> state = blockView.getTrackedTileEntity(world, new ImmutableBlockSpatialImpl(position.getX(), position.getY(), position.getZ()));
        if (state != null && (!state.visible() || !state.clientVisible())) {
            event.setCancelled(true);
        }
    }

    /** Must be read before the tile entity is updated: true only if the client already received the disguise. */
    private static boolean isDisguised(BlockView blockView, UUID world, BlockSpatial position) {
        TrackedTileEntity<?> state = blockView.getTrackedTileEntity(world, position);
        return state != null && !state.clientVisible();
    }

    private void removeChunk(WrapperPlayServerUnloadChunk packet, BlockView blockView, UUID world) {
        blockView.removeChunk(world, packet.getChunkX(), packet.getChunkZ());
    }

    private void handleMultiBlockChange(PacketSendEvent event, User viewer, BlockView blockView, UUID world, WrapperPlayServerMultiBlockChange packet, Locatable playerLocation, boolean tileChecksEnabled) {
        MutableBlockSpatialImpl key = new MutableBlockSpatialImpl(0, 0, 0);
        List<WrapperPlayServerMultiBlockChange.EncodedBlock> outbound = new ArrayList<>(packet.getBlocks().length);
        for (WrapperPlayServerMultiBlockChange.EncodedBlock change : packet.getBlocks()) {
            boolean silent = false;
            char blockID = (char) change.getBlockId();
            boolean tileEntity = blockInfoResolver.isTileEntity(blockID);
            blockView.upsertBlock(world, change.getX(), change.getY(), change.getZ(), blockID);
            key.setBlockPosition(change.getX(), change.getY(), change.getZ());
            if (tileEntity) {
                boolean visibleIfNew = !tileChecksEnabled || visibleIfNew(key, playerLocation, world);
                boolean disguised = isDisguised(blockView, world, key);
                TrackedTileEntity<?> state = blockView.updateOrInsertTileEntity(world, key, blockID, visibleIfNew);
                if (!tileChecksEnabled) {
                    blockView.recordOutboundTileEntityVisibility(state, true);
                } else if (state != null) {
                    boolean visible = state.visible();
                    if (!visible) {
                        change.setBlockId(getHiddenBlockId(dimensionOf(viewer), key.blockY()));
                        event.markForReEncode(true);
                        silent = disguised;
                    }
                    state.setClientVisible(visible);
                }
            } else {
                blockView.removeTileEntity(world, key);
            }
            if (!silent) {
                outbound.add(change);
            }
        }
        if (outbound.isEmpty()) {
            event.setCancelled(true);
        } else if (outbound.size() != packet.getBlocks().length) {
            packet.setBlocks(outbound.toArray(new WrapperPlayServerMultiBlockChange.EncodedBlock[0]));
            event.markForReEncode(true);
        }
    }

    static class MutableVector3i extends Vector3i {
        int x,y,z;

        public int getX() {
            return x;
        }

        public int getY() {
            return y;
        }

        public int getZ() {
            return z;
        }

        public MutableVector3i set(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
            return this;
        }
    }

    private final ThreadLocal<MutableVector3i> vector = ThreadLocal.withInitial(MutableVector3i::new);
    private final ThreadLocal<WrapperPlayServerBlockChange> blockChangeWrapper = ThreadLocal.withInitial(() -> new WrapperPlayServerBlockChange(vector.get(), 0));

    private WrapperPlayServerBlockChange getBlockChangeWith(int x, int y, int z, int blockID) {
        MutableVector3i vec = vector.get().set(x,y,z);
        WrapperPlayServerBlockChange change = blockChangeWrapper.get();
        change.setBlockID(blockID);
        change.setBlockPosition(vec);
        return change;
    }

    private void processTileEntityTransitions(User viewer, PlayerData playerData) {
        BlockView blockView = playerData.blockView();
        int worldEpoch = playerData.acquireWorldEpoch();
        blockView.drainTransitions((type, tileEntity, modeToken, transitionWorldEpoch) ->
                processTileEntityTransition(viewer, blockView, worldEpoch, type, tileEntity, modeToken, transitionWorldEpoch));
    }

    private void processTileEntityTransition(User viewer, BlockView blockView, int worldEpoch,
            BlockViewTransition.Type type, TrackedTileEntity<?> tileEntity, long modeToken, int transitionWorldEpoch) {
        TrackedTileEntity<PacketEventsTileEntityReplayData> state = resolveCurrentTransitionState(tileEntity, transitionWorldEpoch, worldEpoch);
        if (state == null || state.blockID() == 0) {
            return;
        }
        if (!transitionMatchesCurrentVisibility(type, state.visible())) {
            return;
        }
        switch (type) {
            case HIDE -> {
                if (!blockView.isCurrentEnabledTileEntityMode(modeToken)) {
                    state.setVisible(true);
                    state.setLastChecked(TrackedTileEntity.NEVER_CHECKED);
                    return;
                }
                if (state.clientVisible()) {
                    viewer.writePacketSilently(getBlockChangeWith(tileEntity.blockX(), tileEntity.blockY(), tileEntity.blockZ(), getHiddenBlockId(dimensionOf(viewer), tileEntity.blockY())));
                    state.setClientVisible(false);
                }
            }
            case SHOW -> {
                sendTileEntity(viewer, state);
                state.setClientVisible(true);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void sendTileEntityVisibilityRepair(User viewer, TrackedTileEntity<?> tileEntity) {
        TrackedTileEntity<PacketEventsTileEntityReplayData> state = (TrackedTileEntity<PacketEventsTileEntityReplayData>) tileEntity;
        if (state.blockID() != 0) {
            sendTileEntity(viewer, state);
            state.setClientVisible(true);
        }
    }

    private void sendTileEntity(User viewer, TrackedTileEntity<PacketEventsTileEntityReplayData> tileEntity) {
        viewer.writePacketSilently(getBlockChangeWith(tileEntity.blockX(), tileEntity.blockY(), tileEntity.blockZ(), tileEntity.blockID()));

        PacketEventsTileEntityReplayData replayData = ensureTileReplayData(tileEntity);
        if (replayData.blockEntityType() != null && replayData.nbt() != null) {
            viewer.writePacketSilently(buildBlockEntityDataPacket(tileEntity, replayData));
        }
    }

    private void handleSingleBlockChange(PacketSendEvent event, User viewer, PlayerData playerData, UUID world, WrapperPlayServerBlockChange packet, boolean tileChecksEnabled) {
        char blockID = (char) packet.getBlockId();
        boolean tileEntity = blockInfoResolver.isTileEntity(blockID);
        Vector3i position = packet.getBlockPosition();
        ImmutableBlockSpatialImpl location = new ImmutableBlockSpatialImpl(position.getX(), position.getY(), position.getZ());

        playerData.blockView().upsertBlock(world, position.getX(), position.getY(), position.getZ(), blockID);
        if (tileEntity) {
            boolean visibleIfNew = !tileChecksEnabled || visibleIfNew(location, playerData.ownLocation(), world);
            boolean disguised = isDisguised(playerData.blockView(), world, location);
            TrackedTileEntity<?> state = playerData.blockView().updateOrInsertTileEntity(world, location, blockID, visibleIfNew);
            if (!tileChecksEnabled) {
                playerData.blockView().recordOutboundTileEntityVisibility(state, true);
            } else if (state != null) {
                boolean visible = state.visible();
                if (!visible) {
                    event.setCancelled(true);
                    if (!disguised) {
                        sendHiddenBlock(viewer, location);
                    }
                }
                state.setClientVisible(visible);
            }
        } else {
            playerData.blockView().removeTileEntity(world, location);
        }
    }

    private void sendHiddenBlock(User viewer, BlockSpatial location) {
        viewer.writePacketSilently(new WrapperPlayServerBlockChange(
                new Vector3i(location.blockX(), location.blockY(), location.blockZ()),
                getHiddenBlockId(dimensionOf(viewer), location.blockY())
        ));
    }

    private boolean visibleIfNew(BlockSpatial location, Locatable playerLocation, UUID packetWorld) {
        if (!tileEntityConfig.enabled()) {
            return false;
        }
        if (playerLocation == null || playerLocation.world() == null || !playerLocation.world().equals(packetWorld)) {
            return false;
        }
        return location.distanceSquared(playerLocation) <= tileEntityConfig.hideOnSpawnDistanceSquared;
    }

    private WrapperPlayServerBlockEntityData buildBlockEntityDataPacket(BlockSpatial location, PacketEventsTileEntityReplayData replayData) {
        return new WrapperPlayServerBlockEntityData(
                new Vector3i(location.blockX(), location.blockY(), location.blockZ()),
                replayData.blockEntityType(),
                replayData.nbt()
        );
    }

    static boolean transitionMatchesCurrentVisibility(BlockViewTransition.Type type, boolean visible) {
        return switch (type) {
            case SHOW -> visible;
            case HIDE -> !visible;
        };
    }

    @SuppressWarnings("unchecked")
    private static TrackedTileEntity<PacketEventsTileEntityReplayData> getTrackedTileEntity(BlockView blockView, UUID world, BlockSpatial position) {
        return (TrackedTileEntity<PacketEventsTileEntityReplayData>) blockView.getTrackedTileEntity(world, position);
    }

    @SuppressWarnings("unchecked")
    static @Nullable TrackedTileEntity<PacketEventsTileEntityReplayData> resolveCurrentTransitionState(BlockViewTransition transition, int currentWorldEpoch) {
        return resolveCurrentTransitionState(transition.tileEntity(), transition.worldEpoch(), currentWorldEpoch);
    }

    @SuppressWarnings("unchecked")
    static @Nullable TrackedTileEntity<PacketEventsTileEntityReplayData> resolveCurrentTransitionState(
            TrackedTileEntity<?> tileEntity, int transitionWorldEpoch, int currentWorldEpoch) {
        if (transitionWorldEpoch != currentWorldEpoch
                || !(tileEntity instanceof NettyTileEntity<?> nettyTileEntity)
                || nettyTileEntity.isRemoved()) {
            return null;
        }
        return (TrackedTileEntity<PacketEventsTileEntityReplayData>) tileEntity;
    }

    private PacketEventsTileEntityReplayData ensureTileReplayData(TrackedTileEntity<PacketEventsTileEntityReplayData> tileEntity) {
        PacketEventsTileEntityReplayData replayData = tileEntity.extraData();
        if (replayData == null) {
            replayData = new PacketEventsTileEntityReplayData();
            tileEntity.setExtraData(replayData);
        }
        return replayData;
    }
}
