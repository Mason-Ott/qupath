# Tile review

Compares a raw slide with what STAMP preprocessing made of it, tile by tile.

Start QuPath with `./gradlew run` and drag a slide into the window. That is all: the **Tile review** tab
finds the slide's review, or runs STAMP in the background to make it and then shows it. This needs no GPU.
A review is made again when the preprocessing code or the config has changed since.

The first start after a build is a few seconds slower, because it saves what makes later starts faster.

It looks for the STAMP repository (installed with `uv sync --extra stain`) in and next to your home folder and QuPath's
folder, and uses its `docs/tile-quality-config.yaml`. Under **Settings** you can choose another STAMP folder,
config, stain reference image, or place for the reviews (`~/tile-reviews`), or stop reviews being made by
themselves. If the config's stain reference isn't on this computer, the tiles are shown without stain
normalisation, with a button to choose the image. STAMP's `scripts/save_stain_reference.py` saves the numbers it
needs from that image in the repository, so other computers don't need the image.

Colour slides without an image type are set to H&E, so QuPath doesn't ask. To prepare many slides at once:

```
python scripts/export_tile_review.py --config cfg.yaml --out-dir ~/tile-reviews --all
```

Under **View**, compare the processed tiles with the slide below them: **Raw** shows the slide alone, **Processed** the tiles
over it, and **Split** the raw slide left of a line and the processed tiles right of it: drag the line or its handle.
The `` ` `` key switches to the raw slide and back. **Fade** makes the processed tiles see-through. Sharp tile
pictures load as you zoom in; **Stop** leaves the ones not loaded yet blurry, and **Load** goes on. **Tiles by result** has a count per result, and hides or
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

## Slide list

**Slides** on the toolbar opens a table of every slide in the slides folder and the reviews folder: its patient, whether
it has a review, how many tiles were kept and checked, how many on `to-check.csv` are left, and its flags. Search it,
show only some (such as the flagged ones), sort by any column, and double-click a slide to open it.

Patients come from `patients.csv` in the reviews folder, a table with the columns `slide_id` and `patient_id`, and
optionally `hospital`.

## Exporting a dataset

In the slide list, **Export selected...** (select with Ctrl or Shift and click) or **Export all...** makes a folder to
give to someone else: `project.qpproj`, `slides.csv`, `ISSUES_BY_TYPE.md`, and under `slides/` a folder per slide with
the slide, `tiling.zip`, `my-work.zip`, `notes.md` and pictures. They open the project in QuPath with this extension;
the tab then uses the dataset's own tiling, marks and flags, and their changes are saved in it.

The slides are copied at full detail without the original file names, user names, label or overview photos: only the
tissue's layers and the scanner, date, magnification and pixel size. Only `.svs` slides can be copied that way; others
are left out and listed. The patients' table only has `slide_id`, `patient_id` and `hospital`, for the exported slides.
The whole list of issues is included only if you tick it, as it says things about other slides too.

Exporting into the same folder again goes on where it stopped, replaces the tiling, and leaves the marks and notes
there as they are. Allow about half a minute per GB from a network drive.

## Finding duplicates

**Duplicates...** in the slide list opens the pairs of slides that look like each other. **Search all slides** first
describes each slide's pieces of tissue (their size and how their darkness is spread, which turning or mirroring doesn't
change), pairs each slide with the few that look most like it, and compares those pairs as the Compare slides tab does.
It takes hours for hundreds of slides, and goes on where it stopped. Results are kept in `duplicates.csv`, and the
descriptions in `slide-prints.json`, in the reviews folder. Double-click a pair to compare the two slides.

It finds copies and second scans reliably. It often misses other sections of the same tissue: their outlines differ too
much for them to be paired. **Wider search** compares pairs that look less alike too, which finds more of those and
takes several times as long. Even then, a pair that isn't listed may still be of the same specimen.

## Preparing ahead

While a slide is open, the reviews of the next 3 slides are made in the background if they are missing or out of date:
those on `to-check.csv` first, then the next ones by name. Change the number, or turn it off with 0, under
**Settings**. Nothing is prepared with less than 5 GB free.

## Flagging a slide

**Flag slide** on the toolbar notes what is wrong with the open slide: a type, a note, a second slide (filled in when
comparing) and a picture of the view. It is written to `notes.md` in the slide's folder, and under the type's heading in
`ISSUES_BY_TYPE.md` if that file is in or beside the reviews folder, or chosen with **Settings > Issues list...**. The
types offered are that file's `##` headings. The list as it was before the last flag is kept in
`ISSUES_BY_TYPE.md.bak`.

## Slide folders

Each slide has one folder in the reviews folder, with its latest tiling in `tiling.zip`, replaced each time the
review is made again, and your marks in `my-work.zip`, which a new review never touches. `my-work.previous.zip` holds the
marks as they were before the last round of changes: rename it to `my-work.zip` to undo them.

Reviews made before this, or by the export script, are five loose files with the marks in `corrections/`. They are
still read. **Settings > Make slide folders** turns them into slide folders, keeping the old marks in
`corrections-before-converting/`.

## Correcting the rules

In the tile window, correct what is **marked**; there is no need to say whether to keep the tile. Mark **black pen**
(`B`), **coloured pen** (`C`), **folds** (`F`) and **other** things that are not tissue, such as debris and fibres
(`N`): all are masked. Blood is tissue and needs no mark. What the rules mask shows as
"other" until you paint it as something else. Versions of this extension without these kinds read black pen, coloured
pen and fold marks as tissue, so update them before opening such marks. Whether the tile should be kept follows from how much tissue your marks leave, compared with
`min_tissue_after_masking` in the config, and shows as you draw. Blurred tiles stay dropped, whatever you mark.

A tile opens on the rules' marks. `Enter` (or `M`) there says the rules are right and saves their marks as yours. If
they aren't, start drawing to fix them: your marks start as the rules'. Or press `X` first to mark the tile from nothing.
`Enter` then saves your marks. The button says which
it will do. A tile you checked before opens on your marks. `Enter` goes to the next tile; `Backspace` goes back to the
last one. The up and down arrow keys move without checking the tile. Checked tiles get a green corner on the slide.

**Tiles to check**: with a file `to-check.csv` in the reviews folder (columns `slide`, `col` and `row`, the slide without
its extension), the tab shows how many of those tiles are done, and **Go through them** opens them one by one. `Enter`
goes on to the next, and after the last one of a slide the next slide opens by itself. A comparison of two slides is closed first. The slides must be in the folder
of the slide opened last. Stop at any time: it goes on where you left off.

- **Zoom**: scroll, or `+` and `-`; `0` shows the whole tile. Drag with the move tool (`H`) to move, or with any
  tool with the middle button or `Ctrl`.
  Far in, a grid shows the single pixels of the marks.
- **Tools**: the wand (`W`) is chosen at first: like QuPath's own, it selects what looks alike around the mouse as you
  click or drag. There is also a pen (`P`) and an eraser (`E`), and the right button always erases. `Ctrl` and
  scrolling changes the size, which is a size on screen: zoomed in, the tools are finer. `Ctrl+Z` undoes.
- **Pictures**: the large one, where you draw, shows **Raw** or **Final**; the left and right arrow keys switch.
  What is masked is outlined on both, in the colour of its kind, and the tissue under it stays visible. `X` switches
  between the rules' marks and yours. Holding `V` hides the outlines and holding `Space` shows the raw tile.
  Below it, a bar and its key show how much of the tile is what, then the final
  tiles of the rules and of your marks: click one to see it large.
- **Around this tile**: on the right, the 5 by 5 tiles around it or the whole slide, with a box on the tile.
- **Why**: on the right, the result, why in one sentence, and every check with a limit: its value, a bar with a mark
  at the limit, and a tick or cross. Measurements without a limit are listed below them.
- **Fixing**: drag on the picture to draw. **Copy rules** starts your marks from what the rules marked,
  **Clear all** removes yours, and **Fill tile** marks all tissue as the chosen kind, such as a tile that is
  lightly tinted with pen all over.

Everything is saved at once, in the slide's `my-work.zip` (or `corrections/` in the old layout). Back the marks up:
unlike the reviews, they can't be made again.

**Check random tiles** goes through a few tiles that were kept and a few with too little tissue.
**Score the rules** reports how often the rules are wrong on all corrected slides. Its rates use only the random
check, because tiles you correct while browsing were picked for looking wrong. Tiles dropped for another reason, such
as blur or background, are not checked.

To score other rules against the same marks, export the slides with another config and run, in STAMP:

```
python scripts/score_tile_rules.py --reviews new-reviews/ --corrections ~/tile-reviews/corrections
```

## Focused view

**Tile review** and **Compare** buttons at the start of the toolbar open their tabs, which come first among the tabs.
**Focused view** (on by default, at the end of the toolbar) shows only what is used to look at slides: the Project and
Image tabs besides these two, and on the toolbar the side panel, move, brightness/contrast, zoom, show annotations and
detections, the viewer menu (overview, scale bar, counting grid), log and preferences. Turn it off to show all of
QuPath again; nothing is taken out, and the menus are as they were.

## Comparing two slides

Drag a slide onto the **right half** of the viewer to compare it with the slide there; onto the left half it replaces
it, as usual. The viewer shows which half does what while you drag. **Compare with another slide...** in the **Compare
slides** tab does the same. The tile review is off while two slides are compared, and comes back when the other slide
is closed.

The second slide opens next to the first, and its tissue is found on the first: anywhere on the slide, turned by any
angle or mirrored, piece of tissue by piece. From then on, moving or zooming either slide moves the other to the same
place of the tissue, turned the same way, and a yellow cross shows where the mouse is on the other slide. Each
viewer shows its slide's name at the top. If they don't
line up by themselves, turn off **Linked**, move one slide by hand until both show the same place, and turn it on
again; this also fixes a line-up that is a little off. Dropping another slide on either viewer puts it in place of that
slide, and the two are lined up again.

Zoomed in, the slides line up to a fraction of a pixel where the cells are the same. The pieces are fitted at 4 µm per
pixel, which leaves them a few full-resolution pixels off (up to about 15 on one pair), and a second scan is also
stretched a little here and there. So around where you look, the same cells are found on both slides at full
resolution, every 256 pixels, and the linked view and the cross move to that exact place a moment later. On a slide
scanned twice this left under 0.15 pixel. Two scans don't share their pixel grid, so the middle of a pixel on one can
rightly be on the edge of a pixel on the other. Where the cells differ (another section) or there is only glass, the
fit of the piece is used.

**Layout** puts the slides **Side by side** or **Top and bottom**. **Auto** picks whichever shows them larger in the
window: if the two slides have about the same shape, by their shape (wide slides go one above the other); if not, by
the shape of the tissue they share once lined up; if they don't line up, side by side. The layout goes back to how it
was when the other slide is closed. Whenever the viewers move (the comparison starts, the layout changes, or the
other slide is closed), the slides are shown whole again; once lined up, the first shows all of both and the second
follows. A following slide never goes past its own edge.

Slides are taken as mirrored only if the outlines fit clearly better mirrored (by 0.1): a section is seldom turned
over, and other tissue can fit a little better mirrored by chance. A mirrored slide can't be shown mirrored, so moving
on one goes the other way on the other. A piece whose stain doesn't fit once lined up (under 0.15, as with other
tissue), or that the fit would stretch, is placed by the outline alone.

Two files with the same image (the same size, and every square of tissue compared at full resolution the same pixel
for pixel) are lined up exactly and score 100: "the same scan". Measured, they would come out a little under, as the
pictures compared are resampled; a slide scanned twice scores about 96.

**Copy details** copies the score, what it means, the rows below and the scan details as text (the scan details with
tabs between the columns, to paste into a spreadsheet), with the last "Same section here?" result.

**How alike** gives a score out of 100 and what it most likely means, with what it is made of:

- **Layout**: where one slide's tissue lies on the other, how far it is turned, mirrored or not, in how many pieces, and
  how much of each slide's tissue was lined up.
- **Tissue structure**: how alike the outline of the tissue (20 of the 100) and the glands (30) are once lined up.
- **Stain colour**: how far apart the haematoxylin and eosin colours are, and how strong each is. Slides stained in
  the same lab are alike whatever the tissue, so this counts for 10 only.
- **Cells**: the cells compared at 12 places spread over the tissue both share (40).
- **Scan details**: size, pixel size, magnification, scanner and when it was scanned, from the slide files. File names
  in the files' descriptions are never shown.

On three pairs of slides: one slide scanned twice scored 96 ("the same section"), two sections of one block 40 ("the
same tissue, but another section"), and two different polyps 24 ("probably different tissue"). The same section
scanned twice has cells over 0.9 alike, another section under 0.1. Few pairs were measured, so treat the numbers as a
guide.

**Same section here?** compares the cells in the middle of the view and around it. **Close the other slide** goes back
to one viewer.
