# Tile review

Compares a raw slide with what STAMP preprocessing made of it, tile by tile.

Start QuPath with `./gradlew run` and drag a slide into the window. That is all: the **Tile review** tab
finds the slide's review, or runs STAMP in the background to make it and then shows it. This needs no GPU.
A review is made again when the preprocessing code or the config has changed since.

The first start after a build is a few seconds slower, because it saves what makes later starts faster.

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

## Correcting the rules

In the tile window, say what **should** happen to the tile, whatever the rules did: `K` keep, or drop for
too little tissue (`1`, judged after masking) or blur (`2`); `U` unsure. The window then goes to the next tile; `Backspace` goes back to the last one
answered, and the arrow keys move without answering. Click a small picture to see that step large, or hold
`Space` to see the raw tile.

Nothing else is a reason to drop a tile: ink, folds and debris should be marked as **not tissue** (`N`), which is
masked, and **blood** (`R`) is kept but left out of the stain normalisation. **Filtering** shows what is marked: yellow is masked, green is blood and blue is glass.
You can draw on any of the large pictures; once you do, the marks are outlined there too. The
wand (`W`) is chosen at first: like QuPath's own, it selects what looks alike around the mouse as you click or
drag. There is also a pen (`P`) and an eraser (`E`). The right button always erases, scrolling changes the size, `Ctrl+Z` undoes,
and `M` confirms marks that are already right. Everything is saved at once, in `corrections/` in the reviews folder.
Making a review again doesn't change it. Back this folder up: unlike the reviews, it can't be made again.

**Check random tiles** goes through a few tiles of every result, with the rules' decision hidden until you answer.
**Score the rules** reports how often the rules are wrong on all corrected slides. Its rates use only the random
check, because tiles you correct while browsing were picked for looking wrong.

To score other rules against the same answers, export the slides with another config and run, in STAMP:

```
python scripts/score_tile_rules.py --reviews new-reviews/ --corrections ~/tile-reviews/corrections
```
