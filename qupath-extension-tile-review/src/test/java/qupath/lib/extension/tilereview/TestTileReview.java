package qupath.lib.extension.tilereview;

import java.util.Arrays;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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

			var checks = TileWindow.checks(review, kept, null);
			var he = checks.stream().filter(c -> c.name().equals("H&E colour")).findFirst().orElseThrow();
			assertEquals("50%", he.value());
			assertEquals("\u2265 20%", he.limit());
			assertEquals(Boolean.TRUE, he.passed());
			assertTrue(TileWindow.why(kept, checks).startsWith("Passed"), TileWindow.why(kept, checks));
		}
	}

	@Test
	void refusesOtherFormats(@TempDir Path dir) throws IOException {
		write(dir, 2);
		assertThrows(IOException.class, () -> new SlideReview(dir));
	}

	@Test
	void todoList(@TempDir Path dir) throws IOException {
		assertNull(TodoList.read(dir));
		var file = dir.resolve(TodoList.FILE);
		// The first slide is done, and the second has a tile without an image
		Files.writeString(file, """
				slide,why,col,row
				done,red pen,3,4
				a,"blood",0,0
				a,fold,1,0

				b,fold,7,7
				""");
		Files.createDirectories(dir.resolve("corrections/done"));
		Files.createFile(dir.resolve("corrections/done/3_4.png"));
		var list = TodoList.read(dir);
		assertEquals("a", list.nextSlide());
		assertEquals("1 of 4 tiles done. 3 left on 2 slides, 2 of them on this one.", list.describe("a"));
		var folder = Files.createDirectory(dir.resolve("a"));
		write(folder, 1);
		try (var review = new SlideReview(folder)) {
			assertEquals(List.of("0_0"), list.tiles("a", review).stream().map(ReviewTile::key).toList());
			assertEquals(List.of(), list.tiles("other", review));
		}
		list.setDone("a", "0_0", true);
		list.setDone("a", "5_5", true); // not on the list
		assertEquals(1, list.left("a"));
		list.pass("a");
		assertEquals("b", list.nextSlide());
		list.setDone("b", "7_7", true);
		assertNull(list.nextSlide());
		assertTrue(list.describe("b").startsWith("3 of 4 tiles done. 1 left on 1 slide."), list.describe("b"));
		assertTrue(list.describe("b").endsWith("Slides: a"), list.describe("b"));

		Files.writeString(file, "slide,column\na,1\n");
		assertThrows(IOException.class, () -> TodoList.read(dir));
		Files.writeString(file, "slide,col,row\na,1,x\n");
		assertThrows(IOException.class, () -> TodoList.read(dir));
	}

	@Test
	void filters(@TempDir Path dir) throws IOException {
		write(dir, 1);
		try (var review = new SlideReview(dir)) {
			var kept = review.tiles.get(0);
			var background = review.tiles.get(1);
			var filter = new TileFilter();
			filter.decisions = new Decisions(review);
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
			assertFalse(corrections.hasMask(tile));
			var mask = new BufferedImage(224, 224, BufferedImage.TYPE_BYTE_GRAY);
			TileWindow.paintLine(mask, 10, 10, 50, 10, 3, 1);
			corrections.setMask(tile, mask);
			sample = corrections.sample();
			assertEquals(List.of(tile), sample, "Only tiles that depend on the marks");
			assertEquals(1, corrections.count());
		}
		write(dir, 1);
		try (var review = new SlideReview(dir)) {
			var corrections = new Corrections(folder, review);
			var tile = review.tiles.get(0);
			assertTrue(corrections.hasMask(tile));
			assertFalse(corrections.hasMask(review.tiles.get(1)));
			assertEquals(sample.stream().map(ReviewTile::key).toList(),
					corrections.sample().stream().map(ReviewTile::key).toList());
			var raster = corrections.readMask(tile).getRaster();
			assertEquals(1, raster.getSample(30, 10, 0));
			assertEquals(1, raster.getSample(30, 12, 0));
			assertEquals(0, raster.getSample(30, 14, 0));
			assertEquals(0, raster.getSample(60, 10, 0));
			corrections.setMask(tile, null);
			assertEquals(0, new Corrections(folder, review).count());
			assertNull(corrections.readMask(tile));
		}
		try (var files = Files.list(folder)) {
			assertEquals(1, files.count(), "No temporary files are left");
		}
	}

	@Test
	void oldAnswersAreNotLost(@TempDir Path dir) throws IOException {
		write(dir, 1);
		var file = Files.createDirectories(dir.resolve("c")).resolve("corrections.json");
		Files.writeString(file, """
				{"format": 1, "slide": "a.svs", "width": 1900, "height": 1000, "tile_px": 1000,
				 "sample": [{"col": 1, "row": 0, "stratum": "background: bright", "stratum_size": 1},
				            {"col": 0, "row": 0, "stratum": "kept", "stratum_size": 1}],
				 "tiles": [{"col": 0, "row": 0, "verdict": "keep", "time": "2026-12-01T00:00:00Z"}]}
				""");
		try (var review = new SlideReview(dir)) {
			var corrections = new Corrections(file.getParent(), review);
			var tile = review.tiles.get(0);
			assertEquals(List.of(tile), corrections.sample(), "Background is no longer checked");
			assertEquals(0, corrections.count(), "An answer without marks isn't a checked tile");
			corrections.setMask(tile, new BufferedImage(224, 224, BufferedImage.TYPE_BYTE_GRAY));
			var text = Files.readString(file);
			assertTrue(text.contains("\"verdict\": \"keep\"") && text.contains("2026-12-01T00:00:00Z"), text);
		}
	}

	@Test
	void marksDecideOnlyAboutTissue() {
		assertEquals("too little tissue", TileWindow.expected("kept", 0.2499, 0.25));
		assertEquals("kept", TileWindow.expected("too little tissue", 0.25, 0.25));
		assertEquals("blurred", TileWindow.expected("blurred", 0.9, 0.25));
		assertEquals("kept", TileWindow.expected("kept", 0.01, null));
	}

	/** A row of tiles with an image: status, tissue at 200 and at 220, and why else it would be dropped. */
	private static SlideReview reviewWithThresholds(Path dir) throws IOException {
		write(dir, 1);
		Files.writeString(dir.resolve("manifest.json"), """
				{"format": 1, "slide": "a.svs", "width": 6000, "height": 1000, "tile_px": 1000,
				 "image_px": 224, "columns": 6, "rows": 1,
				 "filters": {"min_tissue_after_masking": 0.25, "background_cutoff": 220},
				 "cutoffs": [200, 220], "otherwise": ["blurred"], "recolour": null,
				 "stain": {"rbc": "raw"}}
				""");
		Files.writeString(dir.resolve("tiles.csv"), """
				col,row,x,y,status,ink,rbc,glass,white,normalised,colour_change,tissue,tissue_200,tissue_220,otherwise
				0,0,0,0,kept,0,0,0.1,0.1,1.0,12.0,0.9,0.8,0.9,0.0
				1,0,1000,0,kept,0,0,0.7,0.7,1.0,12.0,0.3,0.2,0.3,0.0
				2,0,2000,0,too little tissue,0,0,0.8,0.8,1.0,12.0,0.2,0.1,0.2,0.0
				3,0,3000,0,too little tissue,0,0,0.8,0.8,1.0,12.0,0.2,0.1,0.2,1.0
				4,0,4000,0,blurred,0,0,0.5,0.5,1.0,12.0,0.5,0.4,0.5,1.0
				5,0,5000,0,background: bright,,,,,,,,,,
				""");
		return new SlideReview(dir);
	}

	private static List<String> statuses(Decisions decisions, SlideReview review) {
		return review.tiles.stream().map(decisions::status).toList();
	}

	@Test
	void otherThresholds(@TempDir Path dir) throws IOException {
		var low = "too little tissue";
		var background = "background: bright";
		try (var review = reviewWithThresholds(dir)) {
			var decisions = new Decisions(review);
			assertTrue(decisions.isConfig());
			assertEquals(review.tiles.stream().map(ReviewTile::status).toList(), statuses(decisions, review));
			decisions.setThresholds(0.15, 220);
			// Lowering it doesn't bring back a tile that is blurred too
			assertEquals(List.of("kept", "kept", "kept", "blurred", "blurred", background), statuses(decisions, review));
			assertEquals(2, decisions.changed());
			decisions.setThresholds(0.6, 220);
			assertEquals(List.of("kept", low, low, low, low, background), statuses(decisions, review));
			decisions.setThresholds(0.25, 200);
			assertEquals(List.of("kept", low, low, low, "blurred", background), statuses(decisions, review));
			assertEquals(1, decisions.counts().get("kept"));
			decisions.setThresholds(0.25, 220);
			assertEquals(0, decisions.changed());
		}
	}

	@Test
	void ownMarksChangeResultsOnlyInMine(@TempDir Path dir) throws IOException {
		try (var review = reviewWithThresholds(dir)) {
			var decisions = new Decisions(review);
			decisions.setCorrected(review.tiles.get(0), 0.1);
			decisions.setCorrected(review.tiles.get(4), 0.9);
			assertEquals("kept", decisions.status(review.tiles.get(0)));
			decisions.setMine(true);
			assertEquals("too little tissue", decisions.status(review.tiles.get(0)));
			assertEquals("kept", decisions.status(review.tiles.get(1)));
			assertEquals("blurred", decisions.status(review.tiles.get(4)), "Blur is up to the rules");
			decisions.setThresholds(0.05, 220);
			assertEquals("kept", decisions.status(review.tiles.get(0)));
			decisions.setThresholds(0.25, 220);
			decisions.setCorrected(review.tiles.get(0), null);
			assertEquals("kept", decisions.status(review.tiles.get(0)));
		}
	}

	@Test
	void recoloursLikeStamp() {
		// What STAMP's SlideMacenko makes of the same pixels
		var matrix = new double[][] {{0.96, 0.29, 0.32}, {-1.78, 2.09, 1.02}, {-0.14, 0.66, 0.39}};
		int[] raw = {0xC878A0, 0x5A286E, 0xFAFAFA, 0xB41E28};
		int[] expected = {0x923485, 0x2C0F3F, 0xFFFEF9, 0x390020};
		for (int i = 0; i < raw.length; i++) {
			int got = TileWindow.recolour(raw[i], matrix);
			for (int shift = 0; shift <= 16; shift += 8)
				assertEquals(expected[i] >> shift & 0xFF, got >> shift & 0xFF, 1);
		}
	}

	@Test
	void correctedTileChangesOnlyWhereTheMarksDo(@TempDir Path dir) throws IOException {
		try (var review = reviewWithThresholds(dir)) {
			var finalTile = new BufferedImage(224, 224, BufferedImage.TYPE_INT_RGB);
			var raw = new BufferedImage(224, 224, BufferedImage.TYPE_INT_RGB);
			for (int i = 0; i < 224 * 224; i++) {
				finalTile.setRGB(i % 224, i / 224, 0x800080);
				raw.setRGB(i % 224, i / 224, 0xC04040);
			}
			var rules = new BufferedImage(224, 224, BufferedImage.TYPE_BYTE_GRAY);
			rules.getRaster().setSample(0, 0, 0, Corrections.MASKED);
			rules.getRaster().setSample(1, 0, 0, Corrections.MASKED);
			finalTile.setRGB(0, 0, 0xFFFFFF);
			finalTile.setRGB(1, 0, 0xFFFFFF);
			var marks = new BufferedImage(224, 224, BufferedImage.TYPE_BYTE_GRAY);
			marks.getRaster().setSample(1, 0, 0, Corrections.MASKED);
			marks.getRaster().setSample(2, 0, 0, Corrections.MASKED);
			marks.getRaster().setSample(3, 0, 0, Corrections.BLOOD);
			var out = TileWindow.corrected(review, review.tiles.get(0), finalTile, raw, rules, marks);
			var row = new int[5];
			for (int x = 0; x < 5; x++)
				row[x] = out.getRGB(x, 0) & 0xFFFFFF;
			assertArrayEquals(new int[] {0xC04040, 0xFFFFFF, 0xFFFFFF, 0xC04040, 0x800080}, row);
		}
	}

	@Test
	void thinPenPaintsThePixelUnderTheMouse() {
		var mask = new BufferedImage(224, 224, BufferedImage.TYPE_BYTE_GRAY);
		TileWindow.paintLine(mask, 10.05, 20.95, 10.05, 20.95, 0.1, 1);
		assertEquals(1, mask.getRaster().getSample(10, 20, 0));
		assertEquals(0, mask.getRaster().getSample(9, 20, 0));
		assertEquals(0, mask.getRaster().getSample(10, 21, 0));
		TileWindow.paintLine(mask, 30, 30, 40, 37, 0.1, 1);
		int n = 0;
		for (int x = 30; x < 40; x++) {
			boolean found = false;
			for (int y = 0; y < 224; y++) {
				if (mask.getRaster().getSample(x, y, 0) == 1) {
					found = true;
					n++;
				}
			}
			assertTrue(found, "No gap at " + x);
		}
		assertTrue(n <= 20, "Stays thin: " + n);
		TileWindow.paintLine(mask, -5, -5, 230, 230, 0.1, 1);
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
	void everyKindOfNotTissueIsMasked() {
		var found = new BufferedImage(10, 1, BufferedImage.TYPE_BYTE_GRAY);
		var marks = new BufferedImage(10, 1, BufferedImage.TYPE_BYTE_GRAY);
		var kinds = new int[] {Corrections.MASKED, Corrections.BLACK_PEN, Corrections.COLOURED_PEN, Corrections.FOLD};
		for (int i = 0; i < kinds.length; i++) {
			marks.getRaster().setSample(i, 0, 0, kinds[i]);
			assertTrue(Corrections.isMasked(kinds[i]));
			assertEquals(TileWindow.Layer.MASKED, TileWindow.Layer.of(kinds[i], 0));
		}
		marks.getRaster().setSample(kinds.length, 0, 0, Corrections.BLOOD);
		assertFalse(Corrections.isMasked(Corrections.BLOOD));
		assertFalse(Corrections.isMasked(0));
		assertEquals(0.6, TileWindow.tissueShare(found, marks), 1e-9);
		// Each kind can be told apart on the picture
		assertEquals(kinds.length, Arrays.stream(kinds).map(TileWindow::maskColor).distinct().count());
	}

	@Test
	void filledTileMarksEverythingButGlass() {
		var found = new BufferedImage(2, 1, BufferedImage.TYPE_BYTE_GRAY);
		found.getRaster().setSample(1, 0, 0, SlideReview.GLASS);
		var marks = TileWindow.filled(found, Corrections.COLOURED_PEN);
		assertEquals(Corrections.COLOURED_PEN, marks.getRaster().getSample(0, 0, 0));
		assertEquals(0, marks.getRaster().getSample(1, 0, 0));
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

	@Test
	void slideFolder(@TempDir Path reviews) throws IOException {
		var folder = Files.createDirectory(reviews.resolve("a"));
		write(folder, 1);
		var old = reviews.resolve("corrections").resolve("a");
		var mask = new BufferedImage(224, 224, BufferedImage.TYPE_BYTE_GRAY);
		mask.getRaster().setSample(3, 0, 0, Corrections.BLOOD);
		try (var review = new SlideReview(folder)) {
			assertEquals(old, SlideFolder.marks(reviews, "a"));
			new Corrections(old, review).setMask(review.tileAt(0, 0), mask);
		}
		assertEquals(1, SlideFolder.convert(reviews));
		assertEquals(0, SlideFolder.convert(reviews));
		try (var files = Files.list(folder)) {
			assertEquals(List.of("my-work.zip", "tiling.zip"),
					files.map(f -> f.getFileName().toString()).sorted().toList());
		}
		assertTrue(Files.exists(reviews.resolve("corrections-before-converting/a/0_0.png")));

		var work = SlideFolder.marks(reviews, "a");
		assertEquals(folder.resolve("my-work.zip"), work);
		try (var review = new SlideReview(folder)) {
			var tile = review.tileAt(0, 0);
			assertEquals(2, review.tiles.size());
			assertEquals(224, review.readFinal(tile).getWidth());
			assertEquals(5, review.readMask(tile).getRaster().getSample(0, 0, 0));
			var corrections = new Corrections(work, review);
			assertEquals(1, corrections.count());
			assertEquals(Corrections.BLOOD, corrections.readMask(tile).getRaster().getSample(3, 0, 0));
			corrections.setMask(tile, null);
			assertEquals(0, new Corrections(work, review).count());
			// What was there before can be got back
			assertTrue(new SlideFolder.Marks(folder.resolve(SlideFolder.PREVIOUS_WORK)).names().contains("0_0.png"));
			corrections.setMask(tile, mask);
		}

		var copy = reviews.resolve("for-scoring");
		SlideFolder.unpackForScoring(reviews, copy);
		assertTrue(Files.exists(copy.resolve("corrections/a/corrections.json")));
		assertTrue(Files.exists(copy.resolve("corrections/a/0_0.png")));
		try (var zip = new java.util.zip.ZipFile(copy.resolve("a/masks.zip").toFile())) {
			assertTrue(zip.getEntry("0_0.png") != null);
		}

		// A new tiling replaces the old one, and leaves the marks alone
		write(folder, 1);
		var before = Files.readAllBytes(work);
		SlideFolder.pack(folder);
		assertFalse(Files.exists(folder.resolve("manifest.json")));
		assertArrayEquals(before, Files.readAllBytes(work));
	}

	@Test
	void flags(@TempDir Path reviews) throws IOException {
		var list = reviews.resolve(Flags.LIST);
		Files.writeString(list, "# Issues\n\nIntro.\n\n## Out of focus\n\n- A0001\n  - blurred\n\n## Other\n\n- A0009\n");
		assertEquals(list, Flags.list(reviews, ""));
		assertEquals(List.of("Out of focus", "Other"), Flags.types(list));
		var when = java.time.LocalDateTime.of(2026, 1, 2, 3, 4, 5);
		var flag = new Flags.Flag("Out of focus", "very soft", "ABC_A0003", new byte[] {1});
		Flags.add(reviews, "ABC_A0002", flag, list, when);
		assertEquals("# Issues\n\nIntro.\n\n## Out of focus\n\n- A0001\n  - blurred\n"
				+ "- A0002 and A0003 (flagged 2 Jan 2026)\n  - very soft\n"
				+ "  - Picture: ABC_A0002/pictures/2026-01-02_03-04-05.png\n\n## Other\n\n- A0009\n",
				Files.readString(list));
		assertEquals(List.of("Out of focus"), Flags.noted(reviews, "ABC_A0002"));
		assertTrue(Files.exists(reviews.resolve("ABC_A0002/pictures/2026-01-02_03-04-05.png")));
		// A type the list doesn't have yet gets its own heading
		Flags.add(reviews, "ABC_A0002", new Flags.Flag("Torn", "", "", null), list, when);
		assertTrue(Files.readString(list).endsWith("## Torn\n\n- A0002 (flagged 2 Jan 2026)\n"));
		assertEquals(List.of("Out of focus", "Torn"), Flags.noted(reviews, "ABC_A0002"));
		// A folder with only notes is not a review
		assertFalse(SlideFolder.hasReview(reviews.resolve("ABC_A0002")));
	}

	@Test
	void slideList(@TempDir Path dir) throws IOException {
		var reviews = Files.createDirectory(dir.resolve("reviews"));
		var slides = Files.createDirectory(dir.resolve("slides"));
		Files.createFile(slides.resolve("ABC_A0001.svs"));
		Files.createFile(slides.resolve("ABC_A0002.svs"));
		Files.createFile(slides.resolve("notes.txt"));
		var folder = Files.createDirectory(reviews.resolve("ABC_A0002"));
		write(folder, 1);
		var manifest = Files.readString(folder.resolve("manifest.json"));
		Files.writeString(folder.resolve("manifest.json"),
				manifest.replaceFirst("\\{", "{\"counts\": {\"kept\": 7}, "));
		SlideFolder.pack(folder);
		Files.writeString(reviews.resolve(SlideList.PATIENTS), "slide_id,label,patient_id,hospital\nA0002,1,12,North\n");
		Files.writeString(reviews.resolve(TodoList.FILE), "slide,col,row\nABC_A0002,0,0\n");
		Flags.add(reviews, "ABC_A0003", new Flags.Flag("Out of focus", "", "", null), null,
				java.time.LocalDateTime.of(2026, 1, 2, 3, 4));

		var list = SlideList.read(reviews, slides);
		assertEquals(List.of("ABC_A0001", "ABC_A0002", "ABC_A0003"), list.stream().map(SlideList.Entry::name).toList());
		assertFalse(list.get(0).reviewed());
		var second = list.get(1);
		assertEquals("North 12", second.patient());
		assertEquals(7, second.kept());
		assertEquals(1, second.listed());
		assertEquals(1, second.left());
		assertNull(list.get(2).file());
		assertEquals(List.of("Out of focus"), list.get(2).flags());
	}

	/** A classic TIFF like a small .svs: a tiled layer, a strip picture as a label is, and another tiled layer. */
	private static byte[] svs() {
		var b = java.nio.ByteBuffer.allocate(2000).order(java.nio.ByteOrder.LITTLE_ENDIAN);
		b.put((byte)'I').put((byte)'I').putShort((short)42).putInt(8);
		int at = 8;
		var descriptions = new String[] {"Aperio test 4x4|AppMag = 40|Filename = SECRET|MPP = 0.25|User = SECRET",
				"label SECRET", "Aperio test 2x2|Filename = SECRET"};
		for (int page = 0; page < 3; page++) {
			boolean tiled = page != 1;
			int n = tiled ? 4 : 2;
			int text = at + 2 + n * 12 + 4;
			var bytes = (descriptions[page] + "\0").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
			int data = text + bytes.length;
			int next = data + 3;
			b.position(at);
			b.putShort((short)n);
			b.putShort((short)270).putShort((short)2).putInt(bytes.length).putInt(text);
			if (tiled) {
				b.putShort((short)322).putShort((short)3).putInt(1).putInt(2);
				b.putShort((short)324).putShort((short)4).putInt(1).putInt(data);
				b.putShort((short)325).putShort((short)4).putInt(1).putInt(3);
			} else {
				b.putShort((short)273).putShort((short)4).putInt(1).putInt(data);
			}
			b.putInt(page == 2 ? 0 : next);
			b.put(text, bytes);
			b.put(data, new byte[] {(byte)(10 + page), 20, 30});
			at = next;
		}
		return java.util.Arrays.copyOf(b.array(), at);
	}

	@Test
	void stripsSlide(@TempDir Path dir) throws IOException {
		var from = Files.write(dir.resolve("a.svs"), svs());
		var to = dir.resolve("b.svs");
		SlideStripper.copy(from, to, () -> false);
		var copy = new String(Files.readAllBytes(to), java.nio.charset.StandardCharsets.ISO_8859_1);
		assertFalse(copy.contains("SECRET"), "Personal details are still there");
		assertTrue(copy.contains("Aperio test 4x4|AppMag = 40|MPP = 0.25"));
		assertTrue(copy.contains("\n\u0014\u001e"), "The first layer's tile");
		assertTrue(copy.contains("\u000c\u0014\u001e"), "The second layer's tile");
		assertFalse(Files.exists(dir.resolve("b.svs.part")));
		assertThrows(IOException.class, () -> SlideStripper.copy(dir.resolve("none.svs"), to, () -> false));
	}

	@Test
	void exportsDataset(@TempDir Path dir) throws IOException {
		var reviews = Files.createDirectory(dir.resolve("reviews"));
		var folder = Files.createDirectory(reviews.resolve("ABC_A0002"));
		write(folder, 1);
		var manifest = Files.readString(folder.resolve("manifest.json"));
		Files.writeString(folder.resolve("manifest.json"),
				manifest.replaceFirst("\\{", "{\"counts\": {\"kept\": 7}, "));
		var old = Files.createDirectories(reviews.resolve("corrections/ABC_A0002"));
		Files.write(old.resolve("0_0.png"), new byte[] {1, 2});
		Files.writeString(reviews.resolve(SlideList.PATIENTS), "slide_id,label,patient_id\nA0002,1,12\nA0009,0,99\n");
		Flags.add(reviews, "ABC_A0002", new Flags.Flag("Out of focus", "soft", "", null), null,
				java.time.LocalDateTime.of(2026, 1, 2, 3, 4));

		var entries = SlideList.read(reviews, null);
		var to = dir.resolve("out");
		var problems = DatasetExport.export(reviews, entries, to, null, () -> false, s -> {});
		assertEquals(1, problems.size(), "There is no slide file: " + problems);
		var slides = DatasetExport.slideFolders(to);
		assertEquals(to.resolve("slides"), slides);
		assertTrue(Files.exists(slides.resolve("ABC_A0002/tiling.zip")));
		assertTrue(new SlideFolder.Marks(slides.resolve("ABC_A0002/my-work.zip")).names().contains("0_0.png"));
		assertEquals("slide_id,patient_id\nA0002,12\n", Files.readString(slides.resolve(SlideList.PATIENTS)));
		assertTrue(Files.readString(to.resolve(Flags.LIST))
				.contains("## Out of focus\n\n- A0002 (flagged 2 Jan 2026)\n  - soft\n"));
		assertEquals(to.resolve(Flags.LIST), Flags.list(slides, ""));
		assertTrue(Files.exists(to.resolve("project.qpproj")));
		// What was changed in the dataset stays when exported to again
		assertFalse(Files.exists(slides.resolve("ABC_A0002/my-work.previous.zip")));
		new SlideFolder.Marks(slides.resolve("ABC_A0002/my-work.zip")).write("1_0.png", new byte[] {3});
		DatasetExport.export(reviews, entries, to, null, () -> false, s -> {});
		assertTrue(new SlideFolder.Marks(slides.resolve("ABC_A0002/my-work.zip")).names().contains("1_0.png"));
	}

	/** A picture of a slide with two pieces of tissue of different shapes and patterns. */
	private static BufferedImage tissue(double turn, boolean other) {
		var image = new BufferedImage(600, 600, BufferedImage.TYPE_INT_RGB);
		var g = image.createGraphics();
		g.setColor(java.awt.Color.WHITE);
		g.fillRect(0, 0, 600, 600);
		g.rotate(turn, 300, 300);
		g.setColor(new java.awt.Color(200, 90, 160));
		g.fillOval(150, 180, other ? 90 : 200, other ? 220 : 100);
		g.fillRect(330, 320, other ? 160 : 70, other ? 40 : 90);
		g.setColor(new java.awt.Color(90, 30, 110));
		g.fillOval(other ? 160 : 180, other ? 320 : 210, 40, 40);
		g.dispose();
		return image;
	}

	@Test
	void findsLookAlikes(@TempDir Path dir) throws IOException {
		var one = SlidePrint.of(tissue(0, false));
		var turned = SlidePrint.of(tissue(2.2, false));
		var different = SlidePrint.of(tissue(0, true));
		assertEquals(2, one.pieces().size());
		assertTrue(one.distance(turned) < 0.15, "Turned: " + one.distance(turned));
		assertTrue(one.distance(different) > 2 * one.distance(turned), "Different: " + one.distance(different));
		var shortlist = DuplicateFinder.shortlist(java.util.Map.of("a", one, "b", turned, "c", different), false);
		// The most alike pair comes first
		assertEquals("a", shortlist.getFirst().slide());
		assertEquals("b", shortlist.getFirst().other());

		Files.writeString(dir.resolve(DuplicateFinder.RESULTS),
				"slide,other,score,verdict,unlikeness\na,b,96,\"The same, or a \"\"copy\"\", by eye.\",0.010\n");
		var result = DuplicateFinder.read(dir).getFirst();
		assertEquals(96, result.score());
		assertEquals("The same, or a \"copy\", by eye.", result.verdict());
		assertEquals(0.01, result.unlikeness());
		Files.writeString(dir.resolve(DuplicateFinder.RESULTS), "a,b,,\"Not lined up.\",0.200\n");
		assertTrue(Double.isNaN(DuplicateFinder.read(dir).getFirst().score()));
	}

	@Test
	void preparesWhatIsMissing(@TempDir Path dir) throws IOException {
		var reviews = Files.createDirectory(dir.resolve("reviews"));
		var slides = Files.createDirectory(dir.resolve("slides"));
		for (var name : List.of("b.svs", "a.svs", "c.svs", "d.svs", "notes.txt"))
			Files.createFile(slides.resolve(name));
		var files = SlideList.slideFiles(slides);
		assertEquals(List.of("a", "b", "c", "d"), files.stream().map(SlideList::stem).toList());
		// Made by hand, so never remade
		write(Files.createDirectory(reviews.resolve("a")), 1);
		// Of the next two, only the one without a review
		assertEquals(List.of(slides.resolve("b.svs")), Preparer.wanted(reviews, files, "now", 2));
		var manifest = reviews.resolve("a/manifest.json");
		Files.writeString(manifest, Files.readString(manifest).replaceFirst("\\{", "{\"tag\": \"before\", "));
		assertEquals(files.subList(0, 2), Preparer.wanted(reviews, files, "now", 2));
		assertEquals(List.of(), Preparer.wanted(reviews, files, "before", 1));
	}

	@Test
	void stampFailuresAreExplained() {
		var stamp = java.nio.file.Path.of("STAMP");
		var missing = StampRunner.explain(stamp,
				"a.svs: failed: ModuleNotFoundError: No module named 'torchstain'\n1 slides failed: a.svs");
		org.junit.jupiter.api.Assertions.assertTrue(missing.contains("uv sync --inexact --extra stain"), missing);
		var other = StampRunner.explain(stamp, "a warning\na.svs: failed: ValueError: no tissue\n1 slides failed: a.svs");
		org.junit.jupiter.api.Assertions.assertTrue(other.contains("\nValueError: no tissue\n"), other);
		org.junit.jupiter.api.Assertions.assertFalse(other.contains("a warning"), other);
	}

}
