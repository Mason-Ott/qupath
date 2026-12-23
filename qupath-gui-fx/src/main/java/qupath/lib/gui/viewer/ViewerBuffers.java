package qupath.lib.gui.viewer;

import javafx.scene.image.PixelBuffer;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.WritableImage;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.nio.IntBuffer;

class ViewerBuffers {

    private static final BufferedImage EMPTY_IMAGE = createBufferedImage(1, 1);

    private final BufferedImage imgBuffer;
    private final BufferedImage imgOverlay;
    private final Frame[] frames;
    private int current = 0;

    /** A composite image, and a JavaFX image that shares its pixels. */
    private record Frame(BufferedImage image, PixelBuffer<IntBuffer> pixels, WritableImage imageFX) {

        private static Frame create(int width, int height) {
            var img = createBufferedImage(width, height);
            var data = ((DataBufferInt)img.getRaster().getDataBuffer()).getData();
            var pixels = new PixelBuffer<>(width, height, IntBuffer.wrap(data), PixelFormat.getIntArgbPreInstance());
            return new Frame(img, pixels, new WritableImage(pixels));
        }

    }

    private ViewerBuffers() {
        this.imgBuffer = EMPTY_IMAGE;
        this.imgOverlay = EMPTY_IMAGE;
        this.frames = new Frame[] {new Frame(EMPTY_IMAGE, null, null)};
    }

    private ViewerBuffers(int width, int height) {
        imgBuffer = createBufferedImage(width, height);
        imgOverlay = createBufferedImage(width, height);
        frames = new Frame[] {Frame.create(width, height), Frame.create(width, height)};
    }

    public boolean matchesSize(int width, int height) {
        return imgBuffer != EMPTY_IMAGE && imgBuffer.getWidth() == width && imgBuffer.getHeight() == height;
    }

    private static BufferedImage createBufferedImage(int width, int height) {
        var img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB_PRE);
        img.setAccelerationPriority(1f);
        return img;
    }

    /**
     * Get the buffer for the main image, with overlays.
     * @return
     */
    public BufferedImage getImageBuffer() {
        return imgBuffer;
    }

    /**
     * Get the buffer for the overlays only.
     * @return
     */
    public BufferedImage getOverlayBuffer() {
        return imgOverlay;
    }

    /**
     * Get the buffer for the final image, with overlays on top.
     * @return
     */
    public BufferedImage getCompositeBuffer() {
        return frames[current].image();
    }

    /**
     * Get the composite buffer as a JavaFX image that shares its pixels, so that nothing needs to be converted or
     * copied, and then switch to the other composite buffer.
     * There are two because JavaFX may still be reading the pixels while the next frame is painted.
     * @return the image to show; its pixels will be reused for the frame after the next
     */
    public WritableImage nextFrame() {
        var frame = frames[current];
        frame.pixels().updateBuffer(_ -> null);
        current = 1 - current;
        return frame.imageFX();
    }

    /**
     * Ensure that the buffer has the specified width and height.
     * @param width the requested width
     * @param height the requested height
     * @return this buffer if the width and height match, or a new buffer otherwise.
     */
    public ViewerBuffers ensureSize(int width, int height) {
        if (matchesSize(width, height))
            return this;
        return new ViewerBuffers(width, height);
    }

    public static ViewerBuffers create(int width, int height) {
        return new ViewerBuffers(width, height);
    }

    public static ViewerBuffers createEmpty() {
        return new ViewerBuffers();
    }

}
