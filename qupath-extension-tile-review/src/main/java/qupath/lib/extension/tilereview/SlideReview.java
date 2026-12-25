package qupath.lib.extension.tilereview;

import java.awt.image.BufferedImage;
import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;

import javax.imageio.ImageIO;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

/**
 * The review folder of one slide, as written by STAMP's scripts/export_tile_review.py.
 */
class SlideReview implements Closeable {

	static final int INK = 1;
	static final int RBC = 2;
	static final int GLASS = 4;

	private static final int FORMAT = 1;

	final Path folder;
	final String slide;
	final int width;
	final int height;
	final int tilePx;
	final int columns;
	final int rows;
	/** Identifies the code and settings the review was made with. Empty if it was made by hand. */
	final String tag;
	/** How the review differs from a real run, for the user to read. */
	final List<String> warnings = new ArrayList<>();
	final JsonObject filters;
	final JsonObject stain;
	/** Grey values from which a pixel can count as glass: tiles have a tissue_[cutoff] for each. Empty in older reviews. */
	final List<Integer> cutoffs = new ArrayList<>();
	/** Reasons to drop a tile with enough tissue. A tile's "otherwise" is a position in it, from 1, or 0 for none. */
	final List<String> otherwise = new ArrayList<>();
	/** Normalises the slide's optical densities (3 x 3), or null if that isn't known. */
	final double[][] recolour;
	/** Number of tiles per status, in the order they are listed. */
	final Map<String, Integer> counts = new LinkedHashMap<>();
	final List<ReviewTile> tiles;
	final BufferedImage overview;

	private final ReviewTile[] grid;
	/** The same file in a {@link SlideFolder}, where their names start with a folder. */
	private final ZipFile finals;
	private final ZipFile masks;
	private final String finalsFolder;
	private final String masksFolder;

	SlideReview(Path folder) throws IOException {
		this.folder = folder;
		// Loose files are newer than a packed tiling: they are what STAMP has just written
		boolean packed = !Files.exists(folder.resolve("manifest.json"))
				&& Files.exists(folder.resolve(SlideFolder.TILING));
		finalsFolder = packed ? "final/" : "";
		masksFolder = packed ? "masks/" : "";
		var tiling = packed ? new ZipFile(folder.resolve(SlideFolder.TILING).toFile()) : null;
		boolean opened = false;
		try {
			var manifest = new Gson().fromJson(text(tiling, "manifest.json"), JsonObject.class);
			int format = manifest.get("format").getAsInt();
			if (format != FORMAT)
				throw new IOException("Review format " + format + " is not supported (expected " + FORMAT + ")");
			slide = manifest.get("slide").getAsString();
			tag = manifest.has("tag") ? manifest.get("tag").getAsString() : "";
			if (manifest.has("warnings"))
				manifest.getAsJsonArray("warnings").forEach(w -> warnings.add(w.getAsString()));
			width = manifest.get("width").getAsInt();
			height = manifest.get("height").getAsInt();
			tilePx = manifest.get("tile_px").getAsInt();
			columns = manifest.get("columns").getAsInt();
			rows = manifest.get("rows").getAsInt();
			filters = manifest.getAsJsonObject("filters");
			stain = manifest.getAsJsonObject("stain");
			if (manifest.has("cutoffs"))
				manifest.getAsJsonArray("cutoffs").forEach(c -> cutoffs.add(c.getAsInt()));
			if (manifest.has("otherwise"))
				manifest.getAsJsonArray("otherwise").forEach(r -> otherwise.add(r.getAsString()));
			recolour = manifest.has("recolour") && manifest.get("recolour").isJsonArray()
					? new Gson().fromJson(manifest.get("recolour"), double[][].class) : null;

			grid = new ReviewTile[columns * rows];
			tiles = readTiles(text(tiling, "tiles.csv").lines().toList());
			for (var tile : tiles) {
				grid[tile.row() * columns + tile.col()] = tile;
				counts.merge(tile.status(), 1, Integer::sum);
			}
			if (packed) {
				overview = toRGB(read(tiling, "overview.png"));
				finals = tiling;
				masks = tiling;
			} else {
				overview = toRGB(ImageIO.read(folder.resolve("overview.png").toFile()));
				finals = new ZipFile(folder.resolve("final.zip").toFile());
				try {
					masks = new ZipFile(folder.resolve("masks.zip").toFile());
				} catch (IOException e) {
					finals.close();
					throw e;
				}
			}
			opened = true;
		} finally {
			if (!opened && tiling != null)
				tiling.close();
		}
	}

	/** A text file of the review, from the packed tiling or else from the folder. */
	private String text(ZipFile tiling, String name) throws IOException {
		if (tiling == null)
			return Files.readString(folder.resolve(name));
		var entry = tiling.getEntry(name);
		if (entry == null)
			throw new IOException(name + " is missing from " + tiling.getName());
		try (var stream = tiling.getInputStream(entry)) {
			return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	private List<ReviewTile> readTiles(List<String> lines) throws IOException {
		var header = lines.getFirst().split(",", -1);
		var tiles = new ArrayList<ReviewTile>(lines.size());
		for (var line : lines.subList(1, lines.size())) {
			var cells = line.split(",", -1);
			if (cells.length != header.length)
				throw new IOException("Unexpected row in the tiles of " + folder + ": " + line);
			var values = new HashMap<String, Double>();
			for (int i = 5; i < cells.length; i++) {
				// STAMP writes nan for what it can't measure, such as the sharpness of an almost empty tile
				if (!cells[i].isEmpty() && !cells[i].equalsIgnoreCase("nan"))
					values.put(header[i], Double.parseDouble(cells[i]));
			}
			tiles.add(new ReviewTile(Integer.parseInt(cells[0]), Integer.parseInt(cells[1]),
					Integer.parseInt(cells[2]), Integer.parseInt(cells[3]), cells[4], values));
		}
		return tiles;
	}

	/** The tile that contains a full-resolution pixel, or null outside the grid. */
	ReviewTile tileAt(double x, double y) {
		int col = (int)Math.floor(x / tilePx);
		int row = (int)Math.floor(y / tilePx);
		if (col < 0 || row < 0 || col >= columns || row >= rows)
			return null;
		return grid[row * columns + col];
	}

	/** Pixels per tile in {@link #overview}. */
	int overviewTilePx() {
		return overview.getWidth() / columns;
	}

	/** The tile as the model gets it. Safe to call from any thread. */
	BufferedImage readFinal(ReviewTile tile) throws IOException {
		return toRGB(read(finals, finalsFolder + tile.key() + ".jpg"));
	}

	/** One byte per pixel: the sum of {@link #INK}, {@link #RBC} and {@link #GLASS}. */
	BufferedImage readMask(ReviewTile tile) throws IOException {
		return read(masks, masksFolder + tile.key() + ".png");
	}

	private static BufferedImage read(ZipFile zip, String name) throws IOException {
		var entry = zip.getEntry(name);
		if (entry == null)
			throw new IOException(name + " is missing from " + zip.getName());
		try (var stream = zip.getInputStream(entry)) {
			return ImageIO.read(stream);
		}
	}

	static BufferedImage toRGB(BufferedImage img) {
		if (img.getType() == BufferedImage.TYPE_INT_RGB)
			return img;
		var out = new BufferedImage(img.getWidth(), img.getHeight(), BufferedImage.TYPE_INT_RGB);
		var g = out.createGraphics();
		g.drawImage(img, 0, 0, null);
		g.dispose();
		return out;
	}

	@Override
	public void close() throws IOException {
		finals.close();
		masks.close();
	}

}
