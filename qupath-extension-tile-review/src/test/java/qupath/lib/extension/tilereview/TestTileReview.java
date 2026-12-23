package qupath.lib.extension.tilereview;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TestTileReview {

	/** Two columns, one row: a kept tile with ink, and background. */
	private static void write(Path dir, int format) throws IOException {
		Files.writeString(dir.resolve("manifest.json"), """
				{"format": %d, "slide": "a.svs", "width": 1900, "height": 1000, "tile_px": 1000,
				 "image_px": 224, "columns": 2, "rows": 1,
				 "filters": {"mask_background": false, "min_he_fraction": 0.2, "max_white": null, "tile_quality": null},
				 "stain": {"rbc": "raw"}}
				""".formatted(format));
		Files.writeString(dir.resolve("tiles.csv"), """
				col,row,x,y,status,ink,rbc,glass,white,normalised,colour_change,he_fraction,texture
				0,0,0,0,kept,0.25,0.02,0.1,0.3,1.0,12.0,0.5,nan
				1,0,1000,0,background: bright,,,,,,,,
				""");
		ImageIO.write(new BufferedImage(64, 32, BufferedImage.TYPE_3BYTE_BGR), "png", dir.resolve("overview.png").toFile());
		writeZip(dir.resolve("final.zip"), "0_0.jpg", "jpg", BufferedImage.TYPE_3BYTE_BGR);
		writeZip(dir.resolve("masks.zip"), "0_0.png", "png", BufferedImage.TYPE_BYTE_GRAY);
	}

	private static void writeZip(Path file, String name, String format, int type) throws IOException {
		try (var zip = new ZipOutputStream(Files.newOutputStream(file))) {
			zip.putNextEntry(new ZipEntry(name));
			var img = new BufferedImage(224, 224, type);
			if (type == BufferedImage.TYPE_BYTE_GRAY)
				img.getRaster().setSample(0, 0, 0, SlideReview.INK | SlideReview.GLASS);
			ImageIO.write(img, format, zip);
		}
	}

	@Test
	void readsReview(@TempDir Path dir) throws IOException {
		write(dir, 1);
		try (var review = new SlideReview(dir)) {
			assertEquals(2, review.tiles.size());
			assertEquals(1, review.counts.get("kept"));
			assertEquals(32, review.overviewTilePx());
			var kept = review.tileAt(999.9, 10);
			assertEquals("kept", kept.status());
			assertTrue(kept.hasImage());
			assertEquals("background: bright", review.tileAt(1000, 10).status());
			assertFalse(review.tileAt(1000, 10).hasImage());
			assertNull(review.tileAt(-1, 10));
			assertNull(review.tileAt(10, 1000));
			assertEquals(224, review.readFinal(kept).getWidth());
			// The bits must come through as written, without any colour conversion
			assertEquals(5, review.readMask(kept).getRaster().getSample(0, 0, 0));
			assertEquals(0, review.readMask(kept).getRaster().getSample(1, 0, 0));

			var text = TileWindow.describe(review, kept);
			assertTrue(text.contains("Ink set to white: 25.0%"), text);
			assertTrue(text.contains("H&E colour: 50.0% (at least 20.0%)"), text);
		}
	}

	@Test
	void refusesOtherFormats(@TempDir Path dir) throws IOException {
		write(dir, 2);
		assertThrows(IOException.class, () -> new SlideReview(dir));
	}

	@Test
	void filters(@TempDir Path dir) throws IOException {
		write(dir, 1);
		try (var review = new SlideReview(dir)) {
			var kept = review.tiles.get(0);
			var background = review.tiles.get(1);
			var filter = new TileFilter();
			assertFalse(filter.shows(kept));
			filter.statuses.add("kept");
			filter.statuses.add("background: bright");
			assertTrue(filter.shows(kept));
			assertTrue(filter.shows(background));
			filter.changes.add(TileFilter.Change.INK);
			assertTrue(filter.shows(kept));
			assertFalse(filter.shows(background));
			filter.changes.clear();
			// Background was never processed, which is not the same as "not normalised"
			filter.changes.add(TileFilter.Change.NOT_NORMALISED);
			assertFalse(filter.shows(kept));
			assertFalse(filter.shows(background));
		}
	}

	@Test
	void tagChangesWithCodeAndConfig(@TempDir Path stamp) throws IOException {
		var code = Files.createDirectories(stamp.resolve("src/stamp/preprocessing")).resolve("a.py");
		Files.createDirectories(stamp.resolve("scripts"));
		Files.writeString(stamp.resolve("scripts/export_tile_review.py"), "");
		var config = Files.writeString(stamp.resolve("c.yaml"), "a: 1");
		Files.writeString(code, "x = 1");
		var setup = new StampRunner.Setup(stamp, config, null);
		var tag = setup.tag();
		assertEquals(tag, setup.tag());
		Files.writeString(config, "a: 2");
		var changedConfig = setup.tag();
		assertFalse(tag.equals(changedConfig));
		Files.writeString(code, "x = 2");
		assertFalse(changedConfig.equals(setup.tag()));
	}

	@Test
	void correctionsSurviveANewReview(@TempDir Path dir) throws IOException {
		var folder = dir.resolve("corrections/a");
		write(dir, 1);
		List<ReviewTile> sample;
		try (var review = new SlideReview(dir)) {
			var corrections = new Corrections(folder, review);
			assertFalse(Files.exists(folder), "Looking must not write anything");
			var tile = review.tiles.get(0);
			corrections.set(tile, new Corrections.Answer(Corrections.Verdict.DROP, "blurred"));
			var mask = new BufferedImage(224, 224, BufferedImage.TYPE_BYTE_GRAY);
			TileWindow.paintLine(mask, 10, 10, 50, 10, 3, 1);
			corrections.setMask(tile, mask);
			sample = corrections.sample();
			assertEquals(2, sample.size());
		}
		write(dir, 1);
		try (var review = new SlideReview(dir)) {
			var corrections = new Corrections(folder, review);
			var tile = review.tiles.get(0);
			assertEquals(new Corrections.Answer(Corrections.Verdict.DROP, "blurred"), corrections.get(tile));
			assertNull(corrections.get(review.tiles.get(1)));
			assertEquals(sample.stream().map(ReviewTile::key).toList(),
					corrections.sample().stream().map(ReviewTile::key).toList());
			var raster = corrections.readMask(tile).getRaster();
			assertEquals(1, raster.getSample(30, 10, 0));
			assertEquals(1, raster.getSample(30, 12, 0));
			assertEquals(0, raster.getSample(30, 14, 0));
			assertEquals(0, raster.getSample(60, 10, 0));
			corrections.set(tile, null);
			corrections.setMask(tile, null);
			assertNull(new Corrections(folder, review).get(tile));
			assertNull(corrections.readMask(tile));
		}
		try (var files = Files.list(folder)) {
			assertEquals(1, files.count(), "No temporary files are left");
		}
	}

	@Test
	void unusableCorrectionsAreRefused(@TempDir Path dir) throws IOException {
		write(dir, 1);
		var file = Files.createDirectories(dir.resolve("c")).resolve("corrections.json");
		try (var review = new SlideReview(dir)) {
			for (var text : List.of("", "{broken", "{\"format\": 1, \"width\": 1900, \"height\": 1000, \"tile_px\": 500}")) {
				Files.writeString(file, text);
				assertThrows(IOException.class, () -> new Corrections(file.getParent(), review));
				assertEquals(text, Files.readString(file));
			}
		}
	}

	@Test
	void wandSelectsWhatLooksAlike() {
		var raw = new BufferedImage(448, 448, BufferedImage.TYPE_INT_RGB);
		var g = raw.createGraphics();
		g.setColor(java.awt.Color.PINK);
		g.fillRect(0, 0, 448, 448);
		g.setColor(java.awt.Color.BLUE);
		g.fillRect(100, 0, 40, 448);
		g.fillRect(180, 0, 40, 448);
		g.dispose();
		var mask = new BufferedImage(224, 224, BufferedImage.TYPE_BYTE_GRAY);
		var raster = mask.getRaster();
		var wand = new Wand(raw);
		wand.select(120, 200, 60, mask, 1);
		assertEquals(1, raster.getSample(60, 100, 0));
		assertEquals(1, raster.getSample(60, 80, 0));
		assertEquals(1, raster.getSample(52, 100, 0), "Close to the edge of the ink");
		assertEquals(0, raster.getSample(45, 100, 0), "Not the tissue next to it");
		assertEquals(0, raster.getSample(100, 100, 0), "Not ink that isn't connected");
		assertEquals(0, raster.getSample(60, 60, 0), "Not outside the circle");
		wand.select(120, 200, 60, mask, 0);
		assertEquals(0, raster.getSample(60, 100, 0));
		wand.select(-5, 200, 60, mask, 1);
		wand.select(448, 200, 60, mask, 1);
	}

	@Test
	void tissueShareCountsBloodButNotMaskOrGlass() {
		var found = new BufferedImage(10, 10, BufferedImage.TYPE_BYTE_GRAY);
		var marks = new BufferedImage(10, 10, BufferedImage.TYPE_BYTE_GRAY);
		for (int i = 0; i < 10; i++) {
			found.getRaster().setSample(i, 0, 0, SlideReview.GLASS);
			marks.getRaster().setSample(i, 0, 0, Corrections.MASKED); // already glass: not counted twice
			marks.getRaster().setSample(i, 1, 0, Corrections.MASKED);
			marks.getRaster().setSample(i, 2, 0, Corrections.BLOOD);
		}
		assertEquals(0.9, TileWindow.tissueShare(found, null), 1e-9);
		assertEquals(0.8, TileWindow.tissueShare(found, marks), 1e-9);
	}

}
