# Tile review

Compares a raw slide with what STAMP preprocessing made of it, tile by tile.

1. In the STAMP repository, export the slides with the config of the run:

   ```
   python scripts/export_tile_review.py --config cfg.yaml --out-dir review/ --all
   ```

   This needs no GPU. It writes one folder per slide.
2. Start QuPath with `./gradlew run`, open the slide, and choose `review/` in the **Tile review** tab.
   QuPath remembers the folder, and finds the review of each slide you open by its file name.

**Compare** the processed tiles with the slide below them: drag the curtain, fade them, or hold the
button (or the `` ` `` key) to see the raw slide. **Tiles by result** has a count per result, and hides or
shows those tiles. **Only tiles with any of these** narrows them down to tiles with ink, red blood cells,
and so on. With the Move tool, click a tile to see every step side by side; the arrow keys go to the
next and previous tile shown.
