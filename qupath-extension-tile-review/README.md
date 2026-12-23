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
and so on. With the Move tool, click a tile to see every step side by side. The left and
right arrow keys change the step; up and down go to the previous and next tile shown.

**Rules / Mine** (`X`, on the slide and in the tile window) switches between what the settings do and the same with your
corrected marks: the results, the counts and the pictures of the corrected tiles. The stain isn't estimated again for
your version, so only pixels you marked differently change.

**Try other thresholds** shows which tiles would be kept with another least share of tissue
(`min_tissue_after_masking`) or another brightness from which a pixel is glass (`background_cutoff`). Tiles change
colour as you move a slider; untick a result to hide its tiles. Nothing is saved: put the value you like in the config.
The brightness slider needs a review made by a STAMP version that measures it. Tiles STAMP's tiler skipped as
background have no image, so they stay dropped at any threshold.

## Correcting the rules

In the tile window, correct what is **marked**; there is no need to say whether to keep the tile. Mark ink, folds
and debris as **not tissue** (`N`), which is masked, and **blood** (`R`), which is kept but left out of the stain
normalisation. Whether the tile should be kept follows from how much tissue your marks leave, compared with
`min_tissue_after_masking` in the config, and shows as you draw. Blurred tiles stay dropped, whatever you mark.

`Enter` (or `M`) says the marks are right, changed or not, and goes to the next tile; `Backspace` goes back to the
last one. The up and down arrow keys move without checking the tile. Checked tiles get a green corner on the slide.

**Tiles to check**: with a file `to-check.csv` in the reviews folder (columns `slide`, `col` and `row`, the slide without
its extension), the tab shows how many of those tiles are done, and **Go through them** opens them one by one. `Enter`
goes on to the next, and after the last one of a slide the next slide opens by itself. The slides must be in the folder
of the slide opened last. Stop at any time: it goes on where you left off.

- **Zoom**: scroll, or `+` and `-`; `0` shows the whole tile. Drag with the move tool (`H`) to move, or with any
  tool with the middle button or `Ctrl`.
  Far in, a grid shows the single pixels of the marks.
- **Tools**: the wand (`W`) is chosen at first: like QuPath's own, it selects what looks alike around the mouse as you
  click or drag. There is also a pen (`P`) and an eraser (`E`), and the right button always erases. `Ctrl` and
  scrolling changes the size, which is a size on screen: zoomed in, the tools are finer. `Ctrl+Z` undoes.
- **Pictures**: click a small picture, or use the left and right arrow keys, to see that step large. Hold `Space` to see the raw tile. **Filtering** shows
  what is marked: yellow is masked, green is blood and blue is glass. You can draw on any of them; once you do, the
  marks are outlined there too.

Everything is saved at once, in `corrections/` in the reviews folder. Making a review again doesn't change it. Back
this folder up: unlike the reviews, it can't be made again.

**Check random tiles** goes through a few tiles that were kept and a few with too little tissue.
**Score the rules** reports how often the rules are wrong on all corrected slides. Its rates use only the random
check, because tiles you correct while browsing were picked for looking wrong. Tiles dropped for another reason, such
as blur or background, are not checked.

To score other rules against the same marks, export the slides with another config and run, in STAMP:

```
python scripts/score_tile_rules.py --reviews new-reviews/ --corrections ~/tile-reviews/corrections
```
