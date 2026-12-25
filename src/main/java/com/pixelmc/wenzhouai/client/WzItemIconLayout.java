/* SPDX-License-Identifier: Apache-2.0 */
package com.pixelmc.wenzhouai.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.world.item.ItemStack;

import java.util.WeakHashMap;

/**
 * Computes optically centered item icon placements: 2D sprites enlarge cleanly inside their slot
 * using measured non-transparent bounds, while 3D block models keep their natural un-enlarged size.
 */
final class WzItemIconLayout {
    private static final int ALPHA_THRESHOLD = 12;
    private static final float TARGET_FILL = 0.92f;
    private static final float MAX_MARGIN_BOOST = 1.22f;
    private static final float MIN_MEASURED_SPAN = 0.45f;
    private static final int MAX_SCAN_DIMENSION = 256;

    // Keyed by SpriteContents identity so resource pack reloads naturally refresh cached bounds.
    private static final WeakHashMap<SpriteContents, Bounds> SPRITE_BOUNDS = new WeakHashMap<>();

    @FunctionalInterface
    interface PixelAlpha {
        int alpha(int x, int y);
    }

    record Bounds(float minX, float minY, float maxX, float maxY) {
        static final Bounds FULL = new Bounds(0f, 0f, 1f, 1f);

        float width() {
            return Math.max(0f, maxX - minX);
        }

        float height() {
            return Math.max(0f, maxY - minY);
        }

        boolean valid() {
            return width() > 0f && height() > 0f && minX >= 0f && minY >= 0f && maxX <= 1f
                    && maxY <= 1f;
        }
    }

    record Placement(float x, float y, float drawSize) {}

    private WzItemIconLayout() {}

    static Bounds measurePixels(int width, int height, PixelAlpha alpha) {
        if (width <= 0 || height <= 0 || alpha == null) return Bounds.FULL;
        int minX = width, minY = height, maxX = -1, maxY = -1;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (alpha.alpha(x, y) > ALPHA_THRESHOLD) {
                    if (x < minX) minX = x;
                    if (y < minY) minY = y;
                    if (x > maxX) maxX = x;
                    if (y > maxY) maxY = y;
                }
            }
        }
        if (maxX < minX || maxY < minY) return Bounds.FULL;
        return new Bounds(
                minX / (float) width,
                minY / (float) height,
                (maxX + 1) / (float) width,
                (maxY + 1) / (float) height);
    }

    static Placement compute(
            float slotX,
            float slotY,
            float slotSize,
            float blockSize,
            boolean blockModel,
            Bounds bounds) {
        if (slotSize <= 0f) return new Placement(slotX, slotY, 0f);
        if (blockModel) {
            float drawSize = Math.max(0f, Math.min(slotSize, blockSize));
            return new Placement(
                    slotX + (slotSize - drawSize) * 0.5f,
                    slotY + (slotSize - drawSize) * 0.5f,
                    drawSize);
        }
        Bounds safe = bounds != null && bounds.valid() ? bounds : Bounds.FULL;
        float cw = safe.width();
        float ch = safe.height();
        float span = Math.max(cw, ch);
        float boost =
                span < 0.99f
                        ? Math.min(
                                MAX_MARGIN_BOOST, TARGET_FILL / Math.max(MIN_MEASURED_SPAN, span))
                        : 1f;
        float drawSize = Math.min(slotSize * Math.max(1f, boost), slotSize / span);
        float centerX = (safe.minX() + safe.maxX()) * 0.5f;
        float centerY = (safe.minY() + safe.maxY()) * 0.5f;
        float drawX = slotX + slotSize * 0.5f - drawSize * centerX;
        float drawY = slotY + slotSize * 0.5f - drawSize * centerY;
        return new Placement(drawX, drawY, drawSize);
    }

    static Placement resolve(
            ItemStack stack, float slotX, float slotY, float slotSize, float blockSize) {
        if (stack == null || stack.isEmpty()) {
            return compute(slotX, slotY, slotSize, blockSize, false, Bounds.FULL);
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) {
            return compute(slotX, slotY, slotSize, blockSize, false, Bounds.FULL);
        }
        ItemRenderer renderer = mc.getItemRenderer();
        if (renderer == null) {
            return compute(slotX, slotY, slotSize, blockSize, false, Bounds.FULL);
        }
        try {
            BakedModel model = renderer.getModel(stack, null, null, 0);
            if (model == null) {
                return compute(slotX, slotY, slotSize, blockSize, false, Bounds.FULL);
            }
            boolean blockModel = model.isGui3d() || model.isCustomRenderer();
            if (blockModel) {
                return compute(slotX, slotY, slotSize, blockSize, true, Bounds.FULL);
            }
            TextureAtlasSprite sprite = model.getParticleIcon();
            Bounds bounds = sprite == null ? Bounds.FULL : boundsFor(sprite);
            return compute(slotX, slotY, slotSize, blockSize, false, bounds);
        } catch (RuntimeException ignored) {
            return compute(slotX, slotY, slotSize, blockSize, false, Bounds.FULL);
        }
    }

    private static Bounds boundsFor(TextureAtlasSprite sprite) {
        SpriteContents contents = sprite.contents();
        if (contents == null) return Bounds.FULL;
        Bounds cached = SPRITE_BOUNDS.get(contents);
        if (cached != null) return cached;
        Bounds measured = measureSprite(sprite, contents);
        if (SPRITE_BOUNDS.size() >= 2048) SPRITE_BOUNDS.clear();
        SPRITE_BOUNDS.put(contents, measured);
        return measured;
    }

    private static Bounds measureSprite(TextureAtlasSprite sprite, SpriteContents contents) {
        int width = contents.width();
        int height = contents.height();
        if (width <= 0 || height <= 0 || width > MAX_SCAN_DIMENSION || height > MAX_SCAN_DIMENSION)
            return Bounds.FULL;
        try {
            return measurePixels(
                    width, height, (x, y) -> (sprite.getPixelRGBA(0, x, y) >>> 24) & 0xff);
        } catch (RuntimeException fallback) {
            try {
                return measurePixels(
                        width, height, (x, y) -> contents.isTransparent(0, x, y) ? 0 : 255);
            } catch (RuntimeException ignored) {
                return Bounds.FULL;
            }
        }
    }

    static void renderItem(
            GuiGraphics g,
            ItemStack stack,
            float originX,
            float originY,
            float sx,
            float sy,
            float slotX,
            float slotY,
            float slotSize,
            float blockSize) {
        Placement placed = resolve(stack, slotX, slotY, slotSize, blockSize);
        if (placed.drawSize() <= 0f) return;
        g.pose().pushPose();
        try {
            g.pose().translate(originX + placed.x() * sx, originY + placed.y() * sy, 0);
            g.pose().scale(placed.drawSize() * sx / 16f, placed.drawSize() * sy / 16f, 1f);
            g.renderItem(stack, 0, 0);
            g.flush();
        } finally {
            g.pose().popPose();
        }
    }
}
