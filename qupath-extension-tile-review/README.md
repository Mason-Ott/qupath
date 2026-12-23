# Tile review

Compares a raw slide with what STAMP preprocessing made of it, tile by tile.

Start QuPath with `./gradlew run` and drag a slide into the window. That is all: the **Tile review** tab
finds the slide's review, or runs STAMP in the background to make it and then shows it. This needs no GPU.
A review is made again when the preprocessing code or the config has changed since.

It looks for the STAMP repository (installed with `uv sync`) in and next to your home folder and QuPath's
folder, and uses its `docs/tile-quality-config.yaml`. Under **Settings** you can choose another STAMP folder,
config, stain reference image, or place for the reviews (`~/tile-reviews`), or stop reviews being made by
themselves. If the config's stain reference isn't on this computer, the tiles are shown without stain
normalisation, with a button to choose the image. STAMP's `scripts/save_stain_reference.py` saves the numbers it
needs from that image in the repository, so other computers don't need the image.

Colour slides without an image type are set to H&E, so QuPath doesn't ask. To prepare many slides at once:

```
python scripts/export_tile_review.py --config cfg.yaml --out-dir ~/tile-reviews --all
```

**Compare** the processed tiles with the slide below them: drag the curtain, fade them, or hold the
button (or the `` ` `` key) to see the raw slide. **Tiles by result** has a count per result, and hides or
shows those tiles. **Only tiles with any of these** narrows them down to tiles with ink, red blood cells,
and so on. With the Move tool, click a tile to see every step side by side; the arrow keys go to the
next and previous tile shown.
