#!/bin/sh
set -eu
cd "$(dirname "$0")"
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
mkdir "$stage/guest" "$stage/guest-launcher"
# Keep caches, local artifacts and unrelated files outside the Docker build context.
for file in Dockerfile.program guest/runner.py guest/studio_egress.py guest-launcher/requirements.txt guest-launcher/pom.xml; do
    test -f "$file" && test ! -L "$file" || exit 1
    cp "$file" "$stage/$file"
done
CGO_ENABLED=0 GOOS=linux GOARCH="${GOARCH:-amd64}" go build -trimpath -o "$stage/launch" guest-launcher/main.go
for lang in shell python node java; do
    docker build "$@" --target "$lang" -t "studio-program-$lang:local" -f "$stage/Dockerfile.program" "$stage"
    docker image inspect --format '{{.Id}} {{index .Config.Labels "studio.program"}}' "studio-program-$lang:local"
done
