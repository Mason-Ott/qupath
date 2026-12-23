/*-
 * #%L
 * This file is part of QuPath.
 * %%
 * Copyright (C) 2018 - 2026 QuPath developers, The University of Edinburgh
 * %%
 * QuPath is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 * 
 * QuPath is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 * 
 * You should have received a copy of the GNU General Public License 
 * along with QuPath.  If not, see <https://www.gnu.org/licenses/>.
 * #L%
 */

package qupath.lib.awt.common;

import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GraphicsDevice;
import java.awt.geom.AffineTransform;
import java.util.function.Consumer;
import java.util.stream.IntStream;

/**
 * Paint on an image with several threads.
 * <p>
 * Java2D scales images on the CPU, with a single thread. This splits the image into horizontal bands that are
 * painted at the same time, which gives the same pixels because each band is only a restriction of the clip.
 *
 * @since v0.8.0
 */
public class BandPainter {

	// Many small bands are faster than one for each thread, because some have much more to paint than others
	private static final int MIN_BAND_HEIGHT = 24;
	private static final int MAX_BANDS = Math.clamp(Runtime.getRuntime().availableProcessors() * 2, 1, 40);

	private BandPainter() {}

	/**
	 * Paint using several threads, if the graphics object belongs to an image and has a clip.
	 * Otherwise this is the same as calling the painter directly.
	 * @param g the graphics object to paint with; this is not changed
	 * @param painter paints everything using the graphics object it is given. It is called once for each band, by
	 *                different threads at the same time.
	 */
	public static void paint(Graphics g, Consumer<Graphics2D> painter) {
		var parent = (Graphics2D)g.create();
		try {
			var transform = parent.getTransform();
			parent.setTransform(new AffineTransform());
			var bounds = parent.getClipBounds();
			parent.setTransform(transform);
			var config = parent.getDeviceConfiguration();
			boolean isImage = config != null && config.getDevice().getType() == GraphicsDevice.TYPE_IMAGE_BUFFER;
			int n = bounds == null || !isImage ? 1 : Math.clamp(bounds.height / MIN_BAND_HEIGHT, 1, MAX_BANDS);
			if (n == 1) {
				painter.accept(parent);
				return;
			}
			var bands = new Graphics2D[n];
			for (int i = 0; i < n; i++) {
				int y = bounds.y + (int)((long)bounds.height * i / n);
				int y2 = bounds.y + (int)((long)bounds.height * (i + 1) / n);
				bands[i] = (Graphics2D)parent.create();
				bands[i].setTransform(new AffineTransform());
				bands[i].clipRect(bounds.x, y, bounds.width, y2 - y);
				bands[i].setTransform(transform);
			}
			try {
				IntStream.range(0, n).parallel().forEach(i -> painter.accept(bands[i]));
			} finally {
				for (var band : bands)
					band.dispose();
			}
		} finally {
			parent.dispose();
		}
	}

}
