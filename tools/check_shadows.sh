#!/usr/bin/env bash
#
# Checks every @Shadow name in the ported mixins against the Mojang-mapped Minecraft sources.
#
# The Mixin annotation processor does not catch these: a @Shadow naming a field that does not
# exist compiles without complaint and fails at class-transform time, so the game boots far
# enough to look healthy and then dies on the first world load.
#
# The Yarn-to-Mojmap translation leaves exactly this residue. RandomState.noiseRouter is Yarn for
# what Mojang calls router; NoiseInterpolator.x0y0z0 is Yarn for noise000. Nothing before this
# script noticed either, because both compile.
#
# Usage: tools/check_shadows.sh [module...]   (default: the modules in settings.gradle)
# Requires the Mojmap sources at ../mc-1.20.1-sources; override with MC_SOURCES.

set -u

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SOURCES="${MC_SOURCES:-$ROOT/../mc-1.20.1-sources}"

if [ ! -d "$SOURCES" ]; then
    echo "Minecraft sources not found at $SOURCES; set MC_SOURCES" >&2
    exit 2
fi

modules=("$@")
if [ ${#modules[@]} -eq 0 ]; then
    # Only what the build actually compiles. The tree still holds modules from later phases,
    # and reporting those would bury the findings that matter today.
    mapfile -t modules < <(grep -oE "^include '[^']+'" "$ROOT/settings.gradle" \
                           | sed -E "s/^include '//; s/'$//" | grep '^c2me')
fi

problems=0
checked=0

for module in "${modules[@]}"; do
    dir="$ROOT/$module/src/main/java"
    [ -d "$dir" ] || continue
    while IFS= read -r file; do
        target=$(grep -oE '@Mixin\((value = )?[A-Za-z0-9_.]+\.class' "$file" | head -1 \
                 | sed -E 's/@Mixin\((value = )?//; s/\.class$//')
        [ -n "$target" ] || continue

        outer="${target%%.*}"
        import=$(grep -oE "^import (static )?[a-z0-9_.]+\.${outer};" "$file" | head -1 \
                 | sed -E 's/^import (static )?//; s/;$//')
        [ -n "$import" ] || continue
        path="$SOURCES/$(echo "$import" | tr '.' '/').java"
        [ -f "$path" ] || continue

        checked=$((checked + 1))

        # A @Shadow applies to the next member declaration, which may be on the same line or a
        # few lines down past further annotations. The declared name is the identifier just
        # before '(' for a method or ';' for a field.
        names=$(awk '
            /@Shadow/ { pending = 1 }
            pending {
                line = $0
                sub(/.*@Shadow/, "", line)
                # Skip annotation-only lines; wait for the declaration.
                if (match(line, /[A-Za-z0-9_$]+[ \t]*\(/)) {
                    name = substr(line, RSTART, RLENGTH)
                    sub(/[ \t]*\($/, "", name)
                    print name; pending = 0; next
                }
                if (match(line, /[A-Za-z0-9_$]+[ \t]*;/)) {
                    name = substr(line, RSTART, RLENGTH)
                    sub(/[ \t]*;$/, "", name)
                    print name; pending = 0; next
                }
            }
        ' "$file" | sort -u)

        for name in $names; do
            # Anchored to something that looks like a declaration or a call: a bare substring
            # search matches the name in a comment or an unrelated parameter and reports a pass
            # that is not one -- ChunkMap.world got through exactly that way.
            if ! grep -qE "[^A-Za-z0-9_\$]${name}[ \t]*[;=(),]" "$path"; then
                echo "$module/${file#$dir/}: @Shadow '$name' not in $import"
                problems=$((problems + 1))
            fi
        done
    done < <(find "$dir" -name '*.java' -path '*mixin*')
done

echo "checked $checked mixins, $problems suspicious names"
[ "$problems" -eq 0 ]
