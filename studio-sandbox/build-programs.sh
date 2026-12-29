#!/bin/sh
set -eu
cd "$(dirname "$0")"

# The guest includes the x86-64 dynamic loader, glibc libraries and native wheels.
fail() { printf '%s\n' "$1" >&2; exit 1; }
case "${GOOS:-linux}/${GOARCH:-amd64}:${DOCKER_DEFAULT_PLATFORM:-linux/amd64}" in
    linux/amd64:linux/amd64) ;;
    *) fail "Only linux/amd64 program images are supported" ;;
esac
context=
if [ "${1:-}" = --prepare-context ]; then
    [ "$#" = 2 ] && [ -n "$2" ] || fail "Expected a new context directory"
    context=$2
    shift 2
fi
for arg in "$@"; do
    case "$arg" in
        --no-cache|--pull|--progress=plain|--progress=auto) ;;
        *) fail "Supported options: --no-cache, --pull, --progress=plain or --prepare-context DIR" ;;
    esac
done

stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
mkdir "$stage/guest" "$stage/guest-launcher" "$stage/notices" "$stage/notices/go"
# Do not send the checkout, credentials or build caches to the builder.
for file in Dockerfile.program guest/runner.py guest/studio_egress.py \
    guest-launcher/requirements.txt guest-launcher/requirements.lock guest-launcher/pom.xml \
    guest-launcher/package.json guest-launcher/package-lock.json guest-launcher/exceljs.test.cjs \
    guest-launcher/java-libraries.sha256 \
    guest-launcher/inventory.py guest-launcher/saxes-LICENSE.txt; do
    test -f "$file" && test ! -L "$file" || fail "Invalid program build input"
    cp "$file" "$stage/$file"
done
curves=../studio-deploy/notices/licenses/curves.txt
test -f "$curves" && test ! -L "$curves" || fail "Missing curvesapi license"
cp "$curves" "$stage/guest-launcher/curvesapi-LICENSE.txt"
test -f ../LICENSE && test ! -L ../LICENSE || fail "Missing project license"
cp ../LICENSE "$stage/notices/LICENSE"
test -f guest-launcher/IMAGES.md && test ! -L guest-launcher/IMAGES.md || fail "Missing image notices"
cp guest-launcher/IMAGES.md "$stage/notices/"
test -f guest-launcher/main.go && test ! -L guest-launcher/main.go || fail "Missing launcher"
export GOENV=off GOWORK=off GOTOOLCHAIN=local GOFLAGS='' CGO_ENABLED=0 GOOS=linux GOARCH=amd64 GOAMD64=v1
test "$(go env GOVERSION)" = go1.26.10 || fail "Use Go 1.26.10 to build the launcher"
goroot=$(go env GOROOT)
cp "$goroot/LICENSE" "$goroot/PATENTS" "$stage/notices/go/"
go list -deps -f '{{.ImportPath}}' guest-launcher/main.go > "$stage/notices/go/packages.txt"
go build -buildvcs=false -trimpath -o "$stage/launch" guest-launcher/main.go
(cd "$stage" && go version -m launch > notices/go/build.txt)
# Build contexts may come from private checkouts. Guest code and notices must be readable by uid 10001.
chmod -R a+rX "$stage/notices" "$stage/guest"
chmod 755 "$stage/launch"
if [ -n "$context" ]; then
    mkdir -- "$context"
    cp -R "$stage/." "$context/"
    exit 0
fi
for lang in shell python node java; do
    tag="studio-program-$lang:local"
    docker build "$@" --platform=linux/amd64 --target "$lang" -t "$tag" -f "$stage/Dockerfile.program" "$stage"
    actual=$(docker image inspect --format '{{.Os}}/{{.Architecture}} {{index .Config.Labels "studio.program"}}' "$tag")
    test "$actual" = "linux/amd64 $lang" || fail "Unexpected image platform or program label"
    docker image inspect --format '{{.Id}} {{index .Config.Labels "studio.program"}}' "$tag"
done
