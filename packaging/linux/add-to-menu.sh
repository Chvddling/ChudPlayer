#!/bin/sh
# Adds ChudPlayer to your applications menu (run once from the ChudPlayer folder).
DIR="$(cd "$(dirname "$0")" && pwd)"
mkdir -p "$HOME/.local/share/applications"
cat > "$HOME/.local/share/applications/chudplayer.desktop" <<EOD
[Desktop Entry]
Type=Application
Name=ChudPlayer
Comment=YouTube, SoundCloud, Squidify and local music player
Exec="$DIR/bin/ChudPlayer"
Icon=$DIR/lib/ChudPlayer.png
Categories=AudioVideo;Audio;Player;
Terminal=false
EOD
chmod +x "$HOME/.local/share/applications/chudplayer.desktop"
echo "ChudPlayer added to the applications menu."
