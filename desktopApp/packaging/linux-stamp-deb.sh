#!/bin/sh
# Stamps a jpackage-built BitChord .deb with the fork's version line and injects
# it into the bundled launcher's config, since jpackage normalizes package
# versions to MAJOR.MINOR.BUILD and Compose validates them per format.
# Usage: linux-stamp-deb.sh <input.deb> <output.deb> <version>
set -eu

in="$1"
out="$2"
version="$3"
root="$(mktemp -d)"
trap 'rm -rf "$root"' EXIT

dpkg-deb -R "$in" "$root"

# A distro or Nix JDK yields a launcher that aborts inside its own teardown (JDK-8312488)
# or binaries bound to /nix/store paths that garbage collection removes.
command -v readelf >/dev/null || { echo "error: readelf (binutils) is required" >&2; exit 1; }
if readelf -d "$root/opt/bitmusic/lib/libapplauncher.so" | grep -q 'NEEDED.*libstdc++'; then
    echo "error: launcher links libstdc++ dynamically; package with a Temurin JDK" >&2
    exit 1
fi
leaked=$(find "$root/opt/bitmusic" -type f -exec sh -c '
    for file; do
        readelf -ld "$file" 2>/dev/null | grep -Eq "(interpreter|RPATH|RUNPATH).*/nix/store" && echo "$file"
    done' sh {} +) || true
if [ -n "$leaked" ]; then
    printf 'error: packaged binaries reference /nix/store:\n%s\n' "$leaked" >&2
    exit 1
fi
sed -i "s/^Version: .*/Version: $version/" "$root/DEBIAN/control"
# [Application] holds jvm-args in jpackage's cfg grammar. The build already bakes a
# -Dbitchord.version option in (from jvmArgs), and appending a second one left two
# conflicting lines whose winner depended on cfg parse order — rewrite every occurrence
# of the property instead, and add one only when none exists.
cfg="$root/opt/bitmusic/lib/app/BitMusic.cfg"
if grep -q -- "-Dbitchord.version=" "$cfg"; then
    sed -i "s|-Dbitchord.version=[^ ]*|-Dbitchord.version=$version|g" "$cfg"
else
    sed -i "/^\[Application\]/a app.options=-Dbitchord.version=$version" "$cfg"
fi

# Wrap the native binary so standard system libraries (like libGL, libX11, libstdc++)
# are found by the dynamic linker on all host environments.
bin="$root/opt/bitmusic/bin/BitMusic"
if [ -f "$bin" ] && [ ! -f "$root/opt/bitmusic/bin/BitMusic.bin" ]; then
    mv "$bin" "$root/opt/bitmusic/bin/BitMusic.bin"
    cat << 'EOF' > "$bin"
#!/bin/sh
export LD_LIBRARY_PATH="/opt/bitmusic/lib/app:/usr/lib/x86_64-linux-gnu:/lib/x86_64-linux-gnu${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
exec /opt/bitmusic/bin/BitMusic.bin "$@"
EOF
    chmod +x "$bin"
fi

# Package standard desktop icon theme files into /usr/share/icons and /usr/share/pixmaps
mkdir -p "$root/usr/share/pixmaps"
mkdir -p "$root/usr/share/icons/hicolor/scalable/apps"
mkdir -p "$root/usr/share/icons/hicolor/512x512/apps"
mkdir -p "$root/usr/share/icons/hicolor/256x256/apps"
mkdir -p "$root/usr/share/icons/hicolor/128x128/apps"
mkdir -p "$root/usr/share/icons/hicolor/48x48/apps"

if [ -f /usr/share/icons/hicolor/scalable/apps/bitmusic.svg ]; then
    cp /usr/share/icons/hicolor/scalable/apps/bitmusic.svg "$root/usr/share/icons/hicolor/scalable/apps/bitmusic.svg"
    cp /usr/share/icons/hicolor/scalable/apps/bitmusic.svg "$root/usr/share/icons/hicolor/scalable/apps/BitMusic.svg"
fi
for s in 48 128 256 512; do
    if [ -f "/usr/share/icons/hicolor/${s}x${s}/apps/bitmusic.png" ]; then
        cp "/usr/share/icons/hicolor/${s}x${s}/apps/bitmusic.png" "$root/usr/share/icons/hicolor/${s}x${s}/apps/bitmusic.png"
        cp "/usr/share/icons/hicolor/${s}x${s}/apps/bitmusic.png" "$root/usr/share/icons/hicolor/${s}x${s}/apps/BitMusic.png"
    fi
done
if [ -f /usr/share/pixmaps/bitmusic.png ]; then
    cp /usr/share/pixmaps/bitmusic.png "$root/usr/share/pixmaps/bitmusic.png"
    cp /usr/share/pixmaps/bitmusic.png "$root/usr/share/pixmaps/BitMusic.png"
fi

# jpackage ships Categories=Audio; a menu needs the whole multimedia family.
for desktop in "$root"/opt/bitmusic/lib/*.desktop; do
    sed -i "s/^Categories=.*/Categories=AudioVideo;Audio;Player;Multimedia;/" "$desktop"
    sed -i "s|^Icon=.*|Icon=bitmusic|" "$desktop"
    if ! grep -q "StartupWMClass" "$desktop"; then
        echo "StartupWMClass=BitMusic" >> "$desktop"
    fi
done
dpkg-deb -b "$root" "$out"
rm -rf "$root"
rm -rf "$root"
