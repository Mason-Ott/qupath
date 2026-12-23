package qupath.lib.extension.tilereview;

import java.awt.AlphaComposite;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javafx.application.Platform;
import qupath.lib.awt.common.BandPainter;
import qupath.lib.common.ThreadTools;
import qupath.lib.gui.viewer.QuPathViewer;
import qupath.lib.gui.viewer.overlays.AbstractOverlay;
import qupath.lib.images.ImageData;
import qupath.lib.regions.ImageRegion;

/**
 * Draws the processed tiles over the slide, and an outline per tile in the colour of its status.
 */
class ReviewOverlay extends AbstractOverlay {

	private static final Logger logger = LoggerFactory.getLogger(ReviewOverlay.class);

	/** Tiles at least this wide on screen are drawn from their own image instead of the overview. */
	private static final double DETAIL_PX = 64;
	/** Tiles narrower than this on screen are filled, since an outline would be all there is to see. */
	private static final double FILL_PX = 8;
	/** About 200 kB each. */
	private static final int CACHE_TILES = 1200;

	private final QuPathViewer viewer;
	final SlideReview review;
	private final TileFilter filter;

	boolean showProcessed = true;
	boolean showOutlines = true;
	/** Set while the user holds the button or key to see the raw slide. */
	boolean hideProcessed = false;
	double processedOpacity = 1;
	/** Position of the curtain as a fraction of the viewer's width: processed tiles are on its right. Negative = off. */
	double curtain = -1;
	ReviewTile selected;
	/** Hides everything that shows what the rules decided. */
	boolean blind = false;
	/** Marks the corrected tiles. May be null. */
	Corrections corrections;

	private final ExecutorService pool = Executors.newFixedThreadPool(4,
			ThreadTools.createThreadFactory("tile-review-", true));
	private final Map<ReviewTile, BufferedImage> cache = Collections.synchronizedMap(
			new LinkedHashMap<>(256, 0.75f, true) {
				@Override
				protected boolean removeEldestEntry(Map.Entry<ReviewTile, BufferedImage> eldest) {
					return size() > CACHE_TILES;
				}
			});
	private final Set<ReviewTile> requested = Collections.synchronizedSet(new HashSet<>());
	private final AtomicBoolean repaintQueued = new AtomicBoolean();
	/** What the last painting covered; requests for tiles that have since scrolled away are skipped. */
	private volatile ImageRegion lastRegion;

	ReviewOverlay(QuPathViewer viewer, SlideReview review, TileFilter filter) {
		super(viewer.getOverlayOptions());
		this.viewer = viewer;
		this.review = review;
		this.filter = filter;
	}

	void repaint() {
		viewer.repaint();
	}

	void close() {
		pool.shutdownNow();
		cache.clear();
		try {
			review.close();
		} catch (IOException e) {
			logger.warn("Could not close {}", review.folder, e);
		}
	}

	@Override
	public void paintOverlay(Graphics2D g2d, ImageRegion region, double downsample,
			ImageData<BufferedImage> imageData, boolean paintCompletely) {
		var g = (Graphics2D)g2d.create();
		try {
			var bounds = g.getClipBounds();
			if (bounds == null) {
				bounds = new Rectangle(0, 0, review.width, review.height);
				g.setClip(bounds);
			}
			lastRegion = ImageRegion.createInstance(bounds.x, bounds.y, bounds.width, bounds.height, 0, 0);
			int col0 = Math.max(0, Math.floorDiv(bounds.x, review.tilePx));
			int row0 = Math.max(0, Math.floorDiv(bounds.y, review.tilePx));
			int col1 = Math.min(review.columns - 1, Math.floorDiv(bounds.x + bounds.width, review.tilePx));
			int row1 = Math.min(review.rows - 1, Math.floorDiv(bounds.y + bounds.height, review.tilePx));

			if (!blind && showProcessed && !hideProcessed && processedOpacity > 0)
				paintProcessed(g, downsample, col0, row0, col1, row1);
			if (!blind && showOutlines)
				paintOutlines(g, downsample, col0, row0, col1, row1);
			if (!blind && corrections != null)
				paintCorrections(g, downsample, col0, row0, col1, row1);
			if (selected != null) {
				g.setStroke(new BasicStroke((float)(6 * downsample)));
				g.setColor(Color.BLACK);
				g.drawRect(selected.x(), selected.y(), review.tilePx, review.tilePx);
				g.setStroke(new BasicStroke((float)(3 * downsample)));
				g.setColor(Color.YELLOW);
				g.drawRect(selected.x(), selected.y(), review.tilePx, review.tilePx);
			}
		} finally {
			g.dispose();
		}
	}

	private void paintProcessed(Graphics2D parent, double downsample, int col0, int row0, int col1, int row1) {
		var g = (Graphics2D)parent.create();
		if (curtain >= 0) {
			// The curtain is a position on the screen, not on the slide
			var toImage = g.getTransform();
			g.setTransform(new AffineTransform());
			var screen = g.getClipBounds();
			int x = curtainX(screen);
			g.clipRect(x, screen.y, screen.x + screen.width - x, screen.height);
			g.setTransform(toImage);
		}
		if (processedOpacity < 1)
			g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, (float)processedOpacity));
		g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
		BandPainter.paint(g, band -> paintTiles(band, downsample, col0, row0, col1, row1));
		g.dispose();
		if (curtain >= 0) {
			var line = (Graphics2D)parent.create();
			line.setTransform(new AffineTransform());
			var screen = line.getClipBounds();
			int x = curtainX(screen);
			line.setColor(Color.BLACK);
			line.fillRect(x - 2, screen.y, 4, screen.height);
			line.setColor(Color.WHITE);
			line.fillRect(x - 1, screen.y, 2, screen.height);
			line.dispose();
		}
	}

	private void paintTiles(Graphics2D g, double downsample, int col0, int row0, int col1, int row1) {
		boolean detail = review.tilePx / downsample >= DETAIL_PX;
		int s = review.tilePx;
		int o = review.overviewTilePx();
		for (int row = row0; row <= row1; row++) {
			for (int col = col0; col <= col1; col++) {
				var tile = review.tileAt((col + 0.5) * s, (row + 0.5) * s);
				if (tile == null || !tile.hasImage() || !filter.shows(tile) || !g.hitClip(tile.x(), tile.y(), s, s))
					continue;
				var img = detail ? cache.get(tile) : null;
				if (img != null) {
					g.drawImage(img, tile.x(), tile.y(), s, s, null);
				} else {
					g.drawImage(review.overview, tile.x(), tile.y(), tile.x() + s, tile.y() + s,
							col * o, row * o, (col + 1) * o, (row + 1) * o, null);
					if (detail)
						request(tile);
				}
			}
		}
	}

	/** The viewer clips to its own size, so the clip is what gives the width of the screen here. */
	private int curtainX(Rectangle screen) {
		return screen.x + (int)Math.round(curtain * screen.width);
	}

	private void paintOutlines(Graphics2D g, double downsample, int col0, int row0, int col1, int row1) {
		int s = review.tilePx;
		boolean fill = s / downsample < FILL_PX;
		// Drawn just inside the tile, so neighbours don't cover each other's outline
		double line = Math.min(2 * downsample, s / 10.0);
		int inset = (int)Math.ceil(line / 2);
		g.setStroke(new BasicStroke((float)line));
		for (int row = row0; row <= row1; row++) {
			for (int col = col0; col <= col1; col++) {
				var tile = review.tileAt((col + 0.5) * s, (row + 0.5) * s);
				if (tile == null || !filter.shows(tile))
					continue;
				var color = StatusColors.get(tile.status());
				if (fill) {
					g.setColor(new Color(color.getRed(), color.getGreen(), color.getBlue(), 110));
					g.fillRect(tile.x(), tile.y(), s, s);
				} else {
					g.setColor(color);
					g.drawRect(tile.x() + inset, tile.y() + inset, s - 2 * inset, s - 2 * inset);
				}
			}
		}
	}

	/** A corner mark on tiles with an answer: green = should be kept, red = dropped, grey = unsure. */
	private void paintCorrections(Graphics2D g, double downsample, int col0, int row0, int col1, int row1) {
		int s = review.tilePx;
		int size = (int)Math.min(14 * downsample, s / 2.0);
		for (int row = row0; row <= row1; row++) {
			for (int col = col0; col <= col1; col++) {
				var tile = review.tileAt((col + 0.5) * s, (row + 0.5) * s);
				var answer = tile == null || !filter.shows(tile) ? null : corrections.get(tile);
				if (answer == null)
					continue;
				g.setColor(switch (answer.verdict()) {
					case KEEP -> new Color(0x00C060);
					case DROP -> new Color(0xE00020);
					case UNSURE -> Color.GRAY;
				});
				int x = tile.x() + s;
				g.fillPolygon(new int[] {x - size, x, x}, new int[] {tile.y(), tile.y(), tile.y() + size}, 3);
			}
		}
	}

	private void request(ReviewTile tile) {
		if (pool.isShutdown() || !requested.add(tile))
			return;
		pool.execute(() -> {
			try {
				var region = lastRegion;
				if (region != null && !region.intersects(tile.x(), tile.y(), review.tilePx, review.tilePx))
					return;
				cache.put(tile, review.readFinal(tile));
				// Many tiles arrive at once: one repaint shows them all
				if (repaintQueued.compareAndSet(false, true)) {
					Platform.runLater(() -> {
						repaintQueued.set(false);
						repaint();
					});
				}
			} catch (IOException | IllegalStateException e) {
				if (!pool.isShutdown())
					logger.warn("Could not read tile {}", tile.key(), e);
			} finally {
				requested.remove(tile);
			}
		});
	}

	/** The status of the tile, shown by QuPath with the cursor location. */
	@Override
	public String getLocationString(ImageData<BufferedImage> imageData, double x, double y, int z, int t) {
		var tile = review.tileAt(x, y);
		return blind || tile == null || !filter.shows(tile) ? null : tile.status();
	}

}
