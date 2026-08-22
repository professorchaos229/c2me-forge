# Port tooling

Mechanical Yarn -> Mojmap translation helpers. They exist because the port is ~700 files
of the same three mechanical edits, and doing those by hand invites silent mistakes.

| script | what it does |
|---|---|
| `build_map.py` | Derives a Yarn->Mojmap **class** map by pairing same-named files between upstream C2ME and the c2meF Forge port, seeded from `@Mixin` targets and iterated to a fixpoint. |
| `extra_map.py` | Hand-written supplementary class mappings, each **validated** against the real 1.20.1 Mojmap sources. Also records classes with no 1.20.1 counterpart in `no_1201.json`. |
| `translate.py` | Rewrites imports and the simple names that changed with them. Reports files touching classes that do not exist in 1.20.1. |
| `fix_accessors.py` | Pins `@Accessor`/`@Invoker` member names using c2meF's translations, joined on the (stable) C2ME method name. |
| `resolve_members.py` | Resolves remaining member names against the 1.20.1 Mojmap sources by type match + name similarity. Refuses to guess when ambiguous. |

`yarn2moj.json` is the accumulated class map (150 entries, all validated to exist in 1.20.1).

These need the Mojmap sources extracted to `S:\claude_code\c2me\mc-1.20.1-sources` (from
ForgeGradle's cache: `forge-1.20.1-47.4.20_mapped_official_1.20.1-sources.jar`). That directory
is Mojang-licensed and deliberately lives **outside** this repo.

Convention for accessors, following c2meF: keep the C2ME method name and pin the Mojmap member
name in the annotation (`@Accessor("level") ServerLevel getWorld();`) so no call site moves.
