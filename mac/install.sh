#!/bin/sh
# Install the ClipSync daemon for the current user on macOS.
#
#   sh install.sh
#
# It copies the daemon into ~/Library/Application Support/ClipSync, creates its
# self-signed certificate, points it at a relay, and installs a launchd agent so
# it starts at login and restarts if it dies. It does not create a key: the
# daemon pairs with a phone and shows a code.

set -eu

RELAY="${CLIPSYNC_RELAY:-https://clip.dmpilot.org}"
APP_DIR="$HOME/Library/Application Support/ClipSync"
PLIST="$HOME/Library/LaunchAgents/dev.clipsync.daemon.plist"
LABEL="dev.clipsync.daemon"
HERE="$(cd "$(dirname "$0")" && pwd)"

command -v python3 >/dev/null || {
    echo "python3 is required; it ships with the Xcode Command Line Tools." >&2
    exit 1
}

mkdir -p "$APP_DIR" "$HOME/Library/LaunchAgents"
cp "$HERE/clipsync.py" "$HERE/clipsync_crypto.py" "$APP_DIR/"
chmod +x "$APP_DIR/clipsync.py"

python3 "$APP_DIR/clipsync.py" --set-relay "$RELAY" >/dev/null
CODE="$(python3 "$APP_DIR/clipsync.py" --init)"
echo "Mac LAN code: $CODE (only used by the old LAN transport)"

cat > "$PLIST" <<PLIST_EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>Label</key>
    <string>$LABEL</string>
    <key>ProgramArguments</key>
    <array>
        <string>/usr/bin/python3</string>
        <string>$APP_DIR/clipsync.py</string>
    </array>
    <key>RunAtLoad</key>
    <true/>
    <key>KeepAlive</key>
    <true/>
    <key>StandardOutPath</key>
    <string>$APP_DIR/clipsync.log</string>
    <key>StandardErrorPath</key>
    <string>$APP_DIR/clipsync.log</string>
</dict>
</plist>
PLIST_EOF

launchctl unload "$PLIST" 2>/dev/null || true
launchctl load "$PLIST"

sleep 2
echo
echo "Installed and running. Log: $APP_DIR/clipsync.log"
echo
echo "To pair a phone, run:"
echo "  python3 \"$APP_DIR/clipsync.py\" --pair"
echo "and type the eight-character code it prints into ClipSync on the phone."
