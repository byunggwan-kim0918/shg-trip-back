#!/bin/sh
set -eu

target=$1
service=/usr/local/bin/valhalla_service
test "$("$service" --version)" = "3.9.3"
install -d "$target/lib"
install -m 755 "$service" "$target/service"
ldd "$service" > "$target/dependencies.txt"
if grep -q 'not found' "$target/dependencies.txt"; then
    cat "$target/dependencies.txt" >&2
    exit 1
fi
awk '$2 == "=>" && $3 ~ /^\// {print $3}' "$target/dependencies.txt" |
    while IFS= read -r library; do
        cp -L "$library" "$target/lib/"
    done
cp -L /lib/ld-linux-aarch64.so.1 "$target/lib/"
# Keep notices from the runtime packages shipped in the upstream image.
install -d "$target/notices"
for notice in /usr/share/doc/*/copyright; do
    package=${notice%/copyright}
    cp -L "$notice" "$target/notices/${package##*/}"
done
