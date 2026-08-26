#!/usr/bin/env bash
#
# Retained so existing invocations keep working. The @Shadow check now lives in
# tools/check_mixin_targets.py, together with the other Mixin annotation checks.
#
# The bash version accepted any occurrence of the name followed by one of `;=(),`, which matches
# a *call* as readily as a declaration. That let real bugs through twice: DistanceManager.update
# passed because the file calls some other .update(), and CompoundTag.entries passed because
# 1.20.1 has an entries() *method* next to the tags field the @Shadow actually needed. Both
# compiled, and both died at class-transform time on the first world load.
#
# The replacement requires a declaration shape, walks supertypes so inherited members are not
# reported, and understands records and enums, whose members are declared in neither shape.

exec py "$(dirname "$0")/check_mixin_targets.py" "$@"
