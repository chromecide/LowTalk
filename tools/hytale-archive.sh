#!/usr/bin/env bash
#
# Keep a copy of each Hytale build before the launcher overwrites it.
#
# The launcher installs into .../game/latest and replaces it in place, so the moment a new version lands the old
# server jar and its 3.2GB Assets.zip are gone. That matters twice over: an API diff is the only way to tell a
# quiet patch from a breaking one, and a mod built against a version nobody can install again cannot be tested.
#
# Run it after any update (or on a schedule). It is idempotent: a version already archived and intact is skipped,
# so running it twice costs a checksum, not a copy.
#
#   hytale-archive.sh                 archive both channels, then prune
#   hytale-archive.sh --list          show what is archived
#   hytale-archive.sh --keep 6        keep the 6 newest full archives per channel (default 4; jar-only ones stay)
#   hytale-archive.sh --jars-only     skip Assets.zip (for a quick catch-up)
#   hytale-archive.sh --backfill      also pull older server jars out of the Gradle cache
#   hytale-archive.sh --from-maven    also fetch every server jar the Maven repository still offers
#   hytale-archive.sh --dry-run       say what it would do and do nothing
#
set -euo pipefail

INSTALL_ROOT="$HOME/Library/Application Support/Hytale/install"
ARCHIVE="${HYTALE_ARCHIVE:-$HOME/hytale-archive}"
GRADLE_CACHE="$HOME/.gradle/caches/modules-2/files-2.1/com.hypixel.hytale/Server"
# Same repository hytale-check-versions.sh asks, and the same override, so the two agree about what exists.
MAVEN_BASE="${HYTALE_MAVEN:-https://maven.hytale.com}"
MAVEN_PATH="com/hypixel/hytale/Server"
CHANNELS=(release pre-release)

KEEP=4
JARS_ONLY=0
BACKFILL=0
FROM_MAVEN=0
# Whether --keep was asked for, rather than defaulted. A fetch that is pruned on the way out is a wasted
# download, so --from-maven leaves the archive alone unless a keep count was named.
KEEP_SET=0
DRY_RUN=0
LIST_ONLY=0
# Refuse to start a copy that would leave the disk under this much room.
MIN_FREE_GB=20

die() { printf 'error: %s\n' "$*" >&2; exit 1; }
say() { printf '%s\n' "$*"; }
run() { if [ "$DRY_RUN" = 1 ]; then printf '  would: %s\n' "$*"; else "$@"; fi; }

while [ $# -gt 0 ]; do
    case "$1" in
        --keep)      KEEP="${2:-}"; [ -n "$KEEP" ] || die "--keep needs a number"; KEEP_SET=1; shift 2 ;;
        --jars-only) JARS_ONLY=1; shift ;;
        --backfill)  BACKFILL=1; shift ;;
        --from-maven) FROM_MAVEN=1; shift ;;
        --dry-run)   DRY_RUN=1; shift ;;
        --list)      LIST_ONLY=1; shift ;;
        -h|--help)   sed -n '2,19p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *)           die "unknown option: $1" ;;
    esac
done

case "$KEEP" in ''|*[!0-9]*) die "--keep must be a whole number, got '$KEEP'" ;; esac
[ "$KEEP" -ge 1 ] || die "--keep must be at least 1"

# The version a server jar reports, straight from its own manifest. Nothing else is authoritative: the launcher
# directory is always called "latest", whatever is in it.
jar_field() {
    unzip -p "$1" META-INF/MANIFEST.MF 2>/dev/null \
        | tr -d '\r' \
        | awk -v k="$2" -F': ' '$1==k {print $2; exit}'
}

free_gb() { df -g "$1" 2>/dev/null | awk 'NR==2 {print $4}'; }

archived_versions() {  # channel
    local dir="$ARCHIVE/$1"
    [ -d "$dir" ] || return 0
    find "$dir" -mindepth 1 -maxdepth 1 -type d -exec basename {} \; 2>/dev/null | sort -V
}

list_archive() {
    local total
    for channel in "${CHANNELS[@]}"; do
        say "$channel:"
        local found=0
        while IFS= read -r v; do
            [ -n "$v" ] || continue
            found=1
            local d="$ARCHIVE/$channel/$v" size rev
            size=$(du -sh "$d" 2>/dev/null | cut -f1)
            rev=$(awk -F': ' '/^revision/{print substr($2,1,8)}' "$d/info.txt" 2>/dev/null)
            local assets="jar only"
            [ -f "$d/Assets.zip" ] && assets="with assets"
            printf '  %-18s %6s  %-12s %s\n' "$v" "$size" "$assets" "$rev"
        done < <(archived_versions "$channel")
        [ "$found" = 1 ] || say "  (nothing archived)"
    done
    if [ -d "$ARCHIVE" ]; then
        total=$(du -sh "$ARCHIVE" 2>/dev/null | cut -f1)
        say ""
        say "total: ${total:-0} in $ARCHIVE"
    fi
}

# Copy to a temporary name and move into place, so an interrupted copy never looks like a finished archive.
copy_into() {  # src dest
    local src="$1" dest="$2" tmp="$2.partial"
    run rm -f "$tmp"
    run cp "$src" "$tmp"
    run mv "$tmp" "$dest"
}

verify() {  # src dest -> 0 when identical
    [ -f "$2" ] || return 1
    local a b
    a=$(shasum -a 256 "$1" | cut -d' ' -f1)
    b=$(shasum -a 256 "$2" | cut -d' ' -f1)
    [ "$a" = "$b" ]
}

archive_channel() {  # channel
    local channel="$1"
    local latest="$INSTALL_ROOT/$channel/package/game/latest"
    local jar="$latest/Server/HytaleServer.jar"
    local assets="$latest/Assets.zip"

    if [ ! -f "$jar" ]; then
        say "$channel: no server jar installed, skipping"
        return 0
    fi

    local version revision
    version=$(jar_field "$jar" Implementation-Version)
    revision=$(jar_field "$jar" Implementation-Revision-Id)
    [ -n "$version" ] || die "$channel: could not read a version out of $jar"

    local dest="$ARCHIVE/$channel/$version"
    local want_assets=1
    { [ "$JARS_ONLY" = 1 ] || [ ! -f "$assets" ]; } && want_assets=0

    # Already done? Check the bytes, not just the directory: a half-finished copy must not pass for a good one.
    if [ -f "$dest/HytaleServer.jar" ] && verify "$jar" "$dest/HytaleServer.jar"; then
        if [ "$want_assets" = 0 ] || { [ -f "$dest/Assets.zip" ] && [ "$(stat -f%z "$assets")" = "$(stat -f%z "$dest/Assets.zip")" ]; }; then
            say "$channel $version: already archived"
            return 0
        fi
    fi

    local need_gb=1
    [ "$want_assets" = 1 ] && need_gb=$(( ($(stat -f%z "$assets") / 1073741824) + 1 ))
    local have_gb
    have_gb=$(free_gb "$HOME")
    if [ -n "$have_gb" ] && [ "$have_gb" -lt $((need_gb + MIN_FREE_GB)) ]; then
        die "$channel $version: needs ~${need_gb}GB and only ${have_gb}GB free (keeping ${MIN_FREE_GB}GB spare). Prune with --keep."
    fi

    say "$channel $version: archiving${want_assets:+ }$([ "$want_assets" = 1 ] && echo 'jar + assets' || echo 'jar')"
    run mkdir -p "$dest"
    copy_into "$jar" "$dest/HytaleServer.jar"
    [ "$want_assets" = 1 ] && copy_into "$assets" "$dest/Assets.zip"

    if [ "$DRY_RUN" = 0 ]; then
        unzip -p "$jar" META-INF/MANIFEST.MF > "$dest/MANIFEST.MF" 2>/dev/null || true
        {
            echo "channel:  $channel"
            echo "version:  $version"
            echo "revision: $revision"
            echo "archived: $(date '+%Y-%m-%d %H:%M:%S %z')"
            echo "jar:      $(shasum -a 256 "$dest/HytaleServer.jar" | cut -d' ' -f1)"
            [ -f "$dest/Assets.zip" ] && echo "assets:   $(shasum -a 256 "$dest/Assets.zip" | cut -d' ' -f1)"
        } > "$dest/info.txt"
        verify "$jar" "$dest/HytaleServer.jar" || die "$channel $version: the archived jar does not match the original"
    fi
    say "$channel $version: done"
}

# Server jars Gradle happened to keep. Their assets are already gone, so these are jar-only by nature: enough to
# diff an API, not enough to run.
backfill_from_gradle_cache() {
    [ -d "$GRADLE_CACHE" ] || { say "backfill: no Gradle cache at $GRADLE_CACHE"; return 0; }
    local jar version channel dest
    while IFS= read -r jar; do
        version=$(jar_field "$jar" Implementation-Version)
        [ -n "$version" ] || continue
        case "$version" in *pre*) channel=pre-release ;; *) channel=release ;; esac
        dest="$ARCHIVE/$channel/$version"
        if [ -f "$dest/HytaleServer.jar" ]; then continue; fi
        say "backfill $channel $version: jar only (its assets are gone)"
        run mkdir -p "$dest"
        copy_into "$jar" "$dest/HytaleServer.jar"
        if [ "$DRY_RUN" = 0 ]; then
            unzip -p "$jar" META-INF/MANIFEST.MF > "$dest/MANIFEST.MF" 2>/dev/null || true
            {
                echo "channel:  $channel"
                echo "version:  $version"
                echo "revision: $(jar_field "$jar" Implementation-Revision-Id)"
                echo "archived: $(date '+%Y-%m-%d %H:%M:%S %z') (backfilled from the Gradle cache)"
                echo "jar:      $(shasum -a 256 "$dest/HytaleServer.jar" | cut -d' ' -f1)"
                echo "assets:   not archived - overwritten before this archive existed"
            } > "$dest/info.txt"
        fi
    done < <(find "$GRADLE_CACHE" -name "*.jar" ! -name "*sources*" 2>/dev/null)
}

# Every server jar the Maven repository still offers. This is the only way back to a build the launcher has
# already replaced -- but the repository keeps a handful of versions per channel and prunes the rest, so what it
# offers today is not what it offered last month, and a version missing from both here and the archive is gone
# for good. Jar only: Maven publishes no Assets.zip, so these can be diffed but not run.
fetch_from_maven() {  # channel
    local channel="$1"
    local meta="$MAVEN_BASE/$channel/$MAVEN_PATH/maven-metadata.xml"
    local xml
    if ! xml=$(curl -fsS --max-time 30 "$meta" 2>/dev/null); then
        say "maven $channel: could not read $meta, skipping"
        return 0
    fi

    local -a offered=()
    while IFS= read -r v; do [ -n "$v" ] && offered+=("$v"); done < <(
        printf '%s' "$xml" | grep -o '<version>[^<]*</version>' | sed 's/<[^>]*>//g'
    )
    [ "${#offered[@]}" -gt 0 ] || { say "maven $channel: the repository lists no versions"; return 0; }
    say "maven $channel: offers ${#offered[@]} version(s): ${offered[*]}"

    local version url tmp dest real
    for version in "${offered[@]}"; do
        # Skip by the coordinate first, so an already-archived version costs no download at all.
        if [ -f "$ARCHIVE/$channel/$version/HytaleServer.jar" ]; then
            say "maven $channel $version: already archived"
            continue
        fi

        url="$MAVEN_BASE/$channel/$MAVEN_PATH/$version/Server-$version.jar"
        tmp="$ARCHIVE/$channel/.$version.jar.partial"
        say "maven $channel $version: fetching jar"
        if [ "$DRY_RUN" = 1 ]; then
            printf '  would: curl %s\n' "$url"
            continue
        fi

        mkdir -p "$ARCHIVE/$channel"
        if ! curl -fsSL --max-time 600 -o "$tmp" "$url"; then
            rm -f "$tmp"
            say "maven $channel $version: not available at $url, skipping"
            continue
        fi

        # The jar's own manifest names the version, not the coordinate it was published under. They have always
        # agreed so far; if they ever stop, the manifest wins and the mismatch is said out loud rather than
        # filed under a name that would make a later diff compare the wrong two builds.
        real=$(jar_field "$tmp" Implementation-Version)
        if [ -z "$real" ]; then
            rm -f "$tmp"
            say "maven $channel $version: no Implementation-Version in the jar, skipping"
            continue
        fi
        [ "$real" = "$version" ] || say "maven $channel $version: the jar calls itself $real; filing it as $real"

        dest="$ARCHIVE/$channel/$real"
        if [ -f "$dest/HytaleServer.jar" ]; then
            rm -f "$tmp"
            say "maven $channel $real: already archived"
            continue
        fi

        mkdir -p "$dest"
        mv "$tmp" "$dest/HytaleServer.jar"
        unzip -p "$dest/HytaleServer.jar" META-INF/MANIFEST.MF > "$dest/MANIFEST.MF" 2>/dev/null || true
        {
            echo "channel:  $channel"
            echo "version:  $real"
            echo "revision: $(jar_field "$dest/HytaleServer.jar" Implementation-Revision-Id)"
            echo "archived: $(date '+%Y-%m-%d %H:%M:%S %z') (fetched from $MAVEN_BASE/$channel)"
            echo "jar:      $(shasum -a 256 "$dest/HytaleServer.jar" | cut -d' ' -f1)"
            echo "assets:   not archived - Maven publishes the server jar only"
        } > "$dest/info.txt"
        say "maven $channel $real: done (jar only)"
    done
}

# Oldest first by version order, so pruning drops the ones least likely to be wanted.
#
# Only archives that carry Assets.zip are candidates. A jar-only archive is about 110MB against 3.8GB, and it
# is the half that cannot be got back: the launcher install is gone the moment it updates, and Maven keeps only
# a handful of versions per channel before pruning the rest. So --keep counts the big ones, and the diff chain
# survives a default run. Deleting a jar-only archive to save a thirtieth of the space of the thing beside it
# would be the wrong trade in any case; doing it silently, to the only surviving copy, would be worse.
prune_channel() {  # channel
    local channel="$1"
    local -a versions=() lean=()
    while IFS= read -r v; do
        [ -n "$v" ] || continue
        if [ -f "$ARCHIVE/$channel/$v/Assets.zip" ]; then versions+=("$v"); else lean+=("$v"); fi
    done < <(archived_versions "$channel")

    [ "${#lean[@]}" -eq 0 ] || say "$channel: keeping ${#lean[@]} jar-only archive(s), which --keep does not count"

    local n=${#versions[@]}
    [ "$n" -gt "$KEEP" ] || return 0
    local drop=$((n - KEEP)) i
    for ((i = 0; i < drop; i++)); do
        say "$channel ${versions[$i]}: pruning (keeping the $KEEP newest with assets)"
        run rm -rf "$ARCHIVE/$channel/${versions[$i]}"
    done
}

if [ "$LIST_ONLY" = 1 ]; then
    list_archive
    exit 0
fi

# --from-maven and --backfill do not read the install, so they are allowed to work without one.
if [ ! -d "$INSTALL_ROOT" ]; then
    if [ "$FROM_MAVEN" = 0 ] && [ "$BACKFILL" = 0 ]; then
        die "no Hytale install found at $INSTALL_ROOT"
    fi
    say "no Hytale install at $INSTALL_ROOT; doing only what was asked for besides it"
fi
run mkdir -p "$ARCHIVE"

if [ -d "$INSTALL_ROOT" ]; then
    for channel in "${CHANNELS[@]}"; do
        archive_channel "$channel"
    done
fi

[ "$BACKFILL" = 1 ] && backfill_from_gradle_cache

if [ "$FROM_MAVEN" = 1 ]; then
    for channel in "${CHANNELS[@]}"; do
        fetch_from_maven "$channel"
    done
fi

if [ "$FROM_MAVEN" = 1 ] && [ "$KEEP_SET" = 0 ]; then
    say ""
    say "not pruning: --from-maven was used without --keep, and pruning what was just fetched would"
    say "waste the download. Pass --keep N when you want the archive trimmed."
else
    for channel in "${CHANNELS[@]}"; do
        prune_channel "$channel"
    done
fi

say ""
list_archive
