package io.github.octomiku01.lodgen.client.map;

import com.mojang.blaze3d.platform.InputConstants;
import io.github.octomiku01.lodgen.MapFocusPayload;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import io.github.octomiku01.lodgen.client.FarEntities;
import io.github.octomiku01.lodgen.MapPlayersPayload;
import io.github.octomiku01.lodgen.MapProgressPayload;
import io.github.octomiku01.lodgen.StructureMarkers;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.core.BlockPos;
import net.minecraft.client.gui.components.PlayerFaceExtractor;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.resources.DefaultPlayerSkin;
import net.minecraft.world.entity.player.PlayerSkin;
import net.minecraft.world.phys.Vec3;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import org.lwjgl.sdl.SDLScancode;

/**
 * The 3D map: a see-through screen over the world, which {@link MapCamera} renders from high above. Drag to move,
 * wheel to zoom toward the cursor, middle button to turn.
 * <p>
 * Adapted from 3D Maps Voxy Addon by raben12paste (MIT, see THIRD_PARTY_NOTICES), from its Minecraft 1.21.11 version.
 */
public class MapScreen extends Screen {
    private static final long OPEN_ANIMATION_NANOS = 850_000_000L;
    /** The height the map is laid out at: dragging and zooming keep points of this plane under the mouse */
    private static final double MAP_VIEW_LEVEL = 320.0;
    private static final double MAX_KEYBOARD_CAMERA_SPEED = 640.0;
    private static final double MAX_DRAG_STEP_BLOCKS = 1536.0;
    private static final int SETTINGS_ROW_HEIGHT = 24;
    /** Structure markers closer together than this many pixels are left out but one */
    private static final int STRUCTURE_SPACING = 16;
    /** How often the open progress view asks the server again; it sends a new one every few seconds anyway */
    private static final int PROGRESS_ASK_TICKS = 40;
    private static final int MINOR_STRUCTURE_SPACING = 11;
    /** Pixels of room a structure marker keeps or needs beyond the spacing, see claimSpot */
    private static final int STRUCTURE_HYSTERESIS = 3;
    private static final int SPEED_BUTTON_SIZE = 18;
    private static final int HUD_MARGIN = 12;
    private static final int HUD_GAP = 6;
    private static final int HUD_BUTTON_HEIGHT = 24;
    private static final int KEY_HINT_HEIGHT = 22;
    private static final int BG = 0xFF080810;
    /** Where the map looks is sent this often, and again right away once it moved this many chunks */
    private static final int FOCUS_INTERVAL_TICKS = 20;
    private static final int FOCUS_MOVE_CHUNKS = 2;
    private static final int CUT_SLIDER_WIDTH = 156;
    private static final int CUT_SLIDER_HEIGHT = 36;
    /** Frames in the Nether to wait for the hook into Voxy's near plane before giving up on the Nether */
    private static final int NEAR_HOOK_FRAMES = 40;
    /** Where the Nether is cut open, kept between openings of the map */
    private static int netherCut = 120;
    /** Voxy could not be cut open: the Nether stays closed, its roof would hide everything */
    private static boolean netherBroken;
    /** The map stays open behind a screen it opened (Xaero's waypoint screen), which comes back to it */
    private static MapScreen keptOpen;
    private static Screen keptChild;

    private final KeyMapping openKey;
    /** init runs again on every resize */
    private boolean opened;
    /** True once the map actually activated camera/shaders/Voxy (false in unsupported dimensions) */
    private boolean mapActive;
    private double viewCenterX;
    private double viewCenterY;
    private double viewCenterZ;
    private double blocksPerPixel = 4.0;
    private double viewYaw = Math.toRadians(45.0);
    private double viewPitch = 0.68;

    private boolean dragging;
    private boolean middleDragging;
    private double dragStartMouseX;
    private double dragStartYaw;
    private double dragLastMouseX;
    private double dragLastMouseY;
    private double lastMouseX = Double.NaN;
    private double lastMouseY = Double.NaN;
    private double moveVelocityX;
    private double moveVelocityZ;
    private long lastFrameNanos;
    private long openedAtNanos;
    private boolean settingsOpen;
    private int settingsButtonX = -1;
    private int settingsButtonY = -1;
    private int settingsButtonW;
    private int settingsButtonH;
    private int settingsPanelX = -1;
    private int settingsPanelY = -1;
    private int settingsPanelW;
    private int settingsPanelH;
    private int speedMinusX = -1;
    private int speedMinusY = -1;
    private int speedPlusX = -1;
    private int speedPlusY = -1;
    private int pauseRowY = -1;
    private int speedRowY = -1;
    private int timeRowY = -1;
    private int lodsRowY = -1;
    private int structuresRowY = -1;
    private int waypointsRowY = -1;
    /** Frames until the clean screenshot is taken, see takeCleanScreenshot; 0 when none is asked for */
    private int cleanShotFrames;
    /** Ticks until the progress view is asked for again */
    private int progressAskTicks;
    /** Where the progress view was drawn, for clicks on it; width 0 when it is not shown */
    private int progressX;
    private int progressY;
    private int progressSize;
    private Component shotMessage;
    private long shotMessageAt;
    /** The structure markers drawn in the last frame */
    private Set<MapStructures.Shown> shownStructures = Set.of();
    private int focusTicks;
    private int cutSliderX = -1;
    private int cutSliderY = -1;
    private boolean cutDragging;
    private int netherFrames;
    private int sentFocusX = Integer.MIN_VALUE;
    private int sentFocusZ;
    private int sentFocusRadius;
    /** Set while handing over to a screen that comes back to the map: leaving for it does not close the map */
    private boolean handingOver;
    /** Open after a right click on the map, see {@link MapContextMenu} */
    private MapContextMenu contextMenu;

    public MapScreen(KeyMapping openKey) {
        super(Component.translatable("lodgen.map.title"));
        this.openKey = openKey;
    }

    @Override
    protected void init() {
        super.init();
        lastFrameNanos = 0L;
        handingOver = false;
        keptOpen = null;
        keptChild = null;
        if (!opened) {
            openedAtNanos = System.nanoTime();
            viewCenterY = MAP_VIEW_LEVEL;
            if (minecraft.player != null) {
                viewCenterX = minecraft.player.getX();
                viewCenterZ = minecraft.player.getZ();
            }
        }
        syncWorldCamera();
        if (!opened) {
            opened = true;
            if (!isUnsupportedDimension()) {
                mapActive = true;
                ShaderMap.open(minecraft);
                if (MapSettings.get().onlyLods()) {
                    VoxyRange.ingestLoadedChunks(minecraft);
                }
            }
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
        lastMouseX = mouseX;
        lastMouseY = mouseY;
        if (isUnsupportedDimension()) {
            MapCamera.deactivate();
            drawUnsupportedDimension(g);
            drawOpeningAnimation(g);
            super.extractRenderState(g, mouseX, mouseY, delta);
            return;
        }
        if (cleanShotFrames > 0) {
            // One frame without anything of the screen first, then the picture of it
            syncWorldCamera();
            if (--cleanShotFrames == 0) {
                Screenshot.grab(minecraft.gameDirectory, minecraft.gameRenderer.mainRenderTarget(), message -> minecraft.execute(() -> {
                    minecraft.showDebugChat(message);
                    shotMessage = message;
                    shotMessageAt = System.currentTimeMillis();
                }));
            }
            return;
        }
        updateSmoothControls();
        syncWorldCamera();
        checkNetherCut();
        drawStructures(g, mouseX, mouseY);
        drawWaypoints(g, mouseX, mouseY);
        drawPlayers(g, delta);
        drawWorldViewerOverlay(g, mouseX, mouseY);
        drawProgressView(g);
        if (contextMenu != null) {
            contextMenu.draw(minecraft, g, mouseX, mouseY);
        }
        drawShotMessage(g);
        drawOpeningAnimation(g);
        super.extractRenderState(g, mouseX, mouseY, delta);
    }

    /**
     * F2 while the map is open: called instead of the game's screenshot, which would take the map's panels too. The
     * next frame shows the map alone, and the one after takes its picture.
     *
     * @return whether the map takes it
     */
    public static boolean takeCleanScreenshot(Minecraft minecraft) {
        if (minecraft.gui.screen() instanceof MapScreen map && MapCamera.isActive() && map.cleanShotFrames == 0) {
            map.cleanShotFrames = 2;
            map.contextMenu = null;
            return true;
        }
        return false;
    }

    /** For a few seconds after a screenshot, where it went; the chat is hidden on the map */
    private void drawShotMessage(GuiGraphicsExtractor g) {
        if (shotMessage == null || System.currentTimeMillis() - shotMessageAt > 4_000) {
            return;
        }
        int w = minecraft.font.width(shotMessage);
        int y = HUD_MARGIN + 40;
        g.fill(width / 2 - w / 2 - 6, y - 4, width / 2 + w / 2 + 6, y + 12, 0xCC030914);
        g.centeredText(minecraft.font, shotMessage, width / 2, y, 0xFFE9F2FF);
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
        // See-through: the world behind is the map
    }

    @Override
    public void tick() {
        if (MapSettings.get().progressView() && --progressAskTicks <= 0 && ClientPlayNetworking.canSend(MapProgressPayload.Request.TYPE)) {
            ClientPlayNetworking.send(new MapProgressPayload.Request());
            progressAskTicks = PROGRESS_ASK_TICKS;
        }
        syncWorldCamera();
        sendFocus();
    }

    /** Tells the server where the map looks, so the LODs there are made first */
    private void sendFocus() {
        if (isUnsupportedDimension() || !MapCamera.isActive() || !ClientPlayNetworking.canSend(MapFocusPayload.TYPE)) {
            return;
        }
        int chunkX = Mth.floor(viewCenterX) >> 4;
        int chunkZ = Mth.floor(viewCenterZ) >> 4;
        // About half of what the screen shows across
        double halfWidth = MapCamera.range() * Math.tan(Math.toRadians(MapCamera.fov()) / 2) * width / Math.max(1, height);
        int radius = Math.max(4, (int) Math.ceil(halfWidth / 16));
        boolean moved = sentFocusX == Integer.MIN_VALUE || Math.max(Math.abs(chunkX - sentFocusX), Math.abs(chunkZ - sentFocusZ)) >= FOCUS_MOVE_CHUNKS
                || radius != sentFocusRadius;
        if (!moved && ++focusTicks < FOCUS_INTERVAL_TICKS) {
            return;
        }
        focusTicks = 0;
        sentFocusX = chunkX;
        sentFocusZ = chunkZ;
        sentFocusRadius = radius;
        ClientPlayNetworking.send(new MapFocusPayload(chunkX, chunkZ, radius));
    }

    private double openingProgress() {
        if (openedAtNanos == 0L) {
            return 1.0;
        }
        double raw = Mth.clamp((System.nanoTime() - openedAtNanos) / (double) OPEN_ANIMATION_NANOS, 0.0, 1.0);
        return 1.0 - Math.pow(1.0 - raw, 3.0);
    }

    private void updateSmoothControls() {
        long now = System.nanoTime();
        double dt = lastFrameNanos == 0L ? 1.0 / 60.0 : Math.min(0.08, (now - lastFrameNanos) / 1_000_000_000.0);
        lastFrameNanos = now;

        // Behind Xaero's waypoint screen, typed letters are not for the camera
        boolean focused = minecraft.gui.screen() == this;
        double forwardInput = keyDown(focused, SDLScancode.SDL_SCANCODE_W) || keyDown(focused, SDLScancode.SDL_SCANCODE_UP) ? 1.0 : 0.0;
        forwardInput -= keyDown(focused, SDLScancode.SDL_SCANCODE_S) || keyDown(focused, SDLScancode.SDL_SCANCODE_DOWN) ? 1.0 : 0.0;
        double strafeInput = keyDown(focused, SDLScancode.SDL_SCANCODE_A) || keyDown(focused, SDLScancode.SDL_SCANCODE_LEFT) ? 1.0 : 0.0;
        strafeInput -= keyDown(focused, SDLScancode.SDL_SCANCODE_D) || keyDown(focused, SDLScancode.SDL_SCANCODE_RIGHT) ? 1.0 : 0.0;
        double horizontalInput = Math.hypot(forwardInput, strafeInput);
        if (horizontalInput > 1.0) {
            forwardInput /= horizontalInput;
            strafeInput /= horizontalInput;
        }

        double speedBoost = keyDown(focused, SDLScancode.SDL_SCANCODE_LSHIFT) || keyDown(focused, SDLScancode.SDL_SCANCODE_RSHIFT) ? 2.5 : 1.0;
        double moveSpeed = Math.max(12.0, blocksPerPixel * 76.0) * speedBoost * MapSettings.get().cameraSpeed;
        moveSpeed = Math.min(moveSpeed, MAX_KEYBOARD_CAMERA_SPEED * speedBoost);
        double forwardX = -Math.sin(viewYaw);
        double forwardZ = Math.cos(viewYaw);
        double rightX = Math.cos(viewYaw);
        double rightZ = Math.sin(viewYaw);
        double targetVX = dragging ? 0.0 : (forwardX * forwardInput + rightX * strafeInput) * moveSpeed;
        double targetVZ = dragging ? 0.0 : (forwardZ * forwardInput + rightZ * strafeInput) * moveSpeed;

        double response = 1.0 - Math.exp(-dt * 10.0);
        moveVelocityX = Mth.lerp(response, moveVelocityX, targetVX);
        moveVelocityZ = Mth.lerp(response, moveVelocityZ, targetVZ);
        if (!dragging) {
            viewCenterX += moveVelocityX * dt;
            viewCenterZ += moveVelocityZ * dt;
        }
    }

    private static boolean keyDown(boolean focused, int key) {
        return focused && InputConstants.isKeyDown(key);
    }

    /** The point of the map plane under the mouse */
    private GroundPoint mapPointAt(double mouseX, double mouseY) {
        double[] ray = rayAt(mouseX, mouseY);
        if (ray == null || Math.abs(ray[1]) < 1.0E-6) {
            return null;
        }
        double t = (viewCenterY - MapCamera.y()) / ray[1];
        if (t <= 0.0 || !Double.isFinite(t)) {
            return null;
        }
        return new GroundPoint(MapCamera.x() + ray[0] * t, MapCamera.z() + ray[2] * t);
    }

    /** The direction from the camera through the mouse, not normalized */
    private double[] rayAt(double mouseX, double mouseY) {
        if (width <= 0 || height <= 0 || !MapCamera.isActive()) {
            return null;
        }
        double pitch = Math.toRadians(MapCamera.pitch());
        double forwardX = -Math.sin(viewYaw) * Math.cos(pitch);
        double forwardY = -Math.sin(pitch);
        double forwardZ = Math.cos(viewYaw) * Math.cos(pitch);
        double rightX = Math.cos(viewYaw);
        double rightZ = Math.sin(viewYaw);
        double upX = -Math.sin(viewYaw) * Math.sin(pitch);
        double upY = Math.cos(pitch);
        double upZ = Math.cos(viewYaw) * Math.sin(pitch);

        double tanY = Math.tan(Math.toRadians(MapCamera.fov()) * 0.5);
        double tanX = tanY * width / (double) height;
        double ndcX = 1.0 - mouseX / width * 2.0;
        double ndcY = 1.0 - mouseY / height * 2.0;
        double rayX = forwardX + rightX * ndcX * tanX + upX * ndcY * tanY;
        double rayY = forwardY + upY * ndcY * tanY;
        double rayZ = forwardZ + rightZ * ndcX * tanX + upZ * ndcY * tanY;
        return new double[] {rayX, rayY, rayZ};
    }

    /**
     * The spot where the mouse points at the ground, with its height and biome. Where neither the loaded chunks nor the LODs
     * have ground under the mouse, the spot at the sea level, its height left open; null above the horizon.
     */
    private MapContextMenu.Spot spotAt(double mouseX, double mouseY) {
        double[] ray = rayAt(mouseX, mouseY);
        if (ray == null || minecraft.level == null) {
            return null;
        }
        int topY = isNether() ? netherCut : minecraft.level.getMaxY();
        TerrainPick.Hit hit = TerrainPick.pick(minecraft.level, MapCamera.x(), MapCamera.y(), MapCamera.z(), ray[0], ray[1], ray[2], topY);
        if (hit != null) {
            BlockPos ground = hit.pos();
            return new MapContextMenu.Spot(ground.getX(), ground.getY(), ground.getZ(), hit.biome());
        }
        if (ray[1] >= 0) {
            return null;
        }
        double t = (minecraft.level.getSeaLevel() - MapCamera.y()) / ray[1];
        return new MapContextMenu.Spot(Mth.floor(MapCamera.x() + ray[0] * t), null, Mth.floor(MapCamera.z() + ray[2] * t), null);
    }

    /** Opens the menu for the spot under the mouse, see {@link MapContextMenu} */
    private void openContextMenu(double mouseX, double mouseY) {
        Waypoints.Waypoint waypoint = waypointAt(mouseX, mouseY);
        if (waypoint != null) {
            contextMenu = MapContextMenu.forWaypoint(minecraft, waypoint, () -> askName(Component.translatable("lodgen.map.waypoint.rename"),
                    waypoint.name(), name -> Waypoints.rename(minecraft, waypoint, name)), () -> Waypoints.remove(minecraft, waypoint));
            contextMenu.place(minecraft, this, mouseX, mouseY);
            return;
        }
        MapContextMenu.Spot spot = spotAt(mouseX, mouseY);
        if (spot == null) {
            contextMenu = null;
            return;
        }
        contextMenu = new MapContextMenu(minecraft, spot, () -> addOwnWaypoint(spot), XaeroWaypoints.available() ? () -> addWaypoint(spot) : null);
        contextMenu.place(minecraft, this, mouseX, mouseY);
    }

    /** Asks for a name, its biome's to begin with, and adds one of this mod's waypoints at the spot */
    private void addOwnWaypoint(MapContextMenu.Spot spot) {
        String initial = spot.biome() != null ? MapContextMenu.biomeName(spot.biome()).getString()
                : Component.translatable("lodgen.map.waypoint.default").getString();
        int y = spot.y() != null ? spot.y() : minecraft.level == null ? 64 : minecraft.level.getSeaLevel();
        askName(Component.translatable("lodgen.map.waypoint.new"), initial, name -> Waypoints.add(minecraft, name, spot.x(), y, spot.z()));
    }

    /** Opens a screen asking for a name over the map; the map comes back once it closes */
    private void askName(Component title, String initial, java.util.function.Consumer<String> onDone) {
        dragging = false;
        middleDragging = false;
        handingOver = true;
        Screen child = new WaypointNameScreen(this, title, initial, onDone);
        keptOpen = this;
        keptChild = child;
        minecraft.gui.setScreen(child);
    }

    /** Opens Xaero's screen to add a waypoint at the spot; the map comes back once it closes */
    private void addWaypoint(MapContextMenu.Spot spot) {
        Screen screen = XaeroWaypoints.addScreen(minecraft, this, spot.x(), spot.y(), spot.z());
        if (screen != null) {
            dragging = false;
            middleDragging = false;
            handingOver = true;
            keptOpen = this;
            keptChild = screen;
            minecraft.gui.setScreen(screen);
        }
    }

    /** The screen the map handed over to went somewhere else than back to the map: the map is closed then */
    public static void tickKeptOpen(Minecraft minecraft) {
        MapScreen map = keptOpen;
        if (map != null) {
            Screen current = minecraft.gui.screen();
            if (minecraft.level == null || (current != map && current != keptChild)) {
                keptOpen = null;
                keptChild = null;
                map.handingOver = false;
                map.closeMap();
            }
        }
    }

    /** Forces map cleanup on disconnect or client shutdown so Iris shaders and camera state are never left stuck */
    public static void forceClose(Minecraft minecraft) {
        MapScreen map = keptOpen;
        if (map == null && minecraft.gui.screen() instanceof MapScreen active) {
            map = active;
        }
        keptOpen = null;
        keptChild = null;
        if (map != null) {
            map.handingOver = false;
            map.closeMap();
        }
    }

    /** Where a point of the world is on the screen, or null when it is behind the camera */
    private double[] screenPointOf(Vec3 point) {
        double pitch = Math.toRadians(MapCamera.pitch());
        double dx = point.x - MapCamera.x();
        double dy = point.y - MapCamera.y();
        double dz = point.z - MapCamera.z();
        double depth = -Math.sin(viewYaw) * Math.cos(pitch) * dx - Math.sin(pitch) * dy + Math.cos(viewYaw) * Math.cos(pitch) * dz;
        if (depth < 1.0) {
            return null;
        }
        double tanY = Math.tan(Math.toRadians(MapCamera.fov()) * 0.5);
        double tanX = tanY * width / (double) height;
        // As in mapPointAt: x counts to the left, y upward
        double ndcX = (Math.cos(viewYaw) * dx + Math.sin(viewYaw) * dz) / (depth * tanX);
        double ndcY = (-Math.sin(viewYaw) * Math.sin(pitch) * dx + Math.cos(pitch) * dy + Math.cos(viewYaw) * Math.sin(pitch) * dz) / (depth * tanY);
        return new double[] {(1.0 - ndcX) * width / 2.0, (1.0 - ndcY) * height / 2.0};
    }

    /**
     * The structures the server told about, each with an item that stands for it, and its name and place when the
     * mouse is on it. Where they crowd (zoomed far out) only one of those close together is drawn, the same one each
     * frame, so they do not flicker; the big ones before the common small ones.
     */
    private void drawStructures(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        if (minecraft.level == null || !MapSettings.get().structuresShown(minecraft)) {
            return;
        }
        List<MapStructures.Shown> markers = new ArrayList<>(MapStructures.current(minecraft));
        if (markers.isEmpty()) {
            return;
        }
        markers.sort(Comparator.comparing(MapStructures.Shown::minor).thenComparingInt(shown -> shown.marker().x())
                .thenComparingInt(shown -> shown.marker().z()));
        Long2ObjectOpenHashMap<List<int[]>> drawn = new Long2ObjectOpenHashMap<>();
        Set<MapStructures.Shown> shownNow = new HashSet<>();
        MapStructures.Shown hovered = null;
        int hoveredX = 0;
        int hoveredY = 0;
        double hoveredDistance = STRUCTURE_SPACING * STRUCTURE_SPACING / 4.0;
        for (MapStructures.Shown shown : markers) {
            StructureMarkers.Marker marker = shown.marker();
            if (isNether() && marker.y() > netherCut) {
                // Above the cut, which is not shown
                continue;
            }
            double[] screen = screenPointOf(new Vec3(marker.x() + 0.5, marker.y(), marker.z() + 0.5));
            if (screen == null || screen[0] < -10 || screen[0] > width + 10 || screen[1] < -10 || screen[1] > height + 10) {
                continue;
            }
            int x = (int) Math.round(screen[0]);
            int y = (int) Math.round(screen[1]);
            if (!claimSpot(drawn, x, y, shown.minor() ? MINOR_STRUCTURE_SPACING : STRUCTURE_SPACING, shownStructures.contains(shown))) {
                continue;
            }
            shownNow.add(shown);
            if (shown.minor()) {
                drawSmallItem(g, shown, x, y);
            } else {
                g.fill(x - 9, y - 9, x + 9, y + 9, 0x99030914);
                g.item(shown.icon(), x - 8, y - 8);
            }
            double distance = (mouseX - x) * (double) (mouseX - x) + (mouseY - y) * (double) (mouseY - y);
            if (distance < hoveredDistance) {
                hovered = shown;
                hoveredX = x;
                hoveredY = y;
                hoveredDistance = distance;
            }
        }
        shownStructures = shownNow;
        // Items are drawn above everything else of their stratum: the hovered marker gets its own stratum before HUD/players
        g.nextStratum();
        if (hovered != null && contextMenu == null && !isOverHud(mouseX, mouseY)) {
            StructureMarkers.Marker marker = hovered.marker();
            // Drawn again above the others, at its own size, with a thin frame around its backdrop
            int half = hovered.minor() ? 6 : 9;
            if (hovered.minor()) {
                drawSmallItem(g, hovered, hoveredX, hoveredY);
            } else {
                g.fill(hoveredX - half, hoveredY - half, hoveredX + half, hoveredY + half, 0x99030914);
                g.item(hovered.icon(), hoveredX - 8, hoveredY - 8);
            }
            int left = hoveredX - half - 1;
            int top = hoveredY - half - 1;
            int right = hoveredX + half + 1;
            int bottom = hoveredY + half + 1;
            g.fill(left, top, right, top + 1, 0xFF7DEBFF);
            g.fill(left, bottom - 1, right, bottom, 0xFF7DEBFF);
            g.fill(left, top + 1, left + 1, bottom - 1, 0xFF7DEBFF);
            g.fill(right - 1, top + 1, right, bottom - 1, 0xFF7DEBFF);
            g.setComponentTooltipForNextFrame(minecraft.font, List.of(hovered.name(),
                    Component.literal(marker.x() + " / " + marker.y() + " / " + marker.z()).withStyle(ChatFormatting.GRAY)), mouseX, mouseY);
            g.nextStratum();
        }
    }

    private boolean isOverHud(double mouseX, double mouseY) {
        return isInsideSettingsButton(mouseX, mouseY)
                || isInsideSettingsPanel(mouseX, mouseY)
                || isInsideCutSlider(mouseX, mouseY)
                || (progressSize > 0 && mouseX >= progressX - 4 && mouseX <= progressX + progressSize + 4
                    && mouseY >= progressY - 4 && mouseY <= progressY + progressSize + 16);
    }

    /** A common structure's icon at a little more than half size, on a backdrop to match */
    private static void drawSmallItem(GuiGraphicsExtractor g, MapStructures.Shown shown, int x, int y) {
        g.fill(x - 6, y - 6, x + 6, y + 6, 0x99030914);
        g.pose().pushMatrix();
        g.pose().translate(x, y);
        g.pose().scale(0.625f, 0.625f);
        g.item(shown.icon(), -8, -8);
        g.pose().popMatrix();
    }

    /**
     * Whether no marker was drawn yet this close to this spot; if so, it is taken now. Only the real distance counts,
     * so the outcome does not change as markers move across the cells while the map is dragged. A marker shown in
     * the last frame needs a little less room than one that was not, so two at the edge of the spacing do not take
     * turns every frame as the perspective shifts them by a pixel.
     */
    private static boolean claimSpot(Long2ObjectOpenHashMap<List<int[]>> drawn, int x, int y, int spacing, boolean shownBefore) {
        int slack = shownBefore ? -STRUCTURE_HYSTERESIS : STRUCTURE_HYSTERESIS;
        int cellX = Math.floorDiv(x, STRUCTURE_SPACING);
        int cellY = Math.floorDiv(y, STRUCTURE_SPACING);
        for (int cx = cellX - 1; cx <= cellX + 1; cx++) {
            for (int cy = cellY - 1; cy <= cellY + 1; cy++) {
                List<int[]> others = drawn.get(((long) cx << 32) ^ (cy & 0xFFFFFFFFL));
                if (others == null) {
                    continue;
                }
                for (int[] other : others) {
                    int needed = Math.max(spacing, other[2]) + slack;
                    if (Math.abs(other[0] - x) < needed && Math.abs(other[1] - y) < needed) {
                        return false;
                    }
                }
            }
        }
        drawn.computeIfAbsent(((long) cellX << 32) ^ (cellY & 0xFFFFFFFFL), cell -> new ArrayList<>(2)).add(new int[] {x, y, spacing});
        return true;
    }

    /**
     * How far the LODs are around the player, as the server keeps it, seen from above with north up: real chunks,
     * with details, terrain only, horizon. The player in gold, where the map looks in cyan with an arrow for its
     * direction; a click on it moves the map there.
     */
    private void drawProgressView(GuiGraphicsExtractor g) {
        progressSize = 0;
        if (!MapSettings.get().progressView()) {
            return;
        }
        int size = Math.max(64, Math.min(180, height / 3));
        int legendH = 12;
        int x = HUD_MARGIN;
        int y = height - HUD_MARGIN - KEY_HINT_HEIGHT - HUD_GAP * 2 - size - legendH;
        drawGlassPanel(g, x - 4, y - 4, size + 8, size + legendH + 8, 0xCC030914, 0xFF3BA4FF);
        MapProgressPayload view = MapProgress.current(minecraft);
        if (view == null) {
            g.centeredText(minecraft.font, Component.translatable(ClientPlayNetworking.canSend(MapProgressPayload.Request.TYPE)
                    ? "lodgen.map.progress.waiting" : "lodgen.map.progress.unsupported"), x + size / 2, y + size / 2 - 4, 0xFFBFD8FF);
            return;
        }
        progressX = x;
        progressY = y;
        progressSize = size;
        int crop = MapProgress.cropSize();
        g.blit(RenderPipelines.GUI_TEXTURED, MapProgress.TEXTURE, x, y, MapProgress.cropU(), MapProgress.cropV(), size, size, crop, crop,
                view.size(), view.size());
        double blocks = crop * view.cellSize() * 16.0;
        double originX = (view.minX() + MapProgress.cropU() * view.cellSize()) * 16.0;
        double originZ = (view.minZ() + MapProgress.cropV() * view.cellSize()) * 16.0;
        if (minecraft.player != null) {
            int px = x + (int) ((minecraft.player.getX() - originX) / blocks * size);
            int pz = y + (int) ((minecraft.player.getZ() - originZ) / blocks * size);
            if (px >= x && px < x + size && pz >= y && pz < y + size) {
                g.fill(px - 2, pz - 2, px + 2, pz + 2, 0xFFFFC23B);
            }
        }
        int cx = x + (int) ((viewCenterX - originX) / blocks * size);
        int cz = y + (int) ((viewCenterZ - originZ) / blocks * size);
        if (cx >= x && cx < x + size && cz >= y && cz < y + size) {
            // Where the map looks, and which way: its forward direction on the ground
            for (int i = 2; i <= 8; i++) {
                int ax = cx + (int) Math.round(-Math.sin(viewYaw) * i);
                int az = cz + (int) Math.round(Math.cos(viewYaw) * i);
                g.fill(ax, az, ax + 1, az + 1, 0xFF7DEBFF);
            }
            g.fill(cx - 1, cz - 1, cx + 2, cz + 2, 0xFF7DEBFF);
        }
        String[] legend = {"explored", "details", "terrain", "horizon"};
        int[] colors = {MapProgress.COLORS[4], MapProgress.COLORS[3], MapProgress.COLORS[2], MapProgress.COLORS[1]};
        int lx = x;
        int ly = y + size + 3;
        g.pose().pushMatrix();
        g.pose().translate(lx, ly);
        g.pose().scale(0.75f, 0.75f);
        int offset = 0;
        for (int i = 0; i < legend.length; i++) {
            Component label = Component.translatable("lodgen.map.progress." + legend[i]);
            g.fill(offset, 1, offset + 7, 8, colors[i]);
            g.text(minecraft.font, label, offset + 9, 0, 0xFFDFF8FF);
            offset += 9 + minecraft.font.width(label) + 6;
        }
        g.pose().popMatrix();
    }

    /** A click on the progress view moves the map there; @return whether it was on it */
    private boolean clickProgressView(double mouseX, double mouseY) {
        MapProgressPayload view = MapProgress.current(minecraft);
        if (progressSize == 0 || view == null || mouseX < progressX || mouseX >= progressX + progressSize || mouseY < progressY
                || mouseY >= progressY + progressSize) {
            return false;
        }
        double blocks = MapProgress.cropSize() * view.cellSize() * 16.0;
        viewCenterX = (view.minX() + MapProgress.cropU() * view.cellSize()) * 16.0 + (mouseX - progressX) / progressSize * blocks;
        viewCenterZ = (view.minZ() + MapProgress.cropV() * view.cellSize()) * 16.0 + (mouseY - progressY) / progressSize * blocks;
        syncWorldCamera();
        return true;
    }

    /** Where each waypoint was drawn in the last frame, for finding the one under the mouse */
    private record DrawnWaypoint(Waypoints.Waypoint waypoint, int x, int y) {
    }

    private List<DrawnWaypoint> drawnWaypoints = List.of();

    /** The player's own waypoints: a diamond in its colour on the spot, its name above; place and distance under the mouse */
    private void drawWaypoints(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        List<DrawnWaypoint> drawn = new ArrayList<>();
        for (Waypoints.Waypoint waypoint : Waypoints.current(minecraft)) {
            if (isNether() && waypoint.y() > netherCut) {
                continue;
            }
            double[] screen = screenPointOf(new Vec3(waypoint.x() + 0.5, waypoint.y(), waypoint.z() + 0.5));
            if (screen == null || screen[0] < -40 || screen[0] > width + 40 || screen[1] < -20 || screen[1] > height + 20) {
                continue;
            }
            int x = (int) Math.round(screen[0]);
            int y = (int) Math.round(screen[1]);
            WaypointHud.drawDiamond(g, x, y, 5, waypoint.color());
            Component name = Component.literal(waypoint.name());
            int nameWidth = minecraft.font.width(name);
            g.fill(x - nameWidth / 2 - 2, y - 18, x + nameWidth / 2 + 2, y - 8, 0x99030914);
            g.centeredText(minecraft.font, name, x, y - 17, waypoint.color());
            drawn.add(new DrawnWaypoint(waypoint, x, y));
        }
        drawnWaypoints = drawn;
        Waypoints.Waypoint hovered = contextMenu == null ? waypointAt(mouseX, mouseY) : null;
        if (hovered != null && minecraft.player != null) {
            int distance = (int) Math.round(Math.sqrt(minecraft.player.distanceToSqr(hovered.x() + 0.5, hovered.y(), hovered.z() + 0.5)));
            g.setComponentTooltipForNextFrame(minecraft.font, List.of(Component.literal(hovered.name()).withColor(hovered.color()),
                    Component.literal(hovered.x() + " / " + hovered.y() + " / " + hovered.z() + "  (" + distance + " m)").withStyle(ChatFormatting.GRAY)),
                    mouseX, mouseY);
        }
    }

    /** The waypoint drawn nearest to the mouse, if one is close enough to be meant */
    private Waypoints.Waypoint waypointAt(double mouseX, double mouseY) {
        DrawnWaypoint best = null;
        double bestDistance = 8 * 8;
        for (DrawnWaypoint drawn : drawnWaypoints) {
            double dx = drawn.x - mouseX;
            double dy = drawn.y - mouseY;
            if (dx * dx + dy * dy < bestDistance) {
                best = drawn;
                bestDistance = dx * dx + dy * dy;
            }
        }
        return best == null ? null : best.waypoint;
    }

    /**
     * Every player, with their face, name and where they look; this player in gold, on top. Those the client has (near, or far on the
     * LODs) move smoothly; the server tells where the others are once a second.
     */
    private void drawPlayers(GuiGraphicsExtractor g, float partialTick) {
        if (minecraft.level == null) {
            return;
        }
        Set<UUID> shown = new HashSet<>();
        List<AbstractClientPlayer> players = new ArrayList<>();
        for (AbstractClientPlayer player : minecraft.level.players()) {
            if (player != minecraft.player && !player.isSpectator()) {
                players.add(player);
            }
        }
        players.addAll(FarEntities.players());
        for (AbstractClientPlayer player : players) {
            shown.add(player.getUUID());
            drawMarker(g, player.getPosition(partialTick), player.getYHeadRot(), player.getSkin(), player.getName(), false);
        }
        for (MapPlayersPayload.Entry entry : MapPlayers.current(minecraft)) {
            if (shown.contains(entry.uuid()) || minecraft.player != null && entry.uuid().equals(minecraft.player.getUUID())) {
                continue;
            }
            PlayerInfo info = minecraft.getConnection() == null ? null : minecraft.getConnection().getPlayerInfo(entry.uuid());
            PlayerSkin skin = info != null ? info.getSkin() : DefaultPlayerSkin.get(entry.uuid());
            drawMarker(g, new Vec3(entry.x(), entry.y(), entry.z()), entry.yaw(), skin, Component.literal(entry.name()), false);
        }
        if (minecraft.player != null) {
            drawMarker(g, minecraft.player.getPosition(partialTick), minecraft.player.getViewYRot(partialTick), minecraft.player.getSkin(),
                    minecraft.player.getName(), true);
        }
    }

    /** @param yaw where the player looks, in degrees as Minecraft counts them; NaN if not known */
    private void drawMarker(GuiGraphicsExtractor g, Vec3 position, float yaw, PlayerSkin skin, Component name, boolean self) {
        double[] screen = screenPointOf(position);
        if (screen == null || screen[0] < -16 || screen[0] > width + 16 || screen[1] < -16 || screen[1] > height + 16) {
            return;
        }
        int x = (int) Math.round(screen[0]);
        int y = (int) Math.round(screen[1]);
        int size = self ? 12 : 10;
        int color = self ? 0xFFFFC23B : 0xFF7DEBFF;
        int arrowTop = Float.isNaN(yaw) ? 0 : drawFacing(g, position, screen, yaw, size, color);
        g.fill(x - size / 2 - 1, y - size / 2 - 1, x + size / 2 + 1, y + size / 2 + 1, color);
        PlayerFaceExtractor.extractRenderState(g, skin, x - size / 2, y - size / 2, size);
        int nameWidth = minecraft.font.width(name);
        // Above the arrow when it points up, so the name does not hide it
        int nameY = Math.min(y - size / 2 - 12, y - arrowTop - 11);
        g.fill(x - nameWidth / 2 - 2, nameY - 1, x + nameWidth / 2 + 2, nameY + 9, 0x99030914);
        g.centeredText(minecraft.font, name, x, nameY, self ? 0xFFFFE08A : 0xFFE9F2FF);
    }

    /**
     * A small arrow beside the face, pointing where the player looks: the direction on the screen is that of a point a
     * little ahead of them on the ground, so it follows the map's turning and tilt.
     *
     * @return how far above the marker's center the arrow reaches, in pixels; 0 where it is not drawn
     */
    private int drawFacing(GuiGraphicsExtractor g, Vec3 position, double[] screen, float yaw, int size, int color) {
        double radians = Math.toRadians(yaw);
        double ahead = blocksPerPixel * 16.0;
        double[] target = screenPointOf(position.add(-Math.sin(radians) * ahead, 0.0, Math.cos(radians) * ahead));
        if (target == null || Math.abs(target[0] - screen[0]) + Math.abs(target[1] - screen[1]) < 1.0) {
            return 0;
        }
        float angle = (float) Math.atan2(target[1] - screen[1], target[0] - screen[0]);
        g.pose().pushMatrix();
        g.pose().translate((float) screen[0], (float) screen[1]);
        g.pose().rotate(angle);
        // Beyond the face's corners, so it shows whole in every direction
        int start = (int) Math.ceil((size / 2 + 1) * Math.sqrt(2.0)) + 1;
        // A dark edge first, then the triangle in the marker's colour, its tip away from the face
        for (int i = 0; i <= 8; i++) {
            int half = 7 - i;
            g.fill(start + i, -Math.max(half, 0) - 1, start + i + 1, Math.max(half, 0) + 2, 0xAA000000);
        }
        for (int i = 0; i <= 6; i++) {
            int half = 6 - i;
            g.fill(start + 1 + i, -half, start + 2 + i, half + 1, color);
        }
        g.pose().popMatrix();
        // The highest of the tip and the two corners of the base, turned like the arrow
        double sin = Math.sin(angle);
        double cos = Math.cos(angle);
        double top = Math.min((start + 9) * sin, Math.min(start * sin - 8 * cos, start * sin + 8 * cos));
        return (int) Math.ceil(Math.max(0.0, -top));
    }

    private void keepMapPointUnderMouse(GroundPoint anchor, double mouseX, double mouseY) {
        GroundPoint current = mapPointAt(mouseX, mouseY);
        if (anchor == null || current == null) {
            return;
        }
        viewCenterX += anchor.x - current.x;
        viewCenterZ += anchor.z - current.z;
    }

    private void panByPixels(double deltaX, double deltaY) {
        double rightX = Math.cos(viewYaw);
        double rightZ = Math.sin(viewYaw);
        double forwardX = -Math.sin(viewYaw);
        double forwardZ = Math.cos(viewYaw);
        double forwardScale = 1.0 / Math.max(0.35, Math.sin(Math.toRadians(MapCamera.pitch())));
        double sideDistance = deltaX * blocksPerPixel;
        double forwardDistance = deltaY * blocksPerPixel * forwardScale;
        double distance = Math.hypot(sideDistance, forwardDistance);
        if (distance > MAX_DRAG_STEP_BLOCKS) {
            double scale = MAX_DRAG_STEP_BLOCKS / distance;
            sideDistance *= scale;
            forwardDistance *= scale;
        }
        viewCenterX += rightX * sideDistance + forwardX * forwardDistance;
        viewCenterZ += rightZ * sideDistance + forwardZ * forwardDistance;
    }

    private void syncWorldCamera() {
        if (isUnsupportedDimension()) {
            MapCamera.deactivate();
        } else {
            if (isNether()) {
                // The map plane is the cut: dragging and zooming keep its points under the mouse
                viewCenterY = netherCut;
            }
            MapCamera.update(minecraft, viewCenterX, viewCenterY, viewCenterZ, viewYaw, viewPitch, blocksPerPixel);
            VoxyRange.cover(MapCamera.reach());
        }
    }

    /** The Nether's roof would hide everything, unless Voxy can be cut open below it */
    private boolean isUnsupportedDimension() {
        return netherBroken && isNether();
    }

    private boolean isNether() {
        return minecraft != null && minecraft.level != null && minecraft.level.dimension() == Level.NETHER;
    }

    /** Voxy draws the roof unless the hook into its near plane took hold; it shows within a few frames */
    private void checkNetherCut() {
        if (!isNether() || MapCamera.voxyNearSeen || netherBroken) {
            return;
        }
        try {
            if (me.cortex.voxy.client.core.IVoxyRenderSystemHolder.getNullable() == null) {
                return;
            }
        } catch (LinkageError e) {
            return;
        }
        if (++netherFrames > NEAR_HOOK_FRAMES) {
            netherBroken = true;
            MapCamera.deactivate();
            io.github.octomiku01.lodgen.LodGen.LOGGER.warn("Could not cut Voxy open below the Nether's roof, the 3D map stays closed there");
        }
    }

    private int cutMin() {
        return minecraft.level.dimensionType().minY();
    }

    private int cutMax() {
        return minecraft.level.dimensionType().minY() + minecraft.level.dimensionType().logicalHeight() - 1;
    }

    private void setCut(int y) {
        netherCut = Mth.clamp(y, cutMin(), cutMax());
        syncWorldCamera();
    }

    /** In the Nether: where the roof is cut off, from the bottom of the world up to just below the roof */
    private void drawCutSlider(GuiGraphicsExtractor g, int slide) {
        cutSliderX = width - CUT_SLIDER_WIDTH - HUD_MARGIN;
        cutSliderY = settingsButtonY + settingsButtonH + HUD_GAP;
        drawGlassPanel(g, cutSliderX, cutSliderY, CUT_SLIDER_WIDTH, CUT_SLIDER_HEIGHT, 0xAA030914, 0xFF3BA4FF);
        g.text(minecraft.font, Component.translatable("lodgen.map.cut", netherCut), cutSliderX + 10, cutSliderY + 5, 0xFFE9F2FF);
        int trackX = cutSliderX + 10;
        int trackW = CUT_SLIDER_WIDTH - 20;
        int trackY = cutSliderY + 24;
        g.fill(trackX, trackY - 1, trackX + trackW, trackY + 1, 0xFF3BA4FF);
        double share = (netherCut - cutMin()) / (double) Math.max(1, cutMax() - cutMin());
        int knobX = trackX + (int) Math.round(share * trackW);
        g.fill(knobX - 3, trackY - 5, knobX + 3, trackY + 5, cutDragging ? 0xFFFFFFFF : 0xFF7DEBFF);
    }

    private boolean isInsideCutSlider(double mouseX, double mouseY) {
        return isNether() && cutSliderX >= 0 && mouseX >= cutSliderX && mouseX <= cutSliderX + CUT_SLIDER_WIDTH
                && mouseY >= cutSliderY && mouseY <= cutSliderY + CUT_SLIDER_HEIGHT;
    }

    private void dragCut(double mouseX) {
        double share = Mth.clamp((mouseX - cutSliderX - 10) / (CUT_SLIDER_WIDTH - 20), 0.0, 1.0);
        setCut(cutMin() + (int) Math.round(share * (cutMax() - cutMin())));
    }

    private void drawUnsupportedDimension(GuiGraphicsExtractor g) {
        g.fill(0, 0, width, height, BG);
        int boxW = Math.min(width - 40, 420);
        int boxH = 82;
        int x = (width - boxW) / 2;
        int y = (height - boxH) / 2;
        g.fill(x - 2, y - 2, x + boxW + 2, y + boxH + 2, 0x553BA4FF);
        g.fill(x, y, x + boxW, y + boxH, 0xEE030914);
        g.fill(x, y, x + 4, y + boxH, 0xFF3BA4FF);
        g.centeredText(minecraft.font, Component.translatable("lodgen.map.unsupported.title"), width / 2, y + 22, 0xFFFFFFFF);
        g.centeredText(minecraft.font, Component.translatable("lodgen.map.unsupported.nether"), width / 2, y + 46, 0xFFBFD8FF);
    }

    private void drawOpeningAnimation(GuiGraphicsExtractor g) {
        double progress = openingProgress();
        if (progress >= 0.995) {
            return;
        }
        int alpha = (int) (185 * (1.0 - progress));
        g.fill(0, 0, width, height, (alpha << 24) | 0x030914);

        int bandHeight = (int) ((height * 0.28) * (1.0 - progress));
        if (bandHeight > 0) {
            g.fill(0, 0, width, bandHeight, 0xDD030914);
            g.fill(0, height - bandHeight, width, height, 0xDD030914);
            g.fill(0, bandHeight, width, bandHeight + 2, 0xFF3BA4FF);
            g.fill(0, height - bandHeight - 2, width, height - bandHeight, 0xFF3BA4FF);
        }
        int scanY = (int) (height * progress);
        g.fill(0, scanY - 1, width, scanY + 1, 0xAA72D7FF);
        int titleAlpha = (int) (255 * (1.0 - Math.abs(progress - 0.35) / 0.35));
        if (titleAlpha > 0) {
            int color = (Mth.clamp(titleAlpha, 0, 255) << 24) | 0xDFF8FF;
            g.centeredText(minecraft.font, this.title, width / 2, height / 2 - 5, color);
        }
    }

    private void drawWorldViewerOverlay(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        int slide = (int) ((1.0 - openingProgress()) * 28.0);
        int topX = HUD_MARGIN;
        int topY = HUD_MARGIN - slide;
        String playerText = "";
        if (minecraft.player != null) {
            playerText = Component.translatable("lodgen.map.player").getString() + "  " + (int) minecraft.player.getX() + " / "
                    + (int) minecraft.player.getY() + " / " + (int) minecraft.player.getZ();
        }
        String cameraText = Component.translatable("lodgen.map.camera").getString() + "  " + (int) viewCenterX + " / " + (int) viewCenterZ
                + "   " + Component.translatable("lodgen.map.zoom").getString() + " " + String.format("%.2f", blocksPerPixel);
        int textW = Math.max(minecraft.font.width(this.title), Math.max(minecraft.font.width(playerText), minecraft.font.width(cameraText)));
        int topW = Math.max(1, Math.min(width - HUD_MARGIN * 2, textW + 20));
        int topH = minecraft.player != null ? 42 : 30;
        drawGlassPanel(g, topX, topY, topW, topH, 0xAA030914, 0xFF3BA4FF);
        g.text(minecraft.font, this.title, topX + 10, topY + 5, 0xFFFFFFFF);
        if (minecraft.player != null) {
            g.text(minecraft.font, playerText, topX + 10, topY + 18, 0xFFDFF8FF);
        }
        g.text(minecraft.font, cameraText, topX + 10, topY + (minecraft.player != null ? 31 : 18), 0xFF9FD8FF);

        int footerTop = drawFooter(g, slide);
        drawSettingsButton(g, mouseX, mouseY, slide);
        if (isNether()) {
            drawCutSlider(g, slide);
        }
        if (settingsOpen) {
            drawSettingsPanel(g, footerTop);
        }
    }

    private void drawGlassPanel(GuiGraphicsExtractor g, int x, int y, int w, int h, int bg, int accent) {
        g.fill(x, y, x + w, y + h, bg);
        g.fill(x, y, x + 2, y + h, accent);
        g.fill(x, y, x + w, y + 1, 0x33FFFFFF);
        g.fill(x, y + h - 1, x + w, y + h, 0x55000000);
    }

    private void drawSettingsButton(GuiGraphicsExtractor g, int mouseX, int mouseY, int slide) {
        String label = Component.translatable("lodgen.map.settings").getString();
        settingsButtonW = Math.min(width - HUD_MARGIN * 2, Math.min(156, Math.max(104, minecraft.font.width(label) + 28)));
        settingsButtonH = HUD_BUTTON_HEIGHT;
        settingsButtonX = width - settingsButtonW - HUD_MARGIN;
        settingsButtonY = HUD_MARGIN - slide;
        boolean hovered = isInsideSettingsButton(mouseX, mouseY);
        int bg = settingsOpen ? 0xD014283D : hovered ? 0xCC112338 : 0x99030914;
        int accent = settingsOpen || hovered ? 0xFF7DEBFF : 0xFF3BA4FF;
        drawGlassPanel(g, settingsButtonX, settingsButtonY, settingsButtonW, settingsButtonH, bg, accent);
        int gearX = settingsButtonX + 13;
        int gearY = settingsButtonY + 12;
        g.fill(gearX - 4, gearY - 1, gearX + 4, gearY + 1, accent);
        g.fill(gearX - 1, gearY - 4, gearX + 1, gearY + 4, accent);
        g.text(minecraft.font, label, settingsButtonX + 26, settingsButtonY + 8, 0xFFE9F2FF);
    }

    private void drawSettingsPanel(GuiGraphicsExtractor g, int footerTop) {
        MapSettings settings = MapSettings.get();
        settingsPanelW = Math.min(360, width - HUD_MARGIN * 2);
        settingsPanelH = 190;
        settingsPanelX = width - settingsPanelW - HUD_MARGIN;
        settingsPanelY = Math.max(HUD_MARGIN, footerTop - settingsPanelH - HUD_GAP);
        drawGlassPanel(g, settingsPanelX, settingsPanelY, settingsPanelW, settingsPanelH, 0xDD030914, 0xFF3BA4FF);

        int x = settingsPanelX + 12;
        int y = settingsPanelY + 10;
        pauseRowY = y + 20;
        speedRowY = y + 44;
        timeRowY = y + 68;
        lodsRowY = y + 92;
        structuresRowY = y + 116;
        waypointsRowY = y + 140;
        g.text(minecraft.font, Component.translatable("lodgen.map.settings.title"), x, y, 0xFFFFFFFF);
        drawSettingValue(g, x, pauseRowY, "lodgen.map.settings.pause", onOff(settings.pauseSingleplayer), false);
        drawSettingValue(g, x, speedRowY, "lodgen.map.settings.speed", String.format("%.2fx", settings.cameraSpeed), true);
        drawSettingValue(g, x, timeRowY, "lodgen.map.settings.time", settings.timeOfDay.label().getString(), false);
        drawSettingValue(g, x, lodsRowY, "lodgen.map.settings.onlyLods", onOff(settings.onlyLods), false);
        drawSettingValue(g, x, structuresRowY, "lodgen.map.settings.structures", settings.structureMarkers.label(minecraft).getString(), false);
        drawSettingValue(g, x, waypointsRowY, "lodgen.map.settings.waypointsInGame", onOff(settings.waypointsInGame), false);
    }

    private void drawSettingValue(GuiGraphicsExtractor g, int x, int y, String labelKey, String value, boolean plusMinus) {
        int rowX = settingsPanelX + 8;
        int rowW = settingsPanelW - 16;
        g.fill(rowX, y, rowX + rowW, y + SETTINGS_ROW_HEIGHT - 2, 0x66102034);
        g.fill(rowX, y, rowX + 2, y + SETTINGS_ROW_HEIGHT - 2, 0xFF3BA4FF);
        g.text(minecraft.font, Component.translatable(labelKey), x, y + 7, 0xFFDFF8FF);
        int valueW = Math.max(62, minecraft.font.width(value) + 14);
        int valueX = settingsPanelX + settingsPanelW - valueW - 14;
        if (plusMinus) {
            valueX -= SPEED_BUTTON_SIZE + 6;
        }
        g.fill(valueX, y + 3, valueX + valueW, y + 19, 0xAA102034);
        g.fill(valueX, y + 3, valueX + 2, y + 19, 0xFF3BA4FF);
        g.text(minecraft.font, value, valueX + 7, y + 7, 0xFFFFFFFF);
        if (plusMinus) {
            speedMinusX = valueX - SPEED_BUTTON_SIZE - 6;
            speedMinusY = y + 2;
            speedPlusX = valueX + valueW + 6;
            speedPlusY = y + 2;
            drawSmallButton(g, speedMinusX, speedMinusY, "-");
            drawSmallButton(g, speedPlusX, speedPlusY, "+");
        }
    }

    private void drawSmallButton(GuiGraphicsExtractor g, int x, int y, String label) {
        g.fill(x, y, x + SPEED_BUTTON_SIZE, y + SPEED_BUTTON_SIZE, 0xCC102034);
        g.fill(x, y, x + 2, y + SPEED_BUTTON_SIZE, 0xFF7DEBFF);
        g.centeredText(minecraft.font, label, x + SPEED_BUTTON_SIZE / 2, y + 5, 0xFFFFFFFF);
    }

    private int drawFooter(GuiGraphicsExtractor g, int slide) {
        String[][] hints = keyHints();
        int contentWidth = 0;
        for (String[] hint : hints) {
            contentWidth += hintWidth(hint) + HUD_GAP;
        }
        contentWidth -= HUD_GAP;
        float scale = Math.min(1.0f, Math.max(1, width - HUD_MARGIN * 2) / (float) contentWidth);
        int visualHeight = Math.max(1, Math.round(KEY_HINT_HEIGHT * scale));
        int footerY = height - HUD_MARGIN - visualHeight + slide;

        g.pose().pushMatrix();
        g.pose().translate(HUD_MARGIN, footerY);
        g.pose().scale(scale, scale);
        int currentX = 0;
        for (String[] hint : hints) {
            int w = hintWidth(hint);
            drawGlassPanel(g, currentX, 0, w, KEY_HINT_HEIGHT, 0x99030914, 0xFF3BA4FF);
            g.text(minecraft.font, hint[0], currentX + 9, 7, 0xFFFFFFFF);
            g.text(minecraft.font, hint[1], currentX + 14 + minecraft.font.width(hint[0]), 7, 0xFFBFD8FF);
            currentX += w + HUD_GAP;
        }
        g.pose().popMatrix();
        return footerY;
    }

    private String[][] keyHints() {
        List<String> keys = new ArrayList<>(List.of("drag", "rotate", "move", "fast", "zoom"));
        if (isNether()) {
            keys.add("cut");
        }
        keys.add("menu");
        keys.add("progress");
        keys.add("screenshot");
        keys.add("center");
        keys.add("close");
        String[][] hints = new String[keys.size()][];
        for (int i = 0; i < keys.size(); i++) {
            String key = keys.get(i);
            String button = key.equals("close")
                    ? openKey.getTranslatedKeyMessage().getString()
                    : Component.translatable("lodgen.map.key." + key + ".button").getString();
            hints[i] = new String[]{button, Component.translatable("lodgen.map.key." + key).getString()};
        }
        return hints;
    }

    private int hintWidth(String[] hint) {
        return minecraft.font.width(hint[0]) + minecraft.font.width(hint[1]) + 22;
    }

    private String onOff(boolean enabled) {
        return Component.translatable(enabled ? "options.on" : "options.off").getString();
    }

    private boolean isInsideSettingsButton(double mouseX, double mouseY) {
        return settingsButtonW > 0 && mouseX >= settingsButtonX && mouseX <= settingsButtonX + settingsButtonW
                && mouseY >= settingsButtonY && mouseY <= settingsButtonY + settingsButtonH;
    }

    private boolean isInsideSettingsPanel(double mouseX, double mouseY) {
        return settingsOpen && settingsPanelW > 0 && mouseX >= settingsPanelX && mouseX <= settingsPanelX + settingsPanelW
                && mouseY >= settingsPanelY && mouseY <= settingsPanelY + settingsPanelH;
    }

    private boolean handleSettingsClick(double mouseX, double mouseY) {
        if (isInsideSettingsButton(mouseX, mouseY)) {
            settingsOpen = !settingsOpen;
            return true;
        }
        if (!isInsideSettingsPanel(mouseX, mouseY)) {
            if (settingsOpen) {
                settingsOpen = false;
                return true;
            }
            return false;
        }
        MapSettings settings = MapSettings.get();
        if (mouseX >= speedMinusX && mouseX <= speedMinusX + SPEED_BUTTON_SIZE && mouseY >= speedMinusY && mouseY <= speedMinusY + SPEED_BUTTON_SIZE) {
            settings.changeCameraSpeed(-0.25);
        } else if (mouseX >= speedPlusX && mouseX <= speedPlusX + SPEED_BUTTON_SIZE && mouseY >= speedPlusY && mouseY <= speedPlusY + SPEED_BUTTON_SIZE) {
            settings.changeCameraSpeed(0.25);
        } else if (isInsideSettingsRow(mouseX, mouseY, pauseRowY)) {
            settings.togglePause();
        } else if (isInsideSettingsRow(mouseX, mouseY, speedRowY)) {
            settings.changeCameraSpeed(mouseX < settingsPanelX + settingsPanelW / 2.0 ? -0.25 : 0.25);
        } else if (isInsideSettingsRow(mouseX, mouseY, timeRowY)) {
            settings.cycleTimeOfDay();
        } else if (isInsideSettingsRow(mouseX, mouseY, lodsRowY)) {
            settings.toggleOnlyLods();
            if (settings.onlyLods()) {
                VoxyRange.ingestLoadedChunks(minecraft);
            }
        } else if (isInsideSettingsRow(mouseX, mouseY, structuresRowY)) {
            settings.cycleStructures();
        } else if (isInsideSettingsRow(mouseX, mouseY, waypointsRowY)) {
            settings.toggleWaypointsInGame();
        }
        return true;
    }

    private boolean isInsideSettingsRow(double mouseX, double mouseY, int rowY) {
        return rowY >= 0 && mouseX >= settingsPanelX + 8 && mouseX <= settingsPanelX + settingsPanelW - 8
                && mouseY >= rowY && mouseY <= rowY + SETTINGS_ROW_HEIGHT - 2;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (scrollY != 0.0 && isInsideCutSlider(mouseX, mouseY)) {
            setCut(netherCut + (int) Math.signum(scrollY));
        } else if (scrollY != 0.0) {
            zoomAt(mouseX, mouseY, Math.pow(0.82, scrollY));
        }
        return true;
    }

    private void zoomAt(double mouseX, double mouseY, double factor) {
        double newBlocksPerPixel = Mth.clamp(blocksPerPixel * factor, 0.125, 256.0);
        if (newBlocksPerPixel == blocksPerPixel) {
            return;
        }
        syncWorldCamera();
        GroundPoint anchor = mapPointAt(mouseX, mouseY);
        blocksPerPixel = newBlocksPerPixel;
        syncWorldCamera();
        keepMapPointUnderMouse(anchor, mouseX, mouseY);
        syncWorldCamera();
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (contextMenu != null && event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            // A click on an option runs it; any click closes the menu
            MapContextMenu menu = contextMenu;
            contextMenu = null;
            menu.click(event.x(), event.y());
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && handleSettingsClick(event.x(), event.y())) {
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && clickProgressView(event.x(), event.y())) {
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && isInsideCutSlider(event.x(), event.y())) {
            cutDragging = true;
            dragCut(event.x());
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            dragging = true;
            middleDragging = false;
            dragLastMouseX = event.x();
            dragLastMouseY = event.y();
            moveVelocityX = 0.0;
            moveVelocityZ = 0.0;
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_RIGHT && !isUnsupportedDimension()) {
            openContextMenu(event.x(), event.y());
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_MIDDLE) {
            middleDragging = true;
            dragging = false;
            dragStartMouseX = event.x();
            dragStartYaw = viewYaw;
            return true;
        }
        return super.mouseClicked(event, doubleClick);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            dragging = false;
            cutDragging = false;
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_MIDDLE) {
            middleDragging = false;
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dragX, double dragY) {
        if (cutDragging) {
            dragCut(event.x());
            return true;
        }
        if (dragging) {
            panByPixels(event.x() - dragLastMouseX, event.y() - dragLastMouseY);
            dragLastMouseX = event.x();
            dragLastMouseY = event.y();
            syncWorldCamera();
            return true;
        }
        if (middleDragging) {
            viewYaw = dragStartYaw + (event.x() - dragStartMouseX) * 0.01;
            syncWorldCamera();
            return true;
        }
        return super.mouseDragged(event, dragX, dragY);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        if (key == SDLScancode.SDL_SCANCODE_ESCAPE && contextMenu != null) {
            contextMenu = null;
            return true;
        }
        if (key == SDLScancode.SDL_SCANCODE_ESCAPE || openKey.matches(event)) {
            onClose();
            return true;
        }
        if (key == SDLScancode.SDL_SCANCODE_W || key == SDLScancode.SDL_SCANCODE_S || key == SDLScancode.SDL_SCANCODE_A || key == SDLScancode.SDL_SCANCODE_D
                || key == SDLScancode.SDL_SCANCODE_UP || key == SDLScancode.SDL_SCANCODE_DOWN || key == SDLScancode.SDL_SCANCODE_LEFT || key == SDLScancode.SDL_SCANCODE_RIGHT) {
            // Held keys move the camera, see updateSmoothControls
            return true;
        }
        if ((key == SDLScancode.SDL_SCANCODE_PAGEUP || key == SDLScancode.SDL_SCANCODE_PAGEDOWN) && isNether()) {
            setCut(netherCut + (key == SDLScancode.SDL_SCANCODE_PAGEUP ? 4 : -4));
            return true;
        }
        if (key == SDLScancode.SDL_SCANCODE_P) {
            MapSettings.get().toggleProgressView();
            progressAskTicks = 0;
            return true;
        }
        if (key == SDLScancode.SDL_SCANCODE_C && minecraft.player != null) {
            viewCenterX = minecraft.player.getX();
            viewCenterY = MAP_VIEW_LEVEL;
            viewCenterZ = minecraft.player.getZ();
            syncWorldCamera();
            return true;
        }
        if (key == SDLScancode.SDL_SCANCODE_EQUALS || key == SDLScancode.SDL_SCANCODE_KP_PLUS) {
            zoomAt(zoomMouseX(), zoomMouseY(), 0.8);
            return true;
        }
        if (key == SDLScancode.SDL_SCANCODE_MINUS || key == SDLScancode.SDL_SCANCODE_KP_MINUS) {
            zoomAt(zoomMouseX(), zoomMouseY(), 1.25);
            return true;
        }
        return super.keyPressed(event);
    }

    private double zoomMouseX() {
        return Double.isNaN(lastMouseX) ? width / 2.0 : lastMouseX;
    }

    private double zoomMouseY() {
        return Double.isNaN(lastMouseY) ? height / 2.0 : lastMouseY;
    }

    @Override
    public void removed() {
        if (!handingOver) {
            closeMap();
        }
        super.removed();
    }

    private void closeMap() {
        if (!mapActive) {
            MapCamera.deactivate();
            return;
        }
        mapActive = false;
        MapCamera.deactivate();
        // Before Voxy is made again for the shader pack, so the new one gets its own render distance
        VoxyRange.restore();
        ShaderMap.close();
        if (sentFocusX != Integer.MIN_VALUE && ClientPlayNetworking.canSend(MapFocusPayload.TYPE)) {
            ClientPlayNetworking.send(new MapFocusPayload(0, 0, 0));
        }
    }

    @Override
    public boolean isPauseScreen() {
        return MapSettings.get().pauseSingleplayer && minecraft != null && minecraft.getSingleplayerServer() != null
                && !minecraft.getSingleplayerServer().isPublished();
    }

    @Override
    public boolean isInGameUi() {
        return true;
    }

    private record GroundPoint(double x, double z) {
    }
}
