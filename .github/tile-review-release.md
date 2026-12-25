QuPath with the Tile review extension. This is an unofficial build of a fork, not a release of the QuPath project.

Nothing needs installing first. No slides or data are included. An app missing from the files below couldn't be built
this time.

| Computer | File | To start |
|---|---|---|
| Linux | `...-Linux.tar.xz` | Unpack, then run `QuPath/bin/QuPath`. `QuPath/add-to-menu.sh` adds it to the applications menu. |
| Windows | `...-Windows.zip` | Unzip, then open the `QuPath-...exe` in the folder (not the one marked console). Extract it all first: don't run it from inside the zip. |
| Mac (M1 or later) | `...-Mac-AppleSilicon.zip` | Unzip, then open the app. |
| Mac (Intel) | `...-Mac-Intel.zip` | Unzip, then open the app. |

The app is not signed, so the first time:
- **Windows** may say it protected your PC: choose **More info**, then **Run anyway**.
- **Mac** will refuse to open it: go to **System Settings > Privacy & Security** and choose **Open Anyway**.

To open a dataset that was shared with you: **File > Project > Open project...** and choose its `project.qpproj`.
Making new tile reviews needs STAMP as well; looking at and correcting existing ones does not.

## Installing STAMP, to make reviews

Install it in your home folder, where the app finds it. It is a large download (several GB). No GPU is needed.

Windows, in PowerShell (close it and open it again after the first two lines):

    winget install Git.Git
    winget install astral-sh.uv
    cd $HOME
    git clone -b feature/average-stain-target https://github.com/Mason-Ott/STAMP.git
    cd STAMP
    uv sync

Linux, in a terminal:

    sudo apt install -y git curl
    curl -LsSf https://astral.sh/uv/install.sh | sh
    source ~/.local/bin/env
    cd ~
    git clone -b feature/average-stain-target https://github.com/Mason-Ott/STAMP.git
    cd STAMP
    uv sync

Then start the app and drag in a slide: its review is made by itself.
