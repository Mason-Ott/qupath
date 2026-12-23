package qupath.lib.extension.tilereview;

import java.awt.AlphaComposite;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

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
	/** Larger tiles are kept at this size, and at their own only where they are drawn larger than this. */
	private static final int SMALL_PX = 224;
	/** Tiles of up to {@link #SMALL_PX}: about 200 kB each. */
	private static final int CACHE_TILES = 1200;
	/** Larger tiles: about 800 kB each at 448 px. A 4K screen shows up to 200 at the size where they are used. */
	private static final int CACHE_LARGE = 250;
	/** Radius of the round handle in the middle of the curtain, in pixels on screen. */
	static final int KNOB_PX = 13;

	private final QuPathViewer viewer;
	final SlideReview review;
	private final TileFilter filter;

	boolean showProcessed = true;
	boolean showOutlines = true;
	double processedOpacity = 1;
	/** Position of the curtain as a fraction of the viewer's width: processed tiles are on its right. Negative = off. */
	double curtain = -1;
	/** Called on the application thread when the number of tiles waiting to be read changes. May be null. */
	Runnable loadingChanged;
	ReviewTile selected;
	/** Marks the corrected tiles. May be null. */
	Corrections corrections;
	/** Show the corrected tiles as the user's marks would make them. */
	boolean mine;

	/** Newest first: what was asked for last is what is on the screen now. */
	private final LinkedBlockingDeque<Runnable> queue = new LinkedBlockingDeque<>() {
		@Override
		public boolean offer(Runnable task) {
			return offerFirst(task);
		}
	};
	private final ThreadPoolExecutor pool = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, queue,
			ThreadTools.createThreadFactory("tile-review-", true));
	/** Set when the user stops the loading: tiles not read yet are shown from the overview. */
	private volatile boolean stopped;
	private final AtomicBoolean loadingQueued = new AtomicBoolean();
	private final Map<ReviewTile, BufferedImage> cache = newCache(CACHE_TILES);
	private final Map<ReviewTile, BufferedImage> largeCache = newCache(CACHE_LARGE);
	/** Whether the review's tiles are larger than {@link #SMALL_PX}, known once one has been read. */
	private volatile boolean largeTiles;
	/** The corrected tiles, as the user's marks would make them. */
	private final Map<String, BufferedImage> own = new ConcurrentHashMap<>();
	/** Increased when marks change, so that a picture made from older ones isn't kept. */
	private final AtomicInteger ownVersion = new AtomicInteger();
	private final Set<ReviewTile> requested = Collections.synchronizedSet(new HashSet<>());
	private final AtomicBoolean repaintQueued = new AtomicBoolean();
	/** What the last painting covered; requests for tiles that have since scrolled away are skipped. */
	private volatile ImageRegion lastRegion;
	private volatile double lastDownsample;

	ReviewOverlay(QuPathViewer viewer, SlideReview review, TileFilter filter) {
		super(viewer.getOverlayOptions());
		this.viewer = viewer;
		this.review = review;
		this.filter = filter;
	}

	private static Map<ReviewTile, BufferedImage> newCache(int tiles) {
		return Collections.synchronizedMap(new LinkedHashMap<>(256, 0.75f, true) {
			@Override
			protected boolean removeEldestEntry(Map.Entry<ReviewTile, BufferedImage> eldest) {
				return size() > tiles;
			}
		});
	}

	void repaint() {
		viewer.repaint();
	}

	/** The user's marks on a tile changed. */
	void marksChanged(ReviewTile tile) {
		ownVersion.incrementAndGet();
		own.remove(tile.key());
		repaint();
	}

	/** Tiles waiting to be read or being read. */
	int pending() {
		return requested.size();
	}

	boolean isStopped() {
		return stopped;
	}

	/** Drop the tiles waiting to be read, and read no more until {@link #resumeLoading()}. */
	void stopLoading() {
		stopped = true;
		queue.clear();
		requested.clear();
		notifyLoading();
	}

	void resumeLoading() {
		stopped = false;
		notifyLoading();
		repaint();
	}

	/** At most one call of {@link #loadingChanged} waits at a time, however many tiles arrive. */
	private void notifyLoading() {
		if (loadingChanged != null && loadingQueued.compareAndSet(false, true)) {
			Platform.runLater(() -> {
				loadingQueued.set(false);
				var listener = loadingChanged;
				if (listener != null)
					listener.run();
			});
		}
	}

	void close() {
		loadingChanged = null;
		pool.shutdownNow();
		cache.clear();
		largeCache.clear();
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
			lastDownsample = downsample;
			int col0 = Math.max(0, Math.floorDiv(bounds.x, review.tilePx));
			int row0 = Math.max(0, Math.floorDiv(bounds.y, review.tilePx));
			int col1 = Math.min(review.columns - 1, Math.floorDiv(bounds.x + bounds.width, review.tilePx));
			int row1 = Math.min(review.rows - 1, Math.floorDiv(bounds.y + bounds.height, review.tilePx));

			if (showProcessed && processedOpacity > 0)
				paintProcessed(g, downsample, col0, row0, col1, row1);
			if (showOutlines)
				paintOutlines(g, downsample, col0, row0, col1, row1);
			if (corrections != null)
				paintCorrections(g, downsample, col0, row0, col1, row1);
			if (selected != null) {
				g.setStroke(new BasicStroke((float)(6 * downsample)));
				g.setColor(Color.BLACK);
				g.drawRect(selected.x(), selected.y(), review.tilePx, review.tilePx);
				g.setStroke(new BasicStroke((float)(3 * downsample)));
				g.setColor(Color.YELLOW);
				g.drawRect(selected.x(), selected.y(), review.tilePx, review.tilePx);
			}
			if (curtain >= 0)
				paintCurtain(g, curtain);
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
			int x = curtainX(screen, curtain);
			g.clipRect(x, screen.y, screen.x + screen.width - x, screen.height);
			g.setTransform(toImage);
		}
		if (processedOpacity < 1)
			g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, (float)processedOpacity));
		g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
		BandPainter.paint(g, band -> paintTiles(band, downsample, col0, row0, col1, row1));
		g.dispose();
	}

	/**
	 * The line between the raw slide and the processed tiles, with a handle to drag it and a label on each side.
	 * Drawn whether or not processed tiles are shown, so the user always sees where the line is.
	 */
	static void paintCurtain(Graphics2D parent, double curtain) {
		var g = (Graphics2D)parent.create();
		try {
			// The viewer's buffers are as large as the viewer, so this paints in its pixels
			g.setTransform(new AffineTransform());
			g.setComposite(AlphaComposite.SrcOver);
			var screen = g.getClipBounds();
			if (screen == null)
				return;
			int x = curtainX(screen, curtain);
			g.setColor(Color.BLACK);
			g.fillRect(x - 2, screen.y, 4, screen.height);
			g.setColor(Color.WHITE);
			g.fillRect(x - 1, screen.y, 2, screen.height);

			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
			g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
			double cy = screen.y + screen.height / 2.0;
			int r = KNOB_PX;
			g.setColor(Color.WHITE);
			g.fillOval(x - r, (int)cy - r, 2 * r, 2 * r);
			g.setColor(Color.BLACK);
			g.setStroke(new BasicStroke(1.5f));
			g.drawOval(x - r, (int)cy - r, 2 * r, 2 * r);
			// Arrows to say it moves sideways
			var arrows = new Path2D.Double();
			for (int side : new int[] {-1, 1}) {
				arrows.moveTo(x + side * 2.5, cy - 4.5);
				arrows.lineTo(x + side * 8.5, cy);
				arrows.lineTo(x + side * 2.5, cy + 4.5);
				arrows.closePath();
			}
			g.fill(arrows);

			g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
			int top = screen.y + 10;
			label(g, "Raw", x - 10, top, true);
			label(g, "Processed", x + 10, top, false);
		} finally {
			g.dispose();
		}
	}

	/** White text on a dark box, ending ({@code right}) or starting at x. */
	private static void label(Graphics2D g, String text, int x, int top, boolean right) {
		var metrics = g.getFontMetrics();
		int w = metrics.stringWidth(text) + 12;
		int h = metrics.getHeight() + 4;
		int left = right ? x - w : x;
		g.setColor(new Color(0, 0, 0, 170));
		g.fill(new RoundRectangle2D.Double(left, top, w, h, 8, 8));
		g.setColor(Color.WHITE);
		g.drawString(text, left + 6, top + 2 + metrics.getAscent());
	}

	private void paintTiles(Graphics2D g, double downsample, int col0, int row0, int col1, int row1) {
		boolean detail = review.tilePx / downsample >= DETAIL_PX;
		boolean large = review.tilePx / downsample > SMALL_PX;
		int s = review.tilePx;
		int o = review.overviewTilePx();
		for (int row = row0; row <= row1; row++) {
			for (int col = col0; col <= col1; col++) {
				var tile = review.tileAt((col + 0.5) * s, (row + 0.5) * s);
				if (tile == null || !tile.hasImage() || !filter.shows(tile) || !g.hitClip(tile.x(), tile.y(), s, s))
					continue;
				boolean isOwn = mine && corrections != null && corrections.hasMask(tile);
				var img = isOwn ? own.get(tile.key()) : detail ? cache.get(tile) : null;
				if (isOwn && img == null)
					requestOwn(tile);
				if (large && largeTiles && !isOwn) {
					var full = largeCache.get(tile);
					if (full != null)
						img = full;
					else
						request(tile, true);
				}
				if (img != null) {
					g.drawImage(img, tile.x(), tile.y(), s, s, null);
				} else {
					g.drawImage(review.overview, tile.x(), tile.y(), tile.x() + s, tile.y() + s,
							col * o, row * o, (col + 1) * o, (row + 1) * o, null);
					if (detail && !isOwn)
						request(tile, large);
				}
			}
		}
	}

	/** Make the picture of a corrected tile. */
	private void requestOwn(ReviewTile tile) {
		if (stopped || pool.isShutdown() || !requested.add(tile))
			return;
		notifyLoading();
		int version = ownVersion.get();
		pool.execute(() -> {
			try {
				if (stopped || !onScreen(tile))
					return;
				var img = TileWindow.readCorrected(review, viewer.getServer(), tile, corrections);
				if (version == ownVersion.get())
					own.put(tile.key(), img != null ? img : review.readFinal(tile));
			} catch (IOException | RuntimeException e) {
				if (!pool.isShutdown())
					logger.warn("Could not show the corrected tile {}", tile.key(), e);
				// Not tried again until its marks change
				own.put(tile.key(), new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB));
			} finally {
				requested.remove(tile);
				notifyLoading();
				Platform.runLater(this::repaint);
			}
		});
	}

	/** Whether the tile is still where the viewer was painted last, at a size where its own picture is used. */
	private boolean onScreen(ReviewTile tile) {
		var region = lastRegion;
		return region == null || region.intersects(tile.x(), tile.y(), review.tilePx, review.tilePx);
	}

	/** The viewer clips to its own size, so the clip is what gives the width of the screen here. */
	private static int curtainX(Rectangle screen, double curtain) {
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
				var color = StatusColors.get(filter.decisions.status(tile));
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

	/** A green corner on the tiles the user checked. */
	private void paintCorrections(Graphics2D g, double downsample, int col0, int row0, int col1, int row1) {
		int s = review.tilePx;
		int size = (int)Math.min(14 * downsample, s / 2.0);
		for (int row = row0; row <= row1; row++) {
			for (int col = col0; col <= col1; col++) {
				var tile = review.tileAt((col + 0.5) * s, (row + 0.5) * s);
				if (tile == null || !filter.shows(tile) || !corrections.hasMask(tile))
					continue;
				g.setColor(new Color(0x00C060));
				int x = tile.x() + s;
				g.fillPolygon(new int[] {x - size, x, x}, new int[] {tile.y(), tile.y(), tile.y() + size}, 3);
			}
		}
	}

	/** Read a tile. {@code large}: also keep it at its own size if that is larger than {@link #SMALL_PX}. */
	private void request(ReviewTile tile, boolean large) {
		if (stopped || pool.isShutdown() || !requested.add(tile))
			return;
		notifyLoading();
		pool.execute(() -> {
			try {
				// Skip what has scrolled away, or is now too small to need more than the overview
				if (stopped || !onScreen(tile) || review.tilePx / lastDownsample < DETAIL_PX)
					return;
				var img = review.readFinal(tile);
				if (img.getWidth() > SMALL_PX) {
					largeTiles = true;
					if (large)
						largeCache.put(tile, img);
					img = TileWindow.scale(img, SMALL_PX);
				}
				cache.put(tile, img);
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
				notifyLoading();
			}
		});
	}

	/** The status of the tile, shown by QuPath with the cursor location. */
	@Override
	public String getLocationString(ImageData<BufferedImage> imageData, double x, double y, int z, int t) {
		var tile = review.tileAt(x, y);
		return tile == null || !filter.shows(tile) ? null : filter.decisions.status(tile);
	}

}
