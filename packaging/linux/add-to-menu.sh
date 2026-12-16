#!/bin/sh
# Adds ChudTunes to your applications menu (run once from the ChudTunes folder).
DIR="$(cd "$(dirname "$0")" && pwd)"
mkdir -p "$HOME/.local/share/applications"
cat > "$HOME/.local/share/applications/chudtunes.desktop" <<EOD
[Desktop Entry]
Type=Application
Name=ChudTunes
Comment=YouTube, SoundCloud, Squidify and local music player
Exec="$DIR/bin/ChudTunes"
Icon=$DIR/lib/ChudTunes.png
Categories=AudioVideo;Audio;Player;
Terminal=false
EOD
chmod +x "$HOME/.local/share/applications/chudtunes.desktop"
echo "ChudTunes added to the applications menu."
