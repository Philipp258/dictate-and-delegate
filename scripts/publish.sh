#!/bin/sh
# Builds, signs and publishes a release on GitHub, which the apps then offer as an update:
#   scripts/publish.sh android 3.3.0 55 notes.md   (tag v3.3.0: the APK and SHA256SUMS)
#   scripts/publish.sh desktop 2.0.0 notes.md      (tag mac-v2.0.0: Mac, Windows and Linux, with
#                                                   SHA256SUMS and its signature SHA256SUMS.sig)
# The tag says mac- for all three: Mac versions up to 1.2.0 look for nothing else.
# Plain versions only (no -beta): a normal release, marked latest. The apps update only to
# releases whose tag is v<x.y.z> or mac-v<x.y.z>, not pre-releases, and check each download
# against SHA256SUMS. Android needs .signing/ (see release.sh); the computers need DD_SIGNING_PEM and
# RCODESIGN, Windows and Linux docker (see desktop/README.md). DRAFT=1 leaves the release a draft, seen
# only by you. PACKAGES=<folder> takes desktop packages that were built and tried before. Run on the commit to release; it tags and pushes it.
# At the end the local files of the release go, compared with GitHub's first (after-release.js). Exit 3: it is out, but they are still here.
set -eu
cd "$(dirname "$0")/.."
platform=${1:-}
case "$platform" in
android)
    [ $# -eq 4 ] || { echo 'Usage: scripts/publish.sh android <version> <versionCode> <notes.md>' >&2; exit 1; }
    version=$2 code=$3 notes=$4 tag=v$2 ;;
desktop)
    [ $# -eq 3 ] || { echo 'Usage: scripts/publish.sh desktop <version> <notes.md>' >&2; exit 1; }
    version=$2 notes=$3 tag=mac-v$2 ;;
*)
    echo 'Usage: scripts/publish.sh android|desktop …' >&2; exit 1 ;;
esac
echo "$version" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+$' || { echo "Plain versions only (x.y.z), not $version" >&2; exit 1; }
[ -f "$notes" ] || { echo "No release notes at $notes" >&2; exit 1; }
[ -z "$(git status --porcelain)" ] || { echo 'Commit everything first: the release is built from HEAD.' >&2; exit 1; }

if [ "$platform" = android ]; then
    scripts/release.sh "$version" "$code"
    title="Dictate & Delegate $version"
    files="dist/Dictate-and-Delegate-$version.apk dist/SHA256SUMS"
else
    [ "$(node -p "require('./desktop/package.json').version")" = "$version" ] || { echo "desktop/package.json isn't $version" >&2; exit 1; }
    [ -n "${DD_SIGNING_PEM:-}" ] || { echo 'DD_SIGNING_PEM is missing: the updates would be refused.' >&2; exit 1; }
    out=dist/desktop-$version
    [ ! -e "$out" ] || { echo "$out is there already; remove it first." >&2; exit 1; }
    mkdir -p "$out"
    if [ -n "${PACKAGES:-}" ]; then
        # The very files that were tried. BUILT_FROM in there: git's hash of the desktop folder they were built from.
        [ "$(cat "$PACKAGES/BUILT_FROM")" = "$(git rev-parse HEAD:desktop)" ] || { echo "$PACKAGES was built from another state of desktop/" >&2; exit 1; }
        cp "$PACKAGES"/Dictate-and-Delegate-"$version"-* "$out"/
    else
        (cd desktop && node scripts/package.js --platform mac,windows,linux --arch arm64,x64 --dmg --out "../$out")
    fi
    (cd "$out" && sha256sum Dictate-and-Delegate-"$version"-* > SHA256SUMS)
    # Windows and Linux have no signature on the app itself: the app checks this one.
    openssl dgst -sha256 -sign "$DD_SIGNING_PEM" "$out/SHA256SUMS" | openssl base64 -A > "$out/SHA256SUMS.sig"
    node -e "const u=require('./desktop/src/core/updates.js'),f=require('fs');if(!u.signed(f.readFileSync('$out/SHA256SUMS'),f.readFileSync('$out/SHA256SUMS.sig','utf8')))throw Error('The app would refuse this SHA256SUMS.sig')"
    for f in mac-arm64.zip mac-x64.zip mac-arm64.dmg mac-x64.dmg \
        windows-x64-setup.exe windows-x64-portable.zip windows-arm64-setup.exe windows-arm64-portable.zip \
        linux-x64.AppImage linux-x64.deb linux-x64.rpm linux-x64.tar.gz linux-arm64.AppImage linux-arm64.deb linux-arm64.rpm linux-arm64.tar.gz; do
        [ -s "$out/Dictate-and-Delegate-$version-$f" ] || { echo "Missing: $f" >&2; exit 1; }
    done
    title="Dictate & Delegate $version for Mac, Windows and Linux"
    files="$out/*"
fi

git tag "$tag"
git push origin HEAD "$tag"
# A draft until every file is there: an app must never find half a release.
# shellcheck disable=SC2086
gh release create "$tag" --verify-tag --draft --title "$title" --notes-file "$notes" $files
[ -z "${DRAFT:-}" ] || exit 0
gh release edit "$tag" --draft=false --latest
# The release is out. Its files here are no longer needed once GitHub is seen to have the same ones.
if [ "$platform" = desktop ] && [ -n "${PACKAGES:-}" ]; then set -- "$PACKAGES"; else set --; fi
node scripts/after-release.js "$tag" "$@" || {
    echo "PUBLISHED: $tag is out, don't publish it again. But its local files are still here (why: above). Then: node scripts/after-release.js $tag $*" >&2
    exit 3
}
