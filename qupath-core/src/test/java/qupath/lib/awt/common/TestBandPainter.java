package qupath.lib.awt.common;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.util.Random;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TestBandPainter {

	private static final BufferedImage NOISE = createNoise();

	private static BufferedImage createNoise() {
		var img = new BufferedImage(256, 256, BufferedImage.TYPE_INT_RGB);
		var random = new Random(1);
		for (int y = 0; y < 256; y++)
			for (int x = 0; x < 256; x++)
				img.setRGB(x, y, random.nextInt());
		return img;
	}

	private static int[] paint(double scale, boolean bands) {
		var img = new BufferedImage(700, 900, BufferedImage.TYPE_INT_ARGB_PRE);
		var g = img.createGraphics();
		g.setClip(0, 0, 700, 900);
		g.scale(scale, scale);
		g.translate(-31.7, -12.3);
		g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
		g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.7f));
		Consumer<Graphics2D> painter = band -> {
			band.setColor(Color.RED);
			band.fillRect(0, 0, 500, 500);
			for (int i = 0; i < 64; i++)
				band.drawImage(NOISE, (i % 8) * 256, (i / 8) * 256, 256, 256, null);
		};
		if (bands)
			BandPainter.paint(g, painter);
		else
			painter.accept(g);
		g.dispose();
		return img.getRGB(0, 0, 700, 900, null, 0, 700);
	}

	/** There must not be visible seams, or any other difference. */
	@ParameterizedTest
	@ValueSource(doubles = {0.13, 0.5, 0.77, 1, 1.9, 6.3})
	void test_samePixels(double scale) {
		assertArrayEquals(paint(scale, false), paint(scale, true));
	}

	@Test
	void test_noClip() {
		var img = new BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB);
		var g = img.createGraphics();
		BandPainter.paint(g, band -> band.fillRect(0, 0, 100, 100));
		g.dispose();
		assertArrayEquals(new int[] {-1, -1}, new int[] {img.getRGB(0, 0), img.getRGB(99, 99)});
	}

}
